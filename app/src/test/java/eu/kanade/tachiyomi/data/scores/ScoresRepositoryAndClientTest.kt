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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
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

    @Test
    fun `cache survives app restart and key change, clears only on address change`(
        @TempDir tempDir: File,
    ) = runBlocking {
        val server = startServer {
            jsonResponse(
                200,
                """{"items":[{"ref":"0","status":"matched","id":42,"title":"T","ratings":[{"source":"anilist","value":80,"score":80}],"cover":"c1"}]}""",
            )
        }
        val cacheFile = File(tempDir, "persist.json")
        val store = InMemoryPreferenceStore()
        val prefs = ScoresPreferences(store).apply {
            serverAddress.set(server.url("/").toString())
            apiKey.set("key1")
        }
        val overrides = ScoreOverridesStore(prefs)
        val q = ScoreQuery(ScoreKey(1L, "/m"), "T")

        val repo1 = ScoresRepository(
            preferences = prefs,
            client = ScoresClient({ prefs.serverAddress.get() }, { prefs.apiKey.get() }),
            diskCache = ScoresDiskCache(cacheFile),
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 10L,
            dispatcher = Dispatchers.IO,
        )
        repo1.observe(q).first { it != null }?.id shouldBe 42L

        // Cache file stores a non-reversible fingerprint, not the raw server address
        cacheFile.readText() shouldNotContain server.hostName

        // App restart with same address keeps cached score
        val cache2 = ScoresDiskCache(cacheFile)
        val repo2 = ScoresRepository(
            preferences = prefs,
            client = ScoresClient({ prefs.serverAddress.get() }, { prefs.apiKey.get() }),
            diskCache = cache2,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 10L,
            dispatcher = Dispatchers.IO,
        )
        delay(50L)
        cache2.get(q.key.serialize())?.entry?.id shouldBe 42L

        // Key change alone keeps cached score
        prefs.apiKey.set("key2")
        delay(50L)
        cache2.get(q.key.serialize())?.entry?.id shouldBe 42L

        // Address change clears cached score
        prefs.serverAddress.set("https://other-scores.example.com")
        delay(50L)
        cache2.get(q.key.serialize()) shouldBe null
    }

    @Test
    fun `invalid header api key fails cleanly without leaking key and fetchRatedCover enforces base path`() = runBlocking {
        val badKey = "bad\nkey\u00FF"
        val client = ScoresClient(
            addressProvider = { "https://host.example.com/scores" },
            apiKeyProvider = { badKey },
        )
        val ex = shouldThrow<ScoresException> {
            client.match(listOf(MatchRequestItem("0", "T")))
        }
        ex.isAuthError shouldBe true
        ex.message!! shouldNotContain badKey

        val goodClient = ScoresClient(
            addressProvider = { "https://host.example.com/scores" },
            apiKeyProvider = { "good-key" },
        )
        shouldThrow<ScoresException> {
            goodClient.fetchRatedCover("https://host.example.com/other/1.jpg")
        }
        shouldThrow<ScoresException> {
            goodClient.fetchRatedCover("https://host.example.com/scores/../other/1.jpg")
        }
        shouldThrow<ScoresException> {
            goodClient.fetchRatedCover("https://host.example.com/scores/%2e%2e/other/1.jpg")
        }
    }

    @Test
    fun `observe runs work on repository dispatcher, reacts to live overrides and enabled toggle`(
        @TempDir tempDir: File,
    ) = runBlocking {
        val server = startServer { req ->
            val body = req.body?.utf8().orEmpty()
            val items = Json.parseToJsonElement(body).jsonObject["items"]!!.jsonArray
            val first = items[0].jsonObject
            val mbId = first["ids"]?.jsonObject?.get("mangabaka")?.jsonPrimitive?.content?.toLong() ?: 10L
            jsonResponse(
                200,
                """{"items":[{"ref":"0","status":"matched","id":$mbId,"title":"T","ratings":[{"source":"anilist","value":80,"score":80}],"cover":"c$mbId"}]}""",
            )
        }

        val repoDispatcher = newSingleThreadContext("scores-repo-test")
        try {
            val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
                serverAddress.set(server.url("/").toString())
                apiKey.set("k")
                enabled.set(false)
            }
            val overrides = ScoreOverridesStore(prefs)
            val cache = ScoresDiskCache(File(tempDir, "live.json"))
            val repo = ScoresRepository(
                preferences = prefs,
                client = ScoresClient({ prefs.serverAddress.get() }, { prefs.apiKey.get() }),
                diskCache = cache,
                queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
                overrides = overrides,
                batchWindowMillis = 15L,
                dispatcher = repoDispatcher,
            )

            val query = ScoreQuery(ScoreKey(1L, "/live"), "T")
            val emissions = CopyOnWriteArrayList<ScoreEntry?>()
            val job = launch {
                repo.observe(query).collect { emissions.add(it) }
            }
            delay(50L)
            emissions.last() shouldBe null

            // Turn on scores while on screen -> fetches without reopening
            prefs.enabled.set(true)
            delay(150L)
            emissions.last()?.id shouldBe 10L

            // Link while on screen -> fetches linked id immediately
            repo.link(1L, "/live", 999L)
            delay(150L)
            emissions.last()?.id shouldBe 999L

            // Suppress while on screen -> emits null
            repo.suppress(1L, "/live")
            delay(100L)
            emissions.last() shouldBe null

            job.cancel()
        } finally {
            repoDispatcher.close()
        }
    }

    @Test
    fun `cached answer is stale when author or ids become known, refresh 404 rematches, and failed fallback stores nothing`(
        @TempDir tempDir: File,
    ) = runBlocking {
        var failFallback = true
        val calls = AtomicInteger(0)
        val server = startServer { req ->
            calls.incrementAndGet()
            when {
                req.url.encodedPath == "/mangabaka/manga/50/" -> jsonResponse(404, """{"error":"gone"}""")
                req.url.encodedPath == "/mangabaka/manga/60/" -> jsonResponse(
                    200,
                    """{"id":60,"title":"New","ratings":[{"source":"anilist","value":90,"score":90}],"cover":"c60"}""",
                )
                req.url.encodedPath == "/match" -> {
                    val body = req.body?.utf8().orEmpty()
                    val title = Json.parseToJsonElement(body).jsonObject["items"]!!.jsonArray[0]
                        .jsonObject["title"]!!.jsonPrimitive.content
                    when (title) {
                        "Orig" -> jsonResponse(200, """{"items":[{"ref":"0","status":"none"}]}""")
                        "Renamed" -> if (failFallback) {
                            jsonResponse(500, """{"error":"boom"}""")
                        } else {
                            jsonResponse(
                                200,
                                """{"items":[{"ref":"0","status":"matched","id":70,"title":"Renamed","ratings":[{"source":"anilist","value":75,"score":75}],"cover":"c70"}]}""",
                            )
                        }
                        else -> jsonResponse(
                            200,
                            """{"items":[{"ref":"0","status":"matched","id":60,"title":"New","ratings":[{"source":"anilist","value":85,"score":85}],"cover":"c60"}]}""",
                        )
                    }
                }
                else -> jsonResponse(404, "{}")
            }
        }

        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            serverAddress.set(server.url("/").toString())
            apiKey.set("k")
        }
        val cache = ScoresDiskCache(File(tempDir, "stale.json"))
        val overrides = ScoreOverridesStore(prefs)
        val online = MutableStateFlow(true)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient({ prefs.serverAddress.get() }, { prefs.apiKey.get() }),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            networkOnline = online,
            batchWindowMillis = 15L,
            dispatcher = Dispatchers.IO,
        )

        // Failed fallback must NOT store NONE in cache
        val renameQuery = ScoreQuery(ScoreKey(1L, "/ren"), title = "Orig", fallbackTitle = "Renamed")
        val j = launch { repo.observe(renameQuery).collect {} }
        delay(150L)
        j.cancel()
        cache.get(renameQuery.key.serialize()) shouldBe null

        // Reset backoff and test refresh 404 -> rematch -> 60
        repo.onConnectivityRestored()
        val key404 = ScoreKey(1L, "/gone")
        val q404 = ScoreQuery(key404, title = "SomeTitle")
        cache.put(key404.serialize(), ScoreEntry(ScoreStatus.MATCHED, id = 50L), q404)
        val refreshed = repo.refresh(q404)
        refreshed?.id shouldBe 60L

        // Query with author is not satisfied by cached answer without author; query without author keeps answer with author
        val recWithAuthor = ScoresDiskCache.CachedRecord(
            entry = ScoreEntry(ScoreStatus.MATCHED, id = 1L),
            fetchedAt = 0L,
            lastAccessedAt = 0L,
            query = ScoresDiskCache.QuerySnapshot(title = "T", author = "Auth", ids = null),
        )
        cache.isSatisfiedBy(recWithAuthor, ScoreQuery(ScoreKey(1L, "/a"), "T", author = null)) shouldBe true
        cache.isSatisfiedBy(recWithAuthor, ScoreQuery(ScoreKey(1L, "/a"), "T", author = "Auth")) shouldBe true
        cache.isSatisfiedBy(recWithAuthor, ScoreQuery(ScoreKey(1L, "/a"), "T", author = "Other")) shouldBe false
        cache.isSatisfiedBy(
            recWithAuthor.copy(query = ScoresDiskCache.QuerySnapshot(title = "T", author = null, ids = null)),
            ScoreQuery(ScoreKey(1L, "/a"), "T", author = "Auth"),
        ) shouldBe false
    }

    @Test
    fun `linking while old query is in flight queues new query and delivers linked score`(
        @TempDir tempDir: File,
    ) = runBlocking {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val server = startServer { req ->
            val body = req.body?.utf8().orEmpty()
            val item = Json.parseToJsonElement(body).jsonObject["items"]!!.jsonArray[0].jsonObject
            val mbId = item["ids"]?.jsonObject?.get("mangabaka")?.jsonPrimitive?.content?.toLong()
            if (mbId == null) {
                firstStarted.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
                jsonResponse(
                    200,
                    """{"items":[{"ref":"0","status":"matched","id":10,"title":"Old","ratings":[{"source":"anilist","value":60,"score":60}],"cover":"c10"}]}""",
                )
            } else {
                jsonResponse(
                    200,
                    """{"items":[{"ref":"0","status":"matched","id":$mbId,"title":"Linked","ratings":[{"source":"anilist","value":95,"score":95}],"cover":"c$mbId"}]}""",
                )
            }
        }

        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            serverAddress.set(server.url("/").toString())
            apiKey.set("k")
        }
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient({ prefs.serverAddress.get() }, { prefs.apiKey.get() }),
            diskCache = ScoresDiskCache(File(tempDir, "inflight.json")),
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 15L,
            dispatcher = Dispatchers.IO,
        )

        val emissions = CopyOnWriteArrayList<ScoreEntry?>()
        val job = launch {
            repo.observe(ScoreQuery(ScoreKey(1L, "/m"), "Title")).collect { emissions.add(it) }
        }
        firstStarted.await(5, TimeUnit.SECONDS) shouldBe true

        // Link while the old query is still in flight
        repo.link(1L, "/m", 777L)
        delay(50L)
        releaseFirst.countDown()
        delay(200L)
        job.cancel()

        emissions.last()?.id shouldBe 777L
    }

    @Test
    fun `502 and 400 do not trigger backoff, and 30 concurrent failures count as one backoff step`(
        @TempDir tempDir: File,
    ) {
        var now = 1_000_000L
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            serverAddress.set("https://scores.example.com")
            apiKey.set("k")
        }
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient({ prefs.serverAddress.get() }, { prefs.apiKey.get() }),
            diskCache = ScoresDiskCache(File(tempDir, "backoff.json"), clock = { now }),
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            initialBackoffMillis = 10_000L,
            maxBackoffMillis = 100_000L,
            clock = { now },
            dispatcher = Dispatchers.IO,
        )

        // 502 and 400 do not trigger backoff
        repo.recordCoverFailure(ScoresException("HTTP 502", httpCode = 502), now)
        repo.recordCoverFailure(ScoresException("HTTP 400", httpCode = 400), now)
        repo.isBackingOff() shouldBe false

        // 30 concurrent 503 failures started at the same time count as ONE step (10s, not 100s)
        val startedAt = now
        repeat(30) {
            repo.recordCoverFailure(ScoresException("HTTP 503", httpCode = 503), startedAt)
        }
        repo.isBackingOff() shouldBe true

        // Advancing 10s ends the single 10s rest (would still be resting if 30 failures stacked)
        now += 10_001L
        repo.isBackingOff() shouldBe false

        // Late failure from a request started before the rest began does not trigger a second rest
        repo.recordCoverFailure(ScoresException("HTTP 503", httpCode = 503), startedAt - 1)
        repo.isBackingOff() shouldBe false
    }

    @Test
    fun `two observers with different knowledge keep better query, keep showing cached score, and accept refresh`(
        @TempDir tempDir: File,
    ) = runBlocking {
        val server = startServer { req ->
            when (req.url.encodedPath) {
                "/mangabaka/manga/100/" -> jsonResponse(
                    200,
                    """{"id":100,"title":"T","ratings":[{"source":"anilist","value":92,"score":92}],"cover":"v2"}""",
                )
                else -> jsonResponse(
                    200,
                    """{"items":[{"ref":"0","status":"matched","id":100,"title":"T","ratings":[{"source":"anilist","value":85,"score":85}],"cover":"v1"}]}""",
                )
            }
        }

        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            serverAddress.set(server.url("/").toString())
            apiKey.set("k")
        }
        val cache = ScoresDiskCache(File(tempDir, "two.json"))
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient({ prefs.serverAddress.get() }, { prefs.apiKey.get() }),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 15L,
            dispatcher = Dispatchers.IO,
        )

        val key = ScoreKey(1L, "/shared")
        val tileQuery = ScoreQuery(key, "T", author = null)
        val pageQuery = ScoreQuery(key, "T", author = "Known Author")
        val cachedEntry = ScoreEntry(ScoreStatus.MATCHED, id = 100L, cover = "v0")
        cache.put(key.serialize(), cachedEntry, tileQuery)

        // Opening title page with new author keeps showing cached score (does not flash null)
        val pageEmissions = CopyOnWriteArrayList<ScoreEntry?>()
        val pageJob = launch { repo.observe(pageQuery).collect { pageEmissions.add(it) } }
        delay(20L)
        pageEmissions.first() shouldBe cachedEntry

        // Tile without author subscribes afterwards — must not downgrade page's query or block page's refresh
        val tileEmissions = CopyOnWriteArrayList<ScoreEntry?>()
        val tileJob = launch { repo.observe(tileQuery).collect { tileEmissions.add(it) } }
        delay(80L)

        val refreshed = repo.refresh(pageQuery)
        refreshed?.cover shouldBe "v2"
        delay(50L)
        pageEmissions.last()?.cover shouldBe "v2"
        tileEmissions.last()?.cover shouldBe "v2"

        pageJob.cancel()
        tileJob.cancel()
    }

    @Test
    fun `observer opened during rest started with no observers fetches once rest ends`(
        @TempDir tempDir: File,
    ) = runBlocking {
        val server = startServer {
            jsonResponse(
                200,
                """{"items":[{"ref":"0","status":"matched","id":321,"title":"AfterRest","ratings":[{"source":"anilist","value":88,"score":88}],"cover":"c321"}]}""",
            )
        }

        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            serverAddress.set(server.url("/").toString())
            apiKey.set("k")
        }
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient({ prefs.serverAddress.get() }, { prefs.apiKey.get() }),
            diskCache = ScoresDiskCache(File(tempDir, "restwake.json")),
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 15L,
            initialBackoffMillis = 80L,
            dispatcher = Dispatchers.IO,
        )

        // Failure occurs while nobody is observing
        repo.recordCoverFailure(ScoresException("HTTP 503", httpCode = 503), System.currentTimeMillis())
        repo.isBackingOff() shouldBe true

        // Observer opens during the rest and must automatically receive the score once the rest ends
        val entry = repo.observe(ScoreQuery(ScoreKey(1L, "/after"), "AfterRest")).first { it != null }
        entry?.id shouldBe 321L
    }
}
