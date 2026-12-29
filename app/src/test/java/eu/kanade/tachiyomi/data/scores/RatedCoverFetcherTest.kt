package eu.kanade.tachiyomi.data.scores

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okio.Buffer
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

/** Rated covers through a real image loader with both its caches, always under the same address. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35])
class RatedCoverFetcherTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = RuntimeEnvironment.getApplication()
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()

    @Volatile
    private lateinit var answer: MockResponse
    private var now = 1_000_000L

    private val preferences = ScoresPreferences(InMemoryPreferenceStore())
    private val freshness = RatedCoverFreshness { now }
    private lateinit var repository: ScoresRepository
    private lateinit var imageLoader: ImageLoader

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return answer
            }
        }
        server.start()
        preferences.setServer(server.url("/").toString(), "key")
        val client = ScoresClient(preferences)
        val overrides = ScoreOverridesStore(preferences)
        repository = ScoresRepository(
            preferences = preferences,
            client = client,
            diskCache = ScoresDiskCache(folder.root.resolve("scores.json")),
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            clock = { now },
        )
        imageLoader = ImageLoader.Builder(context)
            .components {
                add(RatedCoverKeyer())
                add(RatedCoverFetcher.Factory(lazyOf(client), lazyOf(repository), freshness))
                add(RatedCoverInterceptor(freshness, preferences::isActive))
            }
            .diskCache(DiskCache.Builder().directory(folder.newFolder("images").toOkioPath()).build())
            .memoryCache { MemoryCache.Builder().maxSizeBytes(16L * 1024 * 1024).build() }
            .build()
    }

    @After
    fun tearDown() {
        imageLoader.shutdown()
        server.close()
    }

    private fun picture(color: Int): Buffer {
        val bitmap = Bitmap.createBitmap(64, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return Buffer().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it.outputStream()) }
    }

    private fun response(maxAge: Int, etag: String) = MockResponse.Builder()
        .addHeader("Cache-Control", "private, max-age=$maxAge")
        .addHeader("ETag", etag)

    private fun cover(color: Int, maxAge: Int = DAY, etag: String = "\"$color\"") =
        response(maxAge, etag).body(picture(color)).build()

    private fun load(address: String = server.url("/").toString()) = runBlocking {
        val request = ImageRequest.Builder(context)
            .data(RatedCoverModel("$address-/mangabaka/rating-order/1.jpg?v=a"))
            .allowHardware(false)
            .build()
        imageLoader.execute(request)
    }

    /** "red" or "blue", as the pictures differ in nothing else. */
    private fun loadedColor(): String {
        val pixel = load().shouldBeInstanceOf<SuccessResult>().image.toBitmap().getPixel(32, 48)
        return if (Color.red(pixel) > Color.blue(pixel)) "red" else "blue"
    }

    private fun forgetMemory() = imageLoader.memoryCache!!.clear()

    @Test
    fun `a picture that stands in for a while is replaced, from memory and from disk`() {
        for (fromMemory in listOf(true, false)) {
            requests.clear()
            answer = cover(Color.RED, maxAge = 60)
            now += DAY * 2000L
            loadedColor() shouldBe "red"
            answer = cover(Color.BLUE)

            now += 59_000
            if (!fromMemory) forgetMemory()
            loadedColor() shouldBe "red"
            requests shouldHaveSize 1

            now += 1_000
            if (!fromMemory) forgetMemory()
            loadedColor() shouldBe "blue"
            requests shouldHaveSize 2

            loadedColor() shouldBe "blue"
            requests shouldHaveSize 2
        }
    }

    @Test
    fun `no rated cover stays in memory while scores are off, and the disk still has it`() {
        SingletonImageLoader.setUnsafe(imageLoader)
        val memoryCache = imageLoader.memoryCache!!
        val other = MemoryCache.Key("another picture")
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        memoryCache[other] = MemoryCache.Value(bitmap.asImage())
        answer = cover(Color.RED)
        loadedColor() shouldBe "red"
        memoryCache.keys shouldHaveSize 2
        freshness.size shouldBe 1

        preferences.enabled.set(false)
        freshness.forgetCovers(context)
        memoryCache.keys shouldBe setOf(other)
        freshness.size shouldBe 0

        // The Scores window still shows it
        loadedColor() shouldBe "red"
        memoryCache.keys shouldBe setOf(other)
        freshness.size shouldBe 0

        preferences.enabled.set(true)
        loadedColor() shouldBe "red"
        memoryCache.keys shouldHaveSize 2
        requests shouldHaveSize 1
    }

    @Test
    fun `an unchanged picture is renewed without sending it again`() {
        answer = cover(Color.RED, maxAge = 60, etag = "\"one\"")
        loadedColor() shouldBe "red"

        now += 60_000
        answer = response(maxAge = 60, etag = "\"one\"").code(304).build()
        loadedColor() shouldBe "red"
        requests.map { it.headers["If-None-Match"] } shouldContainExactly listOf(null, "\"one\"")

        now += 59_000
        forgetMemory()
        loadedColor() shouldBe "red"
        requests shouldHaveSize 2
    }

    @Test
    fun `an answer that is no picture is not kept`() {
        answer = response(DAY, "\"bad\"").body("not a picture").build()
        load().shouldBeInstanceOf<ErrorResult>()

        answer = cover(Color.BLUE)
        loadedColor() shouldBe "blue"
        requests.last().headers["If-None-Match"] shouldBe null
        repository.isBackingOff() shouldBe false
    }

    @Test
    fun `a picture that was damaged on disk is asked for again`() {
        answer = cover(Color.RED)
        loadedColor() shouldBe "red"
        val diskCache = imageLoader.diskCache!!
        val key = RatedCoverModel(server.url("/-/mangabaka/rating-order/1.jpg?v=a").toString()).cacheKey
        val data = diskCache.openSnapshot(key)!!.use { it.data }
        diskCache.fileSystem.write(data) { writeUtf8("damaged") }
        forgetMemory()

        answer = cover(Color.BLUE)
        loadedColor() shouldBe "blue"
        requests shouldHaveSize 2
    }

    @Test
    fun `without an answer an expired picture is still shown, and asked for after the rest`() {
        answer = cover(Color.RED, maxAge = 60)
        loadedColor() shouldBe "red"

        now += 60_000
        answer = MockResponse.Builder().code(503).build()
        loadedColor() shouldBe "red"
        repository.isBackingOff() shouldBe true
        requests shouldHaveSize 2

        loadedColor() shouldBe "red"
        requests shouldHaveSize 2

        now += ScoresRepository.DEFAULT_INITIAL_BACKOFF_MILLIS
        answer = cover(Color.BLUE)
        loadedColor() shouldBe "blue"
    }

    @Test
    fun `an expired picture of an entry that is gone is not shown`() {
        answer = cover(Color.RED, maxAge = 60)
        loadedColor() shouldBe "red"

        now += 60_000
        answer = MockResponse.Builder().code(404).build()
        load().shouldBeInstanceOf<ErrorResult>()
        repository.isBackingOff() shouldBe false
    }

    @Test
    fun `a picture that breaks off counts as a failure of the server`() {
        answer = cover(Color.RED).newBuilder().onResponseBody(SocketEffect.CloseSocket()).build()
        load().shouldBeInstanceOf<ErrorResult>()
        repository.isBackingOff() shouldBe true
    }

    @Test
    fun `a picture of the server that was used before starts no rest of this one`() {
        load("https://before.example.org/").shouldBeInstanceOf<ErrorResult>()
        requests shouldHaveSize 0
        repository.isBackingOff() shouldBe false
    }

    private companion object {
        /** In seconds. */
        const val DAY = 24 * 60 * 60
    }
}
