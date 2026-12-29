package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreOverride
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoreServer
import eu.kanade.tachiyomi.data.scores.ScoresBackoff
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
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
    private val networkOnline: Flow<Boolean> = emptyFlow(),
    private val initialBackoffMillis: Long = DEFAULT_INITIAL_BACKOFF_MILLIS,
    private val maxBackoffMillis: Long = DEFAULT_MAX_BACKOFF_MILLIS,
    private val pendingRetryMillis: Long = DEFAULT_PENDING_RETRY_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val appLocale: () -> Locale = Locale::getDefault,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : CommentsRepository {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val generation = AtomicLong(0L)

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

    private val refreshTick = MutableStateFlow(0L)
    private val activeFlights = ConcurrentHashMap<String, Flight>()

    private class Flight(
        val state: MutableStateFlow<CommentsState>,
        val job: Job,
    ) {
        var collectors: Int = 0
    }

    private val backoff = ScoresBackoff(
        scope = scope,
        initialBackoffMillis = initialBackoffMillis,
        maxBackoffMillis = maxBackoffMillis,
        clock = clock,
        currentGeneration = { generation.get() },
        hasActiveObservers = { activeFlights.isNotEmpty() },
        onWake = { refreshTick.value = refreshTick.value + 1L },
    )

    private val translator = CommentsTranslator(
        scope = scope,
        client = client,
        diskCache = diskCache,
        preferences = preferences,
        currentServer = { scoresPreferences.server() },
        currentTarget = { resolveTarget() },
        currentGeneration = { generation.get() },
    )

    /** Tracks last known override per title so any change drops that title's picked episodes. */
    private val lastOverrides = ConcurrentHashMap<String, ScoreOverride?>()

    init {
        scope.launch {
            scoresPreferences.serverChanges().collect { server ->
                generation.incrementAndGet()
                unsupportedServer.value = null
                sitesLoadedForServer = null
                backoff.reset()
                translator.reset()
                cancelAllFlights()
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
                    refreshTick.value = refreshTick.value + 1L
                }
            }
        }
        scope.launch {
            overrides.changes.collect {
                checkOverrideChanges()
            }
        }
    }

    override suspend fun refreshSites() {
        val server = scoresPreferences.server() ?: return
        if (unsupportedServer.value == server.address) return
        if (!isOnline) return
        withContext(dispatcher) {
            try {
                val remoteSites = client.getSites(server)
                preferences.setRememberedSites(remoteSites)
                _sites.value = preferences.mergeSites(remoteSites)
                sitesLoadedForServer = server.address
                runCatching {
                    val langs = client.getLanguages(server)
                    preferences.setRememberedLanguages(langs)
                    _languages.value = langs
                }
            } catch (_: CommentsNotSupportedException) {
                unsupportedServer.value = server.address
            } catch (_: Exception) {
                // Keep remembered sites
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

    override fun observe(subject: CommentsSubject): Flow<CommentsState> {
        val titleKey = "${subject.manga.source}|${subject.manga.url}"
        lastOverrides.putIfAbsent(titleKey, overrides.get(subject.manga.source, subject.manga.url))

        val configFlow = combine(
            scoresPreferences.serverChanges(),
            unsupportedServer,
            preferences.enabled.changes(),
            preferences.sitesConfig.changes(),
            preferences.targetLanguage.changes(),
        ) { server, unsupported, enabled, sitesCfg, targetLang ->
            ObserveConfig(server, unsupported, enabled, sitesCfg, targetLang)
        }

        val dynamicFlow = combine(
            overrides.observe(subject.manga.source, subject.manga.url),
            pickedStore.changes.onStartUnit(),
            refreshTick,
        ) { override, _, tick ->
            Triple(override, pickedStore.getForTitle(subject.manga.source, subject.manga.url), tick)
        }

        return combine(configFlow, dynamicFlow) { cfg, dyn -> cfg to dyn }
            .flatMapLatest { (cfg, dyn) ->
                val server = cfg.server
                if (server == null || cfg.unsupported == server.address || !cfg.enabled) {
                    return@flatMapLatest flowOf(CommentsState(phase = CommentsState.Phase.UNAVAILABLE))
                }
                observeWithConfig(subject, server, dyn.first)
            }
            .flowOn(dispatcher)
    }

    override suspend fun refresh(subject: CommentsSubject) {
        val server = scoresPreferences.server() ?: return
        if (unsupportedServer.value == server.address || !preferences.enabled.get()) return
        backoff.reset()
        cancelAllFlights()
        refreshTick.value = refreshTick.value + 1L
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
        try {
            client.fetchPage(ref = group.ref, order = order, cursor = cursor, parent = parent, server = server)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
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
        try {
            client.fetchEpisodes(from = from, near = near, start = start, release = release, server = server)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun pick(subject: CommentsSubject.Chapter, from: PickFrom, episode: Episode) {
        withContext(dispatcher) {
            val titleKey = "${subject.manga.source}|${subject.manga.url}"
            lastOverrides.putIfAbsent(titleKey, overrides.get(subject.manga.source, subject.manga.url))
            pickedStore.pick(
                sourceId = subject.manga.source,
                mangaUrl = subject.manga.url,
                from = from,
                chapterUrl = subject.chapter.url,
                episode = episode,
            )
        }
    }

    override suspend fun removePick(subject: CommentsSubject.Chapter, from: PickFrom) {
        withContext(dispatcher) {
            pickedStore.removePick(
                sourceId = subject.manga.source,
                mangaUrl = subject.manga.url,
                site = from.site,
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
        val sitesCfg: String,
        val targetLang: String,
    )

    private fun observeWithConfig(
        subject: CommentsSubject,
        server: ScoreServer,
        override: ScoreOverride?,
    ): Flow<CommentsState> {
        val stateFlow = MutableStateFlow(CommentsState(phase = CommentsState.Phase.LOADING))
        val gen = generation.get()
        val job = scope.launch {
            if (sitesLoadedForServer != server.address) {
                refreshSites()
                if (unsupportedServer.value == server.address) {
                    stateFlow.value = CommentsState(phase = CommentsState.Phase.UNAVAILABLE)
                    return@launch
                }
            }
            val built = buildRequest(subject, override) ?: run {
                stateFlow.value = CommentsState(phase = CommentsState.Phase.UNAVAILABLE)
                return@launch
            }
            val (req, cacheKey) = built
            diskCache.ensureServerAddress(server.address)
            val cached = diskCache.get(cacheKey)
            if (cached != null) {
                val fresh = diskCache.isFresh(cached)
                stateFlow.value = CommentsState(
                    groups = cached.groups,
                    sites = cached.sites,
                    phase = if (fresh) CommentsState.Phase.DONE else CommentsState.Phase.PARTIAL,
                )
                if (fresh) return@launch
            }
            if (!isOnline) {
                stateFlow.value = CommentsState(
                    groups = cached?.groups.orEmpty(),
                    sites = cached?.sites.orEmpty(),
                    phase = CommentsState.Phase.OFFLINE,
                )
                return@launch
            }
            if (backoff.isBackingOff()) {
                backoff.ensureWakeTimer()
                stateFlow.value = CommentsState(
                    groups = cached?.groups.orEmpty(),
                    sites = cached?.sites.orEmpty(),
                    phase = CommentsState.Phase.UNREACHABLE,
                )
                return@launch
            }

            val flight = getOrStartFlight(cacheKey, req, server, gen, cached)
            flight.state.collect { st -> stateFlow.value = st }
        }
        return stateFlow.onCompletion { job.cancel() }
    }

    private fun getOrStartFlight(
        cacheKey: String,
        req: CommentsRequest,
        server: ScoreServer,
        gen: Long,
        cached: CommentsDiskCache.CachedComments?,
    ): Flight {
        return activeFlights.computeIfAbsent(cacheKey) {
            val initial = if (cached != null) {
                CommentsState(cached.groups, cached.sites, CommentsState.Phase.PARTIAL)
            } else {
                CommentsState(phase = CommentsState.Phase.LOADING)
            }
            val flow = MutableStateFlow(initial)
            val job = scope.launch {
                runFlight(cacheKey, req, server, gen, cached, flow)
            }
            Flight(flow, job)
        }
    }

    private suspend fun runFlight(
        cacheKey: String,
        req: CommentsRequest,
        server: ScoreServer,
        gen: Long,
        cached: CommentsDiskCache.CachedComments?,
        out: MutableStateFlow<CommentsState>,
    ) {
        try {
            var attempt = 0
            while (attempt <= MAX_PENDING_RETRIES) {
                val startedAt = clock()
                val res = try {
                    client.fetchComments(req, server)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: CommentsNotSupportedException) {
                    if (generation.get() == gen) {
                        unsupportedServer.value = server.address
                        out.value = CommentsState(phase = CommentsState.Phase.UNAVAILABLE)
                    }
                    return
                } catch (e: Exception) {
                    if (generation.get() == gen) {
                        if (!isOnline) {
                            out.value = CommentsState(
                                groups = cached?.groups.orEmpty(),
                                sites = cached?.sites.orEmpty(),
                                phase = CommentsState.Phase.OFFLINE,
                            )
                        } else {
                            backoff.recordFailure(gen, startedAt)
                            out.value = CommentsState(
                                groups = cached?.groups.orEmpty(),
                                sites = cached?.sites.orEmpty(),
                                phase = CommentsState.Phase.UNREACHABLE,
                            )
                        }
                    }
                    return
                }

                if (generation.get() != gen) return
                backoff.recordSuccess(gen, startedAt)

                val siteNames = _sites.value.associate { it.id to it.name }
                val siteStates = res.sites.map { st ->
                    CommentSiteState(
                        site = st.site,
                        name = siteNames[st.site] ?: st.site,
                        result = st.result,
                        pick = st.pick,
                    )
                }
                val hasPending = siteStates.any { it.result == CommentSiteState.Result.PENDING }
                val phase = if (hasPending && attempt < MAX_PENDING_RETRIES) {
                    CommentsState.Phase.PARTIAL
                } else {
                    CommentsState.Phase.DONE
                }
                out.value = CommentsState(groups = res.groups, sites = siteStates, phase = phase)

                if (!hasPending || attempt >= MAX_PENDING_RETRIES) {
                    diskCache.put(cacheKey, res.groups, siteStates, res.freshUntilMillis)
                    return
                }
                attempt++
                delay(pendingRetryMillis)
            }
        } finally {
            activeFlights.remove(cacheKey)
        }
    }

    private suspend fun buildRequest(
        subject: CommentsSubject,
        override: ScoreOverride?,
    ): Pair<CommentsRequest, String>? {
        val manga = subject.manga
        val chapter = (subject as? CommentsSubject.Chapter)?.chapter
        val source = CommentsSourceParser.parse(manga.url, chapter?.url)

        val query = queryResolver.resolve(manga)
        val mode: CommentQueryMode
        val id: Long?
        val ids = query.ids

        when (override) {
            is ScoreOverride.Suppress -> {
                if (source == null) return null
                mode = CommentQueryMode.SOURCE_ONLY
                id = null
            }
            is ScoreOverride.Link -> {
                mode = CommentQueryMode.LINKED
                id = override.mangabakaId
            }
            null -> {
                val trackIds = queryResolver.trackIds(manga).first()
                mode = if (!trackIds.isEmpty()) CommentQueryMode.LINKED else CommentQueryMode.AUTO
                id = null
            }
        }

        val currentSites = _sites.value
        val off = currentSites.filter { !it.enabled }.map { it.id }
        val order = currentSites.filter { it.enabled }.map { it.id }
        val target = resolveTarget()

        val chapterPayload = if (subject is CommentsSubject.Chapter) {
            val picked = pickedStore.resolvePick(
                sourceId = manga.source,
                mangaUrl = manga.url,
                chapter = subject.chapter,
                siblings = subject.siblings,
            )
            ChapterQueryPayload(
                name = subject.chapter.name,
                number = subject.chapter.chapterNumber.takeIf { subject.chapter.isRecognizedNumber },
                picked = picked,
            )
        } else {
            null
        }

        val scopeStr = if (subject is CommentsSubject.Chapter) "chapter" else "title"
        val req = CommentsRequest(
            mode = mode,
            id = id,
            title = query.title,
            author = if (mode == CommentQueryMode.LINKED) null else query.author,
            ids = if (mode == CommentQueryMode.SOURCE_ONLY) null else ids,
            source = source,
            scope = scopeStr,
            chapter = chapterPayload,
            off = off,
            order = order,
            target = target,
        )
        val key = buildCacheKey(req)
        return req to key
    }

    private fun buildCacheKey(req: CommentsRequest): String = buildString {
        append(req.mode.id).append('|')
        append(req.id ?: "").append('|')
        append(req.title).append('|')
        append(req.author ?: "").append('|')
        append(req.ids ?: "").append('|')
        append(req.source ?: "").append('|')
        append(req.scope).append('|')
        append(req.chapter?.name ?: "").append('|')
        append(req.chapter?.number ?: "").append('|')
        append(req.chapter?.picked ?: "").append('|')
        append(req.off.joinToString(",")).append('|')
        append(req.order.joinToString(",")).append('|')
        append(req.target)
    }

    private fun resolveTarget(): String =
        preferences.resolveTargetLanguage(_languages.value.to, appLocale())

    private fun checkOverrideChanges() {
        for ((titleKey, prev) in lastOverrides) {
            val parts = titleKey.split('|', limit = 2)
            if (parts.size != 2) continue
            val sourceId = parts[0].toLongOrNull() ?: continue
            val url = parts[1]
            val current = overrides.get(sourceId, url)
            if (current != prev) {
                lastOverrides[titleKey] = current
                pickedStore.removeAllForTitle(sourceId, url)
                generation.incrementAndGet()
            }
        }
    }

    private fun cancelAllFlights() {
        for ((_, flight) in activeFlights) {
            flight.job.cancel()
        }
        activeFlights.clear()
    }

    private fun Flow<Unit>.onStartUnit(): Flow<Unit> = kotlinx.coroutines.flow.flow {
        emit(Unit)
        collect { emit(Unit) }
    }

    companion object {
        const val DEFAULT_INITIAL_BACKOFF_MILLIS = 30_000L
        const val DEFAULT_MAX_BACKOFF_MILLIS = 5L * 60L * 1000L
        const val DEFAULT_PENDING_RETRY_MILLIS = 3_000L
        const val MAX_PENDING_RETRIES = 2
    }
}
