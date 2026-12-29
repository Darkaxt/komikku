package eu.kanade.tachiyomi.data.scores

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.domain.manga.model.Manga
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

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

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            logUnexpectedError(throwable)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher + exceptionHandler)
    private val activeSlots = ConcurrentHashMap<String, ObserverSlot>()

    private val configState = MutableStateFlow(0L)
    val configurationFlow: StateFlow<Long> = configState.asStateFlow()

    private val automaticGeneration = AtomicLong(0L)
    private val writeSeq = AtomicLong(0L)
    private val latestStoredSeq = ConcurrentHashMap<String, Long>()
    private val writeLock = Any()

    private val serverLock = Any()

    @Volatile
    private var lastServer: ScoreServer? = preferences.server()

    private val correctionLock = Any()
    private var lastCorrectionJob: Job? = null

    private val backoff = ScoresBackoff(
        scope = scope,
        initialBackoffMillis = initialBackoffMillis,
        maxBackoffMillis = maxBackoffMillis,
        clock = clock,
        currentGeneration = configState::value,
        hasActiveObservers = { activeSlots.isNotEmpty() },
        onWake = ::requeueActiveObservers,
    )

    private val flights = ScoresFlightCoordinator(
        scope = scope,
        batchWindowMillis = batchWindowMillis,
        isActive = preferences::isActive,
        isBackingOff = backoff::isBackingOff,
        ensureBackoffWakeTimer = backoff::ensureWakeTimer,
        currentGeneration = configState::value,
        currentAutoGeneration = automaticGeneration::get,
        nextRequestSeq = writeSeq::incrementAndGet,
        hasActiveSlot = { activeSlots[it] != null },
        bestSlotQuery = { key ->
            activeSlots[key]?.takeIf { it.observerCount() > 0 }?.bestQuery()
        },
        onUnexpectedError = { generation, startedAt, error ->
            logUnexpectedError(error)
            backoff.recordFailure(generation, startedAt)
        },
        clock = clock,
    )

    private val lookup = ScoresLookup(
        client = client,
        diskCache = diskCache,
        isBatchActive = ::isBatchActive,
        isStillCurrent = ::isStillCurrent,
        storeAndEmit = ::storeAndEmit,
        storeAndEmitBatch = ::storeAndEmitBatch,
        invalidateSlotAndCache = ::invalidateSlotAndCache,
        awaitSharedMatch = flights::awaitSharedMatch,
        onSuccess = backoff::recordSuccess,
        onBackoffFailure = { generation, startedAt, error ->
            if (isBackoffFailure(error)) {
                backoff.recordFailure(generation, startedAt)
            }
        },
        clock = clock,
    )

    private val isActiveFlow: Flow<Boolean> = combine(
        preferences.enabled.changes(),
        preferences.serverChanges(),
    ) { enabled, server ->
        enabled && server != null
    }.distinctUntilChanged()

    init {
        scope.launch {
            preferences.serverChanges().collect { newServer ->
                try {
                    onServerChanged(newServer, forceIncrement = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logUnexpectedError(e)
                }
            }
        }
        scope.launch {
            preferences.enabled.changes()
                .distinctUntilChanged()
                .drop(1)
                .collect { enabled ->
                    onEnabledChanged(enabled)
                }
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
            val none = ScoreEntry(status = ScoreStatus.NONE)
            activeSlots[cacheKey]?.state?.value = none
            return flowOf(none)
        }
        return flow {
            val slot = activeSlots.compute(cacheKey) { _, existing ->
                (existing ?: ObserverSlot()).also { it.addObserver(query) }
            }!!
            val best = slot.bestQuery() ?: query

            val needsFetch = synchronized(writeLock) {
                ensureCacheForCurrentServerLocked()
                val cached = diskCache.get(cacheKey)
                val satisfied = cached != null && diskCache.isSatisfiedBy(cached, best)
                if (cached != null) {
                    if (diskCache.isCompatibleWith(cached, best)) {
                        slot.state.value = cached.entry
                    } else {
                        val seq = writeSeq.incrementAndGet()
                        latestStoredSeq.merge(cacheKey, seq) { a, b -> maxOf(a, b) }
                        diskCache.remove(cacheKey)
                        slot.state.value = ScoreEntry(status = ScoreStatus.NONE)
                    }
                } else if (slot.state.value?.status != ScoreStatus.NONE) {
                    slot.state.value = null
                }
                !satisfied || !diskCache.isFresh(cached)
            }

            if (needsFetch) {
                flights.enqueue(cacheKey, best, lookup::executeBatch)
            }

            emitAll(slot.state)
        }.onCompletion {
            val remaining = activeSlots.compute(cacheKey) { _, existing ->
                if (existing == null || existing.removeObserver(query) <= 0) null else existing
            }
            if (remaining == null) {
                flights.removePendingIfUnused(cacheKey)
            }
        }
    }

    /**
     * Returns the cached [ScoreEntry] for [manga] off the main thread without starting a network call.
     * Used to populate the title page's initial state so remembered scores appear on the first frame.
     */
    suspend fun cachedEntry(manga: Manga): ScoreEntry? = withContext(dispatcher) {
        if (!preferences.isActive()) return@withContext null
        val query = queryResolver.resolve(manga)
        if (query.suppressed) return@withContext null
        synchronized(writeLock) {
            ensureCacheForCurrentServerLocked()
            val cached = diskCache.get(query.key.serialize()) ?: return@withContext null
            if (!diskCache.isCompatibleWith(cached, query)) return@withContext null
            cached.entry
        }
    }

    sealed interface DialogLookupResult {
        data class Entry(val entry: ScoreEntry) : DialogLookupResult
        data object NothingFound : DialogLookupResult
        data object LinkedEntryNotFound : DialogLookupResult
        data object Suppressed : DialogLookupResult
        data object WrongKey : DialogLookupResult
        data object Unreachable : DialogLookupResult
    }

    /**
     * Explicit lookup for the "Scores" dialog. Runs whenever a server is configured (even if
     * scores are switched off or resting) and returns the real outcome instead of swallowing errors.
     */
    suspend fun loadForDialog(manga: Manga): DialogLookupResult = withContext(dispatcher) {
        if (!preferences.isConfigured()) return@withContext DialogLookupResult.Unreachable
        val query = queryResolver.resolve(manga)
        if (query.suppressed) return@withContext DialogLookupResult.Suppressed
        synchronized(writeLock) { ensureCacheForCurrentServerLocked() }
        val generation = configState.value
        val autoGeneration = automaticGeneration.get()

        try {
            val outcome = flights.runSharedSingleLookup(query, generation, autoGeneration, explicit = true) { seq, isExplicit ->
                lookup.lookupSingle(query, generation, autoGeneration, seq, isExplicit)
            }
            when (outcome) {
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
     * Automatic refresh of an opened title with `refresh=true`, respecting backoff and enabled state.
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
        if (isBackingOff()) {
            backoff.ensureWakeTimer()
            return null
        }
        synchronized(writeLock) { ensureCacheForCurrentServerLocked() }
        val generation = configState.value
        val autoGeneration = automaticGeneration.get()
        val startedAt = clock()

        return try {
            val outcome = flights.runSharedSingleLookup(query, generation, autoGeneration, explicit = false) { seq, isExplicit ->
                lookup.lookupSingle(query, generation, autoGeneration, seq, isExplicit)
            }
            when (outcome) {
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
                backoff.recordFailure(generation, startedAt)
            }
            null
        }
    }

    suspend fun search(query: String, limit: Int = 20): List<ScoreSearchResult> = withContext(dispatcher) {
        if (!preferences.isConfigured()) return@withContext emptyList()
        val config = configState.value
        val results = client.search(query, limit)
        if (configState.value != config || preferences.server() != lastServer) return@withContext emptyList()
        results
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

    suspend fun link(sourceId: Long, url: String, mangabakaId: Long) {
        submitCorrection(sourceId, url) { overrides.link(sourceId, url, mangabakaId) }
    }

    suspend fun suppress(sourceId: Long, url: String) {
        submitCorrection(sourceId, url) { overrides.suppress(sourceId, url) }
    }

    suspend fun automatic(sourceId: Long, url: String) {
        submitCorrection(sourceId, url) { overrides.automatic(sourceId, url) }
    }

    /**
     * Submits a correction on [scope] in strict FIFO order without taking [writeLock] on the
     * caller's thread (so a slow disk write never stalls the UI thread).
     */
    private suspend fun submitCorrection(sourceId: Long, url: String, applyOverrideWrite: () -> Unit) {
        val cacheKey = ScoreKey(sourceId, url).serialize()
        val seq = writeSeq.incrementAndGet()
        latestStoredSeq.merge(cacheKey, seq) { a, b -> maxOf(a, b) }
        val deferred = synchronized(correctionLock) {
            val previous = lastCorrectionJob
            scope.async {
                try {
                    previous?.join()
                    applyOverrideWrite()
                    synchronized(writeLock) {
                        latestStoredSeq.merge(cacheKey, seq) { a, b -> maxOf(a, b) }
                        diskCache.remove(cacheKey)
                        activeSlots[cacheKey]?.state?.value = ScoreEntry(status = ScoreStatus.NONE)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logUnexpectedError(e)
                }
            }.also { lastCorrectionJob = it }
        }
        deferred.await()
    }

    fun configuration(): Long = configState.value

    fun isBackingOff(): Boolean = backoff.isBackingOff()

    internal fun nowMillis(): Long = clock()

    fun recordCoverSuccess(configuration: Long) {
        backoff.recordSuccess(configuration, clock())
    }

    fun recordCoverFailure(error: Throwable, requestStartedAtMillis: Long, configuration: Long) {
        if (configState.value != configuration) return
        if (isBackoffFailure(error)) {
            backoff.recordFailure(configuration, requestStartedAtMillis)
        }
    }

    // TODO(covers-merge): remove once covers branch is merged (needed only for unmerged RatedCoverFetcher on this branch).
    fun recordCoverSuccess() {
        recordCoverSuccess(configuration())
    }

    // TODO(covers-merge): remove once covers branch is merged (needed only for unmerged RatedCoverFetcher on this branch).
    internal fun recordCoverFailure(error: Throwable, requestStartedAtMillis: Long) {
        recordCoverFailure(error, requestStartedAtMillis, configuration())
    }

    fun onServerConfigChanged() {
        onServerChanged(preferences.server(), forceIncrement = true)
    }

    fun onConnectivityRestored() {
        backoff.reset()
        requeueActiveObservers()
    }

    private fun onServerChanged(newServer: ScoreServer?, forceIncrement: Boolean) {
        val addressChanged: Boolean
        synchronized(serverLock) {
            if (!forceIncrement && newServer == lastServer) return
            addressChanged = lastServer?.address != newServer?.address
            lastServer = newServer
            configState.update { it + 1L }
        }
        backoff.reset()
        flights.clearPending()
        if (addressChanged) {
            synchronized(writeLock) {
                if (newServer != null) {
                    diskCache.ensureServerAddress(newServer.address)
                }
                val clearedValue = if (newServer != null) ScoreEntry(status = ScoreStatus.NONE) else null
                for (slot in activeSlots.values) {
                    slot.state.value = clearedValue
                }
            }
        }
        if (newServer != null && preferences.enabled.get()) {
            requeueActiveObservers()
        }
    }

    private fun onEnabledChanged(enabled: Boolean) {
        if (!enabled) {
            automaticGeneration.incrementAndGet()
            flights.clearPending()
        }
    }

    private fun ensureCacheForCurrentServerLocked() {
        val normalized = preferences.server()?.address ?: return
        diskCache.ensureServerAddress(normalized)
    }

    private fun requeueActiveObservers() {
        if (!preferences.isActive() || activeSlots.isEmpty()) return
        scope.launch {
            try {
                for ((cacheKey, slot) in activeSlots) {
                    val query = slot.bestQuery() ?: continue
                    if (query.suppressed || slot.observerCount() <= 0) continue
                    val cached = diskCache.get(cacheKey)
                    val freshAndSatisfied = cached != null &&
                        diskCache.isSatisfiedBy(cached, query) &&
                        diskCache.isFresh(cached)
                    if (!freshAndSatisfied) {
                        flights.enqueue(cacheKey, query, lookup::executeBatch)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logUnexpectedError(e)
            }
        }
    }

    private fun isBatchActive(generation: Long, autoGeneration: Long): Boolean =
        configState.value == generation &&
            preferences.server() == lastServer &&
            automaticGeneration.get() == autoGeneration &&
            preferences.isActive()

    private fun isStillCurrent(
        cacheKey: String,
        asked: ScoreQuery,
        generation: Long,
        autoGeneration: Long,
        explicit: Boolean,
    ): Boolean {
        if (configState.value != generation || preferences.server() != lastServer) return false
        if (!explicit && (automaticGeneration.get() != autoGeneration || !preferences.isActive())) {
            return false
        }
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
        is ScoreOverride.Suppress -> query.copy(suppressed = true, ids = null, fallbackTitle = null, author = null)
        is ScoreOverride.Link -> query.copy(
            suppressed = false,
            ids = ScoreIds(mangabaka = override.mangabakaId),
            fallbackTitle = null,
            author = null,
        )
        null -> query.copy(suppressed = false)
    }

    private fun storeAndEmit(
        cacheKey: String,
        entry: ScoreEntry,
        query: ScoreQuery,
        generation: Long,
        autoGeneration: Long,
        requestSeq: Long,
        explicit: Boolean,
    ) {
        synchronized(writeLock) {
            if (!isStillCurrent(cacheKey, query, generation, autoGeneration, explicit)) return
            if ((latestStoredSeq[cacheKey] ?: 0L) >= requestSeq) return
            latestStoredSeq.merge(cacheKey, requestSeq) { a, b -> maxOf(a, b) }
            diskCache.put(cacheKey, entry, query)
            val slot = activeSlots[cacheKey]
            val best = slot?.bestQuery()
            if (slot != null && (best == null || querySatisfies(query, best))) {
                slot.state.value = entry
            }
        }
    }

    private fun storeAndEmitBatch(
        entries: Map<String, Pair<ScoreEntry, ScoreQuery>>,
        generation: Long,
        autoGeneration: Long,
        requestSeq: Long,
    ) {
        synchronized(writeLock) {
            if (!isBatchActive(generation, autoGeneration)) return
            val surviving = LinkedHashMap<String, Pair<ScoreEntry, ScoreQuery?>>(entries.size)
            for ((cacheKey, pair) in entries) {
                val (entry, query) = pair
                if (!isStillCurrent(cacheKey, query, generation, autoGeneration, explicit = false)) continue
                if ((latestStoredSeq[cacheKey] ?: 0L) >= requestSeq) continue
                latestStoredSeq.merge(cacheKey, requestSeq) { a, b -> maxOf(a, b) }
                surviving[cacheKey] = entry to query
            }
            if (surviving.isEmpty()) return
            diskCache.putAll(surviving)
            for ((cacheKey, pair) in surviving) {
                val (entry, query) = pair
                val slot = activeSlots[cacheKey]
                val best = slot?.bestQuery()
                if (slot != null && query != null && (best == null || querySatisfies(query, best))) {
                    slot.state.value = entry
                }
            }
        }
    }

    private fun invalidateSlotAndCache(cacheKey: String, query: ScoreQuery, requestSeq: Long) {
        synchronized(writeLock) {
            if ((latestStoredSeq[cacheKey] ?: 0L) >= requestSeq) return
            diskCache.remove(cacheKey)
            activeSlots[cacheKey]?.let { slot ->
                val best = slot.bestQuery()
                if (best == null || querySatisfies(query, best)) {
                    slot.state.value = ScoreEntry(status = ScoreStatus.NONE)
                }
            }
        }
    }

    private fun logUnexpectedError(throwable: Throwable) {
        runCatching { Log.w(TAG, "Unexpected scores error: ${throwable.javaClass.simpleName}") }
    }

    companion object {
        private const val TAG = "ScoresRepository"
        const val DEFAULT_BATCH_WINDOW_MILLIS = 50L
        const val DEFAULT_INITIAL_BACKOFF_MILLIS = 2L * 60L * 1000L
        const val DEFAULT_MAX_BACKOFF_MILLIS = 30L * 60L * 1000L
    }
}
