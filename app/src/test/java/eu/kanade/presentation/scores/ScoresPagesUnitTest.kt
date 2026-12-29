package eu.kanade.presentation.scores

import eu.kanade.tachiyomi.data.scores.CoverPicture
import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScoreOverride
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoreRating
import eu.kanade.tachiyomi.data.scores.ScoreSearchResult
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.data.scores.ScoreStatus
import eu.kanade.tachiyomi.data.scores.ScoreTheme
import eu.kanade.tachiyomi.data.scores.ScoresClient
import eu.kanade.tachiyomi.data.scores.ScoresDiskCache
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.scores.ScoresReply.Companion.entry
import eu.kanade.tachiyomi.data.scores.ScoresReply.Companion.match
import eu.kanade.tachiyomi.data.scores.ScoresRepository
import eu.kanade.tachiyomi.data.scores.ScoresTestBed
import eu.kanade.tachiyomi.data.scores.nameOf
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class ScoresPagesUnitTest {

    private fun response(code: Int, body: String = ""): MockResponse =
        MockResponse.Builder().code(code).body(body).build()

    private fun testManga(id: Long = 1L, source: Long = 10L, url: String = "/manga/test", title: String = "Test Title"): Manga =
        Manga.create().copy(
            id = id,
            source = source,
            url = url,
            ogTitle = title,
        )

    private fun createEnv(server: MockWebServer, dispatcher: kotlinx.coroutines.CoroutineDispatcher): Triple<ScoresPreferences, ScoreOverridesStore, ScoresRepository> {
        val store = InMemoryPreferenceStore()
        val prefs = ScoresPreferences(store)
        prefs.setServer(server.url("").toString(), "test-key")
        val overrides = ScoreOverridesStore(prefs)
        val cacheDir: File = Files.createTempDirectory("scores-pages-test").toFile()
        cacheDir.deleteOnExit()
        val diskCache = ScoresDiskCache(cacheDir)
        val client = ScoresClient(preferences = prefs)
        val resolver = ScoreQueryResolver(
            overrides = overrides,
            getTracks = { emptyList() },
            getMangaDexMetadata = { null },
        )
        val repo = ScoresRepository(
            preferences = prefs,
            client = client,
            diskCache = diskCache,
            queryResolver = resolver,
            overrides = overrides,
            dispatcher = dispatcher,
        )
        return Triple(prefs, overrides, repo)
    }

    @Test
    fun `refresh once per opening even when title page is off and cover place is on`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val (prefs, _, repo) = createEnv(server, dispatcher)
            prefs.showOnTitlePage.set(false)
            prefs.showInLibrary.set(true)

            val matchJson = """
                {"items":[{"ref":"0","status":"matched","id":42,"title":"Test Title","year":2022,"type":"manga","score":85.0,"ratings":[{"source":"myanimelist","value":8.5,"score":85}],"cover":"v1"}]}
            """.trimIndent()
            val detailJson = """
                {"id":42,"title":"Test Title","year":2022,"type":"manga","score":86.0,"ratings":[{"source":"myanimelist","value":8.6,"score":86}],"cover":"v2"}
            """.trimIndent()
            server.enqueue(response(200, matchJson))
            server.enqueue(response(200, detailJson))
            server.enqueue(response(200, detailJson))

            val controller = TitlePageScoresController(repo, prefs)
            val manga = testManga()

            controller.refreshOnceOnOpen(manga) shouldBe true
            // Second call (e.g. after rotation) does not refresh again
            controller.refreshOnceOnOpen(manga) shouldBe false
            server.requestCount shouldBe 2 // match + refresh

            // Pull-to-refresh calls refresh again
            controller.refreshOnPullToRefresh(manga) shouldBe true
            server.requestCount shouldBe 3
        } finally {
            server.close()
        }
    }

    @Test
    fun `cached scores are available for first frame without network request`(): Unit = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val (prefs, _, repo) = createEnv(server, Dispatchers.IO)
            val manga = testManga()
            val matchJson = """
                {"items":[{"ref":"0","status":"matched","id":42,"title":"Test Title","year":2022,"type":"manga","score":85.0,"ratings":[{"source":"myanimelist","value":8.5,"score":85}],"cover":"v1"}]}
            """.trimIndent()
            val detailJson = """
                {"id":42,"title":"Test Title","year":2022,"type":"manga","score":86.0,"ratings":[{"source":"myanimelist","value":8.6,"score":86}],"cover":"v2"}
            """.trimIndent()
            server.enqueue(response(200, matchJson))
            server.enqueue(response(200, detailJson))

            val controller = TitlePageScoresController(repo, prefs)
            controller.refreshOnceOnOpen(manga) shouldBe true
            val requestsAfterFetch = server.requestCount

            // Reading cached score for the initial state must not hit the network
            val cached = controller.cachedTitlePageScore(manga)
            cached?.id shouldBe 42L
            cached?.ratings?.firstOrNull()?.value shouldBe 8.6
            server.requestCount shouldBe requestsAfterFetch
        } finally {
            server.close()
        }
    }

    @Test
    fun `the title page begins with what is remembered now, not with what there was when it opened`() {
        val bed = ScoresTestBed(TestCoroutineScheduler(), Files.createTempDirectory("scores-page").toFile())
        val controller = TitlePageScoresController(bed.repository, bed.preferences)
        val manga = ScoresTestBed.manga(1L)
        bed.server.answer = { question -> match(question) { entry(1L, nameOf(it)) } }
        bed.track(manga, 111L, malId = 222L)
        val page = bed.open(manga)
        bed.advance(1_000L)
        page.close()
        controller.rememberedTitlePageScore(manga)?.title shouldBe "tracker:111+mal:222"

        bed.track(manga, null, malId = 222L)
        val cached = bed.scope.async { controller.cachedTitlePageScore(manga) }
        bed.scheduler.runCurrent()
        cached.getCompleted() shouldBe null
        controller.rememberedTitlePageScore(manga) shouldBe null
    }

    @Test
    fun `cachedTitlePageScore returns null when resolver throws`(): Unit = runBlocking {
        val store = InMemoryPreferenceStore()
        val prefs = ScoresPreferences(store)
        prefs.setServer("https://scores.example.com", "test-key")
        val overrides = ScoreOverridesStore(prefs)
        val cacheDir: File = Files.createTempDirectory("scores-throwing-resolver").toFile().apply { deleteOnExit() }
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient(preferences = prefs),
            diskCache = ScoresDiskCache(cacheDir),
            queryResolver = ScoreQueryResolver(
                overrides = overrides,
                getTracks = { throw IllegalStateException("tracks db error") },
                getMangaDexMetadata = { null },
            ),
            overrides = overrides,
            dispatcher = Dispatchers.IO,
        )
        val controller = TitlePageScoresController(repo, prefs)
        controller.cachedTitlePageScore(testManga()) shouldBe null
    }

    @Test
    fun `loadForDialog clears active observer slot when linked entry returns 404`(): Unit = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val (prefs, _, repo) = createEnv(server, Dispatchers.IO)
            val manga = testManga()
            repo.link(manga.source, manga.url, 777L)

            val initialJson = """
                {"items":[{"ref":"0","status":"matched","id":777,"title":"Linked","year":2022,"type":"manga","score":88.0,"ratings":[{"source":"myanimelist","value":8.8,"score":88}]}]}
            """.trimIndent()
            server.enqueue(response(200, initialJson))
            server.enqueue(response(404, """{"error":"not found"}"""))

            val observed = mutableListOf<ScoreEntry?>()
            val collectJob = launch {
                repo.observe(manga).collect { observed.add(it) }
            }
            withTimeout(5_000) {
                while (observed.lastOrNull()?.id != 777L) delay(10)
            }

            // Now dialog refreshes linked entry and gets 404 -> the observer hears that there is nothing any more
            repo.loadForDialog(manga) shouldBe ScoresRepository.DialogLookupResult.LinkedEntryNotFound
            withTimeout(5_000) {
                while (observed.lastOrNull()?.status != ScoreStatus.NONE) delay(10)
            }
            observed.last()?.id shouldBe null
            collectJob.cancel()
        } finally {
            server.close()
        }
    }

    @Test
    fun `dialog loads entry when main switch is off`(): Unit = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val server = MockWebServer()
        server.start()
        try {
            val (prefs, overrides, repo) = createEnv(server, Dispatchers.IO)
            prefs.enabled.set(false)
            val manga = testManga()

            server.enqueue(response(200, """{"items":[{"ref":"0","status":"matched","id":55,"title":"Off Switch Title","ratings":[{"source":"myanimelist","value":8.9,"score":89}]}]}"""))
            server.enqueue(response(200, """{"id":55,"title":"Off Switch Title","year":2024,"type":"manga","score":89.0,"ratings":[{"source":"myanimelist","value":8.9,"score":89}]}"""))

            val model = ScoresDialogScreenModel(
                mangaId = manga.id,
                sourceId = manga.source,
                mangaUrl = manga.url,
                mangaTitle = manga.title,
                repository = repo,
                preferences = prefs,
                overridesStore = overrides,
                getManga = { manga },
                ioDispatcher = Dispatchers.IO,
            )
            withTimeout(5_000) {
                while (model.state.value.detailState is ScoresDetailState.Loading) {
                    delay(10)
                }
            }
            val matched = model.state.value.detailState.shouldBeInstanceOf<ScoresDetailState.Matched>()
            matched.entry.id shouldBe 55L
        } finally {
            server.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `dialog reports distinct states for 500, wrong key, no match, and unknown linked entry`(): Unit = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val server = MockWebServer()
        server.start()
        try {
            val (prefs, overrides, repo) = createEnv(server, Dispatchers.IO)
            val manga = testManga()

            // 500 -> ServerUnreachable
            server.enqueue(response(500))
            val model = ScoresDialogScreenModel(
                mangaId = manga.id,
                sourceId = manga.source,
                mangaUrl = manga.url,
                mangaTitle = manga.title,
                repository = repo,
                preferences = prefs,
                overridesStore = overrides,
                getManga = { manga },
                ioDispatcher = Dispatchers.IO,
            )
            withTimeout(5_000) {
                while (model.state.value.detailState is ScoresDetailState.Loading) delay(10)
            }
            model.state.value.detailState shouldBe ScoresDetailState.ServerUnreachable

            // 403 -> WrongKey
            server.enqueue(response(403, """{"error":"forbidden"}"""))
            model.loadDetail()
            withTimeout(5_000) {
                while (model.state.value.detailState is ScoresDetailState.Loading) delay(10)
            }
            model.state.value.detailState shouldBe ScoresDetailState.WrongKey

            // status=none -> NothingFound
            server.enqueue(response(200, """{"items":[{"ref":"0","status":"none"}]}"""))
            model.loadDetail()
            withTimeout(5_000) {
                while (model.state.value.detailState is ScoresDetailState.Loading) delay(10)
            }
            model.state.value.detailState shouldBe ScoresDetailState.NothingFound

            // Linked entry returning 404 -> LinkedEntryNotFound
            server.enqueue(response(404, """{"error":"not found"}"""))
            model.linkEntry(ScoreSearchResult(id = 999L, title = "Removed"))
            withTimeout(5_000) {
                while (model.state.value.detailState is ScoresDetailState.Loading) delay(10)
            }
            model.state.value.detailState shouldBe ScoresDetailState.LinkedEntryNotFound
            model.state.value.hasOverride shouldBe true
        } finally {
            server.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `suppressing during load is not overwritten when load finishes`(): Unit = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val requestStarted = CountDownLatch(1)
        val allowResponse = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestStarted.countDown()
                allowResponse.await(5, TimeUnit.SECONDS)
                return response(
                    200,
                    """{"items":[{"ref":"0","status":"matched","id":100,"title":"Late","ratings":[{"source":"myanimelist","value":8.0,"score":80}]}]}""",
                )
            }
        }
        server.start()
        try {
            val (prefs, overrides, repo) = createEnv(server, Dispatchers.IO)
            val manga = testManga()
            val model = ScoresDialogScreenModel(
                mangaId = manga.id,
                sourceId = manga.source,
                mangaUrl = manga.url,
                mangaTitle = manga.title,
                repository = repo,
                preferences = prefs,
                overridesStore = overrides,
                getManga = { manga },
                ioDispatcher = Dispatchers.IO,
            )
            requestStarted.await(5, TimeUnit.SECONDS) shouldBe true
            model.suppressScores()
            allowResponse.countDown()
            withTimeout(5_000) {
                while (overrides.get(manga.source, manga.url) != ScoreOverride.Suppress) delay(10)
            }
            delay(150)

            model.state.value.detailState shouldBe ScoresDetailState.Suppressed
            overrides.get(manga.source, manga.url) shouldBe ScoreOverride.Suppress
        } finally {
            allowResponse.countDown()
            server.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `later search wins even when earlier search answers last`(): Unit = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val target = request.target
                return when {
                    target.contains("query=first") -> {
                        firstStarted.countDown()
                        releaseFirst.await(5, TimeUnit.SECONDS)
                        response(200, """{"search":[{"id":1,"title":"First Result"}],"total":1}""")
                    }
                    target.contains("query=second") -> {
                        response(200, """{"search":[{"id":2,"title":"Second Result"}],"total":1}""")
                    }
                    else -> response(200, """{"items":[{"ref":"0","status":"none"}]}""")
                }
            }
        }
        server.start()
        try {
            val (prefs, overrides, repo) = createEnv(server, Dispatchers.IO)
            val manga = testManga()
            val model = ScoresDialogScreenModel(
                mangaId = manga.id,
                sourceId = manga.source,
                mangaUrl = manga.url,
                mangaTitle = manga.title,
                repository = repo,
                preferences = prefs,
                overridesStore = overrides,
                getManga = { manga },
                ioDispatcher = Dispatchers.IO,
            )

            model.updateSearchQuery("first")
            model.submitSearch()
            firstStarted.await(5, TimeUnit.SECONDS) shouldBe true

            model.updateSearchQuery("second")
            model.submitSearch()
            withTimeout(5_000) {
                while (model.state.value.searchState !is ScoresSearchState.Results) delay(10)
            }
            releaseFirst.countDown()
            delay(150)

            val results = model.state.value.searchState.shouldBeInstanceOf<ScoresSearchState.Results>()
            results.items.map { it.title } shouldContainExactly listOf("Second Result")
        } finally {
            releaseFirst.countDown()
            server.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `dialog model link suppress and automatic actions update overrides and state`(): Unit = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val server = MockWebServer()
        server.start()
        try {
            val (prefs, overrides, repo) = createEnv(server, Dispatchers.IO)
            val manga = testManga()

            val detailJson = """
                {"id":100,"title":"Initial","year":2021,"type":"manga","score":80.0,"ratings":[{"source":"myanimelist","value":8.0,"score":80}],"cover":"c1"}
            """.trimIndent()
            val linkedJson = """
                {"id":200,"title":"Chosen Entry","year":2023,"type":"manhwa","score":91.0,"ratings":[{"source":"anilist","value":91.0,"score":91}],"cover":"c2"}
            """.trimIndent()
            // Initial load: match + refresh
            server.enqueue(response(200, """{"items":[{"ref":"0","status":"matched","id":100,"title":"Initial","ratings":[{"source":"myanimelist","value":8.0,"score":80}]}]}"""))
            server.enqueue(response(200, detailJson))
            // After link(200): refresh(200)
            server.enqueue(response(200, linkedJson))
            // After backToAutomatic(): match + refresh
            server.enqueue(response(200, """{"items":[{"ref":"0","status":"matched","id":100,"title":"Initial","ratings":[{"source":"myanimelist","value":8.0,"score":80}]}]}"""))
            server.enqueue(response(200, detailJson))

            val model = ScoresDialogScreenModel(
                mangaId = manga.id,
                sourceId = manga.source,
                mangaUrl = manga.url,
                mangaTitle = manga.title,
                repository = repo,
                preferences = prefs,
                overridesStore = overrides,
                getManga = { manga },
                ioDispatcher = Dispatchers.IO,
            )
            withTimeout(5_000) {
                while (model.state.value.detailState is ScoresDetailState.Loading) {
                    delay(10)
                }
            }
            model.state.value.detailState.shouldBeInstanceOf<ScoresDetailState.Matched>()
            model.state.value.hasOverride shouldBe false

            // Link another entry
            model.linkEntry(ScoreSearchResult(id = 200L, title = "Chosen Entry"))
            withTimeout(5_000) {
                while ((model.state.value.detailState as? ScoresDetailState.Matched)?.entry?.id != 200L) {
                    delay(10)
                }
            }
            overrides.get(manga.source, manga.url) shouldBe ScoreOverride.Link(200L)
            model.state.value.hasOverride shouldBe true
            (model.state.value.detailState as ScoresDetailState.Matched).entry.id shouldBe 200L

            // Suppress ("No scores for this title")
            model.suppressScores()
            withTimeout(5_000) {
                while (overrides.get(manga.source, manga.url) != ScoreOverride.Suppress) delay(10)
            }
            model.state.value.detailState shouldBe ScoresDetailState.Suppressed
            model.state.value.hasOverride shouldBe true

            // Back to automatic
            model.backToAutomatic()
            withTimeout(5_000) {
                while ((model.state.value.detailState as? ScoresDetailState.Matched)?.entry?.id != 100L) {
                    delay(10)
                }
            }
            overrides.get(manga.source, manga.url) shouldBe null
            model.state.value.hasOverride shouldBe false
            (model.state.value.detailState as ScoresDetailState.Matched).entry.id shouldBe 100L
        } finally {
            server.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `connection test returns expected states and http public warning is accurate`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val (_, _, repo) = createEnv(server, dispatcher)
            val baseUrl = server.url("").toString()

            // Not configured
            runScoresConnectionTest(repo, "", "key") shouldBe ScoresTestResult.NotConfigured
            runScoresConnectionTest(repo, baseUrl, "") shouldBe ScoresTestResult.NotConfigured

            // Success (even with spaces and trailing slash)
            server.enqueue(response(200, """{"valid":true}"""))
            runScoresConnectionTest(repo, "  $baseUrl/  ", "good-key") shouldBe ScoresTestResult.Success

            // Wrong key
            server.enqueue(response(403, """{"error":"forbidden"}"""))
            runScoresConnectionTest(repo, baseUrl, "bad-key") shouldBe ScoresTestResult.WrongKey

            // Unreachable (server 500)
            server.enqueue(response(500))
            runScoresConnectionTest(repo, baseUrl, "good-key") shouldBe ScoresTestResult.Unreachable
        } finally {
            server.close()
        }

        // HTTP public host warning
        isHttpPublicAddress("http://scores.example.com") shouldBe true
        isHttpPublicAddress("https://scores.example.com") shouldBe false
        isHttpPublicAddress("http://192.168.1.10:8080") shouldBe false
        isHttpPublicAddress("http://localhost:8080") shouldBe false
    }

    @Test
    fun `settings kept when main switch toggles off and on and site order is saved`() {
        val store = InMemoryPreferenceStore()
        val prefs = ScoresPreferences(store)
        prefs.setServer("https://scores.example.com", "secret")
        prefs.showOnTitlePage.set(false)
        prefs.showInLibrary.set(true)
        prefs.theme.set(ScoreTheme.BAR_LIGHT.id)
        prefs.coverPicture.set(CoverPicture.SOURCE.id)

        val customOrder = listOf(
            ScoreSite.ANILIST to true,
            ScoreSite.MYANIMELIST to true,
            ScoreSite.KITSU to false,
            ScoreSite.MANGAUPDATES to true,
            ScoreSite.ANIMEPLANET to true,
            ScoreSite.ANIMENEWSNETWORK to true,
        )
        prefs.setKnownSiteConfigs(customOrder)

        // Toggle main switch off and back on
        prefs.enabled.set(false)
        prefs.enabled.set(true)

        prefs.showOnTitlePage.get() shouldBe false
        prefs.showInLibrary.get() shouldBe true
        prefs.getTheme() shouldBe ScoreTheme.BAR_LIGHT
        prefs.getCoverPicture() shouldBe CoverPicture.SOURCE
        prefs.getKnownSiteConfigs() shouldContainExactly customOrder

        val entry = ScoreEntry(
            status = ScoreStatus.MATCHED,
            id = 1L,
            ratings = listOf(
                ScoreRating("myanimelist", 8.5, 85),
                ScoreRating("anilist", 88.0, 88),
                ScoreRating("kitsu", 82.0, 82),
            ),
        )
        orderedTitlePageRatings(entry, prefs.getEnabledSites()).map { it.first } shouldContainExactly listOf(
            ScoreSite.ANILIST,
            ScoreSite.MYANIMELIST,
        )
    }
}
