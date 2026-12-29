package eu.kanade.tachiyomi.data.scores

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Call
import okhttp3.EventListener
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class ScoresRepositoryRaceTest {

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

    @Test
    fun `switching scores off and back on during delayed batch does not leak inFlight and delivers score`(
        @TempDir tempDir: File,
    ) = runTest {
        val calls = AtomicInteger(0)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val server = startServer {
            val n = calls.incrementAndGet()
            if (n == 1) {
                firstStarted.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
                jsonResponse(
                    """{"items":[{"ref":"0","status":"matched","id":10,"title":"T","ratings":[{"source":"anilist","value":60,"score":60}],"cover":"c1"}]}""",
                )
            } else {
                jsonResponse(
                    """{"items":[{"ref":"0","status":"matched","id":20,"title":"T","ratings":[{"source":"anilist","value":90,"score":90}],"cover":"c2"}]}""",
                )
            }
        }

        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer(server.url("/").toString(), "k")
        }
        val cache = ScoresDiskCache(File(tempDir, "offon.json"), clock = { testScheduler.currentTime })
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
            repo.observe(ScoreQuery(ScoreKey(1L, "/t"), "T")).collect { emissions.add(it) }
        }
        testScheduler.advanceTimeBy(30L)
        testScheduler.runCurrent()
        firstStarted.await(5, TimeUnit.SECONDS) shouldBe true

        // Toggle scores off and back on while first batch is in flight (same config generation)
        prefs.enabled.set(false)
        testScheduler.runCurrent()
        prefs.enabled.set(true)
        testScheduler.advanceTimeBy(30L)
        testScheduler.runCurrent()
        releaseFirst.countDown()

        awaitCondition(testScheduler) { emissions.lastOrNull()?.id == 20L }
        job.cancel()
    }

    @Test
    fun `key change during delayed batch on multi-threaded executor never drops retry`(
        @TempDir tempDir: File,
    ) = runBlocking {
        withTimeout(15_000L) {
            val pool = Executors.newFixedThreadPool(4)
            val dispatcher = pool.asCoroutineDispatcher()
            var job: Job? = null
            try {
                val firstStarted = CountDownLatch(1)
                val releaseFirst = CountDownLatch(1)
                val server = startServer { req ->
                    if (req.headers[ScoresClient.HEADER_API_KEY] == "key1") {
                        firstStarted.countDown()
                        releaseFirst.await(5, TimeUnit.SECONDS)
                        jsonResponse(
                            """{"items":[{"ref":"0","status":"matched","id":11,"title":"T","ratings":[{"source":"anilist","value":60,"score":60}]}]}""",
                        )
                    } else {
                        jsonResponse(
                            """{"items":[{"ref":"0","status":"matched","id":22,"title":"T","ratings":[{"source":"anilist","value":90,"score":90}]}]}""",
                        )
                    }
                }

                val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
                    setServer(server.url("/").toString(), "key1")
                }
                val cache = ScoresDiskCache(File(tempDir, "mt.json"))
                val overrides = ScoreOverridesStore(prefs)
                val repo = ScoresRepository(
                    preferences = prefs,
                    client = ScoresClient(prefs),
                    diskCache = cache,
                    queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
                    overrides = overrides,
                    batchWindowMillis = 15L,
                    dispatcher = dispatcher,
                )

                val received22 = CountDownLatch(1)
                job = launch(dispatcher) {
                    repo.observe(ScoreQuery(ScoreKey(1L, "/mt"), "T")).collect { entry ->
                        if (entry?.id == 22L) received22.countDown()
                    }
                }
                firstStarted.await(5, TimeUnit.SECONDS) shouldBe true

                prefs.setServer(server.url("/").toString(), "key2")
                releaseFirst.countDown()
                received22.await(5, TimeUnit.SECONDS) shouldBe true
            } finally {
                job?.cancelAndJoin()
                dispatcher.close()
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `old server response returning after setServer before onServerChanged runs is not written to new server cache`(
        @TempDir tempDir: File,
    ) = runTest {
        val answersRead = AtomicInteger()
        val matchStarted = CountDownLatch(1)
        val releaseMatch = CountDownLatch(1)
        val serverA = startServer {
            matchStarted.countDown()
            releaseMatch.await(5, TimeUnit.SECONDS)
            jsonResponse(
                """{"items":[{"ref":"0","status":"matched","id":111,"title":"FromA","ratings":[{"source":"anilist","value":50,"score":50}]}]}""",
            )
        }

        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer(serverA.url("/").toString(), "keyA")
        }
        val cache = ScoresDiskCache(File(tempDir, "switch-race.json"), clock = { testScheduler.currentTime })
        val overrides = ScoreOverridesStore(prefs)
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient(
                preferences = prefs,
                clientFactory = {
                    ScoresClient.defaultClient().newBuilder()
                        .eventListener(
                            object : EventListener() {
                                override fun callEnd(call: Call) {
                                    answersRead.incrementAndGet()
                                }
                            },
                        )
                        .build()
                },
            ),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 20L,
            clock = { testScheduler.currentTime },
            dispatcher = dispatcher,
        )

        val key = ScoreKey(1L, "/race")
        val job = launch(dispatcher) {
            repo.observe(ScoreQuery(key, "FromA")).collect {}
        }
        testScheduler.advanceTimeBy(30L)
        testScheduler.runCurrent()
        matchStarted.await(5, TimeUnit.SECONDS) shouldBe true

        // Change server in preferences WITHOUT running onServerChanged yet, and move disk cache to B
        prefs.setServer("https://server-b.example.com", "keyB")
        cache.ensureServerAddress("https://server-b.example.com")
        releaseMatch.countDown()

        // Let the old server A response finish; it must NOT be stored into server B's cache
        awaitCondition(testScheduler) { answersRead.get() == 1 }
        testScheduler.runCurrent()
        cache.get(key.serialize()) shouldBe null
        job.cancel()
    }

    @Test
    fun `observeResolved reading cache under writeLock does not overwrite a concurrent refresh on screen`(
        @TempDir tempDir: File,
    ) = runTest {
        val server = startServer {
            jsonResponse(
                """{"id":50,"title":"T","ratings":[{"source":"anilist","value":95,"score":95}],"cover":"v2"}""",
            )
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer(server.url("/").toString(), "k")
        }
        val cache = ScoresDiskCache(File(tempDir, "obs-race.json"), clock = { testScheduler.currentTime })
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

        val key = ScoreKey(1L, "/r")
        val q = ScoreQuery(key, "T")
        cache.put(key.serialize(), ScoreEntry(ScoreStatus.MATCHED, id = 50L, cover = "v1"), q)

        val refreshJob = async(dispatcher) { repo.refresh(q) }
        val emissions = CopyOnWriteArrayList<ScoreEntry?>()
        val obsJob = launch(dispatcher) { repo.observe(q).collect { emissions.add(it) } }
        awaitCondition(testScheduler) { refreshJob.isCompleted && emissions.lastOrNull()?.cover == "v2" }
        emissions.lastOrNull()?.cover shouldBe "v2"
        obsJob.cancel()
    }
}
