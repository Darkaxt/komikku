package eu.kanade.presentation.comments

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import eu.kanade.presentation.manga.components.ExpandableMangaDescription
import eu.kanade.presentation.reader.FullReaderBar
import eu.kanade.presentation.scores.ScoreTestSetup
import eu.kanade.tachiyomi.data.comments.Comment
import eu.kanade.tachiyomi.data.comments.CommentSiteState.Result
import eu.kanade.tachiyomi.data.comments.CommentSpan
import eu.kanade.tachiyomi.data.comments.CommentsPreferences
import eu.kanade.tachiyomi.data.comments.CommentsState
import eu.kanade.tachiyomi.data.comments.Episode
import eu.kanade.tachiyomi.data.comments.EpisodeWindow
import eu.kanade.tachiyomi.data.comments.Release
import eu.kanade.tachiyomi.data.comments.Translation
import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Draws the comments with the pictures of the scores, into build/score-pictures. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w1300dp-h1400dp-xhdpi")
class CommentsPicturesTest {
    private val rule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(ScoreTestSetup()).around(rule)

    private class Look(
        val name: String,
        val width: Int = 400,
        val height: Int = 860,
        val dark: Boolean = false,
        val fontScale: Float = 1f,
        val rtl: Boolean = false,
    )

    private val looks = listOf(
        Look("phone"),
        Look("phone-dark", dark = true),
        Look("phone-large-text", fontScale = 2f),
        Look("phone-rtl", rtl = true),
        Look("tablet", width = 1200, height = 800),
        Look("tablet-dark", width = 1200, height = 800, dark = true),
    )

    private val comments = listOf(
        comment(
            "1",
            block(words("Do you remember?"), quote = true),
            block(
                words("Slow start, but once "),
                CommentSpan.Hidden(1, listOf(words("the king falls"))),
                words(" it is "),
                CommentSpan.Text("great", bold = true),
                words(" and "),
                CommentSpan.Text("moving", italic = true),
                words(". See "),
                CommentSpan.Text("this page", link = "https://reader.test/page"),
                words("."),
                CommentSpan.Picture,
            ),
            replies = 3,
        ).copy(score = 90f, recommendation = Comment.Recommendation.YES),
        comment("2", block(words("정말 재미있어요")), language = "ko"),
        comment("3", spoiler = true).copy(score = 40f, recommendation = Comment.Recommendation.NO),
        comment("4", block(words("قصة جميلة جدا، والرسم رائع")), language = "ar"),
        comment("5", block(words((1..40).joinToString(" ") { "Sentence $it of a long review." }))),
        comment("6"),
    )

    private val full = done(
        group("reviews:7", comments),
        group("toons:en", comments.take(3), name = "Toons", ofChapter = true, picked = pickFrom),
    )

    private fun repository(state: CommentsState) = FakeCommentsRepository(state).apply {
        translationOf("2").value = Translation.Done("ko", listOf(block(words("This is really fun"))))
        translationOf("4").value = Translation.Offered(chooseLanguage = false)
        translationOf("6").value = Translation.Failed
    }

    private fun model(repository: FakeCommentsRepository, start: CommentsStart) = CommentsScreenModel(
        load = { start },
        repository = repository,
        preferences = CommentsPreferences(InMemoryPreferenceStore()),
        ioDispatcher = Dispatchers.Main.immediate,
    )

    private var shot by mutableStateOf<Pair<Look, @Composable () -> Unit>?>(null)

    private fun start() = rule.setContent {
        shot?.let { (look, content) ->
            key(look, content) {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, look.fontScale),
                    LocalLayoutDirection provides if (look.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    MaterialTheme(if (look.dark) darkColorScheme() else lightColorScheme()) {
                        Surface(Modifier.testTag("shot")) { content() }
                    }
                }
            }
        }
    }

    private fun draw(name: String, look: Look, ready: String? = null, content: @Composable () -> Unit) {
        shot = look to content
        rule.waitForIdle()
        if (ready != null) {
            rule.waitUntil(5_000) {
                rule.onAllNodesWithText(ready, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            rule.waitForIdle()
        }
        val file = File("build/score-pictures", "comments-$name-${look.name}.png")
        file.parentFile!!.mkdirs()
        rule.onNodeWithTag("shot").captureRoboImage(file)
    }

    private fun drawPage(name: String, look: Look, model: CommentsScreenModel) = draw(name, look) {
        Box(Modifier.size(look.width.dp, look.height.dp)) { CommentsScreenContent(model, navigateUp = {}) }
    }

    @Test
    fun page() {
        start()
        looks.forEach { drawPage("page", it, model(repository(full), titleStart())) }
    }

    @Test
    fun sheet() {
        start()
        looks.forEach { look ->
            val model = model(repository(done(full.groups[1])), chapterStart())
            draw("sheet", look) {
                Box(Modifier.size(minOf(look.width, 460).dp, look.height.dp)) { CommentsSheetContent(model, {}) }
            }
        }
    }

    @Test
    fun states() {
        start()
        val states = mapOf(
            "loading" to CommentsState(),
            "none" to done(),
            "no-chapter" to done(sites = listOf(siteState(Result.NO_CHAPTER, pickFrom))),
            "chosen-none" to done(sites = listOf(siteState(Result.EMPTY, picked = pickFrom))),
            "chosen-unreachable" to done(sites = listOf(siteState(Result.FAILED, picked = pickFrom))),
            "site-unreachable" to done(sites = listOf(siteState(Result.FAILED))),
            "site-slow" to done(sites = listOf(siteState(Result.PENDING))),
            "older" to done(group("reviews:7", comments, stale = true)),
            "server-unreachable" to CommentsState(phase = CommentsState.Phase.UNREACHABLE),
            "offline" to CommentsState(phase = CommentsState.Phase.OFFLINE),
        )
        states.forEach { (name, state) ->
            looks.forEach { drawPage("state-$name", it, model(repository(state), chapterStart())) }
        }
    }

    @Test
    fun choices() {
        start()
        looks.forEach { look ->
            val chapters = model(repository(full), chapterStart())
            chapters.openChapters()
            drawPage("chapters", look, chapters)

            val repository = repository(full)
            val releases = (1..100).map { Release("en · Group $it", 200 - it) }
            repository.onEpisodes = { _, _, release ->
                val episodes = (1..30).map { Episode("e$it", it.toDouble(), "Episode $it", 1_797_408_000_000L) }
                EpisodeWindow(episodes, 0, 30, if (release == null) releases else emptyList())
            }
            val model = model(repository, chapterStart())
            rule.waitForIdle()
            rule.runOnUiThread { model.openEpisodes(pickFrom, "Toons") }
            drawPage("releases", look, model)
            rule.runOnUiThread { model.picker.chooseRelease(releases.first()) }
            drawPage("episodes", look, model)
        }
    }

    @Test
    fun places() {
        start()
        looks.forEach { look ->
            val preview = repository(done(group("reviews:7", comments)))
            draw("preview", look, ready = "Slow start") {
                Column(Modifier.width(look.width.dp)) {
                    TitleCommentsPreview(manga(), onOpen = {}, repository = preview)
                }
            }
            val button = repository(done(group("toons:en", comments, name = "Toons")))
            draw("button", look, ready = "Comments (40)") {
                ChapterCommentsButton(chapterSubject(), inView = true, onOpen = {}, repository = button)
            }
        }
    }

    /** With every button, on a narrow phone and where they fit. */
    @Test
    fun readerBar() {
        start()
        looks.forEach { look ->
            draw("reader-bar", look) { FullReaderBar(Modifier.width(look.width.dp)) }
        }
        draw("reader-bar", Look("phone-320")) { FullReaderBar(Modifier.width(320.dp)) }
    }

    /** The description and what follows it, as wide as the title page has them. */
    @Test
    fun titlePage() {
        start()
        looks.forEach { look ->
            val repository = repository(done(group("reviews:7", comments)))
            draw("title-page", look, ready = "Slow start") {
                Column(Modifier.width(minOf(look.width, 450).dp)) {
                    ExpandableMangaDescription(
                        defaultExpandState = false,
                        description = "A tower no one has left. A young climber looks for the friend who went in first, " +
                            "and finds that every floor asks for something else. What it takes, it keeps.",
                        tagsProvider = { listOf("Action", "Adventure", "Fantasy") },
                        notes = "",
                        onTagSearch = {},
                        onCopyTagToClipboard = {},
                        onEditNotes = {},
                        searchMetadataChips = null,
                        doSearch = { _, _ -> },
                    )
                    TitleCommentsPreview(manga(), onOpen = {}, repository = repository)
                }
            }
        }
    }

    @Test
    fun settings() {
        start()
        looks.forEach { look ->
            draw("settings-sites", look) {
                Column(Modifier.width(look.width.dp)) {
                    CommentSites(FakeCommentsRepository().sites.value, onChange = {})
                    CommentSites(emptyList(), onChange = {})
                }
            }
        }
    }
}
