package eu.kanade.presentation.comments

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.scores.ScoreTestSetup
import eu.kanade.tachiyomi.data.comments.CommentSiteState.Result
import eu.kanade.tachiyomi.data.comments.CommentSpan
import eu.kanade.tachiyomi.data.comments.CommentsPreferences
import eu.kanade.tachiyomi.data.comments.CommentsState
import eu.kanade.tachiyomi.data.comments.Translation
import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w420dp-h900dp-xhdpi")
class CommentsPageTest {
    // Of v2: what the comments bring from another thread waits for the test's thread, instead of drawing on its own
    private val rule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(ScoreTestSetup()).around(rule)

    private val twoPassages = comment(
        "1",
        block(
            words("Once "),
            CommentSpan.Hidden(1, listOf(words("the king falls"))),
            words(" and then "),
            CommentSpan.Hidden(2, listOf(words("his son rules"))),
        ),
    )

    private fun show(repository: FakeCommentsRepository, start: CommentsStart = titleStart()): CommentsScreenModel {
        val model = CommentsScreenModel(
            load = { start },
            repository = repository,
            preferences = CommentsPreferences(InMemoryPreferenceStore()),
            ioDispatcher = Dispatchers.Main.immediate,
        )
        rule.setContent {
            MaterialTheme {
                Box(Modifier.size(400.dp, 800.dp)) { CommentsScreenContent(model, navigateUp = {}) }
            }
        }
        rule.waitForIdle()
        return model
    }

    /** Everything a screen reader could find, also in what is covered or measured out of sight. */
    private fun has(text: String) =
        rule.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `a tap uncovers one of two passages and asks for that one`() {
        val repository = FakeCommentsRepository(done(group("reviews:7", listOf(twoPassages))))
        show(repository)
        has("king falls") shouldBe false
        has("son rules") shouldBe false
        rule.onAllNodesWithText("Hidden, tap to show")[1].assertHeightIsAtLeast(48.dp).performClick()
        rule.waitForIdle()
        has("king falls") shouldBe false
        has("son rules") shouldBe true
        repository.revealed shouldContainExactly listOf(2)
    }

    @Test
    fun `a comment hidden as a whole is asked for only after the tap`() {
        val repository = FakeCommentsRepository(done(group("reviews:7", listOf(comment("1", spoiler = true)))))
        repository.translationOf("1").value = Translation.Offered(chooseLanguage = false)
        show(repository)
        has("Text of 1") shouldBe false
        has("Translate") shouldBe false
        rule.onNodeWithText("Hidden, tap to show").performClick()
        rule.waitForIdle()
        has("Text of 1") shouldBe true
        has("Translate") shouldBe true
        repository.revealed shouldContainExactly listOf(0)
    }

    @Test
    fun `translation and original change places`() {
        val repository = FakeCommentsRepository(done(group("reviews:7", listOf(comment("1", language = "ko")))))
        repository.translationOf("1").value = Translation.Running
        show(repository)
        rule.onNodeWithText("Text of 1").assertIsDisplayed()
        repository.translationOf("1").value = Translation.Done("ko", listOf(block(words("New words"))))
        rule.waitForIdle()
        rule.onNodeWithText("New words").assertIsDisplayed()
        rule.onNodeWithText("Translated from Korean · Show original").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Text of 1").assertIsDisplayed()
        rule.onNodeWithText("Show translation").assertIsDisplayed()
    }

    @Test
    fun `an uncertain language is chosen by the user and one the server lacks has no button`() {
        val repository = FakeCommentsRepository(done(group("reviews:7", listOf(comment("1"), comment("2")))))
        repository.translationOf("1").value = Translation.Offered(chooseLanguage = true)
        repository.translationOf("2").value = Translation.Unsupported
        show(repository)
        rule.onAllNodesWithText("Translate").fetchSemanticsNodes().size shouldBe 1
        rule.onNodeWithText("Translate").performClick()
        rule.onNodeWithText("Japanese").performClick()
        rule.waitForIdle()
        repository.translated shouldContainExactly listOf("ja")
    }

    @Test
    fun `a longer translation above moves nothing below it`() = translationKeepsPlace("Longer words here. ".repeat(40))

    @Test
    fun `a shorter translation above moves nothing below it`() = translationKeepsPlace("Short")

    private fun translationKeepsPlace(translated: String) {
        val text = "Some words of the original. ".repeat(12)
        val comments = (0..20).map { comment("c$it", block(words("$it $text")), language = "ko") }
        val repository = FakeCommentsRepository(done(group("reviews:7", comments)))
        show(repository)
        val list = rule.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(3)
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 120f) }
        rule.waitForIdle()
        val before = rule.onNodeWithText("Writer c3").getUnclippedBoundsInRoot().top

        repository.translationOf("c2").value = Translation.Done("ko", listOf(block(words(translated))))
        rule.waitForIdle()

        rule.onNodeWithText("Writer c3").getUnclippedBoundsInRoot().top shouldBe before
        has(translated.trim()) shouldBe true
    }

    @Test
    fun `long text is folded and unfolds`() {
        val text = (1..60).joinToString(" ") { "Sentence number $it of a long review." }
        show(FakeCommentsRepository(done(group("reviews:7", listOf(comment("1", block(words(text))), comment("2"))))))
        rule.onNodeWithText("Writer 2").assertIsDisplayed()
        rule.onNodeWithText("Show more").assertHeightIsAtLeast(40.dp).performClick()
        rule.waitForIdle()
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(2)
        rule.onNodeWithText("Show less").assertExists()
    }

    @Test
    fun `without a match the episode can be chosen and the title's comments opened`() {
        val state = done(sites = listOf(siteState(Result.NO_CHAPTER, pickFrom)))
        val model = show(FakeCommentsRepository(state), chapterStart())
        rule.onNodeWithText("Choose the episode").performClick()
        rule.waitForIdle()
        model.state.value.view shouldBe CommentsView.EPISODES
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        rule.onNodeWithText("Comments on the whole title").performClick()
        rule.waitForIdle()
        model.state.value.subject shouldBe model.state.value.title
    }

    @Test
    fun `a chosen episode without comments can be changed and removed`() {
        val sites = listOf(siteState(Result.EMPTY, picked = pickFrom))
        val repository = FakeCommentsRepository(done(sites = sites))
        val model = show(repository, chapterStart())
        rule.onNodeWithText("No comments yet.").assertIsDisplayed()
        rule.onNodeWithText("Toons: you chose this episode.").assertIsDisplayed()
        rule.onNodeWithText("Change").performClick()
        rule.waitForIdle()
        model.state.value.view shouldBe CommentsView.EPISODES
        rule.runOnUiThread { model.back() }
        rule.waitForIdle()
        rule.onNodeWithText("Remove").performClick()
        rule.waitForIdle()
        repository.picks shouldContainExactly listOf("toons 7 removed")

        repository.comments.value = CommentsState(sites = sites, phase = CommentsState.Phase.UNREACHABLE)
        rule.waitForIdle()
        has("Your server can't be reached.") shouldBe true
        has("Toons: you chose this episode.") shouldBe true

        repository.comments.value = done(
            group("toons:en", listOf(comment("1")), name = "Toons", ofChapter = true, picked = pickFrom),
            sites = listOf(siteState(Result.OK, picked = pickFrom)),
        )
        rule.waitForIdle()
        rule.onAllNodesWithText("chose this episode", substring = true).fetchSemanticsNodes().size shouldBe 1
        rule.onAllNodesWithText("Change").fetchSemanticsNodes().size shouldBe 1
    }

    @Test
    fun `the preview follows the first site and moves nothing below`() {
        val reviews = group("reviews:7", listOf(comment("1")))
        val long = comment("t1", block(words("Words of the original site. ".repeat(30))), language = "ko")
        val repository = FakeCommentsRepository(CommentsState(listOf(reviews), phase = CommentsState.Phase.PARTIAL))
        rule.setContent {
            MaterialTheme {
                Column {
                    TitleCommentsPreview(manga(), onOpen = {}, repository = repository)
                    Text("Below")
                }
            }
        }
        rule.waitUntil(5_000) { has("Text of 1") }
        rule.waitForIdle()
        fun below() = rule.onNodeWithText("Below").getUnclippedBoundsInRoot().top
        val top = below()

        repository.comments.value = done(group("toons:en", listOf(long), name = "Toons"), reviews)
        rule.waitUntil(5_000) { has("Words of the original site.") }
        rule.waitForIdle()
        has("Text of 1") shouldBe false
        below() shouldBe top

        repository.translationOf("t1").value = Translation.Done("ko", listOf(block(words("Short"))))
        rule.waitUntil(5_000) { has("Short") }
        rule.waitForIdle()
        below() shouldBe top

        repository.comments.value = done(group("toons:en", emptyList(), name = "Toons"), reviews)
        rule.waitUntil(5_000) { has("Text of 1") }
        rule.waitForIdle()
        below() shouldBe top
    }

    @Test
    fun `the preview hides passages and appears without moving what is above`() {
        val repository = FakeCommentsRepository()
        rule.setContent {
            MaterialTheme {
                Column {
                    Text("Above")
                    TitleCommentsPreview(manga(), onOpen = {}, repository = repository)
                    Text("Below")
                }
            }
        }
        rule.waitForIdle()
        val above = rule.onNodeWithText("Above").getUnclippedBoundsInRoot()
        rule.onNodeWithText("Below").getUnclippedBoundsInRoot().top shouldBe above.bottom

        repository.comments.value = done(group("reviews:7", listOf(twoPassages)))
        rule.waitUntil(5_000) { has("Once [hidden] and then [hidden]") }
        has("king falls") shouldBe false
        rule.onNodeWithText("Above").getUnclippedBoundsInRoot() shouldBe above

        repository.comments.value = done(group("reviews:7", listOf(comment("s", spoiler = true))))
        rule.waitUntil(5_000) { has("Hidden, tap to show") }
        has("Text of s") shouldBe false

        repository.shown.value = false
        rule.waitUntil(5_000) { !has("Comments") }
    }

    @Test
    fun `the preview keeps its height while sites are still open`() {
        val repository = FakeCommentsRepository(done(group("reviews:7", listOf(comment("1")))))
        rule.setContent {
            MaterialTheme {
                Column {
                    TitleCommentsPreview(manga(), onOpen = {}, repository = repository)
                    Text("Below")
                }
            }
        }
        rule.waitUntil(5_000) { has("Text of 1") }
        rule.waitForIdle()
        val top = rule.onNodeWithText("Below").getUnclippedBoundsInRoot().top

        repository.comments.value = CommentsState(phase = CommentsState.Phase.PARTIAL)
        rule.waitUntil(5_000) { !has("Text of 1") }
        rule.waitForIdle()
        rule.onNodeWithText("Below").getUnclippedBoundsInRoot().top shouldBe top

        repository.comments.value = done()
        rule.waitUntil(5_000) { rule.onNodeWithText("Below").getUnclippedBoundsInRoot().top == 0.dp }
    }

    @Test
    fun `the preview asks again when the user renames the title, not when something else in it changes`() {
        fun named(name: String, writer: String, lastUpdate: Long) =
            spyk(manga().copy(lastUpdate = lastUpdate, ogAuthor = "Lee Writer")) {
                every { title } returns name
                every { author } returns writer
            }
        val repository = FakeCommentsRepository()
        repository.commentsOf = { subject ->
            done(group("reviews:7", listOf(comment("${subject.manga.title} by ${subject.manga.author}"))))
        }
        var shown by mutableStateOf(named("Silver Garden", "Lee Writer", lastUpdate = 1L))
        rule.setContent {
            MaterialTheme { TitleCommentsPreview(shown, onOpen = {}, repository = repository) }
        }
        rule.waitUntil(5_000) { has("Text of Silver Garden by Lee Writer") }

        shown = named("Silver Garden", "Lee Writer", lastUpdate = 2L)
        rule.waitForIdle()
        repository.observed.size shouldBe 1

        // Equal to the first one but for its name
        shown = named("Golden Garden", "Lee Writer", lastUpdate = 1L)
        rule.waitUntil(5_000) { has("Text of Golden Garden by Lee Writer") }
        has("Silver Garden") shouldBe false
        repository.observed.size shouldBe 2

        shown = named("Golden Garden", "Kim Writer", lastUpdate = 2L)
        rule.waitUntil(5_000) { has("Text of Golden Garden by Kim Writer") }
        repository.observed.size shouldBe 3
    }

    @Test
    fun `the button asks nothing before it is seen and keeps its height`() {
        val repository = FakeCommentsRepository(CommentsState())
        var inView by mutableStateOf(false)
        var opened = 0
        rule.setContent {
            MaterialTheme {
                ChapterCommentsButton(chapterSubject(), inView, onOpen = { opened++ }, repository = repository)
            }
        }
        rule.waitUntil(5_000) { has("Comments") }
        val height = rule.onNode(hasText("Comments")).fetchSemanticsNode().size.height
        repository.observed.shouldBeEmpty()

        inView = true
        // Unlike a look at the screen, a look at the repository doesn't make Compose take up the change
        rule.waitForIdle()
        rule.waitUntil(5_000) { repository.observed.size == 1 }
        repository.comments.value = done(group("toons:en", listOf(comment("1"))))
        rule.waitUntil(5_000) { has("Comments (40)") }
        val button = rule.onNodeWithText("Comments (40)")
        button.fetchSemanticsNode().size.height shouldBe height
        button.performClick()
        opened shouldBe 1
    }
}
