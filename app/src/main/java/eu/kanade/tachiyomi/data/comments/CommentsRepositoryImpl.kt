package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoreServer
import eu.kanade.tachiyomi.data.scores.ScoresBackoff
import eu.kanade.tachiyomi.data.scores.ScoresClient
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.domain.manga.model.Manga
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates comment fetching, caching, pending retries, picked episodes, and translation.
 * Needs the scores' server address/key, not the scores' main switch.
 *
 * What a title or chapter asks is found out in one place, [inquiryOf], from what is stored at that moment. The flows
 * only tell when to look again, and an answer counts only if its subject would still ask the same.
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
    scoresClient: ScoresClient,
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

    @Volatile
    private var isOnline: Boolean = true

    /** Normalized server address that returned 404 for comments; cleared on server change. */
    private val unsupportedServer = MutableStateFlow<String?>(null)

    private val wakeTick = MutableStateFlow(0L)
    private val subjects = CommentsSubjects()

    /** Titles and chapters that something is kept for. */
    internal val openSubjects: Int get() = subjects.size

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
        hasActiveObservers = { subjects.size > 0 || translator.hasActiveCollectors() },
        onWake = ::wake,
    )

    private val catalog: CommentsCatalog = CommentsCatalog(
        scope = scope,
        client = client,
        preferences = preferences,
        backoff = backoff,
        currentServer = scoresPreferences::server,
        currentServerGen = serverGeneration::get,
        isOnline = { isOnline },
        onUnsupportedServer = { address -> unsupportedServer.value = address },
        clock = clock,
    )
    override val sites: StateFlow<List<CommentSite>> = catalog.sites
    override val languages: StateFlow<TranslationLanguages> = catalog.languages

    private val titleMatch: CommentsTitleMatch = CommentsTitleMatch(
        scope = scope,
        client = scoresClient,
        diskCache = diskCache,
        backoff = backoff,
        currentServer = scoresPreferences::server,
        currentServerGen = serverGeneration::get,
        isOnline = { isOnline },
        clock = clock,
    )

    private val flights: CommentsFlightCoordinator = CommentsFlightCoordinator(
        scope = scope,
        client = client,
        diskCache = diskCache,
        catalog = catalog,
        backoff = backoff,
        currentServerGen = { serverGeneration.get() },
        isOnline = { isOnline },
        onUnsupportedServer = { address -> unsupportedServer.value = address },
        pendingRetryMillis = pendingRetryMillis,
        clock = clock,
    )

    private val targetLanguageFlow: Flow<String> = combine(
        preferences.targetLanguage.changes(),
        catalog.languages,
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
        modeFlow = combine(preferences.translateMode.changes(), preferences.enabled.changes()) { _, _ -> currentMode() }
            .distinctUntilChanged(),
        currentServer = { scoresPreferences.server() },
        currentServerGen = { serverGeneration.get() },
        currentTarget = ::currentTarget,
        currentMode = ::currentMode,
        isOff = { ref -> catalog.isOff(siteOf(ref)) },
        clock = clock,
    )

    init {
        scope.launch {
            scoresPreferences.serverChanges().collect { server ->
                serverGeneration.incrementAndGet()
                unsupportedServer.value = null
                catalog.onServerChanged()
                endPause()
                if (server != null) {
                    diskCache.ensureServerAddress(server.address)
                }
            }
        }
        scope.launch {
            preferences.sitesConfig.changes().collect {
                catalog.onSwitchesChanged()
            }
        }
        scope.launch {
            networkOnline.distinctUntilChanged().collect { online ->
                val wasOffline = !isOnline
                isOnline = online
                if (online && wasOffline) wake()
            }
        }
    }

    /** Everybody who waits for the server looks again. */
    private fun wake() {
        wakeTick.update { it + 1L }
        translator.onWake()
    }

    /** Also wakes the others, whose own alarm this takes away. */
    private fun endPause() {
        val wasPaused = backoff.isBackingOff()
        backoff.reset()
        if (wasPaused) wake()
    }

    /** Null while comments are off, without a server, and for one without the calls. */
    private fun usableServer(): ScoreServer? =
        scoresPreferences.server()?.takeIf { it.address != unsupportedServer.value && preferences.enabled.get() }

    override suspend fun refreshSites() {
        val server = scoresPreferences.server() ?: return
        if (unsupportedServer.value != server.address) catalog.load(server)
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
        val key = subjectKeyOf(subject)
        val record = subjects.enter(key)
        val offers = CommentsLastOffers()
        try {
            val settings = combine(
                scoresPreferences.serverChanges(),
                unsupportedServer,
                preferences.enabled.changes(),
                catalog.sites,
                targetLanguageFlow,
            ) { _, _, _, _, _ -> }
            val ofSubject = combine(
                overrides.observe(subject.manga.source, subject.manga.url),
                queryResolver.trackIds(subject.manga),
                pickedStore.observe(subject.manga.source, subject.manga.url),
                record.refreshes,
                wakeTick,
            ) { _, _, _, _, _ -> }
            emitAll(combine(settings, ofSubject) { _, _ -> }.flatMapLatest { ask(subject, key, record, offers) })
        } finally {
            subjects.leave(key)
        }
    }.flowOn(dispatcher)

    override suspend fun refresh(subject: CommentsSubject): Boolean {
        if (usableServer() == null) return false
        val waiter = subjects.refresh(subjectKeyOf(subject)) ?: return false
        endPause()
        return try {
            waiter.await()
        } finally {
            subjects.forget(waiter)
        }
    }

    override suspend fun page(
        subject: CommentsSubject,
        group: CommentGroup,
        order: CommentOrder,
        cursor: String?,
        parent: String?,
    ): CommentPage = withContext(dispatcher) {
        val server = usableServer()?.takeUnless { catalog.isOff(group.site) }
            ?: return@withContext CommentPage.Failed(offline = false)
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
        val server = usableServer()?.takeIf { holds(from) != null } ?: return@withContext null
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
            res.copy(releases = CommentsReleases.sorted(res.releases, currentTarget())).takeIf { holds(from) != null }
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
            val offer = holds(from, subject) ?: return@withContext
            pickedStore.pick(
                sourceId = subject.manga.source,
                mangaUrl = subject.manga.url,
                match = offer.match,
                from = from,
                chapter = subject.chapter,
                episode = episode,
            )
        }
    }

    override suspend fun removePick(subject: CommentsSubject.Chapter, from: PickFrom) {
        withContext(dispatcher) {
            val offer = holds(from, subject) ?: return@withContext
            pickedStore.removePick(
                sourceId = subject.manga.source,
                mangaUrl = subject.manga.url,
                site = from.site,
                match = offer.match,
            )
        }
    }

    /** What [from] was offered under, if that is all the same now: comments and site on, server and match. */
    private suspend fun holds(from: PickFrom, subject: CommentsSubject? = null): CommentsPickOffer? {
        val offer = CommentsPickOffer.decode(from.match) ?: return null
        val server = usableServer() ?: return null
        if (catalog.isOff(from.site)) return null
        val title = subject?.manga
            ?: Manga.create().copy(id = offer.mangaId, source = offer.sourceId, url = offer.mangaUrl)
        return offer.takeIf { it == offerOf(server, title, matchOf(title)) }
    }

    private fun offerOf(server: ScoreServer, title: Manga, match: PickMatch) =
        CommentsPickOffer(server.address, title.source, title.id, title.url, match)

    private suspend fun matchOf(title: Manga): PickMatch =
        PickMatch.of(overrides.get(title.source, title.url), queryResolver.trackIds(title).first())

    override fun translation(ref: String, comment: Comment): Flow<Translation> =
        translator.translation(ref, comment)

    override fun translate(ref: String, comment: Comment, from: String?) {
        translator.translate(ref, comment, from)
    }

    override fun reveal(ref: String, comment: Comment, number: Int) {
        translator.reveal(ref, comment, number)
    }

    /** What is to be asked for a subject now. */
    private class Inquiry(
        val server: ScoreServer,
        val built: CommentsRequestBuilder.BuiltRequest,
        val match: String,
        /** Null for a title with one name, or whose entry was set by hand. */
        val name: CommentsTitleMatch.Known?,
    ) {
        val isNameKnown = built.names == null || name != null
        val isNameFresh = built.names == null || name?.isFresh == true

        fun isSameAs(other: Inquiry?): Boolean = other != null && server == other.server &&
            built.cacheKey == other.built.cacheKey && isNameKnown == other.isNameKnown
    }

    /** Null when there is nothing to ask. */
    private suspend fun inquiryOf(subject: CommentsSubject): Inquiry? {
        val server = usableServer() ?: return null
        diskCache.ensureServerAddress(server.address)
        val override = overrides.get(subject.manga.source, subject.manga.url)
        val trackIds = queryResolver.trackIds(subject.manga).first()
        val listed = catalog.sites.value
        val built = requestBuilder.build(
            subject = subject,
            override = override,
            trackIds = trackIds,
            sites = listed,
            target = currentTarget(),
            absentSitesOff = preferences.absentSitesOff(listed),
            matchedName = { titleMatch.remembered(it)?.title },
        ) ?: return null
        return Inquiry(
            server = server,
            built = built,
            match = offerOf(server, subject.manga, PickMatch.of(override, trackIds)).encode(),
            name = built.names?.let(titleMatch::remembered),
        )
    }

    /** From what is remembered to the end of the question. Begins again when something has changed that no flow tells. */
    private fun ask(
        subject: CommentsSubject,
        key: String,
        record: CommentsSubjects.Record,
        offers: CommentsLastOffers,
    ): Flow<CommentsState> = flow {
        val refresh = record.refreshes.value
        while (true) {
            val inquiry = inquiryOf(subject)
            if (inquiry == null) {
                emit(CommentsState(phase = CommentsState.Phase.UNAVAILABLE))
                subjects.end(record, refresh, answered = false)
                return@flow
            }
            val request = inquiry.built.request
            askedTarget.value = request.target

            suspend fun show(state: CommentsState) {
                emit(offers.addTo(state, request.chapter?.picked.orEmpty(), inquiry.match, catalog::isOff))
                if (isTerminalPhase(state.phase)) {
                    subjects.end(record, refresh, answered = state.phase == CommentsState.Phase.DONE)
                }
            }

            val cached = if (inquiry.isNameKnown) diskCache.get(inquiry.built.cacheKey) else null
            if (cached != null && diskCache.isFresh(cached) && !subjects.isOpen(record, refresh)) {
                show(CommentsState(cached.groups, cached.sites, CommentsState.Phase.DONE))
                return@flow
            }
            val remembered = if (cached != null) {
                CommentsState(cached.groups, cached.sites, CommentsState.Phase.PARTIAL)
            } else {
                CommentsState(phase = CommentsState.Phase.LOADING)
            }
            show(remembered)

            if (!isOnline) {
                show(remembered.copy(phase = CommentsState.Phase.OFFLINE))
                return@flow
            }
            if (!catalog.isLoadedFrom(inquiry.server)) catalog.load(inquiry.server)
            val isPaused = backoff.isBackingOff()
            if (isPaused || !(inquiry.isNameFresh || titleMatch.find(inquiry.built.names!!, inquiry.server))) {
                // Not for a server that turned out to have no comments, or another one
                if (usableServer() != inquiry.server) continue
                backoff.ensureWakeTimer()
                val phase = if (isOnline) CommentsState.Phase.UNREACHABLE else CommentsState.Phase.OFFLINE
                show(remembered.copy(phase = phase))
                return@flow
            }
            // Other sites, a language or a name may have arrived: ask only with these
            if (!inquiry.isSameAs(inquiryOf(subject))) continue

            var isOver = false
            flights.collect(
                server = inquiry.server,
                cacheKey = inquiry.built.cacheKey,
                request = request,
                remembered = remembered,
                asker = key,
                isAsked = { inquiry.isSameAs(inquiryOf(subject)) },
            ).collect { state ->
                if (state != null) {
                    isOver = isTerminalPhase(state.phase)
                    show(state)
                }
            }
            if (isOver) return@flow
        }
    }

    private fun currentMode(): CommentsTranslateMode =
        if (preferences.enabled.get()) preferences.getTranslateMode() else CommentsTranslateMode.NEVER

    private fun currentTarget(): String = preferences.resolveTargetLanguage(catalog.languages.value.to, appLocale())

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

    private fun subjectKeyOf(subject: CommentsSubject): String = when (subject) {
        is CommentsSubject.Title -> "T|${subject.manga.source}|${subject.manga.url}"
        is CommentsSubject.Chapter -> "C|${subject.manga.source}|${subject.manga.url}|${subject.chapter.url}"
    }

    companion object {
        const val DEFAULT_INITIAL_BACKOFF_MILLIS = 30_000L
        const val DEFAULT_MAX_BACKOFF_MILLIS = 5L * 60L * 1000L
        const val DEFAULT_PENDING_RETRY_MILLIS = 3_000L
    }
}
