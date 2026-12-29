package eu.kanade.tachiyomi.data.scores

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tachiyomi.domain.manga.model.Manga
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Coordinates score lookups, batching, caching, backoff, and single-entry refresh.
 * When no server is configured or scores are disabled, does no I/O and creates no client or cache file.
 */
class ScoresRepository(
    private val preferences: ScoresPreferences,
    private val client: ScoresClient,
    private val diskCache: ScoresDiskCache,
    private val queryResolver: ScoreQueryResolver,
    private val overrides: ScoreOverridesStore,
    private val batchWindowMillis: Long = DEFAULT_BATCH_WINDOW_MILLIS,
    private val initialBackoffMillis: Long = DEFAULT_INITIAL_BACKOFF_MILLIS,
    private val maxBackoffMillis: Long = DEFAULT_MAX_BACKOFF_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val queueMutex = Mutex()
    private val pending = LinkedHashMap<String, ScoreQuery>()
    private val inFlight = HashSet<String>()
    private val activeObservers = ConcurrentHashMap<String, AtomicInteger>()
    private val updates = MutableSharedFlow<Pair<String, ScoreEntry?>>(extraBufferCapacity = 256)

    private val configGeneration = AtomicLong(0L)
    private var batchJob: Job? = null

    @Volatile
    private var consecutiveFailures = 0

    @Volatile
    private var backoffUntilMillis = 0L

    init {
        scope.launch {
            preferences.serverAddress.changes().collect { onServerConfigChanged() }
        }
        scope.launch {
            preferences.apiKey.changes().collect { onServerConfigChanged() }
        }
    }

    fun observe(manga: Manga): Flow<ScoreEntry?> {
        if (!preferences.isActive()) return flowOf(null)
        return flow {
            val query = queryResolver.resolve(manga)
            emitAll(observe(query))
        }
    }

    fun observe(query: ScoreQuery): Flow<ScoreEntry?> {
        if (!preferences.isActive() || query.suppressed) return flowOf(null)
        val cacheKey = query.key.serialize()
        return flow {
            val counter = activeObservers.computeIfAbsent(cacheKey) { AtomicInteger(0) }
            counter.incrementAndGet()

            val cached = diskCache.get(cacheKey)
            emit(cached?.entry)

            if (cached == null || !diskCache.isFresh(cached)) {
                enqueue(cacheKey, query)
            }

            updates.collect { (updatedKey, entry) ->
                if (updatedKey == cacheKey) {
                    emit(entry)
                }
            }
        }.onCompletion {
            val counter = activeObservers[cacheKey]
            if (counter != null && counter.decrementAndGet() <= 0) {
                activeObservers.remove(cacheKey, counter)
                scope.launch {
                    queueMutex.withLock {
                        if ((activeObservers[cacheKey]?.get() ?: 0) <= 0) {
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
    suspend fun refresh(manga: Manga): ScoreEntry? {
        if (!preferences.isActive()) return null
        val query = queryResolver.resolve(manga)
        return refresh(query)
    }

    suspend fun refresh(query: ScoreQuery): ScoreEntry? {
        if (!preferences.isActive() || query.suppressed) return null
        val cacheKey = query.key.serialize()
        val generation = configGeneration.get()

        return try {
            val existingId = query.ids?.mangabaka ?: diskCache.get(cacheKey)?.entry?.id
            val resolvedId = existingId ?: run {
                val matched = matchWithFallback(query)
                if (configGeneration.get() != generation) return null
                if (matched.id == null) {
                    storeAndEmit(cacheKey, matched)
                    return matched
                }
                matched.id
            }
            val refreshed = client.refresh(resolvedId)
            if (configGeneration.get() != generation) return null
            recordSuccess()
            if (refreshed != null) {
                storeAndEmit(cacheKey, refreshed)
            }
            refreshed
        } catch (_: ScoresException) {
            recordFailure(generation)
            null
        }
    }

    suspend fun search(query: String, limit: Int = 20): List<ScoreSearchResult> {
        if (!preferences.isConfigured()) return emptyList()
        return client.search(query, limit)
    }

    suspend fun testConnection(
        address: String = preferences.serverAddress.get(),
        apiKey: String = preferences.apiKey.get(),
    ): Boolean = client.isValid(address, apiKey)

    fun link(sourceId: Long, url: String, mangabakaId: Long) {
        overrides.link(sourceId, url, mangabakaId)
        invalidate(ScoreKey(sourceId, url))
    }

    fun suppress(sourceId: Long, url: String) {
        overrides.suppress(sourceId, url)
        val cacheKey = ScoreKey(sourceId, url).serialize()
        diskCache.remove(cacheKey)
        updates.tryEmit(cacheKey to null)
    }

    fun automatic(sourceId: Long, url: String) {
        overrides.automatic(sourceId, url)
        invalidate(ScoreKey(sourceId, url))
    }

    fun invalidate(key: ScoreKey) {
        val cacheKey = key.serialize()
        diskCache.remove(cacheKey)
        updates.tryEmit(cacheKey to null)
    }

    fun onServerConfigChanged() {
        configGeneration.incrementAndGet()
        resetBackoff()
        if (preferences.isConfigured()) {
            diskCache.clear()
        }
    }

    fun onConnectivityRestored() {
        resetBackoff()
    }

    private fun resetBackoff() {
        consecutiveFailures = 0
        backoffUntilMillis = 0L
    }

    private fun isBackingOff(): Boolean = clock() < backoffUntilMillis

    private fun recordSuccess() {
        consecutiveFailures = 0
        backoffUntilMillis = 0L
    }

    private fun recordFailure(generation: Long) {
        if (configGeneration.get() != generation) return
        val failures = ++consecutiveFailures
        val shift = min(failures - 1, 10)
        val backoff = min(initialBackoffMillis * (1L shl shift), maxBackoffMillis)
        backoffUntilMillis = clock() + backoff
    }

    private suspend fun enqueue(cacheKey: String, query: ScoreQuery) {
        if (isBackingOff()) return
        queueMutex.withLock {
            if (cacheKey in inFlight || cacheKey in pending) return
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
                // Drop items whose observers scrolled away before the batch was sent
                val iterator = pending.entries.iterator()
                val taken = ArrayList<Pair<String, ScoreQuery>>(min(pending.size, ScoresClient.MAX_BATCH_SIZE))
                while (iterator.hasNext() && taken.size < ScoresClient.MAX_BATCH_SIZE) {
                    val (k, q) = iterator.next()
                    iterator.remove()
                    if ((activeObservers[k]?.get() ?: 0) > 0 && k !in inFlight) {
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
        } catch (_: ScoresException) {
            recordFailure(generation)
            return
        }

        if (configGeneration.get() != generation) return
        recordSuccess()

        val fallbackQueries = mutableListOf<Pair<String, ScoreQuery>>()
        val toStore = LinkedHashMap<String, ScoreEntry>(batch.size)

        batch.forEachIndexed { index, (cacheKey, query) ->
            val entry = responseMap[index.toString()] ?: ScoreEntry(status = ScoreStatus.NONE)
            if (entry.status == ScoreStatus.NONE && query.fallbackTitle != null) {
                fallbackQueries.add(cacheKey to query)
            } else {
                toStore[cacheKey] = entry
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
            val fallbackMap = runCatching { client.match(fallbackItems) }.getOrNull()
            if (configGeneration.get() != generation) return
            fallbackQueries.forEachIndexed { index, (cacheKey, _) ->
                toStore[cacheKey] = fallbackMap?.get(index.toString()) ?: ScoreEntry(status = ScoreStatus.NONE)
            }
        }

        if (configGeneration.get() != generation) return
        diskCache.putAll(toStore)
        for ((cacheKey, entry) in toStore) {
            updates.tryEmit(cacheKey to entry)
        }
    }

    private suspend fun matchWithFallback(query: ScoreQuery): ScoreEntry {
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
            return client.match(
                listOf(
                    MatchRequestItem(
                        ref = "0",
                        title = query.fallbackTitle,
                        author = query.author,
                        ids = query.ids,
                    ),
                ),
            )["0"] ?: ScoreEntry(status = ScoreStatus.NONE)
        }
        return primary
    }

    private fun storeAndEmit(cacheKey: String, entry: ScoreEntry) {
        diskCache.put(cacheKey, entry)
        updates.tryEmit(cacheKey to entry)
    }

    companion object {
        const val DEFAULT_BATCH_WINDOW_MILLIS = 50L
        const val DEFAULT_INITIAL_BACKOFF_MILLIS = 2L * 60L * 1000L
        const val DEFAULT_MAX_BACKOFF_MILLIS = 30L * 60L * 1000L
    }
}
