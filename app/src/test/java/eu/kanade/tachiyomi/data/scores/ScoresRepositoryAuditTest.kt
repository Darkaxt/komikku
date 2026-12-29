package eu.kanade.tachiyomi.data.scores

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class ScoresRepositoryAuditTest {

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

    private fun awaitCondition(
        scheduler: TestCoroutineScheduler,
        timeoutMs: Long = 5_000L,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            scheduler.runCurrent()
            if (condition()) return
            check(System.nanoTime() < deadline) { "Timed out waiting for condition" }
            Thread.yield()
        }
    }

    private fun testManga(
        id: Long = 1L,
        source: Long = 1L,
        url: String = "/m/1",
        title: String = "Shared Title",
        author: String? = "Author A",
    ): Manga = Manga.create().copy(
        id = id,
        source = source,
        url = url,
        ogTitle = title,
        ogAuthor = author,
    )

    @Test
    fun `overlapping observe refresh and dialog share one match and one refresh and late batch cannot overwrite refresh`(
        @TempDir tempDir: File,
    ) = runTest {
        val matchCalls = AtomicInteger(0)
        val refreshCalls = AtomicInteger(0)
        val firstMatchArrived = CountDownLatch(1)
        val releaseFirstMatch = CountDownLatch(1)
        val fallbackArrived = CountDownLatch(1)
        val releaseFallback = CountDownLatch(1)

        val server = startServer { req ->
            when (req.url.encodedPath) {
                "/match" -> {
                    val items = Json.parseToJsonElement(req.body?.utf8().orEmpty()).jsonObject["items"]!!.jsonArray
                    val titles = items.map { it.jsonObject["title"]?.jsonPrimitive?.content }
                    if (titles.contains("FallbackName")) {
                        fallbackArrived.countDown()
                        releaseFallback.await(5, TimeUnit.SECONDS)
                        jsonResponse(
                            """{"items":[{"ref":"0","status":"matched","id":200,"title":"FallbackName","ratings":[{"source":"anilist","value":70,"score":70}],"cover":"fb1"}]}""",
                        )
                    } else if (titles.contains("OrigB")) {
                        val reply = items.joinToString(",") { el ->
                            val ref = el.jsonObject["ref"]!!.jsonPrimitive.content
                            val title = el.jsonObject["title"]!!.jsonPrimitive.content
                            if (title == "OrigB") {
                                """{"ref":"$ref","status":"none"}"""
                            } else {
                                """{"ref":"$ref","status":"matched","id":100,"title":"OverlapA","ratings":[{"source":"anilist","value":80,"score":80}],"cover":"v1"}"""
                            }
                        }
                        jsonResponse("""{"items":[$reply]}""")
                    } else {
                        matchCalls.incrementAndGet()
                        firstMatchArrived.countDown()
                        releaseFirstMatch.await(5, TimeUnit.SECONDS)
                        jsonResponse(
                            """{"items":[{"ref":"0","status":"matched","id":50,"title":"Shared Title","ratings":[{"source":"anilist","value":80,"score":80}],"cover":"v1"}]}""",
                        )
                    }
                }
                "/mangabaka/manga/50/" -> {
                    refreshCalls.incrementAndGet()
                    jsonResponse(
                        """{"id":50,"title":"Shared Title","ratings":[{"source":"anilist","value":92,"score":92}],"cover":"v2"}""",
                    )
                }
                "/mangabaka/manga/100/" -> jsonResponse(
                    """{"id":100,"title":"OverlapA","ratings":[{"source":"anilist","value":95,"score":95}],"cover":"v2"}""",
                )
                else -> jsonResponse("{}", code = 404)
            }
        }

        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer(server.url("/").toString(), "k")
        }
        val cache = ScoresDiskCache(File(tempDir, "share.json"), clock = { testScheduler.currentTime })
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient(prefs),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 50L,
            clock = { testScheduler.currentTime },
            dispatcher = dispatcher,
        )

        val manga = testManga()
        val observed = CopyOnWriteArrayList<ScoreEntry?>()
        val obsJob = launch(dispatcher) { repo.observe(manga).collect { observed.add(it) } }
        testScheduler.runCurrent()

        val refreshDeferred = async(dispatcher) { repo.refresh(manga) }
        val dialogDeferred = async(dispatcher) { repo.loadForDialog(manga) }
        testScheduler.advanceTimeBy(60L)
        testScheduler.runCurrent()

        firstMatchArrived.await(5, TimeUnit.SECONDS) shouldBe true
        // Cancel automatic refresh caller -> dialog caller must still receive the shared result
        refreshDeferred.cancel()
        releaseFirstMatch.countDown()

        awaitCondition(testScheduler) { dialogDeferred.isCompleted }
        val dialogRes = dialogDeferred.await() as ScoresRepository.DialogLookupResult.Entry
        dialogRes.entry.cover shouldBe "v2"
        awaitCondition(testScheduler) { observed.lastOrNull()?.cover == "v2" }
        matchCalls.get() shouldBe 1
        refreshCalls.get() shouldBe 1
        obsJob.cancel()

        // Part 2: Batch starts for OverlapA + OrigB (which waits on fallback). Refresh finishes v2 before batch putAll.
        val qA = ScoreQuery(ScoreKey(1L, "/a"), "OverlapA")
        val qB = ScoreQuery(ScoreKey(1L, "/b"), "OrigB", fallbackTitle = "FallbackName")
        val emissionsA = CopyOnWriteArrayList<ScoreEntry?>()
        val jA = launch(dispatcher) { repo.observe(qA).collect { emissionsA.add(it) } }
        val jB = launch(dispatcher) { repo.observe(qB).collect {} }
        testScheduler.advanceTimeBy(60L)
        testScheduler.runCurrent()

        awaitCondition(testScheduler) { fallbackArrived.count == 0L }
        // While batch is awaiting fallback for OrigB, refresh for OverlapA completes and writes v2
        val refreshA = async(dispatcher) { repo.refresh(qA) }
        awaitCondition(testScheduler) { refreshA.isCompleted }
        refreshA.await()?.cover shouldBe "v2"

        // Now release the older batch's fallback -> its putAll must NOT overwrite v2 with v1
        releaseFallback.countDown()
        awaitCondition(testScheduler) { cache.get(qB.key.serialize()) != null }
        cache.get(qA.key.serialize())?.entry?.cover shouldBe "v2"
        emissionsA.lastOrNull()?.cover shouldBe "v2"

        jA.cancel()
        jB.cancel()
    }

    @Test
    fun `key or address switch during in-flight batch restarts same observer and ignores stale cover failure`(
        @TempDir tempDir: File,
    ) = runTest {
        val oldKeyStarted = CountDownLatch(1)
        val releaseOldKey = CountDownLatch(1)
        val serverA = startServer { req ->
            if (req.headers[ScoresClient.HEADER_API_KEY] == "key1") {
                oldKeyStarted.countDown()
                releaseOldKey.await(5, TimeUnit.SECONDS)
                jsonResponse(
                    """{"items":[{"ref":"0","status":"matched","id":11,"title":"T","ratings":[{"source":"anilist","value":60,"score":60}],"cover":"k1"}]}""",
                )
            } else {
                jsonResponse(
                    """{"items":[{"ref":"0","status":"matched","id":22,"title":"T","ratings":[{"source":"anilist","value":80,"score":80}],"cover":"k2"}]}""",
                )
            }
        }
        val serverB = startServer {
            jsonResponse(
                """{"items":[{"ref":"0","status":"matched","id":33,"title":"T","ratings":[{"source":"anilist","value":95,"score":95}],"cover":"b1"}]}""",
            )
        }

        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer(serverA.url("/").toString(), "key1")
        }
        val cache = ScoresDiskCache(File(tempDir, "switch.json"), clock = { testScheduler.currentTime })
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient(prefs),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 20L,
            clock = { testScheduler.currentTime },
            dispatcher = dispatcher,
        )

        val emissions = CopyOnWriteArrayList<ScoreEntry?>()
        val job = launch(dispatcher) {
            repo.observe(ScoreQuery(ScoreKey(1L, "/m"), "T")).collect { emissions.add(it) }
        }
        testScheduler.advanceTimeBy(30L)
        testScheduler.runCurrent()
        oldKeyStarted.await(5, TimeUnit.SECONDS) shouldBe true

        val configBeforeKeyChange = repo.configuration()
        // Change key while old batch is in-flight -> same observer must retry and receive id=22
        prefs.setServer(serverA.url("/").toString(), "key2")
        testScheduler.advanceTimeBy(30L)
        testScheduler.runCurrent()
        releaseOldKey.countDown()

        awaitCondition(testScheduler) { emissions.lastOrNull()?.id == 22L }
        emissions.any { it?.id == 11L } shouldBe false

        // Stale cover failure from old configuration must NOT trigger backoff on new configuration
        repo.recordCoverFailure(
            ScoresException("HTTP 503", httpCode = 503),
            testScheduler.currentTime,
            configBeforeKeyChange,
        )
        repo.isBackingOff() shouldBe false

        // Switch server address -> immediately drops serverA's entry (NONE) and fetches from serverB
        prefs.setServer(serverB.url("/").toString(), "keyB")
        testScheduler.runCurrent()
        emissions.any { it?.status == ScoreStatus.NONE } shouldBe true
        testScheduler.advanceTimeBy(30L)
        awaitCondition(testScheduler) { emissions.lastOrNull()?.id == 33L }
        job.cancel()
    }

    @Test
    fun `manual link sends id only in batch accepts merged id and shows NONE while keeping link when unknown`(
        @TempDir tempDir: File,
    ) = runTest {
        val sentBodies = CopyOnWriteArrayList<String>()
        var serverMode = "none"
        val server = startServer { req ->
            when (req.url.encodedPath) {
                "/match" -> {
                    val body = req.body?.utf8().orEmpty()
                    sentBodies.add(body)
                    when (serverMode) {
                        "none" -> jsonResponse("""{"items":[{"ref":"0","status":"none"}]}""")
                        else -> jsonResponse(
                            """{"items":[{"ref":"0","status":"matched","id":888,"title":"Merged","ratings":[{"source":"anilist","value":90,"score":90}],"cover":"m1"}]}""",
                        )
                    }
                }
                "/mangabaka/manga/777/" -> jsonResponse("""{"error":"not found"}""", code = 404)
                else -> jsonResponse("{}", code = 404)
            }
        }

        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer(server.url("/").toString(), "k")
        }
        val cache = ScoresDiskCache(File(tempDir, "manual.json"), clock = { testScheduler.currentTime })
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient(prefs),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 20L,
            clock = { testScheduler.currentTime },
            dispatcher = dispatcher,
        )

        val manga = testManga(title = "Orig Title", author = "Some Author")
        val queryWithFallback = ScoreQuery(
            key = ScoreKey(manga.source, manga.url),
            title = "Orig Title",
            fallbackTitle = "Renamed Title",
            author = "Some Author",
        )
        repo.link(manga.source, manga.url, 777L)

        val emissions = CopyOnWriteArrayList<ScoreEntry?>()
        val job = launch(dispatcher) { repo.observe(queryWithFallback).collect { emissions.add(it) } }
        testScheduler.advanceTimeBy(30L)
        awaitCondition(testScheduler) { sentBodies.isNotEmpty() && emissions.lastOrNull()?.status == ScoreStatus.NONE }

        // Only one /match sent (no fallback title), containing id only (no title, no author)
        sentBodies.size shouldBe 1
        val item = Json.parseToJsonElement(sentBodies.single()).jsonObject["items"]!!.jsonArray[0].jsonObject
        item["title"] shouldBe null
        item["author"] shouldBe null
        item["ids"]!!.jsonObject["mangabaka"]!!.jsonPrimitive.content shouldBe "777"
        overrides.get(manga.source, manga.url) shouldBe ScoreOverride.Link(777L)

        // Dialog direct lookup returns LinkedEntryNotFound and keeps the link
        repo.loadForDialog(manga) shouldBe ScoresRepository.DialogLookupResult.LinkedEntryNotFound
        overrides.get(manga.source, manga.url) shouldBe ScoreOverride.Link(777L)

        // When server follows a merge (777 -> 888), batch accepts merged id=888
        job.cancel()
        cache.clear()
        serverMode = "merged"
        val mergedEmissions = CopyOnWriteArrayList<ScoreEntry?>()
        val job2 = launch(dispatcher) { repo.observe(manga).collect { mergedEmissions.add(it) } }
        testScheduler.advanceTimeBy(30L)
        awaitCondition(testScheduler) { mergedEmissions.lastOrNull()?.id == 888L }
        job2.cancel()
    }

    @Test
    fun `observe drops incompatible cached entry on conflicting ids or removed manual link but keeps compatible expired entry offline`(
        @TempDir tempDir: File,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer("https://scores.example.com", "k")
        }
        val cache = ScoresDiskCache(File(tempDir, "compat.json"), clock = { testScheduler.currentTime })
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient(prefs),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 20L,
            clock = { testScheduler.currentTime },
            dispatcher = dispatcher,
        )

        // Enter backoff to simulate offline (no network requests sent)
        repo.recordCoverFailure(ScoresException("offline"), testScheduler.currentTime, repo.configuration())

        val key = ScoreKey(1L, "/same")
        val oldEntry = ScoreEntry(ScoreStatus.MATCHED, id = 100L, title = "Same Name", cover = "c1")
        cache.put(key.serialize(), oldEntry, ScoreQuery(key, "Same Name", ids = ScoreIds(anilist = 111L)))

        // Conflicting tracker ID (anilist 111 -> 222) while offline -> drops from slot (NONE) and disk
        val conflictingEmissions = CopyOnWriteArrayList<ScoreEntry?>()
        val j1 = launch(dispatcher) {
            repo.observe(ScoreQuery(key, "Same Name", ids = ScoreIds(anilist = 222L)))
                .collect { conflictingEmissions.add(it) }
        }
        testScheduler.runCurrent()
        conflictingEmissions.lastOrNull() shouldBe ScoreEntry(status = ScoreStatus.NONE)
        cache.get(key.serialize()) shouldBe null
        j1.cancel()

        // Restoring automatic over a cached manual link while offline -> drops from slot (NONE) and disk
        val manualEntry = ScoreEntry(ScoreStatus.MATCHED, id = 999L, title = "Manual")
        cache.put(key.serialize(), manualEntry, ScoreQuery(key, "Same Name", ids = ScoreIds(mangabaka = 999L)))
        val autoEmissions = CopyOnWriteArrayList<ScoreEntry?>()
        val j2 = launch(dispatcher) {
            repo.observe(ScoreQuery(key, "Same Name")).collect { autoEmissions.add(it) }
        }
        testScheduler.runCurrent()
        autoEmissions.lastOrNull() shouldBe ScoreEntry(status = ScoreStatus.NONE)
        cache.get(key.serialize()) shouldBe null
        j2.cancel()

        // Compatible expired entry with enrichment (author + matching id added) still shows offline
        cache.put(key.serialize(), oldEntry, ScoreQuery(key, "Same Name", author = "Author A"))
        testScheduler.advanceTimeBy(ScoresDiskCache.DEFAULT_TTL_MILLIS + 10L)
        val differentAuthorQuery = ScoreQuery(
            key,
            "Same Name",
            author = "Author A, Author B",
            ids = ScoreIds(anilist = 111L),
        )
        // Another author alone is compatible (keeps showing offline), while isSatisfiedBy is false (re-asks online)
        cache.isCompatibleWith(cache.get(key.serialize())!!, differentAuthorQuery) shouldBe true
        cache.isSatisfiedBy(cache.get(key.serialize())!!, differentAuthorQuery) shouldBe false
        val enrichedEmissions = CopyOnWriteArrayList<ScoreEntry?>()
        val j3 = launch(dispatcher) {
            repo.observe(differentAuthorQuery)
                .collect { enrichedEmissions.add(it) }
        }
        testScheduler.runCurrent()
        enrichedEmissions.lastOrNull() shouldBe oldEntry
        j3.cancel()
    }

    @Test
    fun `automatic refresh respects backoff disable stops in-flight work and late old success does not strand skipped observers`(
        @TempDir tempDir: File,
    ) = runTest {
        val requests = CopyOnWriteArrayList<String>()
        val matchStarted = CountDownLatch(1)
        val releaseMatch = CountDownLatch(1)
        val lateOldStarted = CountDownLatch(1)
        val releaseLateOld = CountDownLatch(1)

        val server = startServer { req ->
            requests.add(req.url.encodedPath)
            when (req.url.encodedPath) {
                "/-/isValid" -> jsonResponse("""{"valid":true}""")
                "/match" -> {
                    val body = req.body?.utf8().orEmpty()
                    when {
                        body.contains("DisableMe") -> {
                            matchStarted.countDown()
                            releaseMatch.await(5, TimeUnit.SECONDS)
                            jsonResponse(
                                """{"items":[{"ref":"0","status":"matched","id":500,"title":"DisableMe","ratings":[{"source":"anilist","value":80,"score":80}]}]}""",
                            )
                        }
                        body.contains("LateOld") -> {
                            lateOldStarted.countDown()
                            releaseLateOld.await(5, TimeUnit.SECONDS)
                            jsonResponse(
                                """{"items":[{"ref":"0","status":"matched","id":600,"title":"LateOld","ratings":[{"source":"anilist","value":80,"score":80}]}]}""",
                            )
                        }
                        else -> jsonResponse(
                            """{"items":[{"ref":"0","status":"matched","id":700,"title":"AfterRest","ratings":[{"source":"anilist","value":85,"score":85}]}]}""",
                        )
                    }
                }
                "/mangabaka/manga/500/" -> jsonResponse(
                    """{"id":500,"title":"DisableMe","ratings":[{"source":"anilist","value":80,"score":80}]}""",
                )
                "/mangabaka/manga/700/" -> jsonResponse(
                    """{"id":700,"title":"AfterRest","ratings":[{"source":"anilist","value":85,"score":85}]}""",
                )
                else -> jsonResponse("{}", code = 404)
            }
        }

        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer(server.url("/").toString(), "k")
        }
        val cache = ScoresDiskCache(File(tempDir, "auto.json"), clock = { testScheduler.currentTime })
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient(prefs),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 20L,
            initialBackoffMillis = 1_000L,
            clock = { testScheduler.currentTime },
            dispatcher = dispatcher,
        )

        // 1. Disable while automatic refresh /match is in flight -> no /refresh sent, nothing cached
        val disableManga = testManga(url = "/disable", title = "DisableMe")
        val refreshJob = async(dispatcher) { repo.refresh(disableManga) }
        testScheduler.runCurrent()
        matchStarted.await(5, TimeUnit.SECONDS) shouldBe true
        prefs.enabled.set(false)
        testScheduler.runCurrent()
        releaseMatch.countDown()
        awaitCondition(testScheduler) { refreshJob.isCompleted }
        refreshJob.await() shouldBe null
        requests.none { it == "/mangabaka/manga/500/" } shouldBe true
        cache.get(ScoreKey(1L, "/disable").serialize()) shouldBe null

        // Explicit dialog & testConnection still work while disabled
        repo.testConnection() shouldBe true
        val dialogWhileOff = repo.loadForDialog(testManga(url = "/off-dialog", title = "AfterRest"))
        (dialogWhileOff is ScoresRepository.DialogLookupResult.Entry) shouldBe true

        // Re-enable -> automatic work resumes cleanly
        prefs.enabled.set(true)
        testScheduler.runCurrent()

        // 2. Enter backoff -> automatic refresh makes no request, explicit actions still ask
        requests.clear()
        repo.recordCoverFailure(ScoresException("HTTP 503", httpCode = 503), testScheduler.currentTime, repo.configuration())
        repo.refresh(testManga(url = "/backed-off", title = "BackedOff")) shouldBe null
        requests.isEmpty() shouldBe true
        repo.testConnection() shouldBe true
        repo.onConnectivityRestored()

        // 3. Late success of an old request started before backoff must not cancel retry of skipped observer
        val oldJob = launch(dispatcher) {
            repo.observe(ScoreQuery(ScoreKey(1L, "/late-old"), "LateOld")).collect {}
        }
        testScheduler.advanceTimeBy(25L)
        testScheduler.runCurrent()
        lateOldStarted.await(5, TimeUnit.SECONDS) shouldBe true

        // Advance time and trigger backoff AFTER LateOld started
        testScheduler.advanceTimeBy(100L)
        repo.recordCoverFailure(ScoresException("HTTP 503", httpCode = 503), testScheduler.currentTime, repo.configuration())
        repo.isBackingOff() shouldBe true

        // Observer opens during backoff -> skipped, relying on wake timer
        val skippedEmissions = CopyOnWriteArrayList<ScoreEntry?>()
        val skippedJob = launch(dispatcher) {
            repo.observe(ScoreQuery(ScoreKey(1L, "/skipped"), "AfterRest")).collect { skippedEmissions.add(it) }
        }
        testScheduler.runCurrent()

        // Release old request started before backoff -> must NOT cancel backoff or strand skipped observer
        releaseLateOld.countDown()
        awaitCondition(testScheduler) { cache.get(ScoreKey(1L, "/late-old").serialize()) != null }
        repo.isBackingOff() shouldBe true

        // Advance past backoff -> wake timer fires and skipped observer receives its score
        testScheduler.advanceTimeBy(1_100L)
        testScheduler.runCurrent()
        awaitCondition(testScheduler) { skippedEmissions.lastOrNull()?.id == 700L }

        oldJob.cancel()
        skippedJob.cancel()
    }
}
