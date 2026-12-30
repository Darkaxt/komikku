package eu.kanade.tachiyomi.ui.reader.comments

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.viewpager.widget.ViewPager
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.connections.service.ConnectionsPreferences
import eu.kanade.presentation.comments.comment
import eu.kanade.presentation.comments.done
import eu.kanade.presentation.comments.group
import eu.kanade.presentation.comments.loadChapterPage
import eu.kanade.presentation.scores.ScoreTestSetup
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.comments.CommentsPlace
import eu.kanade.tachiyomi.data.comments.CommentsRepository
import eu.kanade.tachiyomi.data.comments.CommentsSubject
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.databinding.ReaderActivityBinding
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.ui.reader.viewer.pager.L2RPagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.pager.Pager
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.pager.R2LPagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.pager.VerticalPagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonViewer
import exh.source.EH_SOURCE_ID
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addFactory
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.concurrent.TimeUnit

/** The real viewers in each reading mode, and which questions reach the repository. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w400dp-h800dp-mdpi")
class ReaderCommentsTest(private val mode: Mode) {

    enum class Mode(val create: (ReaderActivity) -> Viewer) {
        LEFT_TO_RIGHT({ L2RPagerViewer(it) }),
        RIGHT_TO_LEFT({ R2LPagerViewer(it) }),
        VERTICAL({ VerticalPagerViewer(it) }),
        LONG_STRIP({ WebtoonViewer(it) }),
        LONG_STRIP_WITH_GAPS({ WebtoonViewer(it, isContinuous = false) }),
    }

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(ScoreTestSetup()).around(composeRule)

    private val scope = MainScope()
    private val repository = RecordingCommentsRepository()
    private val readerViewModel = mockk<ReaderViewModel>(relaxed = true)
    private lateinit var preferences: ReaderPreferences
    private lateinit var reader: ReaderActivity
    private lateinit var comments: ReaderComments
    private lateinit var viewer: Viewer

    private val titles = listOf(11L, 12L).associateWith { Manga.create().copy(id = it, source = it, url = "/$it") }

    /** Not a state flow, which would drop a title that differs only in the user's name for it. */
    private val titlesNow = titles.mapValues { (_, title) ->
        MutableSharedFlow<Manga>(1, onBufferOverflow = BufferOverflow.DROP_OLDEST).apply { tryEmit(title) }
    }
    private var galleries = emptySet<Long>()
    private val titlesAsked = mutableListOf<Long>()
    private val stored = listOf(
        chapter(id = 1, title = 11, number = 1.1),
        chapter(id = 2, title = 12, number = 2.0),
        chapter(id = 3, title = 11, number = 3.0),
    )

    @Before
    fun setUp() {
        val store = Injekt.get<PreferenceStore>()
        preferences = ReaderPreferences(store).apply {
            // Kept from one test to the next, as Injekt keeps the store it was given first
            alwaysShowChapterTransition.set(true)
            showNavigationOverlayNewUser.set(false)
            pageTransitionsPager.set(false)
            pageTransitionsWebtoon.set(false)
            readerTheme.set(BLACK)
        }
        val basePreferences = BasePreferences(composeRule.activity, store)
        val connectionsPreferences = ConnectionsPreferences(store)
        val sourceManager = mockk<SourceManager>(relaxed = true)
        val downloadManager = mockk<DownloadManager>(relaxed = true)
        // Not addSingleton, which keeps the instance of an earlier test in the same JVM
        Injekt.addFactory<ReaderPreferences> { preferences }
        Injekt.addFactory<BasePreferences> { basePreferences }
        Injekt.addFactory<ConnectionsPreferences> { connectionsPreferences }
        Injekt.addFactory<SourceManager> { sourceManager }
        Injekt.addFactory<DownloadManager> { downloadManager }
        Injekt.addFactory<CommentsRepository> { repository }

        val chapters = mockk<ChapterRepository> {
            coEvery { getChapterByMangaId(any(), any()) } answers { stored.filter { it.mangaId == firstArg<Long>() } }
        }
        val getChapters = GetChaptersByMangaId(chapters)
        val getManga = GetManga(
            mockk<MangaRepository> {
                coEvery { getMangaById(any()) } answers { titlesNow.getValue(firstArg()).replayCache.last() }
                coEvery { getMangaByIdAsFlow(any()) } answers { titlesNow.getValue(firstArg()) }
            },
        )
        Injekt.addFactory<GetChaptersByMangaId> { getChapters }
        Injekt.addFactory<GetManga> { getManga }
        composeRule.runOnUiThread {
            comments = ReaderComments(scope, ::titleOf, getChapters, getManga, repository)
            every { readerViewModel.comments } returns comments
            every { readerViewModel.manga } returns titles.getValue(11)
            every { readerViewModel.state } returns MutableStateFlow(ReaderViewModel.State())

            // Not created: only the viewers and what they call are under test
            reader = Robolectric.buildActivity(ReaderActivity::class.java).get()
            ReaderActivity::class.java.getDeclaredField("viewModel\$delegate").apply { isAccessible = true }
                .set(reader, lazyOf(readerViewModel))
            val themed = ContextThemeWrapper(reader, R.style.Theme_Tachiyomi)
            reader.binding = ReaderActivityBinding.inflate(LayoutInflater.from(themed))
        }
    }

    @After
    fun tearDown() {
        composeRule.runOnUiThread {
            if (::viewer.isInitialized) viewer.destroy()
            scope.cancel()
        }
    }

    @Test
    fun `asks for the finished chapter once its page is in view, not when it is prepared`() {
        val (first, second) = readerChapters()
        open(ViewerChapters(first, null, second), at = first.pages!!.last())
        awaitSubjectOf(first)
        repository.questions shouldBe emptyList()

        forward()
        subject().chapter.id shouldBe 1
        awaitOpen(1)
        viewer.chapterInView() shouldBe first
    }

    @Test
    fun `after a sync renames the title the count asks by the name the sheet opens with`() {
        val (first, second) = readerChapters()
        open(ViewerChapters(first, null, second), at = first.pages!!.last())
        awaitSubjectOf(first)
        val siblings = comments.remembered(first)!!.siblings
        rename("Golden Garden")
        composeRule.waitUntil(10_000) { comments.remembered(first)!!.manga.title == "Golden Garden" }
        settle()
        // The page is only prepared
        repository.questions shouldBe emptyList()

        forward()
        awaitOpen(1)
        repository.questions.map { it.manga.title } shouldBe listOf("Golden Garden")

        // In view, and nothing but the name differs
        rename("Silver Garden")
        composeRule.waitUntil(10_000) {
            settle()
            repository.questions.size == 2
        }
        awaitOpen(1)
        subject().siblings shouldBeSameInstanceAs siblings
        val sheet = runBlocking { loadChapterPage(mangaId = 11, chapterId = 1) }!!
        subject().manga.title shouldBe "Silver Garden"
        sheet.subject.manga.title shouldBe "Silver Garden"
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a page in view waits for the name the title has now, with its button already there`() {
        val (first, second) = readerChapters()
        val chapters = ViewerChapters(first, null, second)
        titlesNow.getValue(11).resetReplayCache()
        // The second time the chapters of the title are known already
        repeat(2) {
            open(chapters, at = first.pages!!.last())
            awaitSubjectOf(first)
            forward()
            viewer.chapterInView() shouldBe first
            buttons() shouldBe 1
            repository.questions shouldBe emptyList()
            if (it == 0) composeRule.runOnUiThread { viewer.destroy() }
        }

        rename("Golden Garden")
        awaitOpen(1)
        repository.questions.map { it.manga.title } shouldBe listOf("Golden Garden")
    }

    @Test
    fun `asks nothing while the reader is still moving`() {
        val (first, second) = readerChapters()
        open(ViewerChapters(first, null, second), at = first.pages!!.last())
        awaitSubjectOf(first)
        val pages = viewer as? PagerViewer ?: return
        composeRule.runOnUiThread {
            pages.transitionInView.onPageScrollStateChanged(ViewPager.SCROLL_STATE_SETTLING)
        }
        forward()
        repository.questions shouldBe emptyList()
        composeRule.runOnUiThread { pages.transitionInView.onPageScrollStateChanged(ViewPager.SCROLL_STATE_IDLE) }
        settle()
        subject().chapter.id shouldBe 1
    }

    @Test
    fun `leaving the page ends its question`() {
        val (first, second) = readerChapters()
        open(ViewerChapters(first, null, second), at = first.pages!!.last())
        awaitSubjectOf(first)
        forward()
        awaitOpen(1)
        forward(screens = 1.5f)
        awaitOpen(0)
        viewer.chapterInView() shouldBe second
    }

    @Test
    fun `after the last chapter there is the button too`() {
        val last = readerChapters().last()
        open(ViewerChapters(last, null, null), at = last.pages!!.last())
        awaitSubjectOf(last)
        forward()
        subject().chapter.id shouldBe 3
        buttons() shouldBe 1
    }

    @Test
    fun `going backwards there is no button and no question`() {
        val (first, second) = readerChapters()
        open(ViewerChapters(second, first, null), at = second.pages!!.first())
        backward()
        buttons() shouldBe 0
        repository.questions shouldBe emptyList()
        (titles.keys.first() in titlesAsked) shouldBe false
    }

    @Test
    fun `without a page between the chapters none appears`() {
        preferences.alwaysShowChapterTransition.set(false)
        val (first, second) = readerChapters()
        open(ViewerChapters(first, null, second), at = first.pages!!.last())
        forward(screens = 1.5f)
        viewer.chapterInView() shouldBe second
        (titles.keys.first() in titlesAsked) shouldBe false
        repository.questions shouldBe emptyList()
    }

    @Test
    fun `the title and its chapters are those the chapter comes from`() {
        val (_, second, third) = readerChapters()
        open(ViewerChapters(second, null, third), at = second.pages!!.last())
        awaitSubjectOf(second)
        forward()
        subject().manga.id shouldBe 12
        subject().siblings.map { it.id } shouldBe listOf(2L)
    }

    @Test
    fun `a gallery in a merged title has no button, and the bar follows the chapter in view`() {
        galleries = setOf(12L)
        val (_, second, third) = readerChapters()
        open(ViewerChapters(second, null, third), at = second.pages!!.last())
        // As the reader's bar does
        val offered = derivedStateOf { comments.isOfferedFor(viewer.chapterInView()) }
        offered.value shouldBe false
        forward()
        viewer.chapterInView() shouldBe second
        buttons() shouldBe 0
        repository.questions shouldBe emptyList()
        offered.value shouldBe false
        forward(screens = 1.5f)
        viewer.chapterInView() shouldBe third
        offered.value shouldBe true
    }

    @Test
    fun `a chapter keeps the number it has at its source`() {
        val (first, second) = readerChapters()
        open(ViewerChapters(first, null, second), at = first.pages!!.last())
        awaitSubjectOf(first)
        val subject = comments.remembered(first)!!
        subject.chapter.chapterNumber shouldBe 1.1
        subject.siblings.map { it.id } shouldContainExactlyInAnyOrder listOf(1L, 3L)
    }

    @Test
    fun `with the place switched off nothing is shown, asked or read`() {
        repository.shown.getValue(CommentsPlace.READER).value = false
        val (first, second) = readerChapters()
        open(ViewerChapters(first, null, second), at = first.pages!!.last())
        forward()
        buttons() shouldBe 0
        repository.questions shouldBe emptyList()
        titlesAsked shouldBe emptyList()
    }

    @Test
    fun `a tap on the button opens the comments and leaves page and menu alone`() {
        val (first, second) = readerChapters()
        open(ViewerChapters(first, null, second), at = first.pages!!.last())
        awaitSubjectOf(first)
        forward()
        val before = currentPage()
        tapButton()

        verify(exactly = 1) { readerViewModel.openCommentsDialog(subject()) }
        verify(exactly = 0) { readerViewModel.showMenus(any()) }
        (currentPage() === before) shouldBe true
        (viewer as? PagerViewer)?.let {
            // The next tap is the reader's again
            Pager::class.java.getDeclaredField("isGestureDetectorEnabled").apply { isAccessible = true }
                .getBoolean(it.pager) shouldBe true
        }
    }

    @Test
    fun `turning the device ends the question of the old page and keeps the chapter`() {
        val (first, second) = readerChapters()
        val chapters = ViewerChapters(first, null, second)
        open(chapters, at = first.pages!!.last())
        awaitSubjectOf(first)
        forward()
        awaitOpen(1)

        composeRule.runOnUiThread { viewer.destroy() }
        open(chapters, at = first.pages!!.last())
        awaitOpen(0)
        viewer.chapterInView() shouldBe first
        repository.questions.size shouldBe 1
        forward()
        awaitOpen(1)
        repository.questions.toSet().size shouldBe 1
    }

    /** Into build/score-pictures, on the reader's black and white backgrounds. */
    @Test
    @Config(qualifiers = "w400dp-h800dp-xhdpi")
    fun `pictures of the page between chapters`() {
        val name = when (mode) {
            Mode.LEFT_TO_RIGHT -> "paged"
            Mode.LONG_STRIP -> "strip"
            else -> return
        }
        repository.answer = done(group("toons:en", listOf(comment("1")), ofChapter = true))
        listOf(WHITE to "phone", BLACK to "phone-dark").forEach { (theme, look) ->
            preferences.readerTheme.set(theme)
            val (first, second) = readerChapters()
            open(ViewerChapters(first, null, second), at = first.pages!!.last())
            awaitSubjectOf(first)
            forward()
            composeRule.waitUntil(10_000) {
                settle()
                buttonNodes().fetchSemanticsNodes().any { node -> "(40)" in node.config.toString() }
            }
            composeRule.runOnUiThread {
                val screen = composeRule.activity.findViewById<View>(android.R.id.content)
                val picture = Bitmap.createBitmap(screen.width, screen.height, Bitmap.Config.ARGB_8888)
                // As the activity colours the container behind the viewer
                picture.eraseColor(if (theme == WHITE) Color.WHITE else Color.BLACK)
                screen.draw(Canvas(picture))
                val file = File("build/score-pictures", "comments-between-chapters-$name-$look.png")
                file.parentFile!!.mkdirs()
                file.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
                viewer.destroy()
            }
        }
    }

    /** The first thing done for a chapter's button, on the main thread. */
    private fun titleOf(id: Long): Manga? {
        titlesAsked += id
        return titles[id]?.let { if (id in galleries) it.copy(source = EH_SOURCE_ID) else it }
    }

    /** Custom names are not a part of what makes titles equal. */
    private fun rename(name: String) {
        val title = titles.getValue(11)
        titlesNow.getValue(11).tryEmit(spyk(title) { every { this@spyk.title } returns name })
    }

    private fun readerChapters() = stored.map { chapter ->
        ReaderChapter(chapter).apply {
            val pages = List(2) { index -> ReaderPage(index).also { it.chapter = this } }
            state = ReaderChapter.State.Loaded(pages)
        }
    }

    private fun open(chapters: ViewerChapters, at: ReaderPage) {
        composeRule.runOnUiThread {
            chapters.currChapter.requestedPage = at.index
            viewer = mode.create(reader)
            composeRule.activity.setContentView(viewer.getView())
        }
        // The settings reach the viewer's configuration
        settle()
        composeRule.runOnUiThread { viewer.setChapters(chapters) }
        settle()
    }

    private fun forward(screens: Float = 0.5f) = move(screens)

    private fun backward() = move(-0.5f)

    /** One page in the pager, a part of the screen in the strip. */
    private fun move(screens: Float) {
        composeRule.runOnUiThread {
            when (val viewer = viewer) {
                is PagerViewer -> if (screens > 0) viewer.moveToNext() else viewer.moveToPrevious()
                is WebtoonViewer -> viewer.recycler.scrollBy(0, (viewer.recycler.height * screens).toInt())
            }
        }
        settle()
    }

    private fun currentPage() = (viewer as? PagerViewer)?.currentPage ?: (viewer as? WebtoonViewer)?.currentPage

    private fun buttons() = buttonNodes().fetchSemanticsNodes().size

    private fun buttonNodes() =
        composeRule.onAllNodesWithText("Comments", substring = true, ignoreCase = true, useUnmergedTree = true)

    private fun subject() = repository.questions.last() as CommentsSubject.Chapter

    /** The page is prepared: its button knows what it belongs to. */
    private fun awaitSubjectOf(chapter: ReaderChapter) {
        composeRule.waitUntil(10_000) { comments.remembered(chapter) != null }
        settle()
    }

    private fun awaitOpen(questions: Int) = composeRule.waitUntil(10_000) { repository.open == questions }

    private fun settle() {
        composeRule.waitForIdle()
        shadowOf(composeRule.activity.mainLooper).idle()
        composeRule.waitForIdle()
    }

    private fun tapButton() {
        val view = viewer.getView()
        val button = buttonNodes().fetchSemanticsNodes().single().let { node ->
            // Not boundsInWindow: Compose may still know the place from before the strip was scrolled
            val page = (node.root as ViewRootForTest).view
            val inWindow = IntArray(2).also(page::getLocationInWindow)
            val origin = IntArray(2).also(view::getLocationInWindow)
            node.boundsInRoot.center + Offset(
                (inWindow[0] - origin[0]).toFloat(),
                (inWindow[1] - origin[1]).toFloat(),
            )
        }
        withClue("the button is on the screen, at $button") {
            (button.x > 0 && button.x < view.width && button.y > 0 && button.y < view.height) shouldBe true
        }
        composeRule.runOnUiThread {
            val start = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(
                    start,
                    start + if (action == MotionEvent.ACTION_UP) 50 else 0,
                    action,
                    button.x,
                    button.y,
                    0,
                )
                view.dispatchTouchEvent(event)
                event.recycle()
            }
        }
        // Long enough for the reader to be sure that it was a single tap
        shadowOf(composeRule.activity.mainLooper).idleFor(1, TimeUnit.SECONDS)
        settle()
    }

    private fun chapter(id: Long, title: Long, number: Double) =
        Chapter.create().copy(id = id, mangaId = title, url = "/$title/$id", name = "Part $id", chapterNumber = number)

    companion object {
        private const val WHITE = 0
        private const val BLACK = 1

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes() = Mode.entries.map { arrayOf<Any>(it) }
    }
}
