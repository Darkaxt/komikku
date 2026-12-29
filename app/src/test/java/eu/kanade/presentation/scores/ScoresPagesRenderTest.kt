package eu.kanade.presentation.scores

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScoreRating
import eu.kanade.tachiyomi.data.scores.ScoreSearchResult
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.data.scores.ScoreStatus
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Draws title page rows, dialog states, and settings states into build/score-pictures. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w1000dp-h1400dp-xhdpi")
class ScoresPagesRenderTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(ScoreTestSetup()).around(composeRule)

    private val outputDir = File("build/score-pictures")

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
        content: @Composable () -> Unit,
    ) {
        val density = LocalDensity.current
        CompositionLocalProvider(
            LocalDensity provides Density(density.density, fontScale = fontScale),
            LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
        ) {
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                Surface(modifier = Modifier.width(widthDp.dp).testTag("shot")) {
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
                            coverModelProvider = { _, _ -> cover },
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
    fun renderSettingsStates() {
        val cover = generatedCoverBitmap()
        val sites = ScoreSite.defaultOrder.map { it to true }

        captureAll(
            listOf(
                "pages-settings-with-server-on" to {
                    RenderWrapper(dark = false, widthDp = 380) {
                        Column(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
                            Text("Scores (Server configured, ON)", style = MaterialTheme.typography.titleMedium)
                            ScoresSampleCoverSection(sampleCoverModel = cover, enabled = true)
                            ScoresSitesOrderSection(
                                sites = sites,
                                enabled = true,
                                onToggleSite = { _, _ -> },
                                onMoveSite = { _, _ -> },
                            )
                        }
                    }
                },
                "pages-settings-with-server-off" to {
                    RenderWrapper(dark = false, widthDp = 380) {
                        Column(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
                            Text("Scores (Server configured, OFF)", style = MaterialTheme.typography.titleMedium)
                            ScoresSampleCoverSection(sampleCoverModel = cover, enabled = false)
                            ScoresSitesOrderSection(
                                sites = sites,
                                enabled = false,
                                onToggleSite = { _, _ -> },
                                onMoveSite = { _, _ -> },
                            )
                        }
                    }
                },
                "pages-settings-without-server" to {
                    RenderWrapper(dark = false, widthDp = 380) {
                        Column(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
                            Text("Scores (No server)", style = MaterialTheme.typography.titleMedium)
                            ScoresSampleCoverSection(sampleCoverModel = null, enabled = true)
                            ScoresSitesOrderSection(
                                sites = sites,
                                enabled = true,
                                onToggleSite = { _, _ -> },
                                onMoveSite = { _, _ -> },
                            )
                        }
                    }
                },
            ),
        )
    }
}
