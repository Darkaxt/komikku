package eu.kanade.presentation.scores

import android.app.Application
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.lifecycle.Lifecycle
import com.github.takahirom.roborazzi.captureRoboImage
import eu.kanade.presentation.library.components.MangaComfortableGridItem
import eu.kanade.presentation.library.components.MangaCompactGridItem
import eu.kanade.presentation.library.components.MangaListItem
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import eu.kanade.tachiyomi.data.scores.CoverPicture
import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScorePlacement
import eu.kanade.tachiyomi.data.scores.ScoreStatus
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.asMangaCover
import tachiyomi.source.local.LocalSource
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w1000dp-h1400dp-xhdpi")
class ScoredTileTest {

    private val rule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(ScoreTestSetup()).around(rule)

    private val environment by lazy { ScoreTestEnvironment() }
    private val preferences get() = environment.preferences

    private val first by lazy { ScoreTestEnvironment.manga(1) }
    private val second by lazy { ScoreTestEnvironment.manga(2) }

    private var manga by mutableStateOf<Manga?>(null)

    private fun show(manga: Manga?) {
        rule.runOnIdle { this.manga = manga }
        rule.waitForIdle()
    }

    private fun setTile(width: Dp = 200.dp, tile: @Composable (Manga) -> Unit) {
        rule.setContent {
            CompositionLocalProvider(LocalScoreCovers provides environment.covers) {
                TachiyomiPreviewTheme {
                    Box(Modifier.testTag(TAG).width(width)) { manga?.let { tile(it) } }
                }
            }
        }
    }

    private fun setGridTile(width: Dp = 200.dp, placement: ScorePlacement = ScorePlacement.BROWSE) = setTile(width) {
        MangaComfortableGridItem(
            coverData = it.asMangaCover(),
            title = it.title,
            onClick = {},
            onLongClick = {},
            usePanoramaCover = false,
            scoredTitle = it.scoredIn(placement),
        )
    }

    private fun setListTile(width: Dp) = setTile(width) {
        MangaListItem(
            coverData = it.asMangaCover(),
            title = it.title,
            onClick = {},
            onLongClick = {},
            badge = {},
            scoredTitle = it.scoredIn(ScorePlacement.LIBRARY),
        )
    }

    /** What the tile says besides its title. */
    private fun spoken(): String = rule.onAllNodes(hasClickAction()).fetchSemanticsNodes().single()
        .config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        .filter { it.isNotEmpty() }
        .joinToString()

    /** The test pictures of the source are dark, the rated ones light. */
    private fun showsRatedCover(): Boolean {
        val file = File.createTempFile("tile", ".png")
        rule.onNodeWithTag(TAG).captureRoboImage(file)
        val picture = BitmapFactory.decodeFile(file.path)
        file.delete()
        return Color.red(picture.getPixel(picture.width / 2, picture.width / 5)) > 128
    }

    @Test
    fun `a title with scores gets the rated cover and says its scores in one stop`() {
        setGridTile()
        show(first)
        showsRatedCover() shouldBe true
        spoken() shouldBe "MyAnimeList 87 percent, AniList 86 percent, MangaUpdates 85 percent"
    }

    @Test
    fun `a narrow cover says the two scores it shows`() {
        setGridTile(width = 96.dp)
        show(first)
        spoken() shouldBe "MyAnimeList 87 percent, AniList 86 percent"
        environment.askedCovers.single().queryParameter("maxRatings") shouldBe "2"
    }

    @Test
    fun `nothing is asked without a server`() {
        preferences.serverAddress.set("")
        setGridTile()
        show(first)
        environment.askedTitles.shouldBeEmpty()
        showsRatedCover() shouldBe false
    }

    @Test
    fun `nothing is asked with scores off, and switching them on applies at once`() {
        preferences.enabled.set(false)
        setGridTile()
        show(first)
        environment.askedTitles.shouldBeEmpty()

        rule.runOnIdle { preferences.enabled.set(true) }
        rule.waitForIdle()
        showsRatedCover() shouldBe true

        rule.runOnIdle { preferences.showInBrowse.set(false) }
        rule.waitForIdle()
        showsRatedCover() shouldBe false
        spoken() shouldBe ""
    }

    @Test
    fun `local titles are not asked for`() {
        setGridTile()
        show(first.copy(source = LocalSource.ID))
        environment.askedTitles.shouldBeEmpty()
    }

    @Test
    fun `a cover set by hand stays, also when it is set while the title is on the screen`() {
        setGridTile()
        environment.customCovers += first.id
        show(first)
        environment.askedTitles.shouldBeEmpty()

        show(second)
        showsRatedCover() shouldBe true
        environment.customCovers += second.id
        show(second.copy(coverLastModified = 5))
        showsRatedCover() shouldBe false
    }

    @Test
    fun `no picture is asked for without a match, a score or a site that is on`() {
        environment.answer(first.url).value = ScoreEntry(ScoreStatus.NONE)
        environment.answer(second.url).value = ScoreEntry(ScoreStatus.UNRATED, id = 2)
        setGridTile()
        show(first)
        show(second)
        environment.askedTitles.shouldNotBeEmpty()
        environment.askedCovers.shouldBeEmpty()

        rule.runOnIdle { preferences.sitesConfig.set("myanimelist:0,anilist:0,mangaupdates:0") }
        show(ScoreTestEnvironment.manga(3))
        environment.askedCovers.shouldBeEmpty()
    }

    @Test
    fun `a reused tile never shows the title it had before`() {
        setGridTile()
        show(first)
        showsRatedCover() shouldBe true

        environment.ratedAnswer = RatedAnswer.WAITS
        show(second)
        showsRatedCover() shouldBe false
        spoken() shouldBe ""

        environment.letCoversThrough()
        rule.waitForIdle()
        showsRatedCover() shouldBe true
        environment.askedCovers.map { it.pathSegments.last() } shouldContainExactly listOf("1.jpg", "2.jpg")
    }

    @Test
    fun `a tile that scrolls back has its cover without asking again`() {
        setGridTile()
        show(first)
        show(null)
        environment.ratedAnswer = RatedAnswer.WAITS
        show(first)
        showsRatedCover() shouldBe true
        environment.askedCovers shouldHaveSize 1
    }

    @Test
    fun `new scores replace the cover once their picture is there`() {
        setGridTile()
        show(first)
        environment.ratedAnswer = RatedAnswer.WAITS
        rule.runOnIdle { environment.answer(first.url).value = ScoreTestEnvironment.rated(1, version = "b") }
        rule.waitForIdle()
        showsRatedCover() shouldBe true
        environment.askedCovers.map { it.queryParameter("v") } shouldContainExactly listOf("a", "b")
    }

    @Test
    fun `a title of which nothing is known any more loses its cover at once`() {
        setGridTile()
        show(first)
        val answer = environment.answer(first.url)
        // The repository says NONE after a choice of the user, null when nothing that applies is remembered
        for (nothing in listOf(null, ScoreEntry(ScoreStatus.NONE))) {
            rule.runOnIdle { answer.value = ScoreTestEnvironment.rated(1) }
            rule.waitForIdle()
            showsRatedCover() shouldBe true
            rule.runOnIdle { answer.value = nothing }
            rule.waitForIdle()
            showsRatedCover() shouldBe false
            spoken() shouldBe ""
        }
    }

    @Test
    fun `a failure leaves the source's cover`() {
        environment.ratedAnswer = RatedAnswer.FAILS
        setGridTile()
        show(first)
        environment.askedCovers shouldHaveSize 1
        showsRatedCover() shouldBe false
        spoken() shouldBe ""
    }

    @Test
    fun `a corrected key loads a picture that failed, while the tile stays on the screen`() {
        environment.ratedAnswer = RatedAnswer.FAILS
        setGridTile()
        show(first)
        showsRatedCover() shouldBe false

        environment.ratedAnswer = RatedAnswer.LOADS
        correctKey()
        showsRatedCover() shouldBe true
        environment.askedCovers.distinct() shouldHaveSize 1
    }

    @Test
    fun `a corrected key does not ask again for a picture that is there`() {
        setGridTile()
        show(first)
        environment.ratedAnswer = RatedAnswer.FAILS
        correctKey()
        showsRatedCover() shouldBe true
        environment.askedCovers shouldHaveSize 1
    }

    /** As the user does it: the address stays, and the repository counts the change. */
    private fun correctKey() {
        rule.runOnIdle {
            preferences.setServer(preferences.serverAddress.get(), "corrected")
            environment.serverRevision.value++
        }
        rule.waitForIdle()
    }

    @Test
    fun `a removed entry takes its cover along, also from what is remembered`() {
        setGridTile()
        show(first)
        showsRatedCover() shouldBe true

        val answer = environment.answer(first.url)
        rule.runOnIdle { answer.value = ScoreEntry(ScoreStatus.NONE) }
        rule.waitForIdle()
        showsRatedCover() shouldBe false
        spoken() shouldBe ""

        // Neither when the title scrolls back while it is asked for again
        show(null)
        rule.runOnIdle { answer.value = null }
        show(first)
        showsRatedCover() shouldBe false
        spoken() shouldBe ""
    }

    @Test
    fun `a removed entry takes its scores out of a list`() {
        setListTile(width = 800.dp)
        show(first)
        spoken() shouldBe "MyAnimeList 87 percent, AniList 86 percent"

        val answer = environment.answer(first.url)
        rule.runOnIdle { answer.value = ScoreEntry(ScoreStatus.NONE) }
        rule.waitForIdle()
        spoken() shouldBe ""

        show(null)
        rule.runOnIdle { answer.value = null }
        show(first)
        spoken() shouldBe ""
    }

    @Test
    fun `new scores whose picture fails bring the source's cover back`() {
        setGridTile()
        show(first)
        environment.ratedAnswer = RatedAnswer.FAILS
        rule.runOnIdle { environment.answer(first.url).value = ScoreTestEnvironment.rated(1, version = "b") }
        rule.waitForIdle()
        environment.askedCovers shouldHaveSize 2
        showsRatedCover() shouldBe false
        spoken() shouldBe ""
    }

    @Test
    fun `another entry removes the cover before its own is there`() {
        setGridTile()
        show(first)
        environment.ratedAnswer = RatedAnswer.WAITS
        rule.runOnIdle { environment.answer(first.url).value = ScoreTestEnvironment.rated(2) }
        rule.waitForIdle()
        showsRatedCover() shouldBe false
        spoken() shouldBe ""

        environment.letCoversThrough()
        rule.waitForIdle()
        showsRatedCover() shouldBe true
    }

    @Test
    fun `a cover stays when only another size of it fails`() {
        var width by mutableStateOf(160.dp)
        setTile {
            Box(Modifier.width(width)) {
                MangaComfortableGridItem(
                    coverData = it.asMangaCover(),
                    title = it.title,
                    onClick = {},
                    onLongClick = {},
                    usePanoramaCover = false,
                    scoredTitle = it.scoredIn(ScorePlacement.BROWSE),
                )
            }
        }
        show(first)
        environment.ratedAnswer = RatedAnswer.FAILS
        rule.runOnIdle { width = 200.dp }
        rule.waitForIdle()
        environment.askedCovers shouldHaveSize 2
        showsRatedCover() shouldBe true
    }

    @Test
    fun `an expired cover in memory is shown and renewed`() {
        environment.expiresAt = 60
        setGridTile()
        show(first)
        show(null)
        environment.now = 59
        show(first)
        environment.askedCovers shouldHaveSize 1

        show(null)
        environment.now = 60
        environment.expiresAt = 120
        environment.ratedAnswer = RatedAnswer.WAITS
        show(first)
        showsRatedCover() shouldBe true
        environment.askedCovers shouldHaveSize 2

        environment.letCoversThrough()
        rule.waitForIdle()
        show(null)
        show(first)
        environment.askedCovers shouldHaveSize 2
    }

    @Test
    fun `an extension that throws gets the standard rated cover`() {
        preferences.coverPicture.set(CoverPicture.SOURCE.id)
        val source = mockk<HttpSource> { every { headers } throws IllegalStateException("not logged in") }
        environment.getSource = { source }
        setGridTile()
        show(first)
        showsRatedCover() shouldBe true

        environment.getSource = { throw NoClassDefFoundError("Missing") }
        show(second)
        showsRatedCover() shouldBe true
        environment.askedCovers.map { it.queryParameter("img") } shouldContainExactly listOf(null, null)
    }

    @Test
    fun `an error while asking for scores leaves the source's cover`() {
        environment.observeFailure = IllegalStateException("broken")
        setGridTile()
        show(first)
        environment.askedTitles shouldHaveSize 1
        showsRatedCover() shouldBe false
        spoken() shouldBe ""
    }

    @Test
    fun `nothing is asked while the app is in the background`() {
        setGridTile()
        show(first)
        val answer = environment.answer(first.url)
        answer.subscriptionCount.value shouldBe 1
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        answer.subscriptionCount.value shouldBe 0
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        rule.waitForIdle()
        answer.subscriptionCount.value shouldBe 1
    }

    @Test
    fun `chips stay clear of the title and of the continue button`() {
        fun position(showTitle: Boolean, continueButton: Boolean, comfortable: Boolean): String? {
            layout = Triple(showTitle, continueButton, comfortable)
            show(null)
            environment.askedCovers.clear()
            // A title of its own for each layout, as the pictures of the last one are still in memory
            show(ScoreTestEnvironment.manga(nextId++))
            return environment.askedCovers.single().queryParameter("ratingBarPos")
        }
        setTile {
            val (showTitle, continueButton, comfortable) = layout
            val onContinue = {}.takeIf { continueButton }
            if (comfortable) {
                MangaComfortableGridItem(
                    coverData = it.asMangaCover(),
                    title = it.title,
                    onClick = {},
                    onLongClick = {},
                    onClickContinueReading = onContinue,
                    usePanoramaCover = false,
                    scoredTitle = it.scoredIn(ScorePlacement.LIBRARY),
                )
            } else {
                MangaCompactGridItem(
                    coverData = it.asMangaCover(),
                    title = it.title.takeIf { showTitle },
                    onClick = {},
                    onLongClick = {},
                    onClickContinueReading = onContinue,
                    scoredTitle = it.scoredIn(ScorePlacement.LIBRARY),
                )
            }
        }
        position(showTitle = true, continueButton = false, comfortable = false) shouldBe "left-center"
        position(showTitle = false, continueButton = false, comfortable = false) shouldBe "bottom"
        position(showTitle = false, continueButton = true, comfortable = false) shouldBe "left-center"
        position(showTitle = true, continueButton = false, comfortable = true) shouldBe "bottom"
        position(showTitle = true, continueButton = true, comfortable = true) shouldBe "left-center"
    }

    private var layout = Triple(true, false, false)
    private var nextId = 21L

    @Test
    fun `the shape follows the source's cover in panorama layouts`() {
        var fit by mutableStateOf(true)
        setTile {
            MangaComfortableGridItem(
                coverData = it.asMangaCover(),
                title = it.title,
                onClick = {},
                onLongClick = {},
                usePanoramaCover = true,
                fitToPanoramaCover = fit,
                scoredTitle = it.scoredIn(ScorePlacement.LIBRARY),
            )
        }
        fun aspect(manga: Manga): String? {
            environment.askedCovers.clear()
            show(manga)
            return environment.askedCovers.single().queryParameter("aspect")
        }
        aspect(ScoreTestEnvironment.manga(1)) shouldBe "0.667"
        aspect(ScoreTestEnvironment.manga(2, wide = true)) shouldBe "1.500"
        // A tile that showed a wide cover before
        aspect(ScoreTestEnvironment.manga(3)) shouldBe "0.667"
        rule.runOnIdle { fit = false }
        aspect(ScoreTestEnvironment.manga(5, wide = true)) shouldBe "1.500"
        aspect(ScoreTestEnvironment.manga(6)) shouldBe "0.667"
    }

    @Test
    fun `a list row keeps its height and gives the scores what the title can spare`() {
        environment.answer(first.url).value = null
        setListTile(width = 800.dp)
        show(first)
        val height = rule.onNodeWithTag(TAG).getUnclippedBoundsInRoot().height
        spoken() shouldBe ""

        rule.runOnIdle { environment.answer(first.url).value = ScoreTestEnvironment.rated(1) }
        rule.waitForIdle()
        rule.onNodeWithTag(TAG).getUnclippedBoundsInRoot().height shouldBe height
        spoken() shouldBe "MyAnimeList 87 percent, AniList 86 percent"
        environment.askedCovers.shouldBeEmpty()
    }

    @Test
    fun `a title with a cover set by hand has scores in lists, but no rated cover in grids`() {
        var list by mutableStateOf(true)
        environment.customCovers += first.id
        setTile(width = 400.dp) {
            if (list) {
                MangaListItem(
                    coverData = it.asMangaCover(),
                    title = it.title,
                    onClick = {},
                    onLongClick = {},
                    badge = {},
                    scoredTitle = it.scoredIn(ScorePlacement.LIBRARY),
                )
            } else {
                MangaCompactGridItem(
                    coverData = it.asMangaCover(),
                    title = it.title,
                    onClick = {},
                    onLongClick = {},
                    scoredTitle = it.scoredIn(ScorePlacement.LIBRARY),
                )
            }
        }
        show(first)
        spoken() shouldBe "MyAnimeList 87 percent, AniList 86 percent"

        // What the list knows must not reach the grid
        rule.runOnIdle { list = false }
        rule.waitForIdle()
        spoken() shouldBe ""
        environment.askedCovers.shouldBeEmpty()
    }

    @Test
    fun `local titles have no scores in lists`() {
        setListTile(width = 400.dp)
        show(first.copy(source = LocalSource.ID))
        spoken() shouldBe ""
        environment.askedTitles.shouldBeEmpty()
    }

    @Test
    fun `a narrow list row has fewer scores`() {
        var width by mutableStateOf(360.dp)
        setTile(width = 1000.dp) {
            Box(Modifier.width(width)) {
                MangaListItem(
                    coverData = it.asMangaCover(),
                    title = LONG_TITLE,
                    onClick = {},
                    onLongClick = {},
                    badge = {},
                    scoredTitle = it.scoredIn(ScorePlacement.LIBRARY),
                )
            }
        }
        show(first)
        for (dp in listOf(360, 300, 240, 200, 160)) {
            rule.runOnIdle { width = dp.dp }
            rule.waitForIdle()
            val title = rule.onNodeWithText(LONG_TITLE, useUnmergedTree = true).getUnclippedBoundsInRoot()
            val hasScores = spoken().isNotEmpty()
            // The row without its outer padding of 16 dp on both sides
            if (hasScores) (title.width >= ((dp - 32) / 2).dp) shouldBe true
            if (dp == 360) spoken() shouldBe "MyAnimeList 87 percent, AniList 86 percent"
            if (dp == 160) hasScores shouldBe false
        }
    }

    companion object {
        private const val TAG = "tile"
        private const val LONG_TITLE = "A title that is long enough to fill two lines of every row in this test"
    }
}
