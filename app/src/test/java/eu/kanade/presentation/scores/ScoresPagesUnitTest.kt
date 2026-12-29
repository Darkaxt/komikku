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
import eu.kanade.tachiyomi.data.scores.ScoresRepository
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga
import java.io.File
import java.nio.file.Files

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
        prefs.serverAddress.set(server.url("").toString().trimEnd('/'))
        prefs.apiKey.set("test-key")
        val overrides = ScoreOverridesStore(prefs)
        val cacheDir: File = Files.createTempDirectory("scores-pages-test").toFile()
        cacheDir.deleteOnExit()
        val diskCache = ScoresDiskCache(cacheDir)
        val client = ScoresClient(
            addressProvider = { prefs.serverAddress.get() },
            apiKeyProvider = { prefs.apiKey.get() },
        )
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
            overrides.get(manga.source, manga.url) shouldBe ScoreOverride.Suppress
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
        prefs.serverAddress.set("https://scores.example.com")
        prefs.apiKey.set("secret")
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
