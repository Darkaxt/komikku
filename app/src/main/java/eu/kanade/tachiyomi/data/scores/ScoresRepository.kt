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
 * When no server is configured or scores are disabled, does no I/O, creates no client or cache file, and keeps nothing
 * in memory. What the user asks for in the Scores window is still done then, and leaves nothing behind either.
 *
 * @param onInactive called when scores were switched off or the server was removed, to forget what others keep
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScoresRepository(
    private val preferences: ScoresPreferences,
    private val client: ScoresClient,
    private val diskCache: ScoresDiskCache,
    private val queryResolver: ScoreQueryResolver,
    private val overrides: ScoreOverridesStore,
    private val networkOnline: Flow<Boolean> = emptyFlow(),
    private val onInactive: () -> Unit = {},
    private val batchWindowMillis: Long = DEFAULT_BATCH_WINDOW_MILLIS,
    private val initialBackoffMillis: Long = DEFAULT_INITIAL_BACKOFF_MILLIS,
    private val maxBackoffMillis: Long = DEFAULT_MAX_BACKOFF_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private class ObserverSlot {
        val state: MutableStateFlow<ScoreEntry?> = MutableStateFlow(null)

        /** What each observer wants to know, in the order they came. */
        private val queries = ArrayList<ScoreQuery>()

        @Synchronized
        fun addObserver(query: ScoreQuery) {
            queries.add(query)
        }

        @Synchronized
        fun removeObserver(query: ScoreQuery) {
            queries.remove(query)
        }

        /** The one that knows most. Of those that know as much, or that mean another entry, the newest. */
        @Synchronized
        fun bestQuery(): ScoreQuery? = queries.reduceOrNull { best, query ->
            if (meansAnotherEntry(query, best) || knowledgeRank(query) >= knowledgeRank(best)) query else best
        }

        private fun meansAnotherEntry(a: ScoreQuery, b: ScoreQuery): Boolean =
            a.ids != null && b.ids != null && !a.ids.isEmpty() && !b.ids.isEmpty() && a.ids != b.ids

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

    /**
     * Changes only under [writeLock], together with the cache and what is on screen. Everything else goes by this and
     * not by the preferences, which may already have another server: a change is then on its way.
     */
    @Volatile
    private var connection = ScoresConnection(0L, preferences.server())
    private val configState = MutableStateFlow(connection.number)
    val configurationFlow: StateFlow<Long> = configState.asStateFlow()

    private val automaticGeneration = AtomicLong(0L)
    private val order = ScoresWriteOrder()
    private val writeLock = Any()

    /** Raised when a dialog or a refresh finds that a title is no longer the one its observers know. */
    private val resolutions = MutableStateFlow(0L)

    internal val openOrderRecords: Int
        get() = order.size

    private val correctionLock = Any()
    private var lastCorrectionJob: Job? = null

    private val backoff = ScoresBackoff(
        scope = scope,
        initialBackoffMillis = initialBackoffMillis,
        maxBackoffMillis = maxBackoffMillis,
        clock = clock,
        currentGeneration = { connection.number },
        hasActiveObservers = { activeSlots.isNotEmpty() },
        onWake = ::requeueActiveObservers,
    )

    private val flights = ScoresFlightCoordinator(
        scope = scope,
        batchWindowMillis = batchWindowMillis,
        order = order,
        isActive = ::isActive,
        isBackingOff = backoff::isBackingOff,
        ensureBackoffWakeTimer = backoff::ensureWakeTimer,
        currentConnection = { connection },
        currentAutoGeneration = automaticGeneration::get,
        bestSlotQuery = { activeSlots[it]?.bestQuery() },
        executeBatch = { lookup.executeBatch(it) },
        lookupSingle = { lookup.lookupSingle(it) },
        onSingleEnded = ::catchUp,
        onFailure = ::recordFailure,
        clock = clock,
    )

    private val lookup: ScoresLookup = ScoresLookup(
        client = client,
        rememberedId = ::rememberedId,
        isStillCurrent = ::isStillCurrent,
        isBackingOff = backoff::isBackingOff,
        store = ::store,
        invalidate = ::invalidate,
        awaitSharedMatch = flights::awaitSharedMatch,
        onSuccess = backoff::recordSuccess,
        onFailure = ::recordFailure,
        clock = clock,
    )

    private val isActiveFlow: Flow<Boolean> = combine(
        preferences.enabled.changes(),
        configurationFlow,
    ) { enabled, _ ->
        enabled && connection.server != null
    }.distinctUntilChanged()

    init {
        scope.launch {
            preferences.serverChanges().collect {
                try {
                    onServerChanged(forceIncrement = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logUnexpectedError(e)
                }
            }
        }
        scope.launch {
            // Also when it seems the same: it may have been off for a moment, in which something was left undone
            preferences.enabled.changes().collect { enabled ->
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
                combine(
                    overrides.observe(manga.source, manga.url),
                    queryResolver.trackIds(manga),
                    resolutions,
                ) { _, trackIds, _ -> queryResolver.resolve(manga, trackIds) }
                    .distinctUntilChanged()
                    .flatMapLatest { observeResolved(it) }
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
            withCache { forgetLocked(cacheKey) }
            return flowOf(ScoreEntry(status = ScoreStatus.NONE))
        }
        return flow {
            val slot = activeSlots.compute(cacheKey) { _, existing ->
                (existing ?: ObserverSlot()).also { it.addObserver(query) }
            }!!
            catchUp(cacheKey)
            emitAll(slot.state)
        }.onCompletion {
            var isOther = false
            val remaining = activeSlots.computeIfPresent(cacheKey) { _, slot ->
                val before = slot.bestQuery()
                slot.removeObserver(query)
                val best = slot.bestQuery()
                isOther = best != before
                slot.takeIf { best != null }
            }
            if (remaining == null) {
                flights.removePendingIfUnused(cacheKey)
            } else if (isOther) {
                catchUp(cacheKey)
            }
        }
    }

    /**
     * Shows the observers of a title what is remembered about the entry it means now, and asks for it when that is
     * not good enough and nobody does yet.
     */
    private fun catchUp(cacheKey: String) {
        val slot = activeSlots[cacheKey] ?: return
        try {
            val query = withCache {
                val best = slot.bestQuery() ?: return
                if (showRememberedLocked(cacheKey, slot, best)) return
                best
            } ?: return
            flights.enqueue(cacheKey, query)
        } catch (e: Exception) {
            logUnexpectedError(e)
        }
    }

    /**
     * The only way to the cache, which is open for the server in use while [work] runs. When scores are off by the end
     * of it, nothing stays in memory. If they are switched off later, [forgetWhenInactive] sees to that.
     *
     * @param evenWhenOff for what the user asked for in the Scores window
     * @return null, without doing [work], when there is no server or scores are off
     */
    private inline fun <T> withCache(evenWhenOff: Boolean = false, work: () -> T): T? = synchronized(writeLock) {
        val server = connection.server ?: return null
        if (!evenWhenOff && !isActive()) return null
        try {
            diskCache.ensureServerAddress(server.address)
            work()
        } finally {
            if (!isActive()) diskCache.unload()
        }
    }

    private fun forgetWhenInactive() {
        if (isActive()) return
        synchronized(writeLock) {
            if (!isActive()) diskCache.unload()
        }
        overrides.unload()
        onInactive()
    }

    /** Whether what is remembered is good enough not to ask for [query]. Null in the slot: nothing is known. */
    private fun showRememberedLocked(cacheKey: String, slot: ObserverSlot, query: ScoreQuery): Boolean {
        val cached = diskCache.get(cacheKey)
        when {
            cached == null -> if (slot.state.value?.status != ScoreStatus.NONE) slot.state.value = null
            diskCache.isCompatibleWith(cached, query) -> {
                slot.state.value = cached.entry
                return diskCache.isSatisfiedBy(cached, query) && diskCache.isFresh(cached)
            }
            // Takes no place in the order: the answer for the right entry may already be on its way
            else -> forgetLocked(cacheKey)
        }
        return false
    }

    /** Only in [withCache]. */
    private fun forgetLocked(cacheKey: String) {
        diskCache.remove(cacheKey)
        activeSlots[cacheKey]?.state?.value = ScoreEntry(status = ScoreStatus.NONE)
    }

    /**
     * What is remembered about a title, for a first frame on the main thread. It may still be of another entry when
     * the title changed while nobody observed it: [observe] and [cachedEntry] then forget it.
     */
    fun rememberedEntry(key: ScoreKey): ScoreEntry? = if (isActive()) diskCache.peek(key.serialize()) else null

    /**
     * Returns the cached [ScoreEntry] for [manga] off the main thread without starting a network call.
     * Used to populate the title page's initial state so remembered scores appear on the first frame.
     */
    suspend fun cachedEntry(manga: Manga): ScoreEntry? = withContext(dispatcher) {
        if (!isActive()) return@withContext null
        val query = queryResolver.resolve(manga)
        val cacheKey = query.key.serialize()
        withCache {
            val cached = diskCache.get(cacheKey) ?: return@withContext null
            if (!query.suppressed && diskCache.isCompatibleWith(cached, query)) return@withContext cached.entry
            forgetLocked(cacheKey)
        } ?: return@withContext null
        tellObservers(query)
        null
    }

    /** What is remembered as the answer to this very [query]. */
    internal suspend fun keptEntry(query: ScoreQuery): ScoreEntry? = withContext(dispatcher) {
        withCache {
            diskCache.get(query.key.serialize())?.takeIf { diskCache.isSatisfiedBy(it, query) }?.entry
        }
    }

    /** The id that was found for the same question before. */
    private fun rememberedId(request: ScoreRequest): Long? = withCache(evenWhenOff = request.isExplicit) {
        diskCache.get(request.cacheKey)?.takeIf { diskCache.isSatisfiedBy(it, request.query) }?.entry?.id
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
        if (connection.server == null) return@withContext DialogLookupResult.Unreachable
        val query = queryResolver.resolve(manga)
        if (query.suppressed) return@withContext DialogLookupResult.Suppressed
        tellObservers(query)

        try {
            val outcome = flights.lookUp(query, explicit = true)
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
        if (!isActive()) return@withContext null
        val query = queryResolver.resolve(manga)
        refreshResolved(query)
    }

    suspend fun refresh(query: ScoreQuery): ScoreEntry? = withContext(dispatcher) {
        if (!isActive()) return@withContext null
        val effective = applyOverride(query, overrides.get(query.key))
        refreshResolved(effective)
    }

    private suspend fun refreshResolved(query: ScoreQuery): ScoreEntry? {
        if (!isActive() || query.suppressed) return null
        if (isBackingOff()) {
            backoff.ensureWakeTimer()
            return null
        }
        tellObservers(query)

        return try {
            val outcome = flights.lookUp(query, explicit = false)
            when (outcome) {
                is ScoresLookup.Outcome.Entry -> outcome.entry
                ScoresLookup.Outcome.NothingFound -> ScoreEntry(status = ScoreStatus.NONE)
                ScoresLookup.Outcome.LinkedEntryNotFound,
                ScoresLookup.Outcome.Stale,
                -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /** Observers look again at what the title is when [query], which was just resolved, is not what they know. */
    private fun tellObservers(query: ScoreQuery) {
        val best = activeSlots[query.key.serialize()]?.bestQuery() ?: return
        if (!querySatisfies(query, best)) resolutions.update { it + 1L }
    }

    suspend fun search(query: String, limit: Int = 20): List<ScoreSearchResult> = withContext(dispatcher) {
        val asked = connection
        if (asked.server == null) return@withContext emptyList()
        val results = client.search(query, limit, asked.server)
        if (connection == asked) results else emptyList()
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
        val deferred = synchronized(correctionLock) {
            val previous = lastCorrectionJob
            scope.async {
                try {
                    previous?.join()
                    applyOverrideWrite()
                    synchronized(writeLock) {
                        order.overtakeAll(cacheKey)
                        withCache(evenWhenOff = true) { forgetLocked(cacheKey) }
                    }
                    // Observers only notice another choice, and the answer to their question is no longer accepted
                    catchUp(cacheKey)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logUnexpectedError(e)
                }
            }.also { lastCorrectionJob = it }
        }
        deferred.await()
    }

    fun configuration(): Long = connection.number

    internal fun connection(): ScoresConnection = connection

    private fun isActive(): Boolean = connection.server != null && preferences.enabled.get()

    fun isBackingOff(): Boolean = backoff.isBackingOff()

    internal fun nowMillis(): Long = clock()

    fun recordCoverSuccess(requestStartedAtMillis: Long, configuration: Long) {
        backoff.recordSuccess(configuration, requestStartedAtMillis)
    }

    fun recordCoverFailure(error: Throwable, requestStartedAtMillis: Long, configuration: Long) {
        recordFailure(configuration, requestStartedAtMillis, error)
    }

    private fun recordFailure(configuration: Long, startedAt: Long, error: Throwable) {
        if (error !is ScoresException) logUnexpectedError(error)
        if (isBackoffFailure(error)) backoff.recordFailure(configuration, startedAt)
    }

    fun onServerConfigChanged() {
        onServerChanged(forceIncrement = true)
    }

    fun onConnectivityRestored() {
        backoff.reset()
        requeueActiveObservers()
    }

    private fun onServerChanged(forceIncrement: Boolean) {
        synchronized(writeLock) {
            val old = connection
            val new = ScoresConnection(old.number + 1L, preferences.server())
            if (!forceIncrement && new.server == old.server) return
            // Whoever sees the new number no longer meets the answers or the rest of the old server, which can't start
            // one any more
            val isAnotherAddress = new.server?.address != old.server?.address
            if (isAnotherAddress) diskCache.unload()
            backoff.reset {
                connection = new
                configState.value = new.number
            }
            if (isAnotherAddress) {
                val clearedValue = if (new.server != null) ScoreEntry(status = ScoreStatus.NONE) else null
                for (slot in activeSlots.values) slot.state.value = clearedValue
                // This server may be the one from before
                withCache {
                    for ((cacheKey, slot) in activeSlots) {
                        slot.bestQuery()?.let { showRememberedLocked(cacheKey, slot, it) }
                    }
                }
            }
        }
        flights.clearPending()
        forgetWhenInactive()
        requeueActiveObservers()
    }

    private fun onEnabledChanged(enabled: Boolean) {
        if (enabled) {
            // An observer that saw it before this did may have lost its question to the clean-up below
            requeueActiveObservers()
        } else {
            automaticGeneration.incrementAndGet()
            flights.clearPending()
            forgetWhenInactive()
        }
    }

    private fun requeueActiveObservers() {
        if (!isActive() || activeSlots.isEmpty()) return
        scope.launch {
            for ((cacheKey, _) in activeSlots) catchUp(cacheKey)
        }
    }

    private fun isStillCurrent(request: ScoreRequest): Boolean {
        if (connection != request.connection) return false
        if (!request.isExplicit &&
            (automaticGeneration.get() != request.autoGeneration || !isActive())
        ) {
            return false
        }
        val linkedId = request.query.ids?.mangabaka
        return when (val override = overrides.get(request.query.key)) {
            is ScoreOverride.Suppress -> false
            is ScoreOverride.Link -> linkedId == override.mangabakaId
            null -> linkedId == null
        }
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

    private fun store(answers: List<Pair<ScoreRequest, ScoreEntry>>) {
        synchronized(writeLock) {
            val written = answers.filter { (request, _) -> claimLocked(request) }
            if (written.isEmpty()) return
            withCache(evenWhenOff = true) {
                diskCache.putAll(written.associate { (request, entry) -> request.cacheKey to (entry to request.query) })
            }
            for ((request, entry) in written) {
                activeSlots[request.cacheKey]?.state?.value = entry
            }
        }
    }

    /** Forgets an entry that the server no longer has, and with it older answers that still bring it. */
    private fun invalidate(request: ScoreRequest) {
        synchronized(writeLock) {
            if (!claimLocked(request)) return
            withCache(evenWhenOff = true) { forgetLocked(request.cacheKey) }
        }
    }

    /** Whether the answer is for the entry the title means now, and later than what is there. */
    private fun claimLocked(request: ScoreRequest): Boolean {
        if (!isStillCurrent(request)) return false
        val best = activeSlots[request.cacheKey]?.bestQuery()
        if (best != null && !querySatisfies(request.query, best)) return false
        return order.claim(request.cacheKey, request.seq)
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
