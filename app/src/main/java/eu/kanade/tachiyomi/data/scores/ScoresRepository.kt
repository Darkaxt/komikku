package eu.kanade.tachiyomi.data.scores

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tachiyomi.domain.manga.model.Manga
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Coordinates score lookups, batching, caching, backoff, and single-entry refresh.
 * When no server is configured or scores are disabled, does no I/O and creates no client or cache file.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScoresRepository(
    private val preferences: ScoresPreferences,
    private val client: ScoresClient,
    private val diskCache: ScoresDiskCache,
    private val queryResolver: ScoreQueryResolver,
    private val overrides: ScoreOverridesStore,
    private val networkOnline: Flow<Boolean> = emptyFlow(),
    private val batchWindowMillis: Long = DEFAULT_BATCH_WINDOW_MILLIS,
    private val initialBackoffMillis: Long = DEFAULT_INITIAL_BACKOFF_MILLIS,
    private val maxBackoffMillis: Long = DEFAULT_MAX_BACKOFF_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private class ObserverSlot {
        val state: MutableStateFlow<ScoreEntry?> = MutableStateFlow(null)
        private val queries = ArrayList<ScoreQuery>()

        @Synchronized
        fun addObserver(query: ScoreQuery): Int {
            queries.add(query)
            return queries.size
        }

        @Synchronized
        fun removeObserver(query: ScoreQuery): Int {
            queries.remove(query)
            return queries.size
        }

        @Synchronized
        fun observerCount(): Int = queries.size

        @Synchronized
        fun bestQuery(): ScoreQuery? {
            var best: ScoreQuery? = null
            for (q in queries) {
                if (best == null || knowledgeRank(q) > knowledgeRank(best)) {
                    best = q
                }
            }
            return best
        }

        private fun knowledgeRank(q: ScoreQuery): Int {
            var rank = 0
            if (q.ids?.mangabaka != null) rank += 8
            if (q.ids != null && !q.ids.isEmpty()) rank += 4
            if (q.author != null) rank += 2
            if (q.fallbackTitle != null) rank += 1
            return rank
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val queueMutex = Mutex()
    private val pending = LinkedHashMap<String, ScoreQuery>()
    private val inFlight = HashMap<String, ScoreQuery>()
    private val activeSlots = ConcurrentHashMap<String, ObserverSlot>()

    private val configGeneration = AtomicLong(0L)
    private var batchJob: Job? = null

    private val backoffLock = Any()
    private var backoffWakeJob: Job? = null

    @Volatile
    private var consecutiveFailures = 0

    @Volatile
    private var backoffStartedAtMillis = 0L

    @Volatile
    private var backoffUntilMillis = 0L

    private val isActiveFlow: Flow<Boolean> = combine(
        preferences.enabled.changes(),
        preferences.serverChanges(),
    ) { enabled, server ->
        enabled && server != null
    }.distinctUntilChanged()

    init {
        scope.launch {
            preferences.serverAddress.changes()
                .distinctUntilChanged()
                .drop(1)
                .collect { onAddressChanged(it) }
        }
        scope.launch {
            preferences.apiKey.changes()
                .distinctUntilChanged()
                .drop(1)
                .collect { onApiKeyChanged() }
        }
        scope.launch {
            isActiveFlow.flatMapLatest { active ->
                if (active) networkOnline.distinctUntilChanged() else emptyFlow()
            }.collect { online ->
                if (online) {
                    onConnectivityRestored()
                }
            }
        }
    }

    fun observe(manga: Manga): Flow<ScoreEntry?> {
        return isActiveFlow.flatMapLatest { active ->
            if (!active) {
                flowOf(null)
            } else {
                overrides.observe(manga.source, manga.url).flatMapLatest {
                    flow<ScoreEntry?> {
                        val query = queryResolver.resolve(manga)
                        emitAll(observeResolved(query))
                    }
                }
            }
        }.flowOn(dispatcher)
    }

    fun observe(query: ScoreQuery): Flow<ScoreEntry?> {
        return isActiveFlow.flatMapLatest { active ->
            if (!active) {
                flowOf(null)
            } else {
                overrides.observe(query.key.sourceId, query.key.url).flatMapLatest { override ->
                    val effective = applyOverride(query, override)
                    observeResolved(effective)
                }
            }
        }.flowOn(dispatcher)
    }

    private fun observeResolved(query: ScoreQuery): Flow<ScoreEntry?> {
        val cacheKey = query.key.serialize()
        if (query.suppressed) {
            activeSlots[cacheKey]?.state?.value = null
            return flowOf(null)
        }
        return flow {
            ensureCacheForCurrentServer()
            val slot = activeSlots.compute(cacheKey) { _, existing ->
                (existing ?: ObserverSlot()).also { it.addObserver(query) }
            }!!
            val best = slot.bestQuery() ?: query

            val cached = diskCache.get(cacheKey)
            val satisfied = cached != null && diskCache.isSatisfiedBy(cached, best)
            if (cached != null) {
                val shouldClear = cached.query != null && (
                    cached.query.title != best.title ||
                        (best.ids?.mangabaka != null && cached.query.ids?.mangabaka != best.ids.mangabaka)
                    )
                if (shouldClear) {
                    slot.state.value = null
                } else {
                    slot.state.value = cached.entry
                }
            } else {
                slot.state.value = null
            }

            if (!satisfied || !diskCache.isFresh(cached!!)) {
                enqueue(cacheKey, best)
            }

            emitAll(slot.state)
        }.onCompletion {
            val remaining = activeSlots.compute(cacheKey) { _, existing ->
                if (existing == null || existing.removeObserver(query) <= 0) null else existing
            }
            if (remaining == null) {
                scope.launch {
                    queueMutex.withLock {
                        if (activeSlots[cacheKey] == null) {
                            pending.remove(cacheKey)
                        }
                    }
                }
            }
        }
    }

    /**
     * Returns the cached [ScoreEntry] for [manga] off the main thread without starting a network call.
     * Used to populate the title page's initial state so remembered scores appear on the first frame.
     */
    suspend fun cachedEntry(manga: Manga): ScoreEntry? = withContext(dispatcher) {
        if (!preferences.isActive()) return@withContext null
        ensureCacheForCurrentServer()
        val query = queryResolver.resolve(manga)
        if (query.suppressed) return@withContext null
        val cached = diskCache.get(query.key.serialize()) ?: return@withContext null
        if (!diskCache.isSatisfiedBy(cached, query)) return@withContext null
        cached.entry
    }

    sealed interface DialogLookupResult {
        data class Entry(val entry: ScoreEntry) : DialogLookupResult
        data object NothingFound : DialogLookupResult
        data object LinkedEntryNotFound : DialogLookupResult
        data object Suppressed : DialogLookupResult
        data object WrongKey : DialogLookupResult
        data object Unreachable : DialogLookupResult
    }

    private val lookup = ScoresLookup(
        client = client,
        diskCache = diskCache,
        currentGeneration = configGeneration::get,
        isStillCurrent = ::isStillCurrent,
        storeAndEmit = ::storeAndEmit,
        emitToSlot = { cacheKey, entry -> activeSlots[cacheKey]?.state?.value = entry },
        clearActiveSlot = ::clearActiveSlot,
        onSuccess = ::recordSuccess,
        onBackoffFailure = { generation, startedAt, error ->
            if (isBackoffFailure(error)) {
                recordFailure(generation, startedAt)
            }
        },
        clock = clock,
    )

    /**
     * Explicit lookup for the "Scores" dialog. Runs whenever a server is configured (even if
     * scores are switched off) and returns the real outcome instead of swallowing errors.
     */
    suspend fun loadForDialog(manga: Manga): DialogLookupResult = withContext(dispatcher) {
        if (!preferences.isConfigured()) return@withContext DialogLookupResult.Unreachable
        val query = queryResolver.resolve(manga)
        if (query.suppressed) return@withContext DialogLookupResult.Suppressed
        ensureCacheForCurrentServer()
        val generation = configGeneration.get()

        try {
            when (val outcome = lookup.lookupSingle(query, generation)) {
                is ScoresLookup.Outcome.Entry -> DialogLookupResult.Entry(outcome.entry)
                ScoresLookup.Outcome.NothingFound -> DialogLookupResult.NothingFound
                ScoresLookup.Outcome.LinkedEntryNotFound -> DialogLookupResult.LinkedEntryNotFound
                ScoresLookup.Outcome.Stale -> DialogLookupResult.Unreachable
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ScoresException) {
            if (e.isAuthError) DialogLookupResult.WrongKey else DialogLookupResult.Unreachable
        } catch (_: Throwable) {
            DialogLookupResult.Unreachable
        }
    }

    /**
     * Always asks the server for the latest scores of an opened title with `refresh=true`,
     * replacing the cached entry everywhere (including its cover version).
     */
    suspend fun refresh(manga: Manga): ScoreEntry? = withContext(dispatcher) {
        if (!preferences.isActive()) return@withContext null
        val query = queryResolver.resolve(manga)
        refreshResolved(query)
    }

    suspend fun refresh(query: ScoreQuery): ScoreEntry? = withContext(dispatcher) {
        if (!preferences.isActive()) return@withContext null
        val effective = applyOverride(query, overrides.get(query.key))
        refreshResolved(effective)
    }

    private suspend fun refreshResolved(query: ScoreQuery): ScoreEntry? {
        if (!preferences.isActive() || query.suppressed) return null
        ensureCacheForCurrentServer()
        val generation = configGeneration.get()
        val startedAt = clock()

        return try {
            when (val outcome = lookup.lookupSingle(query, generation)) {
                is ScoresLookup.Outcome.Entry -> outcome.entry
                ScoresLookup.Outcome.NothingFound -> ScoreEntry(status = ScoreStatus.NONE)
                ScoresLookup.Outcome.LinkedEntryNotFound,
                ScoresLookup.Outcome.Stale,
                -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (isBackoffFailure(e)) {
                recordFailure(generation, startedAt)
            }
            null
        }
    }

    private fun clearActiveSlot(cacheKey: String, query: ScoreQuery) {
        activeSlots[cacheKey]?.let { slot ->
            val best = slot.bestQuery()
            if (best == null || querySatisfies(query, best)) {
                slot.state.value = null
            }
        }
    }

    suspend fun search(query: String, limit: Int = 20): List<ScoreSearchResult> = withContext(dispatcher) {
        if (!preferences.isConfigured()) return@withContext emptyList()
        client.search(query, limit)
    }

    suspend fun testConnection(): Boolean = withContext(dispatcher) {
        client.isValid()
    }

    suspend fun testConnection(
        address: String,
        apiKey: String,
    ): Boolean = withContext(dispatcher) {
        client.isValid(address, apiKey)
    }

    suspend fun link(sourceId: Long, url: String, mangabakaId: Long) = withContext(dispatcher) {
        overrides.link(sourceId, url, mangabakaId)
        val cacheKey = ScoreKey(sourceId, url).serialize()
        diskCache.remove(cacheKey)
        activeSlots[cacheKey]?.state?.value = null
    }

    suspend fun suppress(sourceId: Long, url: String) = withContext(dispatcher) {
        overrides.suppress(sourceId, url)
        val cacheKey = ScoreKey(sourceId, url).serialize()
        diskCache.remove(cacheKey)
        activeSlots[cacheKey]?.state?.value = ScoreEntry(status = ScoreStatus.NONE)
    }

    suspend fun automatic(sourceId: Long, url: String) = withContext(dispatcher) {
        overrides.automatic(sourceId, url)
        val cacheKey = ScoreKey(sourceId, url).serialize()
        diskCache.remove(cacheKey)
        activeSlots[cacheKey]?.state?.value = null
    }

    fun configuration(): Long = configGeneration.get()

    fun isBackingOff(): Boolean = clock() < backoffUntilMillis

    internal fun nowMillis(): Long = clock()

    fun recordCoverSuccess(configuration: Long) {
        if (configGeneration.get() != configuration) return
        recordSuccess()
    }

    fun recordCoverFailure(error: Throwable, requestStartedAtMillis: Long, configuration: Long) {
        if (configGeneration.get() != configuration) return
        if (isBackoffFailure(error)) {
            recordFailure(configuration, requestStartedAtMillis)
        }
    }

    // TODO(covers-merge): remove legacy overloads once covers branch is merged.
    fun recordCoverSuccess() {
        recordCoverSuccess(configuration())
    }

    // TODO(covers-merge): remove legacy overloads once covers branch is merged.
    fun recordCoverFailure() {
        recordFailure(configuration(), clock())
    }

    // TODO(covers-merge): remove legacy overloads once covers branch is merged.
    internal fun recordCoverFailure(error: Throwable, requestStartedAtMillis: Long) {
        recordCoverFailure(error, requestStartedAtMillis, configuration())
    }

    fun onServerConfigChanged() {
        onAddressChanged(preferences.serverAddress.get())
    }

    fun onConnectivityRestored() {
        resetBackoff()
        requeueActiveObservers()
    }

    private fun onAddressChanged(newAddress: String) {
        configGeneration.incrementAndGet()
        resetBackoff()
        val normalized = ScoresClient.normalizeAddress(newAddress)
        if (normalized != null) {
            diskCache.ensureServerAddress(normalized)
        }
        requeueActiveObservers()
    }

    private fun onApiKeyChanged() {
        configGeneration.incrementAndGet()
        resetBackoff()
        requeueActiveObservers()
    }

    private fun ensureCacheForCurrentServer() {
        val normalized = ScoresClient.normalizeAddress(preferences.serverAddress.get()) ?: return
        diskCache.ensureServerAddress(normalized)
    }

    private fun resetBackoff() {
        synchronized(backoffLock) {
            consecutiveFailures = 0
            backoffStartedAtMillis = 0L
            backoffUntilMillis = 0L
            backoffWakeJob?.cancel()
            backoffWakeJob = null
        }
    }

    private fun recordSuccess() {
        synchronized(backoffLock) {
            consecutiveFailures = 0
            backoffStartedAtMillis = 0L
            backoffUntilMillis = 0L
            backoffWakeJob?.cancel()
            backoffWakeJob = null
        }
    }

    private fun recordFailure(generation: Long, requestStartedAtMillis: Long) {
        synchronized(backoffLock) {
            if (configGeneration.get() != generation) return
            val now = clock()
            // Already resting, or this request was sent before the current rest began: count once
            if (now < backoffUntilMillis || requestStartedAtMillis < backoffStartedAtMillis) return

            val failures = ++consecutiveFailures
            val shift = min(failures - 1, 10)
            val backoff = min(initialBackoffMillis * (1L shl shift), maxBackoffMillis)
            backoffStartedAtMillis = now
            backoffUntilMillis = now + backoff

            backoffWakeJob?.cancel()
            backoffWakeJob = if (activeSlots.isNotEmpty()) {
                scope.launch {
                    delay(backoff)
                    if (configGeneration.get() == generation && !isBackingOff() && activeSlots.isNotEmpty()) {
                        requeueActiveObservers()
                    }
                }
            } else {
                null
            }
        }
    }

    private fun requeueActiveObservers() {
        if (!preferences.isActive() || activeSlots.isEmpty()) return
        scope.launch {
            for ((cacheKey, slot) in activeSlots) {
                val query = slot.bestQuery() ?: continue
                if (query.suppressed || slot.observerCount() <= 0) continue
                val cached = diskCache.get(cacheKey)
                val freshAndSatisfied = cached != null &&
                    diskCache.isSatisfiedBy(cached, query) &&
                    diskCache.isFresh(cached)
                if (!freshAndSatisfied) {
                    enqueue(cacheKey, query)
                }
            }
        }
    }

    private fun ensureBackoffWakeTimer() {
        synchronized(backoffLock) {
            val remaining = backoffUntilMillis - clock()
            if (remaining <= 0L || activeSlots.isEmpty() || backoffWakeJob?.isActive == true) return
            val generation = configGeneration.get()
            backoffWakeJob = scope.launch {
                delay(remaining)
                if (configGeneration.get() == generation && !isBackingOff() && activeSlots.isNotEmpty()) {
                    requeueActiveObservers()
                }
            }
        }
    }

    private suspend fun enqueue(cacheKey: String, query: ScoreQuery) {
        if (isBackingOff()) {
            ensureBackoffWakeTimer()
            return
        }
        queueMutex.withLock {
            if (inFlight[cacheKey] == query) return
            pending[cacheKey] = query
            if (batchJob?.isActive != true) {
                batchJob = scope.launch {
                    delay(batchWindowMillis)
                    drainBatches()
                }
            }
        }
    }

    private suspend fun drainBatches() {
        while (true) {
            if (!preferences.isActive() || isBackingOff()) {
                queueMutex.withLock { pending.clear() }
                return
            }

            val batch: List<Pair<String, ScoreQuery>> = queueMutex.withLock {
                val iterator = pending.entries.iterator()
                val taken = ArrayList<Pair<String, ScoreQuery>>(min(pending.size, ScoresClient.MAX_BATCH_SIZE))
                while (iterator.hasNext() && taken.size < ScoresClient.MAX_BATCH_SIZE) {
                    val (k, q) = iterator.next()
                    iterator.remove()
                    val slot = activeSlots[k]
                    val best = slot?.bestQuery()
                    if (slot != null &&
                        slot.observerCount() > 0 &&
                        best != null &&
                        querySatisfies(q, best) &&
                        inFlight[k] != q
                    ) {
                        inFlight[k] = q
                        taken.add(k to q)
                    }
                }
                taken
            }

            if (batch.isEmpty()) return

            val generation = configGeneration.get()
            val startedAt = clock()
            try {
                lookup.executeBatch(batch, generation)
            } finally {
                queueMutex.withLock {
                    for ((k, q) in batch) {
                        if (inFlight[k] == q) {
                            inFlight.remove(k)
                        }
                    }
                }
            }
        }
    }

    private fun isStillCurrent(cacheKey: String, asked: ScoreQuery, generation: Long): Boolean {
        if (configGeneration.get() != generation) return false
        val currentOverride = overrides.get(asked.key)
        when (currentOverride) {
            is ScoreOverride.Suppress -> return false
            is ScoreOverride.Link -> if (asked.ids?.mangabaka != currentOverride.mangabakaId) return false
            null -> if (asked.ids?.mangabaka != null) return false
        }
        val best = activeSlots[cacheKey]?.bestQuery()
        if (best != null && !querySatisfies(asked, best)) return false
        return true
    }

    private fun applyOverride(query: ScoreQuery, override: ScoreOverride?): ScoreQuery = when (override) {
        is ScoreOverride.Suppress -> query.copy(suppressed = true, ids = null)
        is ScoreOverride.Link -> query.copy(suppressed = false, ids = ScoreIds(mangabaka = override.mangabakaId))
        null -> query.copy(suppressed = false)
    }

    private fun storeAndEmit(cacheKey: String, entry: ScoreEntry, query: ScoreQuery) {
        diskCache.put(cacheKey, entry, query)
        val slot = activeSlots[cacheKey]
        val best = slot?.bestQuery()
        if (slot != null && (best == null || querySatisfies(query, best))) {
            slot.state.value = entry
        }
    }

    companion object {
        const val DEFAULT_BATCH_WINDOW_MILLIS = 50L
        const val DEFAULT_INITIAL_BACKOFF_MILLIS = 2L * 60L * 1000L
        const val DEFAULT_MAX_BACKOFF_MILLIS = 30L * 60L * 1000L
    }
}
