package eu.kanade.tachiyomi.data.track.auto

import android.app.Application
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.anilist.Anilist
import eu.kanade.tachiyomi.data.track.kitsu.Kitsu
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.data.track.myanimelist.MyAnimeList
import eu.kanade.tachiyomi.data.track.shikimori.Shikimori
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

/** The real services, asked for a title that is paused at chapter 10 in the account, or isn't in its list. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class QuietTakeOverTest {
    private lateinit var previousInjekt: InjektScope
    private lateinit var service: Service
    private var isListed = true

    /** The bodies of all that would change something. */
    private val written = mutableListOf<String>()

    /** @param written what it answers to a change */
    private class Service(
        val create: () -> BaseTracker,
        val listed: String,
        val unlisted: String,
        val written: String,
        val score: Double = 8.0,
        val hasEntryId: Boolean = true,
    )

    private val services = listOf(
        Service(
            create = { Anilist(2L) },
            listed = """{"data":{"Page":{"mediaList":[{"id":77,"status":"PAUSED","scoreRaw":80,"progress":10,""" +
                """"private":true,"startedAt":{"year":2024,"month":1,"day":2},"completedAt":{},"media":{"id":5,""" +
                """"title":{"userPreferred":"Title"},"coverImage":{"large":""},"format":"MANGA",""" +
                """"status":"RELEASING","startDate":{},"staff":{"edges":[]}}}]}}}""",
            unlisted = """{"data":{"Page":{"mediaList":[]}}}""",
            written = """{"data":{"SaveMediaListEntry":{"id":78}}}""",
            score = 80.0,
        ),
        Service(
            create = { Kitsu(3L) },
            listed = """{"data":[{"id":"77","attributes":{"status":"on_hold","progress":10,"ratingTwenty":16,""" +
                """"private":true,"startedAt":"2024-01-02T00:00:00.000Z"}}],""" +
                """"included":[{"id":"5","attributes":{"canonicalTitle":"Title","status":"current"}}]}""",
            unlisted = """{"data":[]}""",
            written = """{"data":{"id":"78"}}""",
        ),
        Service(
            create = { MyAnimeList(1L) },
            listed = """{"num_chapters":0,"my_list_status":{"is_rereading":false,"status":"on_hold",""" +
                """"num_chapters_read":10,"score":8,"start_date":"2024-01-02"}}""",
            unlisted = """{"num_chapters":0}""",
            written = """{"is_rereading":false,"status":"plan_to_read","num_chapters_read":0,"score":0}""",
            hasEntryId = false,
        ),
        Service(
            create = { Shikimori(4L) },
            listed = """[{"id":77,"chapters":10,"score":8,"status":"on_hold"}]""",
            unlisted = "[]",
            written = """{"id":78}""",
        ),
    )
    private val shikimoriManga = """{"id":5,"name":"Title","chapters":0,"image":{"preview":"/p.jpg"},"score":"9.2",""" +
        """"url":"/mangas/5","status":"ongoing","kind":"manga"}"""

    @Before
    fun setUp() {
        previousInjekt = Injekt
        val network = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val sent = Buffer().also { request.body?.writeTo(it) }.readUtf8()
            // AniList is also asked with a POST
            val isWrite = request.method != "GET" && !sent.contains("mediaList(")
            if (isWrite) written += sent
            val answer = when {
                isWrite -> service.written
                request.url.encodedPath == "/api/mangas/5" -> shikimoriManga
                isListed -> service.listed
                else -> service.unlisted
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body(answer.toResponseBody()).build()
        }.build()
        val networkHelper = mockk<NetworkHelper> { every { client } returns network }
        Injekt = InjektScope(DefaultRegistrar()).apply {
            addSingleton(TrackPreferences(TrackPreferenceStore()))
            addSingleton(networkHelper)
            addSingleton(
                Json {
                    ignoreUnknownKeys = true
                    explicitNulls = false
                },
            )
        }
    }

    @After
    fun tearDown() {
        Injekt = previousInjekt
    }

    private fun forEach(services: List<Service> = this.services, check: suspend (BaseTracker) -> Unit) {
        services.forEach {
            service = it
            written.clear()
            val tracker = it.create().apply { saveCredentials("1", "token") }
            withClue(tracker.name) { runBlocking { check(tracker) } }
        }
    }

    /** With fewer chapters read here than there. */
    private suspend fun BaseTracker.bindQuietly(hasReadChapters: Boolean = true): Track =
        withContext(QuietTracking) { bind(entry(), hasReadChapters) }

    private fun BaseTracker.entry() = TrackSearch.create(id).apply { remote_id = 5L }

    @Test
    fun `without the user an entry of the account is taken over as it is and nothing is written`() = forEach { tracker ->
        val bound = tracker.bindQuietly()

        // The same number for all four
        bound.status shouldBe Anilist.ON_HOLD
        bound.last_chapter_read shouldBe 10.0
        bound.score shouldBe service.score
        bound.remote_id shouldBe 5L
        if (service.hasEntryId) bound.library_id shouldBe 77L
        (bound.started_reading_date > 0L) shouldBe tracker.supportsReadingDates
        bound.private shouldBe tracker.supportsPrivateTracking
        written.shouldBeEmpty()
    }

    @Test
    fun `a private entry stays private when the progress is written later`() = forEach(services.take(2)) { tracker ->
        val bound = tracker.bindQuietly()
        bound.last_chapter_read = 11.0
        tracker.update(bound, true)
        written.single() shouldContain """"private":true"""
    }

    @Test
    fun `without the user a title that is not in the list is added`() {
        isListed = false
        forEach { tracker ->
            val bound = tracker.bindQuietly(hasReadChapters = false)
            tracker.hasNotStartedReading(bound.status) shouldBe true
            bound.last_chapter_read shouldBe 0.0
            written shouldHaveSize 1
        }
    }

    @Test
    fun `by hand too a title is only added when its list is really empty`() {
        val withoutManga = Service(
            create = { Kitsu(3L) },
            listed = """{"data":[{"id":"77","attributes":{"status":"on_hold","progress":10,"private":true}}]}""",
            unlisted = "",
            written = "",
        )
        forEach(listOf(withoutManga)) { tracker ->
            shouldThrow<IllegalStateException> { tracker.bind(tracker.entry(), false) }
                .message shouldBe "Unreadable list entry"
            written.shouldBeEmpty()
        }

        isListed = false
        forEach { tracker ->
            tracker.hasNotStartedReading(tracker.bind(tracker.entry(), false).status) shouldBe true
            written shouldHaveSize 1
        }
    }

    @Test
    fun `by hand a paused entry is read again and gets the visibility that was chosen`() = forEach { tracker ->
        val bound = tracker.bind(tracker.entry(), true)
        // What MyAnimeList answers is taken over in turn
        if (service.hasEntryId) bound.status shouldBe Anilist.READING
        bound.private shouldBe false
        written shouldHaveSize 1
    }
}
