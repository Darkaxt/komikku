package eu.kanade.tachiyomi.data.track.mdlist

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.auto.TrackPreferenceStore
import eu.kanade.tachiyomi.source.online.all.MangaDex
import exh.md.handlers.FollowsHandler
import exh.md.service.MangaDexAuthService
import exh.md.utils.FollowStatus
import exh.md.utils.MdPreferredTitle
import exh.md.utils.MdUtil
import io.kotest.matchers.collections.shouldContainExactly
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.interactor.InsertTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

/** A title that has the score 8 in the account, and none in the copy here. */
class MdListScoreTest {
    private lateinit var previousInjekt: InjektScope

    /** Method, path and body of all that would change something. */
    private val written = mutableListOf<String>()

    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        if (request.method != "GET") {
            val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
            written += "${request.method} $path ${body.filterNot(Char::isWhitespace)}".trim()
        }
        val answer = when {
            request.method != "GET" -> """{"result":"ok"}"""
            path.endsWith("/status") -> """{"result":"ok","status":"reading"}"""
            else -> """{"result":"ok","ratings":{"abc":{"rating":8,"createdAt":""}}}"""
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("")
            .body(answer.toResponseBody()).build()
    }.build()

    @BeforeEach
    fun setUp() {
        previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar()).apply {
            addSingleton(TrackPreferences(TrackPreferenceStore()))
            addSingleton(mockk<InsertTrack>(relaxed = true))
            addSingleton(mockk<SourcePreferences>())
            addSingleton(mockk<SourceManager>())
        }
        val service = MangaDexAuthService(client, Headers.headersOf())
        val follows = FollowsHandler("en", service) { MdPreferredTitle.entries.first() }
        val source = mockk<MangaDex> {
            coEvery { fetchTrackingInfo(any()) } coAnswers { follows.fetchTrackingInfo(firstArg()) }
            coEvery { updateFollowStatus(any(), any()) } coAnswers {
                follows.updateFollowStatus(firstArg(), secondArg())
            }
            coEvery { updateRating(any()) } coAnswers { follows.updateRating(firstArg()) }
        }
        mockkObject(MdUtil.Companion)
        every { MdUtil.getEnabledMangaDex(any(), any()) } returns source
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(MdUtil.Companion)
        Injekt = previousInjekt
    }

    @Test
    fun `an automatic chapter doesn't put back a status that was changed since it was read`(): Unit = runBlocking {
        val tracker = MdList(TrackerManager.MDLIST)
        // The account says that it is being read
        val link = oldCopy().apply {
            status = FollowStatus.ON_HOLD.long
            is_just_read = true
        }

        tracker.update(link, true)
        written shouldContainExactly emptyList()

        link.is_just_read = false
        tracker.update(link, true)
        written shouldContainExactly listOf(
            "POST /manga/abc/follow",
            """POST /manga/abc/status {"status":"on_hold"}""",
        )
    }

    private fun oldCopy() = Track.create(TrackerManager.MDLIST).apply {
        manga_id = 1L
        title = "Title"
        tracking_url = "https://mangadex.org/manga/abc"
        status = FollowStatus.READING.long
    }

    @Test
    fun `a score goes out only when the user changes it`(): Unit = runBlocking {
        val tracker = MdList(TrackerManager.MDLIST)

        tracker.setRemoteStatus(oldCopy(), FollowStatus.COMPLETED.long)
        tracker.update(oldCopy(), true)
        tracker.bind(oldCopy(), true)
        written shouldContainExactly listOf(
            "POST /manga/abc/follow",
            """POST /manga/abc/status {"status":"completed"}""",
        )

        written.clear()
        tracker.setRemoteScore(oldCopy(), "9")
        tracker.setRemoteScore(oldCopy(), "0")
        written shouldContainExactly listOf("""POST /rating/abc {"rating":9}""", "DELETE /rating/abc")
    }
}
