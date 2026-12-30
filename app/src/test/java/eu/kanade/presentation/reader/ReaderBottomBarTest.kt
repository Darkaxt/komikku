package eu.kanade.presentation.reader

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.reader.appbars.ReaderBottomBar
import eu.kanade.presentation.scores.ScoreTestSetup
import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.collections.immutable.toImmutableSet
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The bar with every button that can be chosen, with the reader's space at its sides. */
@Composable
internal fun FullReaderBar(
    modifier: Modifier,
    buttons: Set<ReaderBottomButton> = ReaderBottomButton.entries.toSet(),
    doublePages: Boolean = true,
    onClick: (String) -> Unit = {},
) = ReaderBottomBar(
    enabledButtons = buttons.map { it.value }.toImmutableSet(),
    readingMode = ReadingMode.LEFT_TO_RIGHT,
    onClickReadingMode = { onClick("reading mode") },
    orientation = ReaderOrientation.FREE,
    onClickOrientation = { onClick("rotation") },
    cropEnabled = false,
    onClickCropBorder = { onClick("crop") },
    onClickSettings = { onClick(SETTINGS) },
    currentReadingMode = ReadingMode.LEFT_TO_RIGHT,
    dualPageSplitEnabled = false,
    doublePages = doublePages,
    onClickChapterList = { onClick("chapters") },
    onClickWebView = { onClick("web view") },
    onClickBrowser = { onClick("browser") },
    onClickShare = { onClick("share") },
    onClickPageLayout = { onClick("page layout") },
    onClickShiftPage = { onClick("shift") },
    onClickComments = { onClick("comments") },
    modifier = modifier.padding(horizontal = 8.dp),
)

private const val SETTINGS = "settings"

/** Where the buttons of the reader's bar are and what a tap there does. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w800dp-h800dp-mdpi")
class ReaderBottomBarTest {
    private val rule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(ScoreTestSetup()).around(rule)

    private val clicks = mutableListOf<String>()
    private var width by mutableStateOf(400)
    private var direction by mutableStateOf(LayoutDirection.Ltr)

    /** What a user had chosen before there was a button for the comments. */
    private val sevenBefore = ReaderBottomButton.entries - ReaderBottomButton.PageLayout - ReaderBottomButton.Comments

    private fun show(content: @Composable () -> Unit) = rule.setContent {
        key(width, direction) { CompositionLocalProvider(LocalLayoutDirection provides direction, content) }
    }

    private fun nodes(tag: String) = rule.onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag(tag)))

    private fun forEachSize(check: () -> Unit) {
        for (nextDirection in LayoutDirection.entries) {
            for (nextWidth in listOf(400, 320)) {
                direction = nextDirection
                width = nextWidth
                rule.waitForIdle()
                clicks.clear()
                withClue("$nextWidth dp, $nextDirection") { check() }
            }
        }
    }

    /** With its whole size inside the bar, and at least 48 dp to tap in both directions. */
    private fun SemanticsNode.isWhole() {
        val bar = rule.onNodeWithTag(BAR).fetchSemanticsNode().boundsInRoot
        withClue("$config at $boundsInRoot in $bar") {
            boundsInRoot.width shouldBe size.width.toFloat()
            (boundsInRoot.left >= bar.left && boundsInRoot.right <= bar.right) shouldBe true
            (touchBoundsInRoot.width >= 48f && touchBoundsInRoot.height >= 48f) shouldBe true
        }
    }

    @Test
    fun `every button can be tapped on a narrow screen and the settings are always there`() {
        show { FullReaderBar(Modifier.testTag(BAR).width(width.dp), onClick = { clicks += it }) }
        forEachSize {
            val settings = rule.onNodeWithContentDescription("Settings")
            val place = settings.fetchSemanticsNode().boundsInRoot
            // At the end of the bar
            if (direction == LayoutDirection.Ltr) {
                (place.center.x > width - 8 - 48) shouldBe true
            } else {
                (place.center.x < 8 + 48) shouldBe true
            }
            repeat(ACTIONS.size) { index ->
                val button = nodes(BAR)[index].performScrollTo()
                rule.waitForIdle()
                button.fetchSemanticsNode().isWhole()
                button.performClick()
                settings.fetchSemanticsNode().isWhole()
                settings.fetchSemanticsNode().boundsInRoot shouldBe place
            }
            clicks shouldContainExactly ACTIONS
            settings.performClick()
            clicks.last() shouldBe SETTINGS
        }
    }

    @Test
    fun `a selection that fitted before the comments came keeps every button`() {
        val saved = sevenBefore.toSet() + ReaderBottomButton.Comments
        show {
            FullReaderBar(Modifier.testTag(BAR).width(width.dp), saved, doublePages = false, onClick = { clicks += it })
        }
        forEachSize {
            rule.onNodeWithContentDescription("Settings").fetchSemanticsNode().isWhole()
            val comments = rule.onNodeWithContentDescription("Comments").performScrollTo()
            rule.waitForIdle()
            comments.fetchSemanticsNode().isWhole()
            comments.performClick()
            clicks shouldContainExactly listOf("comments")
        }
    }

    @Test
    fun `where the buttons fit they stand as in a plain row`() {
        var buttons by mutableStateOf(sevenBefore.toSet())
        show {
            Column {
                FullReaderBar(Modifier.testTag(BAR).width(width.dp), buttons, doublePages = false)
                Row(
                    modifier = Modifier.testTag("plain").width(width.dp).padding(horizontal = 8.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    repeat(nodesExpected(buttons)) { IconButton(onClick = {}) {} }
                }
            }
        }
        fun places(tag: String) = nodes(tag).fetchSemanticsNodes().map { it.boundsInRoot.left }
        val some = setOf(ReaderBottomButton.ViewChapters, ReaderBottomButton.Share, ReaderBottomButton.Comments)
        for ((nextButtons, nextWidth) in listOf(sevenBefore.toSet() to 400, some to 400, some to 320, some to 733)) {
            for (nextDirection in LayoutDirection.entries) {
                buttons = nextButtons
                width = nextWidth
                direction = nextDirection
                rule.waitForIdle()
                withClue("$nextButtons, $nextWidth dp, $nextDirection") {
                    places(BAR).size shouldBe nodesExpected(nextButtons)
                    places(BAR) shouldContainExactly places("plain")
                }
            }
        }
    }

    /** One of the three for cropping, and the settings. */
    private fun nodesExpected(buttons: Set<ReaderBottomButton>) = 1 + buttons.count {
        it != ReaderBottomButton.CropBordersContinuesVertical && it != ReaderBottomButton.CropBordersWebtoon
    }

    private companion object {
        const val BAR = "bar"
        val ACTIONS = listOf(
            "chapters",
            "web view",
            "browser",
            "share",
            "reading mode",
            "rotation",
            "crop",
            "page layout",
            "shift",
            "comments",
        )
    }
}
