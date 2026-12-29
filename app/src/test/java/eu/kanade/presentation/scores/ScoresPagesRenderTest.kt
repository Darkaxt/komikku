package eu.kanade.presentation.scores

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.navigator.Navigator
import com.github.takahirom.roborazzi.captureRoboImage
import eu.kanade.presentation.comments.FakeCommentsRepository
import eu.kanade.tachiyomi.data.comments.CommentsPreferences
import eu.kanade.tachiyomi.data.comments.CommentsRepository
import eu.kanade.tachiyomi.data.scores.CoverPicture
import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoreRating
import eu.kanade.tachiyomi.data.scores.ScoreSearchResult
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.data.scores.ScoreStatus
import eu.kanade.tachiyomi.data.scores.ScoresClient
import eu.kanade.tachiyomi.data.scores.ScoresDiskCache
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.scores.ScoresRepository
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Call
import okhttp3.EventListener
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addFactory
import uy.kohesive.injekt.api.get
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Draws title page rows, dialog states, and real SettingsScoresScreen states into build/score-pictures. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w1000dp-h3600dp-xhdpi")
class ScoresPagesRenderTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(ScoreTestSetup()).around(composeRule)

    private val outputDir = File("build/score-pictures")

    /** The settings page has the groups of the comments too. */
    @Before
    fun setUpComments() {
        val commentsPreferences = CommentsPreferences(InMemoryPreferenceStore())
        val commentsRepository = FakeCommentsRepository()
        Injekt.addFactory<CommentsPreferences> { commentsPreferences }
        Injekt.addFactory<CommentsRepository> { commentsRepository }
    }

    private val allSixRatings = listOf(
        ScoreRating("myanimelist", 8.7, 87, "https://myanimelist.net/manga/1"),
        ScoreRating("anilist", 86.0, 86, "https://anilist.co/manga/1"),
        ScoreRating("mangaupdates", 8.4, 84, "https://www.mangaupdates.com/series/1"),
        ScoreRating("kitsu", 83.0, 83, "https://kitsu.app/manga/1"),
        ScoreRating("animeplanet", 4.3, 86, "https://www.anime-planet.com/manga/sample"),
        ScoreRating("animenewsnetwork", 8.1, 81, "https://www.animenewsnetwork.com/encyclopedia/manga.php?id=1"),
    )

    private fun sampleEntry(count: Int): ScoreEntry = ScoreEntry(
        status = ScoreStatus.MATCHED,
        id = 2060L,
        title = "Sample Manga Title",
        year = 2021,
        type = "manhwa",
        score = 86.0,
        scoreAverage = 85.5,
        ratings = allSixRatings.take(count),
        cover = "v1",
    )

    private fun generatedCoverBitmap(): Bitmap {
        val bmp = Bitmap.createBitmap(240, 360, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(42, 58, 92))
        val paint = Paint().apply {
            color = Color.rgb(230, 190, 90)
            isAntiAlias = true
        }
        canvas.drawRect(16f, 290f, 224f, 344f, paint)
        return bmp
    }

    @Composable
    private fun RenderWrapper(
        dark: Boolean = false,
        fontScale: Float = 1f,
        rtl: Boolean = false,
        widthDp: Int = 380,
        heightDp: Int? = null,
        content: @Composable () -> Unit,
    ) {
        val density = LocalDensity.current
        CompositionLocalProvider(
            LocalDensity provides Density(density.density, fontScale = fontScale),
            LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
        ) {
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                val baseModifier = Modifier
                    .width(widthDp.dp)
                    .let { if (heightDp != null) it.height(heightDp.dp) else it }
                    .testTag("shot")
                Surface(modifier = baseModifier) {
                    content()
                }
            }
        }
    }

    private fun captureAll(shots: List<Pair<String, @Composable () -> Unit>>) {
        outputDir.mkdirs()
        var current by mutableStateOf<@Composable () -> Unit>({})
        composeRule.setContent { current() }
        for ((name, content) in shots) {
            current = content
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("shot").captureRoboImage(File(outputDir, "$name.png"))
        }
    }

    /** waitUntil alone does not run what waits for the main thread, such as the rest of a request. */
    private fun waitUntilIdleAnd(condition: () -> Boolean) = composeRule.waitUntil(5_000) {
        composeRule.waitForIdle()
        condition()
    }

    @Test
    fun backInSearchModeReturnsToDetail() {
        var mode by mutableStateOf(ScoresDialogMode.SEARCH)
        composeRule.setContent {
            RenderWrapper(widthDp = 380) {
                ScoresDialogContent(
                    state = ScoresDialogUiState(
                        mode = mode,
                        detailState = ScoresDetailState.Matched(sampleEntry(3)),
                        searchQuery = "Sample",
                        searchState = ScoresSearchState.Empty,
                    ),
                    coverModelProvider = { _, _, _ -> null },
                    onOpenUrl = {},
                    onTryAgain = {},
                    onChooseAnother = {},
                    onNoScores = {},
                    onBackToAutomatic = {},
                    onSearchQueryChange = {},
                    onSubmitSearch = {},
                    onSelectSearchResult = {},
                    onCloseSearch = { mode = ScoresDialogMode.DETAIL },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
        mode shouldBe ScoresDialogMode.DETAIL
    }

    @Test
    fun draggingSiteHandleChangesSavedOrder() {
        val env = ScoreTestEnvironment()
        val prefs = env.preferences
        var sites by mutableStateOf(prefs.getKnownSiteConfigs())

        composeRule.setContent {
            RenderWrapper(widthDp = 380) {
                ScoresSitesOrderSection(
                    sites = sites,
                    enabled = true,
                    onToggleSite = { _, _ -> },
                    onMoveSite = { fromIndex, toIndex ->
                        val mutable = sites.toMutableList()
                        val item = mutable.removeAt(fromIndex)
                        mutable.add(toIndex, item)
                        sites = mutable
                        prefs.setKnownSiteConfigs(mutable)
                    },
                )
            }
        }
        composeRule.waitForIdle()

        val firstHandle = composeRule.onNodeWithTag("site-drag-myanimelist", useUnmergedTree = true)
        firstHandle.performTouchInput {
            down(center)
            moveBy(Offset(0f, 180f), delayMillis = 200)
            up()
        }
        composeRule.waitForIdle()

        val savedOrder = prefs.getKnownSiteConfigs().map { it.first }
        savedOrder.first() shouldBe ScoreSite.ANILIST
        savedOrder.take(2) shouldContainExactly listOf(ScoreSite.ANILIST, ScoreSite.MYANIMELIST)
    }

    @Test
    fun switchingServerClearsKeyAndNotationOnlyKeepsIt() {
        val env = ScoreTestEnvironment()
        val prefs = env.preferences
        prefs.setServer("https://first.example.org", "first-key")
        prefs.server()?.address shouldBe "https://first.example.org"
        prefs.server()?.apiKey shouldBe "first-key"

        // Notation-only change (spaces + trailing slash) keeps the key
        applyServerAddressChange(prefs, "  https://first.example.org/  ") shouldBe true
        prefs.server()?.address shouldBe "https://first.example.org"
        prefs.server()?.apiKey shouldBe "first-key"

        // Switching to a different server clears the key so it is never sent to the new host
        applyServerAddressChange(prefs, "https://second.example.org") shouldBe true
        prefs.serverAddress.get() shouldBe "https://second.example.org"
        prefs.apiKey.get() shouldBe ""
        prefs.server() shouldBe null

        // Entering the new key completes the pair
        prefs.setServer("https://second.example.org", "second-key")
        prefs.server()?.address shouldBe "https://second.example.org"
        prefs.server()?.apiKey shouldBe "second-key"

        // Clearing the address clears the key too
        applyServerAddressChange(prefs, "   ") shouldBe true
        prefs.serverAddress.get() shouldBe ""
        prefs.apiKey.get() shouldBe ""
        prefs.server() shouldBe null
    }

    @Test
    fun switchingServerInRealSettingsCancelsInFlightTestAndBlocksRequestsToNewServerUntilKeyIsSet() {
        val testStarted = CountDownLatch(1)
        val releaseTest = CountDownLatch(1)
        val serverA = MockWebServer()
        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.target.contains("isValid")) {
                    testStarted.countDown()
                    releaseTest.await(5, TimeUnit.SECONDS)
                    return MockResponse.Builder().code(200).body("""{"valid":true}""").build()
                }
                return MockResponse.Builder().code(200).body("{}").build()
            }
        }
        val serverB = MockWebServer()
        serverB.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().code(200).body("{}").build()
        }
        val answersRead = AtomicInteger()
        serverA.start()
        serverB.start()
        try {
            val urlA = serverA.url("").toString().trimEnd('/')
            val urlB = serverB.url("").toString().trimEnd('/')
            val env = ScoreTestEnvironment()
            val prefs = env.preferences
            prefs.setServer(urlA, "key-a")
            prefs.enabled.set(true)

            val overrides = ScoreOverridesStore(prefs)
            val cacheDir = Files.createTempDirectory("scores-switch-test").toFile().apply { deleteOnExit() }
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
                diskCache = ScoresDiskCache(cacheDir),
                queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
                overrides = overrides,
                // An answer that was read has then also reached the screen when the main thread is idle
                dispatcher = Dispatchers.Main.immediate,
            )
            // Not addSingleton, which keeps the instance of an earlier test in the same JVM
            Injekt.addFactory<ScoresPreferences> { prefs }
            Injekt.addFactory<ScoresRepository> { repo }

            composeRule.setContent {
                RenderWrapper(widthDp = 380, heightDp = 3000) {
                    Box {
                        Navigator(SettingsScoresScreen)
                    }
                }
            }
            composeRule.waitForIdle()
            // Sample cover for A was requested
            env.askedCovers.any { it.toString().startsWith(urlA) } shouldBe true
            env.askedCovers.clear()

            // Start "Test connection" against A (delayed)
            composeRule.onNodeWithText("Test connection").performClick()
            waitUntilIdleAnd { testStarted.count == 0L }
            composeRule.onAllNodesWithText("Testing connection\u2026").fetchSemanticsNodes().size shouldBe 1

            // Switch address to B in the dialog while A's test is still in flight
            composeRule.onNodeWithText("Server address").performClick()
            composeRule.onNode(hasSetTextAction()).performTextReplacement(urlB)
            composeRule.onNodeWithText("OK").performClick()
            composeRule.waitForIdle()
            composeRule.onAllNodesWithText("OK").fetchSemanticsNodes().isEmpty() shouldBe true
            composeRule.onAllNodesWithText("Testing connection\u2026").fetchSemanticsNodes().isEmpty() shouldBe true

            // Release A's delayed test response and wait until the app has read it
            releaseTest.countDown()
            waitUntilIdleAnd { answersRead.get() == 1 }
            composeRule.waitForIdle()

            // Delayed success from A must NOT appear, B must receive zero requests, and key row must say "Not set"
            composeRule.onAllNodesWithText("Connected to the scores server.").fetchSemanticsNodes().isEmpty() shouldBe true
            serverB.requestCount shouldBe 0
            env.askedCovers.none { it.toString().startsWith(urlB) } shouldBe true
            composeRule.onAllNodesWithText("Not set").fetchSemanticsNodes().isNotEmpty() shouldBe true

            // Entering B's key completes the pair and loads B's sample
            prefs.setServer(urlB, "key-b")
            composeRule.waitForIdle()
            prefs.server()?.address shouldBe urlB
            prefs.server()?.apiKey shouldBe "key-b"
            env.askedCovers.any { it.toString().startsWith(urlB) } shouldBe true
        } finally {
            releaseTest.countDown()
            serverA.close()
            serverB.close()
        }
    }

    /** The real settings with a repository whose work is done when the main thread is idle. */
    private fun showSettings(prefs: ScoresPreferences) {
        val overrides = ScoreOverridesStore(prefs)
        val cacheDir = Files.createTempDirectory("scores-settings-test").toFile().apply { deleteOnExit() }
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient(preferences = prefs),
            diskCache = ScoresDiskCache(File(cacheDir, "scores.json")),
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            dispatcher = Dispatchers.Main.immediate,
        )
        Injekt.addFactory<ScoresPreferences> { prefs }
        Injekt.addFactory<ScoresRepository> { repo }
        composeRule.setContent {
            RenderWrapper(widthDp = 380, heightDp = 3000) {
                Box {
                    Navigator(SettingsScoresScreen)
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun shows(text: String) = composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun aCorrectedKeyLoadsTheSampleCoverAgain() {
        val env = ScoreTestEnvironment()
        env.preferences.setServer("https://scores.example.org", "wrong-key")
        env.ratedAnswer = RatedAnswer.FAILS
        showSettings(env.preferences)
        shows(SAMPLE_FAILED) shouldBe true
        val asked = env.askedCovers.size

        env.ratedAnswer = RatedAnswer.LOADS
        composeRule.onNodeWithText("API key").performClick()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("right-key")
        composeRule.onNodeWithText("OK").performClick()
        composeRule.waitForIdle()
        env.preferences.server()?.apiKey shouldBe "right-key"
        shows(SAMPLE_FAILED) shouldBe false
        (env.askedCovers.size > asked) shouldBe true
        env.askedCovers.distinct().size shouldBe 1
    }

    @Test
    fun theKeyEditorClosesWhenASyncReplacesItsServer() {
        val prefs = ScoreTestEnvironment().preferences
        prefs.setServer("https://first.example.org", "first-key")
        showSettings(prefs)
        composeRule.onNodeWithText("API key").performClick()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("draft-for-first")

        // A sync or a restored backup writes the values one by one
        composeRule.runOnIdle {
            prefs.serverAddress.set("https://second.example.org")
            prefs.apiKey.set("second-key")
            prefs.confirmedServer.set("https://second.example.org\nsecond-key")
        }
        composeRule.waitForIdle()
        if (shows("OK")) composeRule.onNodeWithText("OK").performClick()
        composeRule.waitForIdle()
        shows("OK") shouldBe false
        prefs.server()?.address shouldBe "https://second.example.org"
        prefs.server()?.apiKey shouldBe "second-key"
    }

    @Test
    fun anAddressEditNeverPairsItWithTheKeyOfAnotherServer() {
        val prefs = ScoreTestEnvironment().preferences
        prefs.setServer("https://first.example.org", "first-key")
        // A sync has just written its key, and not yet its address
        prefs.apiKey.set("second-key")
        applyServerAddressChange(prefs, "https://first.example.org/") shouldBe true
        prefs.server() shouldBe null
        prefs.apiKey.get() shouldBe ""
    }

    @Test
    fun dialogAndSearchHandleDuplicateIdsAndNonFiniteScoresThroughRealClient() {
        val server = MockWebServer()
        server.start()
        val searchResults = try {
            val baseUrl = server.url("").toString().trimEnd('/')
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .body(
                        """
                        {
                          "search": [
                            {"id": 42, "title": "First Copy", "year": 2021, "type": "manga", "score": "NaN"},
                            {"id": 42, "title": "Duplicate Copy", "year": 2021, "type": "manga", "score": 85.0},
                            {"id": 43, "title": "Second Entry", "year": 2022, "type": "manhwa", "score": 90.2}
                          ],
                          "total": 3
                        }
                        """.trimIndent(),
                    )
                    .build(),
            )
            val client = ScoresClient(addressProvider = { baseUrl }, apiKeyProvider = { "k" })
            runBlocking { client.search("test") }
        } finally {
            server.close()
        }

        // Render both search list (from real client) and detail view with non-finite score without throwing
        var mode by mutableStateOf(ScoresDialogMode.SEARCH)
        composeRule.setContent {
            RenderWrapper(widthDp = 380) {
                ScoresDialogContent(
                    state = ScoresDialogUiState(
                        mode = mode,
                        detailState = ScoresDetailState.Matched(
                            ScoreEntry(
                                status = ScoreStatus.MATCHED,
                                id = 42L,
                                title = "Non-finite score",
                                score = Double.NaN,
                                ratings = allSixRatings.take(1),
                            ),
                        ),
                        searchQuery = "test",
                        searchState = ScoresSearchState.Results(searchResults),
                    ),
                    coverModelProvider = { _, _, _ -> null },
                    onOpenUrl = {},
                    onTryAgain = {},
                    onChooseAnother = {},
                    onNoScores = {},
                    onBackToAutomatic = {},
                    onSearchQueryChange = {},
                    onSubmitSearch = {},
                    onSelectSearchResult = {},
                    onCloseSearch = {},
                )
            }
        }
        composeRule.waitForIdle()
        mode = ScoresDialogMode.DETAIL
        composeRule.waitForIdle()
    }

    @Test
    fun renderTitlePageRows() {
        val shots = buildList<Pair<String, @Composable () -> Unit>> {
            for (count in listOf(1, 3, 6)) {
                add(
                    "pages-row-$count-phone-light" to {
                        RenderWrapper(dark = false, widthDp = 360) {
                            TitlePageScoresRow(
                                entry = sampleEntry(count),
                                enabledSites = ScoreSite.defaultOrder,
                                onClick = {},
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    },
                )
                add(
                    "pages-row-$count-phone-dark" to {
                        RenderWrapper(dark = true, widthDp = 360) {
                            TitlePageScoresRow(
                                entry = sampleEntry(count),
                                enabledSites = ScoreSite.defaultOrder,
                                onClick = {},
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    },
                )
                add(
                    "pages-row-$count-tablet-light" to {
                        RenderWrapper(dark = false, widthDp = 640) {
                            TitlePageScoresRow(
                                entry = sampleEntry(count),
                                enabledSites = ScoreSite.defaultOrder,
                                onClick = {},
                                centerAlign = true,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    },
                )
            }
            add(
                "pages-row-6-font15" to {
                    RenderWrapper(dark = false, fontScale = 1.5f, widthDp = 360) {
                        TitlePageScoresRow(
                            entry = sampleEntry(6),
                            enabledSites = ScoreSite.defaultOrder,
                            onClick = {},
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                },
            )
            add(
                "pages-row-6-rtl" to {
                    RenderWrapper(dark = false, rtl = true, widthDp = 360) {
                        TitlePageScoresRow(
                            entry = sampleEntry(6),
                            enabledSites = ScoreSite.defaultOrder,
                            onClick = {},
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                },
            )
        }
        captureAll(shots)
    }

    @Test
    fun renderDialogStates() {
        val cover = generatedCoverBitmap()
        val states = listOf(
            "pages-dialog-loading" to ScoresDialogUiState(detailState = ScoresDetailState.Loading),
            "pages-dialog-matched" to ScoresDialogUiState(detailState = ScoresDetailState.Matched(sampleEntry(6)), hasOverride = true),
            "pages-dialog-unrated" to ScoresDialogUiState(
                detailState = ScoresDetailState.Unrated(
                    ScoreEntry(status = ScoreStatus.UNRATED, id = 2060L, title = "Unrated Title", year = 2025, type = "manga"),
                ),
            ),
            "pages-dialog-suppressed" to ScoresDialogUiState(detailState = ScoresDetailState.Suppressed, hasOverride = true),
            "pages-dialog-nothing-found" to ScoresDialogUiState(detailState = ScoresDetailState.NothingFound),
            "pages-dialog-linked-not-found" to ScoresDialogUiState(detailState = ScoresDetailState.LinkedEntryNotFound, hasOverride = true),
            "pages-dialog-unreachable" to ScoresDialogUiState(detailState = ScoresDetailState.ServerUnreachable),
            "pages-dialog-wrong-key" to ScoresDialogUiState(detailState = ScoresDetailState.WrongKey),
            "pages-dialog-search-results" to ScoresDialogUiState(
                mode = ScoresDialogMode.SEARCH,
                searchQuery = "Sample Manga",
                searchState = ScoresSearchState.Results(
                    listOf(
                        ScoreSearchResult(id = 1L, title = "Sample Manga", year = 2021, type = "manga", score = 86.0),
                        ScoreSearchResult(id = 2L, title = "Sample Manga: Side Story", year = 2023, type = "manhwa", score = 79.0),
                    ),
                ),
            ),
            "pages-dialog-search-empty" to ScoresDialogUiState(
                mode = ScoresDialogMode.SEARCH,
                searchQuery = "Unknown",
                searchState = ScoresSearchState.Empty,
            ),
            "pages-dialog-search-wrong-key" to ScoresDialogUiState(
                mode = ScoresDialogMode.SEARCH,
                searchQuery = "Sample",
                searchState = ScoresSearchState.WrongKey,
            ),
        )

        captureAll(
            states.map { (name, uiState) ->
                name to {
                    RenderWrapper(dark = false, widthDp = 380) {
                        ScoresDialogContent(
                            state = uiState,
                            coverModelProvider = { _, _, _ -> cover },
                            onOpenUrl = {},
                            onTryAgain = {},
                            onChooseAnother = {},
                            onNoScores = {},
                            onBackToAutomatic = {},
                            onSearchQueryChange = {},
                            onSubmitSearch = {},
                            onSelectSearchResult = {},
                            onCloseSearch = {},
                        )
                    }
                }
            },
        )
    }

    @Test
    fun renderRealSettingsScreenStates() {
        val env = ScoreTestEnvironment()
        val prefs = env.preferences
        val overrides = ScoreOverridesStore(prefs)
        val cacheDir = Files.createTempDirectory("scores-settings-render").toFile().apply { deleteOnExit() }
        val repo = ScoresRepository(
            preferences = prefs,
            client = ScoresClient(preferences = prefs),
            diskCache = ScoresDiskCache(cacheDir),
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
        )
        Injekt.addFactory<ScoresPreferences> { prefs }
        Injekt.addFactory<ScoresRepository> { repo }

        outputDir.mkdirs()
        var dark by mutableStateOf(false)
        var fontScale by mutableStateOf(1f)
        var widthDp by mutableStateOf(380)
        var heightDp by mutableStateOf(3000)
        var active by mutableStateOf(true)

        composeRule.setContent {
            if (active) {
                RenderWrapper(dark = dark, fontScale = fontScale, widthDp = widthDp, heightDp = heightDp) {
                    Box {
                        Navigator(SettingsScoresScreen)
                    }
                }
            }
        }

        fun shoot(name: String, configure: () -> Unit) {
            configure()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("shot").captureRoboImage(File(outputDir, "$name.png"))
        }

        shoot("pages-settings-server-on") {
            dark = false
            fontScale = 1f
            widthDp = 380
            heightDp = 3000
            prefs.setServer("https://scores.example.org", "key")
            prefs.enabled.set(true)
            prefs.coverPicture.set(CoverPicture.MANGABAKA.id)
        }

        shoot("pages-settings-address-no-key") {
            dark = false
            fontScale = 1f
            widthDp = 380
            heightDp = 3000
            prefs.setServer("https://scores.example.org", "")
            prefs.enabled.set(true)
            prefs.coverPicture.set(CoverPicture.MANGABAKA.id)
        }

        shoot("pages-settings-server-off") {
            dark = false
            fontScale = 1f
            widthDp = 380
            heightDp = 3000
            prefs.setServer("https://scores.example.org", "key")
            prefs.enabled.set(false)
            prefs.coverPicture.set(CoverPicture.MANGABAKA.id)
        }

        shoot("pages-settings-no-server") {
            dark = false
            fontScale = 1f
            widthDp = 380
            heightDp = 3000
            prefs.setServer("", "")
            prefs.enabled.set(true)
            prefs.coverPicture.set(CoverPicture.MANGABAKA.id)
        }

        shoot("pages-settings-http-warning") {
            dark = false
            fontScale = 1f
            widthDp = 380
            heightDp = 3000
            prefs.setServer("http://scores.example.org", "key")
            prefs.enabled.set(true)
            prefs.coverPicture.set(CoverPicture.MANGABAKA.id)
        }

        shoot("pages-settings-source-picture") {
            dark = false
            fontScale = 1f
            widthDp = 380
            heightDp = 3050
            prefs.setServer("https://scores.example.org", "key")
            prefs.enabled.set(true)
            prefs.coverPicture.set(CoverPicture.SOURCE.id)
        }

        shoot("pages-settings-font15") {
            dark = false
            fontScale = 1.5f
            widthDp = 360
            heightDp = 3500
            prefs.setServer("https://scores.example.org", "key")
            prefs.enabled.set(true)
            prefs.coverPicture.set(CoverPicture.MANGABAKA.id)
        }

        shoot("pages-settings-dark") {
            dark = true
            fontScale = 1f
            widthDp = 380
            heightDp = 3000
            prefs.setServer("https://scores.example.org", "key")
            prefs.enabled.set(true)
            prefs.coverPicture.set(CoverPicture.MANGABAKA.id)
        }

        shoot("pages-settings-comments-only") {
            dark = false
            prefs.enabled.set(false)
        }
        shows("Show comments") shouldBe true
        shows("Toons") shouldBe true
        shows("Translate comments") shouldBe true

        shoot("pages-settings-comments-off") {
            Injekt.get<CommentsPreferences>().enabled.set(false)
        }
        shows("Show comments") shouldBe true
        shows("Toons") shouldBe false
        shows("Translate comments") shouldBe false
    }

    private companion object {
        const val SAMPLE_FAILED = "Could not load the sample cover."
    }
}
