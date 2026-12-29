package eu.kanade.presentation.scores

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.browse.RelatedMangasContent
import eu.kanade.presentation.browse.components.BrowseSourceComfortableGridItem
import eu.kanade.presentation.browse.components.BrowseSourceCompactGridItem
import eu.kanade.presentation.browse.components.BrowseSourceListItem
import eu.kanade.presentation.browse.components.GlobalSearchCardRow
import eu.kanade.presentation.library.components.LibraryComfortableGrid
import eu.kanade.presentation.library.components.LibraryCompactGrid
import eu.kanade.presentation.library.components.LibraryList
import eu.kanade.presentation.manga.components.RelatedMangaCardRow
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import eu.kanade.tachiyomi.data.scores.ScorePlacement
import eu.kanade.tachiyomi.ui.library.LibraryItem
import eu.kanade.tachiyomi.ui.manga.RelatedManga
import exh.metadata.metadata.RankedSearchMetadata
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.Manga
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File

/** Draws the real lists and grids. The pictures are in build/score-pictures. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w1000dp-h1400dp-xhdpi")
class ScorePicturesTest {

    private val rule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(ScoreTestSetup()).around(rule)

    @Test
    fun browseCompact() = draw("browse-compact", ScorePlacement.BROWSE) {
        BrowseTiles { manga, selected ->
            BrowseSourceCompactGridItem(manga, rank, isSelected = selected, scorePlacement = ScorePlacement.BROWSE)
        }
    }

    @Test
    fun browseComfortable() = draw("browse-comfortable", ScorePlacement.BROWSE) {
        BrowseTiles { manga, selected ->
            BrowseSourceComfortableGridItem(
                manga = manga,
                metadata = rank,
                isSelected = selected,
                usePanoramaCover = false,
                scorePlacement = ScorePlacement.BROWSE,
            )
        }
    }

    @Test
    fun browsePanorama() = draw("browse-panorama", ScorePlacement.BROWSE) {
        BrowseTiles { manga, selected ->
            BrowseSourceComfortableGridItem(
                manga = manga,
                metadata = rank,
                isSelected = selected,
                usePanoramaCover = true,
                scorePlacement = ScorePlacement.BROWSE,
            )
        }
    }

    @Test
    fun browseList() = draw("browse-list", ScorePlacement.BROWSE, isList = true) {
        listOf(360.dp, 412.dp, 800.dp).forEach { width ->
            Column(Modifier.width(width)) {
                browseCases.forEach { (manga, selected) ->
                    BrowseSourceListItem(
                        manga = manga,
                        metadata = rank.takeIf { manga.favorite },
                        isSelected = selected,
                        scorePlacement = ScorePlacement.BROWSE,
                    )
                }
            }
        }
    }

    @Test
    fun searchRow() = draw("search-row", ScorePlacement.SEARCH_AND_FEEDS) { SearchRow(usePanoramaCover = false) }

    @Test
    fun searchRowPanorama() = draw("search-row-panorama", ScorePlacement.SEARCH_AND_FEEDS) {
        SearchRow(usePanoramaCover = true)
    }

    @Test
    fun recommendationsRow() = draw("recommendations-row", ScorePlacement.RECOMMENDATIONS) {
        RecommendationsRow(usePanoramaCover = false)
    }

    @Test
    fun recommendationsRowPanorama() = draw("recommendations-row-panorama", ScorePlacement.RECOMMENDATIONS) {
        RecommendationsRow(usePanoramaCover = true)
    }

    @Test
    fun recommendationsCompact() = recommendationsPage("compact", LibraryDisplayMode.CompactGrid)

    @Test
    fun recommendationsComfortable() = recommendationsPage("comfortable", LibraryDisplayMode.ComfortableGrid)

    @Test
    fun recommendationsPanorama() = recommendationsPage("panorama", LibraryDisplayMode.ComfortableGridPanorama)

    @Test
    fun recommendationsList() = recommendationsPage("list", LibraryDisplayMode.List)

    @Test
    fun libraryCompact() = libraryCompact("library-compact", showTitle = true)

    @Test
    fun libraryCoverOnly() = libraryCompact("library-cover-only", showTitle = false)

    @Test
    fun libraryComfortable() = libraryComfortable("library-comfortable", panorama = false)

    @Test
    fun libraryPanorama() = libraryComfortable("library-panorama", panorama = true)

    @Test
    fun libraryList() = draw("library-list", ScorePlacement.LIBRARY, isList = true) {
        listOf(360.dp, 412.dp, 800.dp).forEach { width ->
            Box(Modifier.size(width, 260.dp)) {
                LibraryList(
                    items = libraryCases,
                    contentPadding = PaddingValues(0.dp),
                    selection = setOf(SELECTED),
                    onClick = {},
                    onLongClick = {},
                    onClickContinueReading = {},
                    searchQuery = null,
                    onGlobalSearchClicked = {},
                )
            }
        }
    }

    /** Covers of exactly these widths, to see whether the scores can be read. */
    @Test
    fun narrowBottom() = draw("narrow-bottom", ScorePlacement.BROWSE) {
        BrowseTiles(NARROW_WIDTHS) { manga, selected ->
            BrowseSourceComfortableGridItem(
                manga = manga,
                metadata = rank,
                isSelected = selected,
                usePanoramaCover = false,
                scorePlacement = ScorePlacement.BROWSE,
            )
        }
    }

    @Test
    fun narrowColumn() = libraryCompact("narrow-column", showTitle = true, widths = NARROW_WIDTHS)

    private fun recommendationsPage(name: String, mode: LibraryDisplayMode) =
        draw("recommendations-$name", ScorePlacement.RECOMMENDATIONS, isList = mode == LibraryDisplayMode.List) {
            Box(Modifier.size(412.dp, 640.dp)) {
                RelatedMangasContent(
                    relatedMangas = listOf(RelatedManga.Success("", browseCases.map { it.first })),
                    getMangaState = { asState(it) },
                    columns = GridCells.Fixed(3),
                    displayMode = mode,
                    contentPadding = PaddingValues(0.dp),
                    onMangaClick = {},
                    onMangaLongClick = {},
                    onKeywordClick = {},
                    onKeywordLongClick = {},
                    selection = browseCases.filter { it.second }.map { it.first },
                )
            }
        }

    private fun libraryCompact(
        name: String,
        showTitle: Boolean,
        widths: List<Dp> = TILE_WIDTHS,
    ) = draw(name, ScorePlacement.LIBRARY) {
        LibraryTiles(widths) { item, padding ->
            LibraryCompactGrid(
                items = listOf(item),
                showTitle = showTitle,
                columns = 1,
                contentPadding = padding,
                selection = setOf(SELECTED),
                onClick = {},
                onLongClick = {},
                onClickContinueReading = {},
                searchQuery = null,
                onGlobalSearchClicked = {},
            )
        }
    }

    private fun libraryComfortable(name: String, panorama: Boolean) = draw(name, ScorePlacement.LIBRARY) {
        LibraryTiles { item, padding ->
            LibraryComfortableGrid(
                items = listOf(item),
                columns = 1,
                contentPadding = padding,
                selection = setOf(SELECTED),
                onClick = {},
                onLongClick = {},
                onClickContinueReading = {},
                searchQuery = null,
                onGlobalSearchClicked = {},
                usePanoramaCover = panorama,
            )
        }
    }

    private enum class Round { OFF, BEFORE, AFTER, FAILED, LARGE_TEXT }

    /** Draws one layout without scores, while they load, with them, after a failure and with large text. */
    private fun draw(
        name: String,
        placement: ScorePlacement,
        isList: Boolean = false,
        layout: @Composable () -> Unit,
    ) {
        var round by mutableStateOf<Pair<Round, ScoreTestEnvironment>?>(null)
        rule.setContent {
            val (current, environment) = round ?: return@setContent
            key(current) {
                val fontScale = if (current == Round.LARGE_TEXT) 1.5f else 1f
                CompositionLocalProvider(
                    LocalScoreCovers provides environment.covers,
                    LocalDensity provides Density(2f, fontScale),
                ) {
                    TachiyomiPreviewTheme {
                        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
                            Column(
                                modifier = Modifier
                                    .testTag(TAG)
                                    .background(MaterialTheme.colorScheme.background)
                                    .padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) { layout() }
                        }
                    }
                }
            }
        }

        fun picture(current: Round, set: ScoreTestEnvironment.() -> Unit): ScoreTestEnvironment {
            rule.waitForIdle()
            val environment = ScoreTestEnvironment().apply(set)
            rule.runOnIdle { round = current to environment }
            rule.waitForIdle()
            rule.onNodeWithTag(TAG).captureRoboImage(file(name, current))
            return environment
        }

        // Every place but this one is switched on
        val off = picture(Round.OFF) {
            preferences.showInBrowse.set(placement != ScorePlacement.BROWSE)
            preferences.showInSearchAndFeeds.set(placement != ScorePlacement.SEARCH_AND_FEEDS)
            preferences.showInRecommendations.set(placement != ScorePlacement.RECOMMENDATIONS)
            preferences.showInLibrary.set(placement != ScorePlacement.LIBRARY)
        }
        off.askedTitles.shouldBeEmpty()
        off.askedCovers.shouldBeEmpty()

        // From here on only this one
        fun ScoreTestEnvironment.onlyHere() {
            preferences.showInBrowse.set(placement == ScorePlacement.BROWSE)
            preferences.showInSearchAndFeeds.set(placement == ScorePlacement.SEARCH_AND_FEEDS)
            preferences.showInRecommendations.set(placement == ScorePlacement.RECOMMENDATIONS)
            preferences.showInLibrary.set(placement == ScorePlacement.LIBRARY)
        }
        val before = picture(Round.BEFORE) {
            onlyHere()
            ratedAnswer = RatedAnswer.WAITS
            if (isList) ALL_IDS.forEach { answer("/title/$it").value = null }
        }
        before.askedTitles.shouldNotBeEmpty()
        val after = picture(Round.AFTER) { onlyHere() }
        if (isList) after.askedCovers.shouldBeEmpty() else after.askedCovers.shouldNotBeEmpty()
        // No tile asks for more than one picture, also where its shape follows the source's cover
        after.askedCovers.distinct().size shouldBe after.askedCovers.size
        picture(Round.FAILED) {
            onlyHere()
            ratedAnswer = RatedAnswer.FAILS
            if (isList) ALL_IDS.forEach { answer("/title/$it").value = null }
        }
        picture(Round.LARGE_TEXT) { onlyHere() }

        fun bytes(current: Round) = file(name, current).readBytes().toList()
        (bytes(Round.BEFORE) == bytes(Round.OFF)) shouldBe true
        (bytes(Round.FAILED) == bytes(Round.OFF)) shouldBe true
        (bytes(Round.AFTER) == bytes(Round.OFF)) shouldBe false
    }

    private fun file(name: String, round: Round) =
        File("build/score-pictures/$name-${round.name.lowercase().replace('_', '-')}.png")

    @Composable
    private fun BrowseTiles(widths: List<Dp> = TILE_WIDTHS, tile: @Composable (Manga, Boolean) -> Unit) {
        widths.forEach { width ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                browseCases.take(if (width == FULL_WIDTH) 2 else 4).forEach { (manga, selected) ->
                    Box(Modifier.width(width)) { tile(manga, selected) }
                }
            }
        }
    }

    /** A grid of its own for each tile, without the padding around it. */
    @Composable
    private fun LibraryTiles(
        widths: List<Dp> = TILE_WIDTHS,
        grid: @Composable (LibraryItem, PaddingValues) -> Unit,
    ) {
        widths.forEach { width ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                libraryCases.take(if (width == FULL_WIDTH) 2 else 4).forEach { item ->
                    Box(Modifier.width(width + 16.dp).height(width * 1.5f + 64.dp)) { grid(item, PaddingValues(0.dp)) }
                }
            }
        }
    }

    @Composable
    private fun SearchRow(usePanoramaCover: Boolean) {
        usesPanorama(usePanoramaCover)
        Box(Modifier.width(960.dp)) {
            GlobalSearchCardRow(
                titles = browseCases.map { it.first },
                getManga = { asState(it) },
                onClick = {},
                onLongClick = {},
                selection = browseCases.filter { it.second }.map { it.first },
                scorePlacement = ScorePlacement.SEARCH_AND_FEEDS,
            )
        }
    }

    @Composable
    private fun RecommendationsRow(usePanoramaCover: Boolean) {
        usesPanorama(usePanoramaCover)
        Box(Modifier.width(960.dp)) {
            RelatedMangaCardRow(
                relatedMangas = listOf(RelatedManga.Success("", browseCases.map { it.first })),
                getManga = { asState(it) },
                onMangaClick = {},
                onMangaLongClick = {},
            )
        }
    }

    /** The setting is kept from one test to the next, as Injekt keeps what it was given first. */
    @Composable
    private fun usesPanorama(value: Boolean) {
        remember(value) { Injekt.get<UiPreferences>().usePanoramaCoverFlow.set(value) }
    }

    @Composable
    private fun asState(manga: Manga): State<Manga> = remember(manga) { mutableStateOf(manga) }

    private val rank = RankedSearchMetadata().apply { rank = 3 }

    /** Upright, wide, selected, already in the library, and one that MyAnimeList has no score for. */
    private val browseCases by lazy {
        listOf(
            ScoreTestEnvironment.manga(1, "Upright cover with a title of two lines") to false,
            ScoreTestEnvironment.manga(2, "Wide cover", wide = true) to false,
            ScoreTestEnvironment.manga(SELECTED, "Selected") to true,
            ScoreTestEnvironment.manga(4, "Already in the library", favorite = true) to false,
        )
    }

    /** Upright with a continue button, wide without, selected, and wide with one. */
    private val libraryCases by lazy {
        listOf(
            libraryItem(ScoreTestEnvironment.manga(1, LONG_TITLE), unread = 12, downloads = 3),
            libraryItem(ScoreTestEnvironment.manga(2, "Wide cover", wide = true), unread = 0),
            libraryItem(ScoreTestEnvironment.manga(SELECTED, "Selected"), unread = 0, downloads = 1),
            libraryItem(ScoreTestEnvironment.manga(4, "Wide with button", wide = true), unread = 5),
        )
    }

    private fun libraryItem(manga: Manga, unread: Long, downloads: Long = 0) = LibraryItem(
        libraryManga = LibraryManga(
            manga = manga,
            categories = emptyList(),
            totalChapters = unread,
            readCount = 0,
            bookmarkCount = 0,
            bookmarkReadCount = 0,
            chapterFlags = 0,
            latestUpload = 0,
            chapterFetchedAt = 0,
            lastRead = 0,
        ),
        downloadCount = downloads,
        unreadCount = unread,
        sourceLanguage = "en",
        useLangIcon = false,
        sourceManager = mockk(),
    )

    companion object {
        private const val TAG = "layout"
        private const val SELECTED = 3L
        private const val LONG_TITLE = "Upright cover with a title that needs two lines"
        private val ALL_IDS = 1L..4L
        private val FULL_WIDTH: Dp = 380.dp
        private val TILE_WIDTHS = listOf(96.dp, 205.dp, FULL_WIDTH)

        /** Covers of 96, 128, 150 and 215 dp: a tile has 4 dp on both sides of its cover. */
        private val NARROW_WIDTHS = listOf(96, 128, 150, 215).map { (it + 8).dp }
    }
}
