package eu.kanade.presentation.scores

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScoreRating
import eu.kanade.tachiyomi.data.scores.ScoreSearchResult
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.data.scores.ScoreStatus
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ScoresPagesRenderTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val outputDir = "build/outputs/roborazzi"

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
                Surface(modifier = Modifier.width(widthDp.dp)) {
                    content()
                }
            }
        }
    }

    private fun capture(name: String, content: @Composable () -> Unit) {
        composeRule.setContent(content)
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage(
            filePath = "$outputDir/$name.png",
            roborazziOptions = RoborazziOptions(taskType = RoborazziTaskType.Record),
        )
    }

    @Test
    fun renderTitlePageRows() {
        for (count in listOf(1, 3, 6)) {
            capture("row_${count}_phone_light") {
                RenderWrapper(dark = false, widthDp = 360) {
                    TitlePageScoresRow(
                        entry = sampleEntry(count),
                        enabledSites = ScoreSite.defaultOrder,
                        onClick = {},
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
            capture("row_${count}_phone_dark") {
                RenderWrapper(dark = true, widthDp = 360) {
                    TitlePageScoresRow(
                        entry = sampleEntry(count),
                        enabledSites = ScoreSite.defaultOrder,
                        onClick = {},
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
            capture("row_${count}_tablet_light") {
                RenderWrapper(dark = false, widthDp = 640) {
                    TitlePageScoresRow(
                        entry = sampleEntry(count),
                        enabledSites = ScoreSite.defaultOrder,
                        onClick = {},
                        centerAlign = true,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }

        capture("row_6_font15") {
            RenderWrapper(dark = false, fontScale = 1.5f, widthDp = 360) {
                TitlePageScoresRow(
                    entry = sampleEntry(6),
                    enabledSites = ScoreSite.defaultOrder,
                    onClick = {},
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        capture("row_6_rtl") {
            RenderWrapper(dark = false, rtl = true, widthDp = 360) {
                TitlePageScoresRow(
                    entry = sampleEntry(6),
                    enabledSites = ScoreSite.defaultOrder,
                    onClick = {},
                    modifier = Modifier.padding(12.dp),
                )
            }
        }
    }

    @Test
    fun renderDialogStates() {
        val cover = generatedCoverBitmap()
        val states = listOf(
            "dialog_loading" to ScoresDialogUiState(detailState = ScoresDetailState.Loading),
            "dialog_matched" to ScoresDialogUiState(detailState = ScoresDetailState.Matched(sampleEntry(6)), hasOverride = true),
            "dialog_unrated" to ScoresDialogUiState(
                detailState = ScoresDetailState.Unrated(
                    ScoreEntry(status = ScoreStatus.UNRATED, id = 2060L, title = "Unrated Title", year = 2025, type = "manga"),
                ),
            ),
            "dialog_suppressed" to ScoresDialogUiState(detailState = ScoresDetailState.Suppressed, hasOverride = true),
            "dialog_nothing_found" to ScoresDialogUiState(detailState = ScoresDetailState.NothingFound),
            "dialog_unreachable" to ScoresDialogUiState(detailState = ScoresDetailState.ServerUnreachable),
            "dialog_wrong_key" to ScoresDialogUiState(detailState = ScoresDetailState.WrongKey),
            "dialog_search_results" to ScoresDialogUiState(
                mode = ScoresDialogMode.SEARCH,
                searchQuery = "Sample Manga",
                searchState = ScoresSearchState.Results(
                    listOf(
                        ScoreSearchResult(id = 1L, title = "Sample Manga", year = 2021, type = "manga", score = 86.0),
                        ScoreSearchResult(id = 2L, title = "Sample Manga: Side Story", year = 2023, type = "manhwa", score = 79.0),
                    ),
                ),
            ),
            "dialog_search_empty" to ScoresDialogUiState(
                mode = ScoresDialogMode.SEARCH,
                searchQuery = "Unknown",
                searchState = ScoresSearchState.Empty,
            ),
            "dialog_search_wrong_key" to ScoresDialogUiState(
                mode = ScoresDialogMode.SEARCH,
                searchQuery = "Sample",
                searchState = ScoresSearchState.WrongKey,
            ),
        )

        for ((name, uiState) in states) {
            capture(name) {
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
        }
    }

    @Test
    fun renderSettingsStates() {
        val cover = generatedCoverBitmap()
        val sites = ScoreSite.defaultOrder.map { it to true }

        capture("settings_with_server_on") {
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
        }

        capture("settings_with_server_off") {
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
        }

        capture("settings_without_server") {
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
        }
    }
}
