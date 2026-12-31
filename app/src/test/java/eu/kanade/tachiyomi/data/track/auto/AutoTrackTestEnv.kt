package eu.kanade.tachiyomi.data.track.auto

import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.scores.FakeScoresServer
import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoresClient
import eu.kanade.tachiyomi.data.scores.ScoresQuestion
import eu.kanade.tachiyomi.data.scores.ScoresReply
import eu.kanade.tachiyomi.data.scores.ScoresTestBed
import eu.kanade.tachiyomi.data.scores.nameOf
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.mangaupdates.MangaUpdates
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import exh.metadata.metadata.MangaDexSearchMetadata
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.TestCoroutineScheduler
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.manga.interactor.GetCustomMangaInfo
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.CustomMangaRepository
import tachiyomi.domain.track.model.Track
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import java.io.File

/** Remembers what is set, and can also make the settings that are kept as an object. */
internal class TrackPreferenceStore(
    private val store: InMemoryPreferenceStore = InMemoryPreferenceStore(),
) : PreferenceStore by store {
    override fun <T> getObjectFromString(
        key: String,
        defaultValue: T,
        serializer: (T) -> String,
        deserializer: (String) -> T,
    ): Preference<T> = InMemoryPreference(key, null, defaultValue)
}

/** For titles that have no link yet. */
internal fun noTrackLinks() = TrackLinks(
    getTracks = mockk { coEvery { awaitLink(any(), any()) } returns null },
    delayedTrackingStore = mockk(relaxed = true),
)

/** A real [AutoTracker] with real scores, in virtual time, between a fake server and fake services. */
internal class AutoTrackTestBed(scheduler: TestCoroutineScheduler, folder: File) {
    init {
        // A title in the library looks for the names the user gave it
        Injekt.addSingleton(
            GetCustomMangaInfo(
                object : CustomMangaRepository {
                    override fun get(mangaId: Long): CustomMangaInfo? = null
                    override fun set(mangaInfo: CustomMangaInfo) = Unit
                },
            ),
        )
    }

    /** What the server says of a title, by its name or link as in `nameOf`. Null: no match. */
    var idsOf: (String) -> String? = { ALL_IDS }
    var reply: ((ScoresQuestion) -> ScoresReply)? = null
    val server = FakeScoresServer().apply {
        answer = { question ->
            reply?.invoke(question)
                ?: question.id?.let { ScoresReply.detail(ScoresReply.entry(it, "Entry") + ALL_IDS) }
                ?: ScoresReply.match(question) { item ->
                    idsOf(nameOf(item))?.let { ids -> ScoresReply.entry(77, "Entry") + ids }
                }
        }
    }
    val scores = ScoresTestBed(scheduler, folder, server)
    val store = TrackPreferenceStore()
    val preferences = TrackPreferences(store)
    var manga: Manga = ScoresTestBed.manga(1, author = "Author").copy(favorite = true)
    var otherTitles = emptyList<Manga>()
    val links = mutableListOf<Track>()
    var areLinksReadable = true
    var sourceIds: MangaDexSearchMetadata? = null
    var mergedParts: () -> List<Manga> = { emptyList() }
    var isIncognito: (Long) -> Boolean = { false }
    var isOnline = true
    var wasQuiet = true

    /** "service:id" for every look into a service. */
    val lookups = mutableListOf<String>()
    val failing = mutableSetOf<Long>()
    val failingBinds = mutableSetOf<Long>()
    var beforeLookup: suspend (Long) -> Unit = {}

    /** While the service is asked for the user's list, and while the entry is added to it. */
    var readingList: suspend () -> Unit = {}
    var adding: suspend () -> Unit = {}

    val removals = AutoTrackRemovals(preferences) { id -> manga.takeIf { it.id == id } }
    var loggedIn = listOf(ANILIST, MAL, MANGAUPDATES, KITSU, SHIKIMORI, BANGUMI)

    private val trackers = (1L..7L).associateWith(::trackerOf)

    val addTracks = mockk<AddTracks> {
        coEvery { bind(any(), any(), any()) } coAnswers {
            if (!QuietTracking.isOn()) wasQuiet = false
            if (firstArg<Tracker>().id in failingBinds) error("HTTP error 500")
            readingList()
            QuietTracking.checkStillWanted()
            adding()
            link(firstArg<Tracker>().id, secondArg<TrackSearch>().remote_id, thirdArg())
        }
    }

    val tracker = AutoTracker(
        preferences = preferences,
        removals = removals,
        loggedInTrackers = { loggedIn.map(trackers::getValue) },
        addTracks = addTracks,
        getManga = { id -> (otherTitles + manga).find { it.id == id } },
        getTracks = { id ->
            check(areLinksReadable) { "The database can't be read" }
            links.filter { it.mangaId == id }
        },
        getMergedParts = { mergedParts() },
        isIncognito = { isIncognito(it) },
        queryResolver = ScoreQueryResolver(
            overrides = scores.overrides,
            // As when it can't be read. The one look that decides which services are missing has to do.
            getTracks = { emptyList() },
            getMangaDexMetadata = { sourceIds },
        ),
        scores = scores.repository,
        client = ScoresClient(scores.preferences, clientFactory = { server.client }),
        isOnline = { isOnline },
        clock = scheduler::currentTime,
        dispatcher = scores.dispatcher,
    )

    private fun trackerOf(service: Long): Tracker {
        suspend fun find(remoteId: Long): TrackSearch? {
            lookups += "$service:$remoteId"
            beforeLookup(service)
            if (service in failing) return null
            return TrackSearch.create(service).apply { remote_id = remoteId }
        }
        return if (service == MANGAUPDATES) {
            mockk<MangaUpdates> {
                every { id } returns service
                every { name } returns "MangaUpdates"
                coEvery { searchByNumber(any()) } coAnswers { find(firstArg()) }
            }
        } else {
            mockk<Tracker> {
                every { id } returns service
                every { name } returns "Service $service"
                coEvery { searchById(any()) } coAnswers { find(firstArg<String>().toLong()) }
            }
        }
    }

    /** Replaces a link to the same service, as the database does. */
    fun link(service: Long, remoteId: Long, mangaId: Long = manga.id) {
        links.removeAll { it.trackerId == service && it.mangaId == mangaId }
        links += Track(
            id = links.size + 1L,
            mangaId = mangaId,
            trackerId = service,
            remoteId = remoteId,
            libraryId = null,
            title = "",
            lastChapterRead = 0.0,
            totalChapters = 0L,
            status = 0L,
            score = 0.0,
            remoteUrl = "",
            startDate = 0L,
            finishDate = 0L,
            private = false,
        )
    }

    fun linked(): Map<Long, Long> = links.associate { it.trackerId to it.remoteId }

    /** Opens the page and waits until all is done. */
    fun open() {
        tracker.linkInBackground(manga)
        scores.advance(FakeScoresServer.TIMEOUT_MILLIS + 1L)
    }

    companion object {
        const val MAL = 1L
        const val ANILIST = 2L
        const val KITSU = 3L
        const val SHIKIMORI = 4L
        const val BANGUMI = 5L
        const val MANGAUPDATES = 7L
        const val DAY = 24L * 60L * 60L * 1000L
        const val ALL_IDS = ""","ids":{"mangabaka":77,"anilist":20,"mal":10,"mangaupdates":70,"kitsu":30}"""
        val ALL_LINKS = mapOf(ANILIST to 20L, MAL to 10L, MANGAUPDATES to 70L, KITSU to 30L, SHIKIMORI to 10L)
    }
}
