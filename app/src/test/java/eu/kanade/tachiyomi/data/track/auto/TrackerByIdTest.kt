package eu.kanade.tachiyomi.data.track.auto

import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.kitsu.Kitsu
import eu.kanade.tachiyomi.data.track.mangaupdates.MangaUpdates
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.data.track.shikimori.Shikimori
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.IOException

/** The real services in front of a fake network, and the real [AddTracks] between fake ones. */
class TrackerByIdTest {
    private lateinit var previousInjekt: InjektScope
    private val sent = mutableListOf<String>()
    private var body = ""
    private val preferences = TrackPreferences(TrackPreferenceStore())

    @BeforeEach
    fun setUp() {
        previousInjekt = Injekt
        val network = OkHttpClient.Builder().addInterceptor { chain ->
            sent += chain.request().url.toString()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body(body.toResponseBody()).build()
        }.build()
        val networkHelper = mockk<NetworkHelper> { every { client } returns network }
        // No Application, so that whatever wants to show something fails
        Injekt = InjektScope(DefaultRegistrar()).apply {
            addSingleton(preferences)
            addSingleton(networkHelper)
            addSingleton(
                Json {
                    ignoreUnknownKeys = true
                    explicitNulls = false
                },
            )
        }
    }

    @AfterEach
    fun tearDown() {
        Injekt = previousInjekt
    }

    @Test
    fun `MangaUpdates is asked by the number, also when its short form has only digits`(): Unit = runBlocking {
        val tracker = MangaUpdates(7L)
        for (number in listOf(12345678901L, "9999999".toLong(36))) {
            sent.clear()
            // Without a title, as reading one needs Android
            body = """{"series_id":$number,"url":"https://example.org"}"""

            tracker.searchByNumber(number)?.remote_id shouldBe number

            sent shouldContainExactly listOf("https://api.mangaupdates.com/v1/series/$number")
        }
    }

    @Test
    fun `Kitsu finds a manga by its id`(): Unit = runBlocking {
        val tracker = Kitsu(3L)
        body = """{"data":{"id":"38","type":"manga","attributes":{"canonicalTitle":"Title","chapterCount":12,""" +
            """"mangaType":"manga","posterImage":{"original":"https://example.org/c.jpg"},"synopsis":"Text",""" +
            """"startDate":"1997-07-22","status":"current","averageRating":"82.1"}}}"""

        val found = tracker.searchById("38")!!

        sent shouldContainExactly listOf("https://kitsu.app/api/edge/manga/38")
        found.tracker_id shouldBe 3L
        found.remote_id shouldBe 38L
        found.title shouldBe "Title"
        found.total_chapters shouldBe 12L
        found.tracking_url shouldBe "https://kitsu.app/manga/38"
    }

    @Test
    fun `Shikimori finds a manga by its id`(): Unit = runBlocking {
        val tracker = Shikimori(4L)
        body = """{"id":13,"name":"Title","chapters":0,"image":{"preview":"/p.jpg"},"score":"9.2",""" +
            """"url":"/mangas/13","status":"ongoing","kind":"manga","aired_on":"1997-07-22"}"""

        val found = tracker.searchById("13")!!

        sent shouldContainExactly listOf("https://shikimori.io/api/mangas/13")
        found.tracker_id shouldBe 4L
        found.remote_id shouldBe 13L
        found.title shouldBe "Title"
    }

    @Test
    fun `binding shows the new progress by hand and nothing when quiet`(): Unit = runBlocking {
        val tracker = mockk<Tracker> { coEvery { bind(any(), any()) } answers { firstArg() } }
        val addTracks = AddTracks(
            insertTrack = mockk(relaxed = true),
            syncChapterProgressWithTrack = mockk { coEvery { await(any(), any(), any()) } returns 5 },
            getChaptersByMangaId = mockk { coEvery { await(any(), any()) } returns emptyList() },
            trackerManager = mockk(),
        )

        withContext(QuietTracking) { addTracks.bind(tracker, entry(), 1L) }

        // By hand it reaches for the Application, to show a message
        shouldThrow<Exception> { addTracks.bind(tracker, entry(), 1L) }
    }

    @Test
    fun `a service that doesn't take the progress says so by hand and nothing when quiet`(): Unit = runBlocking {
        val tracker = spyk(MangaUpdates(7L))
        coEvery { tracker.update(any(), any()) } throws IOException("offline")

        withContext(QuietTracking) { tracker.setRemoteLastChapterRead(entry(), 3) }

        shouldThrow<Throwable> { tracker.setRemoteLastChapterRead(entry(), 3) }
    }

    private fun entry() = TrackSearch.create(7L).apply {
        manga_id = 1L
        remote_id = 5L
        title = "Title"
        tracking_url = ""
    }
}
