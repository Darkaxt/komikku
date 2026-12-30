package eu.kanade.tachiyomi.data.track.auto

import android.net.Uri
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.track.kitsu.Kitsu
import eu.kanade.tachiyomi.data.track.mangaupdates.MangaUpdates
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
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
import kotlin.coroutines.EmptyCoroutineContext

/** Only the service's word that a title is not in the list may lead to adding it. */
class QuietBindTest {
    private lateinit var previousInjekt: InjektScope
    private var list = 200 to """{"list_id":2,"status":{"chapter":7}}"""
    private var rating = 200 to """{"rating":8.5}"""

    /** Method and path of all that would change something. */
    private val written = mutableListOf<String>()
    private val writtenTypes = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        previousInjekt = Injekt
        val network = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            val (code, body) = when {
                request.method != "GET" -> (200 to "{}").also {
                    written += "${request.method} $path"
                    writtenTypes += request.body!!.contentType()!!.run { "$type/$subtype" }
                }
                path.endsWith("/rating") -> rating
                else -> list
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(body.toResponseBody()).build()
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

    @AfterEach
    fun tearDown() {
        Injekt = previousInjekt
    }

    private fun entry() = TrackSearch.create(7L).apply { remote_id = 5L }

    private suspend fun bindQuietly() = withContext(QuietTracking) { MangaUpdates(7L).bind(entry(), false) }

    private suspend fun bindByHand() = withContext(EmptyCoroutineContext) { MangaUpdates(7L).bind(entry(), false) }

    @Test
    fun `MangaUpdates keeps the list, progress and score of an entry that is there`(): Unit = runBlocking {
        val bound = bindQuietly()

        bound.status shouldBe MangaUpdates.COMPLETE_LIST
        bound.last_chapter_read shouldBe 7.0
        bound.score shouldBe 8.5
        written.shouldBeEmpty()
    }

    @Test
    fun `MangaUpdates adds a title that it says is not in the list`(): Unit = runBlocking {
        list = 404 to "{}"

        bindQuietly().status shouldBe MangaUpdates.WISH_LIST
        bindByHand().status shouldBe MangaUpdates.WISH_LIST

        written shouldContainExactly List(2) { "POST /v1/lists/series" }
        // The only type that the site takes for a list
        writtenTypes shouldContainExactly List(2) { "application/json" }
    }

    @Test
    fun `the first chapter read of a title that was added unread goes out`(): Unit = runBlocking {
        list = 404 to "{}"
        val tracker = MangaUpdates(7L).apply { saveCredentials("1", "token") }
        val added = withContext(QuietTracking) {
            tracker.bind(
                entry().apply {
                    title = "Title"
                    tracking_url = ""
                },
                false,
            )
        }
        added.last_chapter_read shouldBe 0.0
        written.clear()

        list = 200 to """{"list_id":1,"status":{"chapter":1}}"""
        rating = 404 to "{}"
        val link = added.toDomainTrack(idRequired = false)!!.copy(id = 1L, mangaId = 1L)
        TrackChapter(
            getTracks = mockk { coEvery { await(1L) } returns listOf(link) },
            trackerManager = mockk { every { get(7L) } returns tracker },
            insertTrack = mockk(relaxed = true),
            delayedTrackingStore = mockk(relaxed = true),
        ).await(mockk(), mangaId = 1L, chapterNumber = 1.0, setupJobOnFailure = false)

        written.first() shouldBe "POST /v1/lists/series/update"
    }

    @Test
    fun `MangaUpdates writes nothing when the list or the rating can't be read`(): Unit = runBlocking {
        val goodList = list
        val goodRating = rating
        for (bind in listOf(::bindQuietly, ::bindByHand)) {
            rating = goodRating
            list = 500 to "{}"
            shouldThrow<HttpException> { bind() }.code shouldBe 500

            // As it answers without a login
            list = 200 to "{}"
            shouldThrow<IllegalStateException> { bind() }

            list = goodList
            rating = 500 to "{}"
            shouldThrow<HttpException> { bind() }.code shouldBe 500
        }
        written.shouldBeEmpty()
    }

    @Test
    fun `an entry without a rating is no failure`(): Unit = runBlocking {
        for (none in listOf(404 to "{}", 200 to "{}")) {
            rating = none
            bindQuietly().score shouldBe 0.0
        }
        written.shouldBeEmpty()
    }

    @Test
    fun `a rating that can't be read is still there after the next progress`(): Unit = runBlocking {
        val tracker = MangaUpdates(7L)
        val bound = bindQuietly()

        rating = 500 to "{}"
        shouldThrow<HttpException> { tracker.refresh(bound) }.code shouldBe 500
        bound.score shouldBe 8.5

        bound.last_chapter_read = 8.0
        tracker.update(bound, true)
        written shouldContainExactly listOf("POST /v1/lists/series/update", "PUT /v1/series/5/rating")
    }

    @Test
    fun `Kitsu doesn't add a title whose entry in the list can't be read`(): Unit = runBlocking {
        val address = mockk<Uri> { every { this@mockk.toString() } returns "https://kitsu.app/api/edge/library-entries" }
        val builder = mockk<Uri.Builder>()
        every { builder.encodedQuery(any()) } returns builder
        every { builder.appendQueryParameter(any(), any()) } returns builder
        every { builder.build() } returns address
        every { address.buildUpon() } returns builder
        mockkStatic(Uri::class)
        try {
            every { Uri.parse(any()) } returns address
            list = 200 to """{"data":[{"id":"1","attributes":{"status":"current","progress":3,"private":false}}]}"""

            shouldThrow<IllegalStateException> {
                withContext(QuietTracking) { Kitsu(3L).bind(entry(), false) }
            }.message shouldBe "Unreadable list entry"

            written.shouldBeEmpty()
        } finally {
            unmockkStatic(Uri::class)
        }
    }
}
