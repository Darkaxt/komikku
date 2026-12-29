package eu.kanade.tachiyomi.data.scores

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.manga.model.Manga
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class ScoresClientValidationTest {

    private val servers = mutableListOf<MockWebServer>()

    @AfterEach
    fun tearDown() {
        servers.forEach { runCatching { it.close() } }
        servers.clear()
    }

    private fun startServer(handler: (RecordedRequest) -> MockResponse): MockWebServer {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = handler(request)
        }
        server.start()
        servers.add(server)
        return server
    }

    private fun jsonResponse(body: String, code: Int = 200): MockResponse =
        MockResponse.Builder()
            .code(code)
            .addHeader("Content-Type", "application/json")
            .body(body)
            .build()

    @Test
    fun `match and detail reject incomplete or malformed replies and preserve cached scores`(
        @TempDir tempDir: File,
    ) = runTest {
        val nextBody = AtomicReference("""{"items":[]}""")
        val server = startServer { jsonResponse(nextBody.get()) }
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer(server.url("/").toString(), "k")
        }
        val client = ScoresClient(prefs)

        // Empty items for non-empty request -> rejected
        shouldThrow<ScoresException> {
            client.match(listOf(MatchRequestItem("0", "Title")))
        }

        // Duplicate ref -> rejected
        nextBody.set(
            """{"items":[
                {"ref":"0","status":"matched","id":1,"ratings":[]},
                {"ref":"0","status":"matched","id":2,"ratings":[]}
            ]}""",
        )
        shouldThrow<ScoresException> {
            client.match(listOf(MatchRequestItem("0", "A"), MatchRequestItem("1", "B")))
        }

        // Unknown ref -> rejected
        nextBody.set("""{"items":[{"ref":"99","status":"none"}]}""")
        shouldThrow<ScoresException> {
            client.match(listOf(MatchRequestItem("0", "A")))
        }

        // Matched without id -> rejected
        nextBody.set("""{"items":[{"ref":"0","status":"matched","ratings":[]}]}""")
        shouldThrow<ScoresException> {
            client.match(listOf(MatchRequestItem("0", "A")))
        }

        // Unrated without id -> rejected
        nextBody.set("""{"items":[{"ref":"0","status":"unrated","ratings":[]}]}""")
        shouldThrow<ScoresException> {
            client.match(listOf(MatchRequestItem("0", "A")))
        }

        // Matched with missing ratings (not an array) -> rejected
        nextBody.set("""{"items":[{"ref":"0","status":"matched","id":10}]}""")
        shouldThrow<ScoresException> {
            client.match(listOf(MatchRequestItem("0", "A")))
        }

        // Detail with missing or non-array ratings -> rejected
        nextBody.set("""{"id":10,"title":"T"}""")
        shouldThrow<ScoresException> {
            client.refresh(10L)
        }
        nextBody.set("""{"id":10,"title":"T","ratings":"bad"}""")
        shouldThrow<ScoresException> {
            client.refresh(10L)
        }

        // Ratings of which none can be used are no answer, and neither is a match without any
        nextBody.set("""{"id":10,"title":"T","ratings":[{}]}""")
        shouldThrow<ScoresException> {
            client.refresh(10L)
        }
        for (ratings in listOf("[]", "[{}]")) {
            nextBody.set("""{"items":[{"ref":"0","status":"matched","id":10,"ratings":$ratings}]}""")
            shouldThrow<ScoresException> {
                client.match(listOf(MatchRequestItem("0", "A")))
            }
        }
        nextBody.set("""{"items":[{"ref":"0","status":"unrated","id":10,"ratings":[]}]}""")
        client.match(listOf(MatchRequestItem("0", "A")))["0"]?.status shouldBe ScoreStatus.UNRATED

        // Explicit empty ratings array is a valid UNRATED detail entry, and unknown sources are tolerated
        nextBody.set("""{"id":10,"title":"T","ratings":[]}""")
        val unrated = client.refresh(10L)
        unrated?.status shouldBe ScoreStatus.UNRATED
        unrated?.id shouldBe 10L

        nextBody.set("""{"id":10,"title":"T","ratings":[{"source":"future_site","value":9.1,"score":91}]}""")
        val unknownSource = client.refresh(10L)
        unknownSource?.status shouldBe ScoreStatus.MATCHED
        unknownSource?.ratings?.map { it.source } shouldContainExactly listOf("future_site")

        // Through repository: malformed match reply preserves existing cache, enters backoff, and dialog sees Unreachable
        val cache = ScoresDiskCache(File(tempDir, "cache.json"), clock = { testScheduler.currentTime })
        val overrides = ScoreOverridesStore(prefs)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = ScoresRepository(
            preferences = prefs,
            client = client,
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            clock = { testScheduler.currentTime },
            dispatcher = dispatcher,
        )
        val key = ScoreKey(1L, "/m/1")
        val existing = ScoreEntry(ScoreStatus.MATCHED, id = 10L, title = "Old")
        cache.put(key.serialize(), existing, ScoreQuery(key, "Old"))

        nextBody.set("""{"items":[]}""")
        val manga = Manga.create().copy(id = 1L, source = 1L, url = "/m/1", ogTitle = "Old")
        // Expire cache so dialog matches again
        cache.remove(key.serialize())
        val dialogResult = repo.loadForDialog(manga)
        dialogResult shouldBe ScoresRepository.DialogLookupResult.Unreachable

        // Restore cached entry and trigger batch with malformed reply -> old record must remain
        cache.put(key.serialize(), existing, ScoreQuery(key, "Old"))
        testScheduler.advanceTimeBy(ScoresDiskCache.DEFAULT_TTL_MILLIS + 1L)
        val emissions = CopyOnWriteArrayList<ScoreEntry?>()
        val job = launch(dispatcher) { repo.observe(ScoreQuery(key, "Old")).collect { emissions.add(it) } }
        testScheduler.advanceTimeBy(ScoresRepository.DEFAULT_BATCH_WINDOW_MILLIS + 1L)
        // The rest begins once the malformed reply was read
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!repo.isBackingOff()) {
            check(System.nanoTime() < deadline) { "The malformed reply was not treated as a failure" }
            testScheduler.runCurrent()
            Thread.yield()
        }
        cache.get(key.serialize())?.entry shouldBe existing
        emissions.last() shouldBe existing
        job.cancel()
    }

    @Test
    fun `search deduplicates repeated ids keeping first and drops non-finite scores across endpoints`() = runTest {
        val server = startServer { req ->
            when (req.url.encodedPath) {
                "/search/manga" -> jsonResponse(
                    """{"search":[
                        {"id":42,"title":"First","score":"NaN","ratings":[{"source":"myanimelist","value":"NaN","score":80},{"source":"anilist","value":85,"score":85}]},
                        {"id":42,"title":"Duplicate","score":90.0,"ratings":[]},
                        {"id":43,"title":"Inf","score":"Infinity","ratings":[]},
                        {"id":44,"title":"Valid","score":88.5,"ratings":[]}
                    ],"total":4}""",
                )
                "/match" -> jsonResponse(
                    """{"items":[{"ref":"0","status":"matched","id":42,"title":"First","score":"NaN","score_average":"Infinity","ratings":[{"source":"anilist","value":85,"score":85}]}]}""",
                )
                "/mangabaka/manga/42/" -> jsonResponse(
                    """{"id":42,"title":"First","score":"-Infinity","score_average":"NaN","ratings":[{"source":"anilist","value":85,"score":85}]}""",
                )
                else -> jsonResponse("{}", code = 404)
            }
        }
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer(server.url("/").toString(), "k")
        }
        val client = ScoresClient(prefs)

        val searchResults = client.search("First")
        searchResults.map { it.id } shouldContainExactly listOf(42L, 43L, 44L)
        searchResults[0].title shouldBe "First"
        searchResults[0].score shouldBe null
        searchResults[0].ratings.map { it.source } shouldContainExactly listOf("anilist")
        searchResults[1].score shouldBe null
        searchResults[2].score shouldBe 88.5

        val matched = client.match(listOf(MatchRequestItem("0", "First")))["0"]!!
        matched.score shouldBe null
        matched.scoreAverage shouldBe null

        val refreshed = client.refresh(42L)!!
        refreshed.score shouldBe null
        refreshed.scoreAverage shouldBe null
    }

    @Test
    fun `fetchRatedCover sends If-None-Match and returns 304 only when etag is provided`() = runTest {
        val seenIfNoneMatch = mutableListOf<String?>()
        val server = startServer { req ->
            seenIfNoneMatch.add(req.headers["If-None-Match"])
            MockResponse.Builder().code(304).build()
        }
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer(server.url("/").toString(), "k")
        }
        val client = ScoresClient(prefs)
        val coverUrl = server.url("/-/mangabaka/rating-order/42.jpg").toString()

        // With etag: sends If-None-Match and returns 304 response without throwing
        client.fetchRatedCover(coverUrl, etag = "\"abc123\"").use { resp ->
            resp.code shouldBe 304
        }
        seenIfNoneMatch.last() shouldBe "\"abc123\""

        // Without etag: does not send If-None-Match and throws on 304
        shouldThrow<ScoresException> {
            client.fetchRatedCover(coverUrl)
        }.httpCode shouldBe 304
        seenIfNoneMatch.last() shouldBe null
    }
}
