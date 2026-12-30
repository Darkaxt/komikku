package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreIds
import eu.kanade.tachiyomi.data.scores.ScoreOverride
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoreServer
import eu.kanade.tachiyomi.data.scores.ScoresBackoff
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates comment fetching, caching, pending retries, picked episodes, and translation.
 * Needs the scores' server address/key, not the scores' main switch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CommentsRepositoryImpl(
    private val scoresPreferences: ScoresPreferences,
    private val preferences: CommentsPreferences,
    private val client: CommentsClient,
    private val diskCache: CommentsDiskCache,
    private val queryResolver: ScoreQueryResolver,
    private val overrides: ScoreOverridesStore,
    private val pickedStore: CommentsPickedStore,
    private val sourceBaseUrl: (Long) -> String? = { null },
    private val networkOnline: Flow<Boolean> = emptyFlow(),
    private val initialBackoffMillis: Long = DEFAULT_INITIAL_BACKOFF_MILLIS,
    private val maxBackoffMillis: Long = DEFAULT_MAX_BACKOFF_MILLIS,
    private val pendingRetryMillis: Long = DEFAULT_PENDING_RETRY_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val appLocale: () -> Locale = Locale::getDefault,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : CommentsRepository {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val serverGeneration = AtomicLong(0L)
    private val observeCollectors = AtomicInteger(0)

    @Volatile
    private var isOnline: Boolean = true

    /** Normalized server address that returned 404 for comments; cleared on server change. */
    private val unsupportedServer = MutableStateFlow<String?>(null)

    private val _sites = MutableStateFlow(preferences.mergeSites(preferences.getRememberedSites()))
    override val sites: StateFlow<List<CommentSite>> = _sites.asStateFlow()

    private val _languages = MutableStateFlow(preferences.getRememberedLanguages())
    override val languages: StateFlow<TranslationLanguages> = _languages.asStateFlow()

    @Volatile
    private var sitesLoadedForServer: String? = null

    private val sitesRefreshLock = Any()
    private var sitesRefreshJob: Job? = null
    private var sitesRefreshServer: String? = null

    private val wakeTick = MutableStateFlow(0L)
    private val subjectRefreshTicks = ConcurrentHashMap<String, MutableStateFlow<Long>>()
    private val subjectObservers = ConcurrentHashMap<String, AtomicInteger>()
    private val pendingRefreshes = ConcurrentHashMap<Pair<String, Long>, CompletableDeferred<Boolean>>()

    private val requestBuilder: CommentsRequestBuilder = CommentsRequestBuilder(
        queryResolver = queryResolver,
        pickedStore = pickedStore,
        sourceBaseUrl = sourceBaseUrl,
    )

    // Explicit types avoid recursive type inference across mutually-referential lambdas (Item 5)
    private val backoff: ScoresBackoff = ScoresBackoff(
        scope = scope,
        initialBackoffMillis = initialBackoffMillis,
        maxBackoffMillis = maxBackoffMillis,
        clock = clock,
        currentGeneration = { serverGeneration.get() },
        hasActiveObservers = { observeCollectors.get() > 0 || translator.hasActiveCollectors() },
        onWake = {
            wakeTick.value = wakeTick.value + 1L
            translator.onWake()
        },
    )

    private val flights: CommentsFlightCoordinator = CommentsFlightCoordinator(
        scope = scope,
        client = client,
        diskCache = diskCache,
        backoff = backoff,
        currentServer = { scoresPreferences.server() },
        currentServerGen = { serverGeneration.get() },
        isOnline = { isOnline },
        onUnsupportedServer = { addr -> unsupportedServer.value = addr },
        siteNameLookup = { _sites.value.associate { it.id to it.name } },
        pendingRetryMillis = pendingRetryMillis,
        clock = clock,
    )

    private val targetLanguageFlow: Flow<String> = combine(
        preferences.targetLanguage.changes(),
        _languages,
    ) { _, langs ->
        preferences.resolveTargetLanguage(langs.to, appLocale())
    }.distinctUntilChanged()

    /** Nothing tells of a new language of the app: the translations follow when a question is asked in it. */
    private val askedTarget = MutableStateFlow("")

    private val translator: CommentsTranslator = CommentsTranslator(
        scope = scope,
        dispatcher = dispatcher,
        client = client,
        diskCache = diskCache,
        backoff = backoff,
        isOnline = { isOnline },
        serverFlow = scoresPreferences.serverChanges(),
        targetFlow = combine(targetLanguageFlow, askedTarget) { _, _ -> currentTarget() }.distinctUntilChanged(),
        modeFlow = preferences.translateMode.changes().map { CommentsTranslateMode.fromId(it) }.distinctUntilChanged(),
        currentServer = { scoresPreferences.server() },
        currentServerGen = { serverGeneration.get() },
        currentTarget = ::currentTarget,
        currentMode = { preferences.getTranslateMode() },
        clock = clock,
    )

    init {
        scope.launch {
            scoresPreferences.serverChanges().collect { server ->
                serverGeneration.incrementAndGet()
                unsupportedServer.value = null
                sitesLoadedForServer = null
                synchronized(sitesRefreshLock) {
                    sitesRefreshJob?.cancel()
                    sitesRefreshJob = null
                    sitesRefreshServer = null
                }
                backoff.reset()
                failAllPendingRefreshes()
                if (server != null) {
                    diskCache.ensureServerAddress(server.address)
                }
            }
        }
        scope.launch {
            preferences.sitesConfig.changes().collect {
                _sites.value = preferences.mergeSites(preferences.getRememberedSites())
            }
        }
        scope.launch {
            networkOnline.distinctUntilChanged().collect { online ->
                val wasOffline = !isOnline
                isOnline = online
                if (online && wasOffline) {
                    wakeTick.value = wakeTick.value + 1L
                    translator.onWake()
                }
            }
        }
    }

    /**
     * Runs in the repository's own [scope], one job at a time per server so callers' cancellation
     * (e.g. `flatMapLatest`) never aborts `getLanguages`, and updates sites and languages together.
     */
    override suspend fun refreshSites() {
        val server = scoresPreferences.server() ?: return
        if (unsupportedServer.value == server.address) return
        if (!isOnline || backoff.isBackingOff()) return
        val gen = serverGeneration.get()
        val job = synchronized(sitesRefreshLock) {
            val active = sitesRefreshJob
            if (active != null && active.isActive && sitesRefreshServer == server.address) {
                active
            } else {
                sitesRefreshServer = server.address
                scope.launch {
                    runRefreshSites(server, gen)
                }.also { sitesRefreshJob = it }
            }
        }
        job.join()
    }

    private suspend fun runRefreshSites(server: ScoreServer, gen: Long) {
        val startedAt = clock()
        try {
            val remoteSites = client.getSites(server)
            if (scoresPreferences.server()?.address != server.address) return
            backoff.recordSuccess(gen, startedAt)

            val remoteLangs = try {
                client.getLanguages(server)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (scoresPreferences.server()?.address != server.address) return

            // Persist and publish sites + languages together at the end (Item 1)
            preferences.setRememberedSites(remoteSites)
            if (remoteLangs != null) {
                preferences.setRememberedLanguages(remoteLangs)
            }
            sitesLoadedForServer = server.address
            _sites.value = preferences.mergeSites(remoteSites)
            if (remoteLangs != null) {
                _languages.value = remoteLangs
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: CommentsNotSupportedException) {
            if (scoresPreferences.server()?.address == server.address) {
                unsupportedServer.value = server.address
            }
        } catch (e: Exception) {
            if (scoresPreferences.server()?.address == server.address && isOnline && isCommentsBackoffFailure(e)) {
                backoff.recordFailure(gen, startedAt)
            }
        }
    }

    override fun isShown(place: CommentsPlace): Flow<Boolean> {
        val placePref = when (place) {
            CommentsPlace.TITLE_PAGE -> preferences.showOnTitlePage.changes()
            CommentsPlace.READER -> preferences.showInReader.changes()
        }
        return combine(
            scoresPreferences.serverChanges(),
            unsupportedServer,
            preferences.enabled.changes(),
            placePref,
        ) { server, unsupported, enabled, placeOn ->
            server != null && unsupported != server.address && enabled && placeOn
        }.distinctUntilChanged()
    }

    override fun observe(subject: CommentsSubject): Flow<CommentsState> = flow {
        val subjectKey = subjectKeyOf(subject)
        val subjectTick = subjectRefreshTicks.computeIfAbsent(subjectKey) { MutableStateFlow(0L) }
        val obsCount = subjectObservers.computeIfAbsent(subjectKey) { AtomicInteger(0) }
        val consumedRefresh = AtomicLong(subjectTick.value)

        observeCollectors.incrementAndGet()
        obsCount.incrementAndGet()
        val configFlow = combine(
            scoresPreferences.serverChanges(),
            unsupportedServer,
            preferences.enabled.changes(),
            _sites,
            targetLanguageFlow,
        ) { server, unsupported, enabled, _, _ ->
            ObserveConfig(server, unsupported, enabled)
        }

        val subjectFlow = combine(
            overrides.observe(subject.manga.source, subject.manga.url),
            queryResolver.trackIds(subject.manga),
            pickedStore.changes.onStartUnit(),
            subjectTick,
            wakeTick,
        ) { override, trackIds, _, sTick, wTick ->
            SubjectSnapshot(override, trackIds, sTick, wTick)
        }

        emitAll(
            combine(configFlow, subjectFlow) { cfg, sub -> cfg to sub }
                .flatMapLatest { (cfg, sub) ->
                    val server = cfg.server
                    if (server == null || cfg.unsupported == server.address || !cfg.enabled) {
                        completeRefreshesUpTo(subjectKey, sub.refreshTick, answered = false)
                        return@flatMapLatest flowOf(CommentsState(phase = CommentsState.Phase.UNAVAILABLE))
                    }
                    observeSnapshot(subject, subjectKey, server, sub, consumedRefresh)
                },
        )
    }.onCompletion {
        observeCollectors.decrementAndGet()
        val subjectKey = subjectKeyOf(subject)
        val remaining = subjectObservers[subjectKey]?.decrementAndGet() ?: 0
        if (remaining <= 0) {
            failPendingRefreshesFor(subjectKey)
        }
    }.flowOn(dispatcher)

    override suspend fun refresh(subject: CommentsSubject): Boolean {
        val server = scoresPreferences.server() ?: return false
        if (unsupportedServer.value == server.address || !preferences.enabled.get()) return false
        val key = subjectKeyOf(subject)
        if ((subjectObservers[key]?.get() ?: 0) <= 0) return false

        backoff.reset()
        val deferred = CompletableDeferred<Boolean>()
        val tickFlow = subjectRefreshTicks.computeIfAbsent(key) { MutableStateFlow(0L) }
        val newTick = synchronized(tickFlow) {
            val next = tickFlow.value + 1L
            pendingRefreshes[key to next] = deferred
            tickFlow.value = next
            next
        }
        if ((subjectObservers[key]?.get() ?: 0) <= 0) {
            pendingRefreshes.remove(key to newTick)?.complete(false)
            return false
        }
        return deferred.await()
    }

    override suspend fun page(
        subject: CommentsSubject,
        group: CommentGroup,
        order: CommentOrder,
        cursor: String?,
        parent: String?,
    ): CommentPage = withContext(dispatcher) {
        val server = scoresPreferences.server() ?: return@withContext CommentPage.Failed(offline = false)
        if (!isOnline) return@withContext CommentPage.Failed(offline = true)
        if (backoff.isBackingOff()) {
            backoff.ensureWakeTimer()
            return@withContext CommentPage.Failed(offline = false)
        }
        val gen = serverGeneration.get()
        val startedAt = clock()
        try {
            val res = client.fetchPage(ref = group.ref, order = order, cursor = cursor, parent = parent, server = server)
            backoff.recordSuccess(gen, startedAt)
            res
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isOnline && isCommentsBackoffFailure(e)) {
                backoff.recordFailure(gen, startedAt)
            }
            CommentPage.Failed(offline = !isOnline)
        }
    }

    override suspend fun episodes(
        from: PickFrom,
        near: Double?,
        start: Int?,
        release: String?,
    ): EpisodeWindow? = withContext(dispatcher) {
        val server = scoresPreferences.server() ?: return@withContext null
        if (!isOnline) return@withContext null
        if (backoff.isBackingOff()) {
            backoff.ensureWakeTimer()
            return@withContext null
        }
        val gen = serverGeneration.get()
        val startedAt = clock()
        try {
            val res = client.fetchEpisodes(from = from, near = near, start = start, release = release, server = server)
            backoff.recordSuccess(gen, startedAt)
            res
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isOnline && isCommentsBackoffFailure(e)) {
                backoff.recordFailure(gen, startedAt)
            }
            null
        }
    }

    override suspend fun pick(subject: CommentsSubject.Chapter, from: PickFrom, episode: Episode) {
        withContext(dispatcher) {
            val match = PickMatch.fromOverride(overrides.get(subject.manga.source, subject.manga.url))
            pickedStore.pick(
                sourceId = subject.manga.source,
                mangaUrl = subject.manga.url,
                match = match,
                from = from,
                chapter = subject.chapter,
                episode = episode,
            )
        }
    }

    override suspend fun removePick(subject: CommentsSubject.Chapter, from: PickFrom) {
        withContext(dispatcher) {
            val match = PickMatch.fromOverride(overrides.get(subject.manga.source, subject.manga.url))
            pickedStore.removePick(
                sourceId = subject.manga.source,
                mangaUrl = subject.manga.url,
                site = from.site,
                match = match,
            )
        }
    }

    override fun translation(ref: String, comment: Comment): Flow<Translation> =
        translator.translation(ref, comment)

    override fun translate(ref: String, comment: Comment, from: String?) {
        translator.translate(ref, comment, from)
    }

    override fun reveal(ref: String, comment: Comment, number: Int) {
        translator.reveal(ref, comment, number)
    }

    private data class ObserveConfig(
        val server: ScoreServer?,
        val unsupported: String?,
        val enabled: Boolean,
    )

    private data class SubjectSnapshot(
        val override: ScoreOverride?,
        val trackIds: ScoreIds,
        val refreshTick: Long,
        val wakeTick: Long,
    )

    private fun observeSnapshot(
        subject: CommentsSubject,
        subjectKey: String,
        server: ScoreServer,
        sub: SubjectSnapshot,
        consumedRefresh: AtomicLong,
    ): Flow<CommentsState> = flow {
        val sites = _sites.value
        val target = currentTarget()
        askedTarget.value = target
        val built = requestBuilder.build(
            subject = subject,
            override = sub.override,
            trackIds = sub.trackIds,
            sites = sites,
            target = target,
        )
        if (built == null) {
            emit(CommentsState(phase = CommentsState.Phase.UNAVAILABLE))
            completeRefreshesUpTo(subjectKey, sub.refreshTick, answered = false)
            return@flow
        }

        diskCache.ensureServerAddress(server.address)
        val cached = diskCache.get(built.cacheKey)
        val forceRefresh = sub.refreshTick > consumedRefresh.get()
        if (cached != null) {
            val fresh = !forceRefresh && diskCache.isFresh(cached)
            emit(
                CommentsState(
                    groups = cached.groups,
                    sites = cached.sites,
                    phase = if (fresh) CommentsState.Phase.DONE else CommentsState.Phase.PARTIAL,
                ),
            )
            if (fresh) {
                completeRefreshesUpTo(subjectKey, sub.refreshTick, answered = true)
                return@flow
            }
        } else {
            emit(CommentsState(phase = CommentsState.Phase.LOADING))
        }

        if (!isOnline) {
            emit(
                CommentsState(
                    groups = cached?.groups.orEmpty(),
                    sites = cached?.sites.orEmpty(),
                    phase = CommentsState.Phase.OFFLINE,
                ),
            )
            completeRefreshesUpTo(subjectKey, sub.refreshTick, answered = false)
            return@flow
        }

        if (sitesLoadedForServer != server.address) {
            refreshSites()
            if (unsupportedServer.value == server.address) {
                emit(CommentsState(phase = CommentsState.Phase.UNAVAILABLE))
                completeRefreshesUpTo(subjectKey, sub.refreshTick, answered = false)
                return@flow
            }
        }

        if (backoff.isBackingOff()) {
            backoff.ensureWakeTimer()
            emit(
                CommentsState(
                    groups = cached?.groups.orEmpty(),
                    sites = cached?.sites.orEmpty(),
                    phase = CommentsState.Phase.UNREACHABLE,
                ),
            )
            completeRefreshesUpTo(subjectKey, sub.refreshTick, answered = false)
            return@flow
        }

        // Other sites or languages have arrived: ask only with these, so that the user's switches count
        if (sites != _sites.value || target != currentTarget()) {
            emitAll(observeSnapshot(subject, subjectKey, server, sub, consumedRefresh))
            return@flow
        }

        if (forceRefresh) {
            consumedRefresh.set(sub.refreshTick)
        }

        val flightFlow = flights.collectFlight(
            server = server,
            serverGen = serverGeneration.get(),
            cacheKey = built.cacheKey,
            req = built.request,
            cached = cached,
            refreshTick = sub.refreshTick,
            forceNew = forceRefresh,
            isMatchCurrent = { overrides.get(subject.manga.source, subject.manga.url) == sub.override },
        )
        flightFlow.collect { state ->
            emit(state)
            if (isTerminalPhase(state.phase)) {
                completeRefreshesUpTo(subjectKey, sub.refreshTick, answered = state.phase == CommentsState.Phase.DONE)
            }
        }
    }

    private fun currentTarget(): String = preferences.resolveTargetLanguage(_languages.value.to, appLocale())

    private fun isTerminalPhase(phase: CommentsState.Phase): Boolean = when (phase) {
        CommentsState.Phase.DONE,
        CommentsState.Phase.UNAVAILABLE,
        CommentsState.Phase.UNREACHABLE,
        CommentsState.Phase.OFFLINE,
        -> true
        CommentsState.Phase.LOADING,
        CommentsState.Phase.PARTIAL,
        -> false
    }

    private fun completeRefreshesUpTo(subjectKey: String, tick: Long, answered: Boolean) {
        if (tick <= 0L) return
        for (k in pendingRefreshes.keys.toList()) {
            if (k.first == subjectKey && k.second <= tick) {
                pendingRefreshes.remove(k)?.complete(answered)
            }
        }
    }

    private fun failPendingRefreshesFor(subjectKey: String) {
        for (k in pendingRefreshes.keys.toList()) {
            if (k.first == subjectKey) {
                pendingRefreshes.remove(k)?.complete(false)
            }
        }
    }

    private fun failAllPendingRefreshes() {
        for (k in pendingRefreshes.keys.toList()) {
            pendingRefreshes.remove(k)?.complete(false)
        }
    }

    private fun subjectKeyOf(subject: CommentsSubject): String = when (subject) {
        is CommentsSubject.Title -> "T|${subject.manga.source}|${subject.manga.url}"
        is CommentsSubject.Chapter -> "C|${subject.manga.source}|${subject.manga.url}|${subject.chapter.url}"
    }

    private fun Flow<Unit>.onStartUnit(): Flow<Unit> = flow {
        emit(Unit)
        collect { emit(Unit) }
    }

    companion object {
        const val DEFAULT_INITIAL_BACKOFF_MILLIS = 30_000L
        const val DEFAULT_MAX_BACKOFF_MILLIS = 5L * 60L * 1000L
        const val DEFAULT_PENDING_RETRY_MILLIS = 3_000L
    }
}
