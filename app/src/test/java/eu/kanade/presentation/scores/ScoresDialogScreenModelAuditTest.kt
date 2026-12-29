package eu.kanade.presentation.scores

import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreOverride
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoreSearchResult
import eu.kanade.tachiyomi.data.scores.ScoresClient
import eu.kanade.tachiyomi.data.scores.ScoresDiskCache
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.scores.ScoresRepository
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.manga.model.Manga
import java.io.File
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class ScoresDialogScreenModelAuditTest {

    private val servers = mutableListOf<MockWebServer>()

    @AfterEach
    fun tearDown() {
        servers.forEach { runCatching { it.close() } }
        servers.clear()
        Dispatchers.resetMain()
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
    fun `dialog reloads on server change and refuses to link search results from an older configuration`(
        @TempDir tempDir: File,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val serverA = startServer { req ->
            when (req.url.encodedPath) {
                "/search/manga" -> jsonResponse("""{"search":[{"id":101,"title":"Server A Result"}],"total":1}""")
                "/match" -> jsonResponse(
                    """{"items":[{"ref":"0","status":"matched","id":101,"title":"Server A","ratings":[{"source":"anilist","value":80,"score":80}]}]}""",
                )
                "/mangabaka/manga/101/" -> jsonResponse(
                    """{"id":101,"title":"Server A","ratings":[{"source":"anilist","value":80,"score":80}]}""",
                )
                else -> jsonResponse("{}", code = 404)
            }
        }
        val serverB = startServer { req ->
            when (req.url.encodedPath) {
                "/search/manga" -> jsonResponse("""{"search":[{"id":202,"title":"Server B Result"}],"total":1}""")
                "/match" -> jsonResponse(
                    """{"items":[{"ref":"0","status":"matched","id":202,"title":"Server B","ratings":[{"source":"anilist","value":92,"score":92}]}]}""",
                )
                "/mangabaka/manga/202/" -> jsonResponse(
                    """{"id":202,"title":"Server B","ratings":[{"source":"anilist","value":92,"score":92}]}""",
                )
                else -> jsonResponse("{}", code = 404)
            }
        }

        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer(serverA.url("/").toString(), "keyA")
        }
        val overrides = ScoreOverridesStore(prefs)
        val cache = ScoresDiskCache(File(tempDir, "dialog-config.json"), clock = { testScheduler.currentTime })
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient(prefs),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            clock = { testScheduler.currentTime },
            dispatcher = dispatcher,
        )
        val manga = Manga.create().copy(id = 1L, source = 10L, url = "/m/1", ogTitle = "Test")

        val model = ScoresDialogScreenModel(
            mangaId = manga.id,
            sourceId = manga.source,
            mangaUrl = manga.url,
            mangaTitle = manga.title,
            repository = repo,
            preferences = prefs,
            overridesStore = overrides,
            getManga = { manga },
            ioDispatcher = dispatcher,
        )
        awaitCondition(testScheduler) { model.state.value.detailState is ScoresDetailState.Matched }

        model.openSearch()
        awaitCondition(testScheduler) { model.state.value.searchState is ScoresSearchState.Results }
        val oldResult = (model.state.value.searchState as ScoresSearchState.Results).items.single()
        oldResult.id shouldBe 101L

        // Switch server while search results from serverA are on screen
        prefs.setServer(serverB.url("/").toString(), "keyB")
        testScheduler.runCurrent()

        // Linking the stale serverA result must be rejected
        model.linkEntry(oldResult)
        testScheduler.runCurrent()
        overrides.get(manga.source, manga.url) shouldBe null

        // Open dialog automatically reloads both search and detail from serverB
        awaitCondition(testScheduler) {
            (model.state.value.searchState as? ScoresSearchState.Results)?.items?.firstOrNull()?.id == 202L &&
                (model.state.value.detailState as? ScoresDetailState.Matched)?.entry?.id == 202L
        }
        val newResults = model.state.value.searchState.shouldBeInstanceOf<ScoresSearchState.Results>()
        newResults.items.map { it.id } shouldContainExactly listOf(202L)
        model.screenModelScope.cancel()
    }

    @Test
    fun `corrections run off UI thread serialize with last click winning and survive immediate dialog close`(
        @TempDir tempDir: File,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val server = startServer { req ->
            when (req.url.encodedPath) {
                "/mangabaka/manga/301/" -> jsonResponse(
                    """{"id":301,"title":"Linked","ratings":[{"source":"anilist","value":85,"score":85}]}""",
                )
                else -> jsonResponse("""{"items":[{"ref":"0","status":"none"}]}""")
            }
        }
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer(server.url("/").toString(), "k")
        }
        val overrides = ScoreOverridesStore(prefs)
        val cache = ScoresDiskCache(File(tempDir, "corrections.json"), clock = { testScheduler.currentTime })
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient(prefs),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            clock = { testScheduler.currentTime },
            dispatcher = dispatcher,
        )
        val manga = Manga.create().copy(id = 1L, source = 10L, url = "/m/1", ogTitle = "Test")

        val model = ScoresDialogScreenModel(
            mangaId = manga.id,
            sourceId = manga.source,
            mangaUrl = manga.url,
            mangaTitle = manga.title,
            repository = repo,
            preferences = prefs,
            overridesStore = overrides,
            getManga = { manga },
            ioDispatcher = dispatcher,
        )
        awaitCondition(testScheduler) { model.state.value.detailState is ScoresDetailState.NothingFound }

        // Rapid taps: link(301) then suppress() before repository dispatcher runs
        model.linkEntry(ScoreSearchResult(id = 301L, title = "Linked"))
        model.suppressScores()

        // UI state updates immediately without waiting for disk/repository dispatcher, and override not yet written on UI thread
        model.state.value.detailState shouldBe ScoresDetailState.Suppressed
        model.state.value.hasOverride shouldBe true
        overrides.get(manga.source, manga.url) shouldBe null

        // Advancing repository dispatcher executes link then suppress in order: last click (suppress) wins
        testScheduler.runCurrent()
        overrides.get(manga.source, manga.url) shouldBe ScoreOverride.Suppress
        model.state.value.detailState shouldBe ScoresDetailState.Suppressed

        // Tap link(301) and close the dialog (cancel screenModelScope) immediately before dispatcher runs
        model.linkEntry(ScoreSearchResult(id = 301L, title = "Linked"))
        model.screenModelScope.cancel()
        testScheduler.runCurrent()

        // Correction must still be persisted on the repository scope
        overrides.get(manga.source, manga.url) shouldBe ScoreOverride.Link(301L)
    }
}
