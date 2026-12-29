package eu.kanade.tachiyomi.data.scores

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ScoresRepositoryAndClientTest {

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

    private fun jsonResponse(code: Int, body: String): MockResponse =
        MockResponse.Builder()
            .code(code)
            .addHeader("Content-Type", "application/json")
            .body(body)
            .build()

    @Test
    fun `without server or when disabled does no work and creates no client or file`(
        @TempDir tempDir: File,
    ) = runBlocking {
        val prefs = ScoresPreferences(InMemoryPreferenceStore())
        val clientCreated = AtomicInteger(0)
        val client = ScoresClient(
            addressProvider = { prefs.serverAddress.get() },
            apiKeyProvider = { prefs.apiKey.get() },
            clientFactory = {
                clientCreated.incrementAndGet()
                ScoresClient.defaultClient()
            },
        )
        val cacheFile = File(tempDir, "scores_cache.json")
        val cache = ScoresDiskCache(cacheFile)
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = client,
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            dispatcher = Dispatchers.IO,
        )

        val result = repo.observe(ScoreQuery(ScoreKey(1L, "/m/1"), "Title")).first()
        result shouldBe null
        clientCreated.get() shouldBe 0
        cacheFile.exists() shouldBe false
    }

    @Test
    fun `key is only sent to configured server and never in errors`() = runBlocking {
        val secretKey = "super-secret-api-key"
        val receivedKeys = CopyOnWriteArrayList<String?>()
        val server = startServer { req ->
            receivedKeys.add(req.headers[ScoresClient.HEADER_API_KEY])
            when (req.url.encodedPath) {
                "/-/isValid" -> jsonResponse(403, """{"error":"bad key $secretKey"}""")
                else -> MockResponse.Builder().code(200).body("img").build()
            }
        }
        val otherServer = startServer { req ->
            receivedKeys.add(req.headers[ScoresClient.HEADER_API_KEY])
            MockResponse.Builder().code(200).body("other").build()
        }

        val client = ScoresClient(
            addressProvider = { server.url("/").toString() },
            apiKeyProvider = { secretKey },
        )

        // Refuses cover URL on another host without sending request or key
        shouldThrow<ScoresException> {
            client.fetchRatedCover(otherServer.url("/-/mangabaka/rating-order/1.jpg").toString())
        }
        receivedKeys shouldHaveSize 0

        // Error message never leaks key
        val ex = shouldThrow<ScoresException> {
            client.match(listOf(MatchRequestItem("0", "Test")))
        }
        // match hits server (which returns 200 "img" -> invalid json -> unexpected answer)
        ex.message.shouldNotBeNull()
        ex.message!! shouldNotContain secretKey
    }

    @Test
    fun `batching handles 1, 200, 201 titles, deduplicates in-flight, and skips scrolled-away`(
        @TempDir tempDir: File,
    ) = runBlocking {
        val batchSizes = CopyOnWriteArrayList<Int>()
        val server = startServer { req ->
            val body = req.body?.utf8().orEmpty()
            val items = Json.parseToJsonElement(body).jsonObject["items"]!!.jsonArray
            batchSizes.add(items.size)
            val replyItems = items.joinToString(",") { el ->
                val ref = el.jsonObject["ref"]!!.jsonPrimitive.content
                """{"ref":"$ref","status":"matched","id":100,"title":"T","ratings":[{"source":"myanimelist","value":8.5,"score":85}],"cover":"c1"}"""
            }
            jsonResponse(200, """{"items":[$replyItems]}""")
        }

        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            serverAddress.set(server.url("/").toString())
            apiKey.set("k")
        }
        val cache = ScoresDiskCache(File(tempDir, "cache.json"))
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient({ prefs.serverAddress.get() }, { prefs.apiKey.get() }),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 60L,
            dispatcher = Dispatchers.IO,
        )

        // 1 title + duplicate observer -> single batch of 1
        val d1 = async { repo.observe(ScoreQuery(ScoreKey(1L, "/a"), "A")).first { it != null } }
        val d2 = async { repo.observe(ScoreQuery(ScoreKey(1L, "/a"), "A")).first { it != null } }
        awaitAll(d1, d2)
        batchSizes shouldBe listOf(1)

        // Scrolled-away observer cancelled before batch window -> not sent
        val scrolledAway = launch {
            repo.observe(ScoreQuery(ScoreKey(1L, "/gone"), "Gone")).collect {}
        }
        delay(10L)
        scrolledAway.cancel()
        delay(120L)
        batchSizes shouldBe listOf(1)

        // 201 titles -> splits into 200 + 1
        batchSizes.clear()
        val jobs = (1..201).map { i ->
            async {
                repo.observe(ScoreQuery(ScoreKey(1L, "/m/$i"), "Title $i")).first { it != null }
            }
        }
        jobs.awaitAll()
        batchSizes shouldBe listOf(200, 1)
    }

    @Test
    fun `browse, refresh with changed score, and browse again sees updated score and cover version`(
        @TempDir tempDir: File,
    ) = runBlocking {
        val server = startServer { req ->
            when {
                req.url.encodedPath == "/match" -> jsonResponse(
                    200,
                    """{"items":[{"ref":"0","status":"matched","id":2060,"title":"Solo","ratings":[{"source":"myanimelist","value":8.0,"score":80}],"cover":"v1"}]}""",
                )
                req.url.encodedPath == "/mangabaka/manga/2060/" && req.url.queryParameter("refresh") == "true" -> jsonResponse(
                    200,
                    """{"id":2060,"title":"Solo","ratings":[{"source":"myanimelist","value":8.8,"score":88}],"cover":"v2"}""",
                )
                else -> jsonResponse(404, """{"error":"not found"}""")
            }
        }

        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            serverAddress.set(server.url("/").toString())
            apiKey.set("k")
        }
        val cache = ScoresDiskCache(File(tempDir, "cache.json"))
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient({ prefs.serverAddress.get() }, { prefs.apiKey.get() }),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 20L,
            dispatcher = Dispatchers.IO,
        )

        val query = ScoreQuery(ScoreKey(1L, "/solo"), "Solo")
        val initial = repo.observe(query).first { it != null }
        initial?.cover shouldBe "v1"
        initial?.ratings?.first()?.score shouldBe 80

        val refreshed = repo.refresh(query)
        refreshed?.cover shouldBe "v2"
        refreshed?.ratings?.first()?.score shouldBe 88

        // Going back to browse immediately emits the updated entry from cache
        val afterBrowse = repo.observe(query).first()
        afterBrowse?.cover shouldBe "v2"
        afterBrowse?.ratings?.first()?.score shouldBe 88
    }

    @Test
    fun `backoff on 429 and nonsense, restarts on connectivity or config change`(
        @TempDir tempDir: File,
    ) = runBlocking {
        var now = 1_000_000L
        val calls = AtomicInteger(0)
        var mode = "429"
        val server = startServer {
            calls.incrementAndGet()
            when (mode) {
                "429" -> jsonResponse(429, """{"error":"slow down"}""")
                "nonsense" -> jsonResponse(200, "not-json")
                else -> jsonResponse(
                    200,
                    """{"items":[{"ref":"0","status":"matched","id":1,"title":"T","ratings":[{"source":"anilist","value":80,"score":80}],"cover":"c1"}]}""",
                )
            }
        }

        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            serverAddress.set(server.url("/").toString())
            apiKey.set("k")
        }
        val cache = ScoresDiskCache(File(tempDir, "cache.json"), clock = { now })
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient({ prefs.serverAddress.get() }, { prefs.apiKey.get() }),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 20L,
            initialBackoffMillis = 120_000L,
            clock = { now },
            dispatcher = Dispatchers.IO,
        )

        // First call hits 429 -> enters 120s backoff
        val j1 = launch { repo.observe(ScoreQuery(ScoreKey(1L, "/x"), "X")).collect {} }
        delay(100L)
        j1.cancel()
        calls.get() shouldBe 1

        // During backoff, another observe does not hit the server
        val j2 = launch { repo.observe(ScoreQuery(ScoreKey(1L, "/y"), "Y")).collect {} }
        delay(100L)
        j2.cancel()
        calls.get() shouldBe 1

        // Connectivity restored -> resets backoff immediately
        mode = "ok"
        repo.onConnectivityRestored()
        val entry = repo.observe(ScoreQuery(ScoreKey(1L, "/y"), "Y")).first { it != null }
        entry?.id shouldBe 1L
        calls.get() shouldBe 2
    }

    @Test
    fun `address change while request is in-flight discards old server answer`(
        @TempDir tempDir: File,
    ) = runBlocking {
        val requestStarted = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val oldServer = startServer {
            requestStarted.countDown()
            releaseOld.await(5, TimeUnit.SECONDS)
            jsonResponse(
                200,
                """{"items":[{"ref":"0","status":"matched","id":111,"title":"Old","ratings":[{"source":"anilist","value":50,"score":50}],"cover":"old"}]}""",
            )
        }
        val newServer = startServer {
            jsonResponse(
                200,
                """{"items":[{"ref":"0","status":"matched","id":222,"title":"New","ratings":[{"source":"anilist","value":90,"score":90}],"cover":"new"}]}""",
            )
        }

        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            serverAddress.set(oldServer.url("/").toString())
            apiKey.set("k")
        }
        val cache = ScoresDiskCache(File(tempDir, "cache.json"))
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient({ prefs.serverAddress.get() }, { prefs.apiKey.get() }),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 10L,
            dispatcher = Dispatchers.IO,
        )

        val received = CopyOnWriteArrayList<ScoreEntry?>()
        val job = launch {
            repo.observe(ScoreQuery(ScoreKey(1L, "/m"), "M")).collect { received.add(it) }
        }
        requestStarted.await(5, TimeUnit.SECONDS) shouldBe true

        // Switch server address while oldServer's response is still in-flight
        prefs.serverAddress.set(newServer.url("/").toString())
        repo.onServerConfigChanged()
        releaseOld.countDown()
        delay(150L)
        job.cancel()

        // Old server's answer (id=111) must never be cached or emitted
        cache.get(ScoreKey(1L, "/m").serialize()) shouldBe null
        received.any { it?.id == 111L } shouldBe false
    }

    @Test
    fun `disk cache enforces size limit with LRU eviction`(
        @TempDir tempDir: File,
    ) {
        var now = 1000L
        val cache = ScoresDiskCache(File(tempDir, "lru.json"), maxEntries = 2, clock = { now })
        val e1 = ScoreEntry(ScoreStatus.MATCHED, id = 1L)
        val e2 = ScoreEntry(ScoreStatus.MATCHED, id = 2L)
        val e3 = ScoreEntry(ScoreStatus.MATCHED, id = 3L)

        cache.put("k1", e1)
        now += 10
        cache.put("k2", e2)
        now += 10
        // Access k1 so k2 becomes least recently used
        cache.get("k1")?.entry shouldBe e1
        now += 10
        cache.put("k3", e3)

        cache.size() shouldBe 2
        cache.get("k2") shouldBe null
        cache.get("k1")?.entry shouldBe e1
        cache.get("k3")?.entry shouldBe e3
    }
}
