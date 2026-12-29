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
import java.util.concurrent.atomic.AtomicInteger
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
    private class ObserverSlot(
        val state: MutableStateFlow<ScoreEntry?> = MutableStateFlow(null),
        val count: AtomicInteger = AtomicInteger(0),
        @Volatile var currentQuery: ScoreQuery? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val queueMutex = Mutex()
    private val pending = LinkedHashMap<String, ScoreQuery>()
    private val inFlight = HashSet<String>()
    private val activeSlots = ConcurrentHashMap<String, ObserverSlot>()

    private val configGeneration = AtomicLong(0L)
    private var batchJob: Job? = null
    private var backoffWakeJob: Job? = null

    @Volatile
    private var consecutiveFailures = 0

    @Volatile
    private var backoffUntilMillis = 0L

    private val isActiveFlow: Flow<Boolean> = combine(
        preferences.enabled.changes(),
        preferences.serverAddress.changes(),
        preferences.apiKey.changes(),
    ) { enabled, address, key ->
        enabled && ScoresClient.normalizeAddress(address) != null && key.isNotBlank()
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
            activeSlots[cacheKey]?.let { slot ->
                slot.currentQuery = query
                slot.state.value = null
            }
            return flowOf(null)
        }
        return flow {
            ensureCacheForCurrentServer()
            val slot = activeSlots.computeIfAbsent(cacheKey) { ObserverSlot() }
            slot.count.incrementAndGet()
            slot.currentQuery = query

            val cached = diskCache.get(cacheKey)
            val satisfied = cached != null && diskCache.isSatisfiedBy(cached, query)
            if (satisfied) {
                slot.state.value = cached!!.entry
            } else {
                slot.state.value = null
            }

            if (!satisfied || !diskCache.isFresh(cached!!)) {
                enqueue(cacheKey, query)
            }

            emitAll(slot.state)
        }.onCompletion {
            val slot = activeSlots[cacheKey]
            if (slot != null && slot.count.decrementAndGet() <= 0) {
                activeSlots.remove(cacheKey, slot)
                scope.launch {
                    queueMutex.withLock {
                        if ((activeSlots[cacheKey]?.count?.get() ?: 0) <= 0) {
                            pending.remove(cacheKey)
                        }
                    }
                }
            }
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
        val cacheKey = query.key.serialize()
        val generation = configGeneration.get()

        return try {
            val cached = diskCache.get(cacheKey)
            val cachedId = if (cached != null && diskCache.isSatisfiedBy(cached, query)) {
                cached.entry.id
            } else {
                null
            }
            val existingId = query.ids?.mangabaka ?: cachedId
            val resolvedId = existingId ?: run {
                val matched = matchWithFallback(query) ?: return null
                if (!isStillCurrent(cacheKey, query, generation)) return null
                if (matched.id == null) {
                    storeAndEmit(cacheKey, matched, query)
                    return matched
                }
                matched.id
            }

            val refreshed = client.refresh(resolvedId)
            if (!isStillCurrent(cacheKey, query, generation)) return null
            recordSuccess()

            if (refreshed != null) {
                storeAndEmit(cacheKey, refreshed, query)
                return refreshed
            }

            // 404: entry was merged or removed on the server — forget cached entry and match again
            diskCache.remove(cacheKey)
            activeSlots[cacheKey]?.let { slot ->
                if (slot.currentQuery == query) slot.state.value = null
            }
            if (query.ids?.mangabaka != null) return null

            val rematched = matchWithFallback(query) ?: return null
            if (!isStillCurrent(cacheKey, query, generation)) return null
            val finalEntry = if (rematched.id != null && rematched.id != resolvedId) {
                client.refresh(rematched.id) ?: rematched
            } else {
                rematched
            }
            if (!isStillCurrent(cacheKey, query, generation)) return null
            storeAndEmit(cacheKey, finalEntry, query)
            finalEntry
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            recordFailure(generation)
            null
        }
    }

    suspend fun search(query: String, limit: Int = 20): List<ScoreSearchResult> = withContext(dispatcher) {
        if (!preferences.isConfigured()) return@withContext emptyList()
        client.search(query, limit)
    }

    suspend fun testConnection(
        address: String = preferences.serverAddress.get(),
        apiKey: String = preferences.apiKey.get(),
    ): Boolean = withContext(dispatcher) {
        client.isValid(address, apiKey)
    }

    fun link(sourceId: Long, url: String, mangabakaId: Long) {
        overrides.link(sourceId, url, mangabakaId)
        val cacheKey = ScoreKey(sourceId, url).serialize()
        diskCache.remove(cacheKey)
    }

    fun suppress(sourceId: Long, url: String) {
        overrides.suppress(sourceId, url)
        val cacheKey = ScoreKey(sourceId, url).serialize()
        diskCache.remove(cacheKey)
        activeSlots[cacheKey]?.state?.value = null
    }

    fun automatic(sourceId: Long, url: String) {
        overrides.automatic(sourceId, url)
        val cacheKey = ScoreKey(sourceId, url).serialize()
        diskCache.remove(cacheKey)
    }

    fun isBackingOff(): Boolean = clock() < backoffUntilMillis

    fun recordCoverSuccess() {
        recordSuccess()
    }

    fun recordCoverFailure() {
        recordFailure(configGeneration.get())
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
        consecutiveFailures = 0
        backoffUntilMillis = 0L
        backoffWakeJob?.cancel()
        backoffWakeJob = null
    }

    private fun recordSuccess() {
        consecutiveFailures = 0
        backoffUntilMillis = 0L
        backoffWakeJob?.cancel()
        backoffWakeJob = null
    }

    private fun recordFailure(generation: Long) {
        if (configGeneration.get() != generation) return
        val failures = ++consecutiveFailures
        val shift = min(failures - 1, 10)
        val backoff = min(initialBackoffMillis * (1L shl shift), maxBackoffMillis)
        backoffUntilMillis = clock() + backoff
        backoffWakeJob?.cancel()
        backoffWakeJob = scope.launch {
            delay(backoff)
            if (configGeneration.get() == generation && !isBackingOff()) {
                requeueActiveObservers()
            }
        }
    }

    private fun requeueActiveObservers() {
        if (!preferences.isActive()) return
        scope.launch {
            for ((cacheKey, slot) in activeSlots) {
                val query = slot.currentQuery ?: continue
                if (query.suppressed || slot.count.get() <= 0) continue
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

    private suspend fun enqueue(cacheKey: String, query: ScoreQuery) {
        if (isBackingOff()) return
        queueMutex.withLock {
            if (cacheKey in inFlight) return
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
                    if (slot != null && slot.count.get() > 0 && slot.currentQuery == q && k !in inFlight) {
                        inFlight.add(k)
                        taken.add(k to q)
                    }
                }
                taken
            }

            if (batch.isEmpty()) return

            val generation = configGeneration.get()
            try {
                executeBatch(batch, generation)
            } finally {
                queueMutex.withLock {
                    for ((k, _) in batch) {
                        inFlight.remove(k)
                    }
                }
            }
        }
    }

    private suspend fun executeBatch(
        batch: List<Pair<String, ScoreQuery>>,
        generation: Long,
    ) {
        val requestItems = batch.mapIndexed { index, (_, q) ->
            MatchRequestItem(
                ref = index.toString(),
                title = q.title,
                author = q.author,
                ids = q.ids,
            )
        }
        val responseMap = try {
            client.match(requestItems)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            recordFailure(generation)
            return
        }

        if (configGeneration.get() != generation) return
        recordSuccess()

        val fallbackQueries = mutableListOf<Pair<String, ScoreQuery>>()
        val toStore = LinkedHashMap<String, Pair<ScoreEntry, ScoreQuery?>>(batch.size)

        batch.forEachIndexed { index, (cacheKey, query) ->
            if (!isStillCurrent(cacheKey, query, generation)) return@forEachIndexed
            val entry = responseMap[index.toString()] ?: ScoreEntry(status = ScoreStatus.NONE)
            if (entry.status == ScoreStatus.NONE && query.fallbackTitle != null) {
                fallbackQueries.add(cacheKey to query)
            } else {
                toStore[cacheKey] = entry to query
            }
        }

        if (fallbackQueries.isNotEmpty() && configGeneration.get() == generation) {
            val fallbackItems = fallbackQueries.mapIndexed { index, (_, q) ->
                MatchRequestItem(
                    ref = index.toString(),
                    title = q.fallbackTitle!!,
                    author = q.author,
                    ids = q.ids,
                )
            }
            val fallbackMap = try {
                client.match(fallbackItems)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                recordFailure(generation)
                null
            }
            if (configGeneration.get() != generation) return
            if (fallbackMap != null) {
                fallbackQueries.forEachIndexed { index, (cacheKey, query) ->
                    if (isStillCurrent(cacheKey, query, generation)) {
                        val entry = fallbackMap[index.toString()] ?: ScoreEntry(status = ScoreStatus.NONE)
                        toStore[cacheKey] = entry to query
                    }
                }
            }
        }

        if (configGeneration.get() != generation || toStore.isEmpty()) return
        diskCache.putAll(toStore)
        for ((cacheKey, pair) in toStore) {
            val (entry, query) = pair
            if (query != null && isStillCurrent(cacheKey, query, generation)) {
                activeSlots[cacheKey]?.state?.value = entry
            }
        }
    }

    private suspend fun matchWithFallback(query: ScoreQuery): ScoreEntry? {
        val primary = client.match(
            listOf(
                MatchRequestItem(
                    ref = "0",
                    title = query.title,
                    author = query.author,
                    ids = query.ids,
                ),
            ),
        )["0"] ?: ScoreEntry(status = ScoreStatus.NONE)

        if (primary.status == ScoreStatus.NONE && query.fallbackTitle != null) {
            return try {
                client.match(
                    listOf(
                        MatchRequestItem(
                            ref = "0",
                            title = query.fallbackTitle,
                            author = query.author,
                            ids = query.ids,
                        ),
                    ),
                )["0"] ?: ScoreEntry(status = ScoreStatus.NONE)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                recordFailure(configGeneration.get())
                null
            }
        }
        return primary
    }

    private fun isStillCurrent(cacheKey: String, query: ScoreQuery, generation: Long): Boolean {
        if (configGeneration.get() != generation) return false
        val currentOverride = overrides.get(query.key)
        when (currentOverride) {
            is ScoreOverride.Suppress -> return false
            is ScoreOverride.Link -> if (query.ids?.mangabaka != currentOverride.mangabakaId) return false
            null -> if (query.ids?.mangabaka != null) return false
        }
        val slot = activeSlots[cacheKey]
        if (slot != null && slot.currentQuery != null && slot.currentQuery != query) return false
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
        if (slot != null && (slot.currentQuery == null || slot.currentQuery == query)) {
            slot.state.value = entry
        }
    }

    companion object {
        const val DEFAULT_BATCH_WINDOW_MILLIS = 50L
        const val DEFAULT_INITIAL_BACKOFF_MILLIS = 2L * 60L * 1000L
        const val DEFAULT_MAX_BACKOFF_MILLIS = 30L * 60L * 1000L
    }
}
