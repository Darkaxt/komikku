package eu.kanade.presentation.comments

import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.tachiyomi.data.comments.CommentOrder
import eu.kanade.tachiyomi.data.comments.CommentPage
import eu.kanade.tachiyomi.data.comments.CommentsPreferences
import eu.kanade.tachiyomi.data.comments.CommentsState
import eu.kanade.tachiyomi.data.comments.CommentsSubject
import eu.kanade.tachiyomi.data.comments.Episode
import eu.kanade.tachiyomi.data.comments.EpisodeWindow
import eu.kanade.tachiyomi.data.comments.Release
import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CommentsScreenModelTest {
    private val reviews = group("reviews:7", listOf(comment("1", replies = 2), comment("2")), next = "p2")
    private val toons = group("toons:en", listOf(comment("t1")), name = "Toons", ofChapter = true)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.model(
        repository: FakeCommentsRepository,
        start: CommentsStart? = titleStart(),
    ): CommentsScreenModel {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val preferences = CommentsPreferences(InMemoryPreferenceStore())
        return CommentsScreenModel({ start }, repository, preferences, dispatcher).also { runCurrent() }
    }

    private val CommentsScreenModel.shown get() = state.value.run { listOf(group!!).items.map { it.id } }

    @Test
    fun `a site that answers late does not take away the comments being read`() = runTest {
        val repository = FakeCommentsRepository(done(reviews).copy(phase = CommentsState.Phase.PARTIAL))
        val model = model(repository)
        repository.comments.value = done(toons, reviews)
        runCurrent()
        model.state.value.group?.ref shouldBe reviews.ref
    }

    @Test
    fun `pages follow each other without doubles`() = runTest {
        val repository = FakeCommentsRepository(done(reviews))
        repository.onPage = { _, _, _ -> CommentPage.Loaded(listOf(comment("2"), comment("3")), null) }
        val model = model(repository)
        model.loadMore()
        model.loadMore()
        runCurrent()
        model.shown shouldContainExactly listOf("1", "2", "3")
        repository.pages shouldContainExactly listOf("reviews:7 best p2 null")
    }

    @Test
    fun `a failed page is asked again only by the user`() = runTest {
        val repository = FakeCommentsRepository(done(reviews))
        val model = model(repository)
        model.loadMore()
        runCurrent()
        model.loadMore()
        runCurrent()
        repository.pages.size shouldBe 1
        model.loadMore(again = true)
        runCurrent()
        repository.pages.size shouldBe 2
        model.shown shouldContainExactly listOf("1", "2")
    }

    @Test
    fun `a site that forgets every place is not asked without end`() = runTest {
        val repository = FakeCommentsRepository(done(reviews))
        repository.onPage = { _, cursor, _ ->
            if (cursor == null) CommentPage.Loaded(listOf(comment("9")), "p2") else CommentPage.StartAgain
        }
        val model = model(repository)
        model.loadMore()
        runCurrent()
        model.shown shouldContainExactly listOf("9")
        model.loadMore()
        runCurrent()
        model.loadMore()
        runCurrent()
        repository.pages.size shouldBe 3
        model.state.value.listOf(reviews).failed shouldBe true
    }

    @Test
    fun `an answer to the order left before is not shown`() = runTest {
        val late = CompletableDeferred<CommentPage>()
        val repository = FakeCommentsRepository(done(reviews))
        repository.onPage = { _, _, _ -> late.await() }
        val model = model(repository)
        model.selectOrder(CommentOrder.NEWEST)
        runCurrent()
        model.selectOrder(CommentOrder.BEST)
        late.complete(CommentPage.Loaded(listOf(comment("late")), null))
        runCurrent()
        model.shown shouldContainExactly listOf("1", "2")
    }

    @Test
    fun `an answer after a correction is not shown`() = runTest {
        val late = CompletableDeferred<CommentPage>()
        val repository = FakeCommentsRepository(done(reviews))
        repository.onPage = { _, _, _ -> late.await() }
        val model = model(repository)
        model.loadMore()
        runCurrent()
        repository.comments.value = CommentsState()
        runCurrent()
        repository.comments.value = done(reviews)
        late.complete(CommentPage.Loaded(listOf(comment("late")), null))
        runCurrent()
        model.shown shouldContainExactly listOf("1", "2")
        model.state.value.listOf(reviews).loading shouldBe false
    }

    @Test
    fun `replies unfold once and fold again`() = runTest {
        val repository = FakeCommentsRepository(done(reviews))
        repository.onPage = { _, _, _ -> CommentPage.Loaded(listOf(comment("1-1")), null) }
        val model = model(repository)
        val parent = reviews.items.first()
        repeat(3) {
            model.toggleReplies(parent)
            runCurrent()
        }
        repository.pages shouldContainExactly listOf("reviews:7 best null 1")
        model.state.value.listOf(reviews).replies["1"]?.open shouldBe true
    }

    @Test
    fun `a chapter of a merged title brings the chapters of its own title only`() = runTest {
        val other = manga(2L, "Other source")
        val choices = listOf(
            ChapterChoice(manga(), chapter(1L)),
            ChapterChoice(other, chapter(2L, mangaId = 2L)),
            ChapterChoice(other, chapter(3L, mangaId = 2L)),
        )
        val repository = FakeCommentsRepository()
        val model = model(repository, titleStart(choices))
        model.showChapter(choices[1])
        runCurrent()
        val subject = repository.observed.last() as CommentsSubject.Chapter
        subject.manga shouldBe other
        subject.siblings.map { it.id } shouldContainExactly listOf(2L, 3L)
        model.showTitle()
        runCurrent()
        (repository.observed.last() is CommentsSubject.Title) shouldBe true
    }

    @Test
    fun `the release comes first, then its episodes in both directions`() = runTest {
        val repository = FakeCommentsRepository()
        val releases = listOf(Release("en · Group", 120))
        repository.onEpisodes = { near, start, release ->
            val from = start ?: 60.takeIf { near != null } ?: 0
            val episodes = (from until minOf(from + 50, 120))
                .map { Episode("e$it", it + 1.0, "Episode ${it + 1}", null) }
            EpisodeWindow(episodes, from, 120, if (release == null) releases else emptyList())
        }
        val model = model(repository, chapterStart())
        model.openEpisodes(pickFrom, "Toons")
        runCurrent()
        model.picker.state.value!!.choosesRelease shouldBe true
        model.picker.chooseRelease(releases.first())
        runCurrent()
        model.picker.loadMore(EpisodePart.EARLIER)
        runCurrent()
        model.picker.loadMore(EpisodePart.LATER)
        runCurrent()
        model.picker.loadMore(EpisodePart.EARLIER)
        runCurrent()
        val picker = model.picker.state.value!!
        picker.start shouldBe 0
        picker.episodes.map { it.id } shouldContainExactly (0 until 120).map { "e$it" }
        repository.episodeQuestions shouldContainExactly listOf(
            "7.0 null null",
            "7.0 null en · Group",
            "null 10 en · Group",
            "null 110 en · Group",
            "null 0 en · Group",
        )
        model.back()
        model.state.value.view shouldBe CommentsView.EPISODES
        model.back()
        model.state.value.view shouldBe CommentsView.COMMENTS
    }

    @Test
    fun `an episode is picked, also when the page closes at once, and removed`() = runTest {
        val repository = FakeCommentsRepository()
        val model = model(repository, chapterStart())
        model.openEpisodes(pickFrom, "Toons")
        model.pick(Episode("e2", 2.0, "Episode 2", null))
        // As closing the page does, for this model only: outside a screen all models share one scope
        model.screenModelScope.coroutineContext.cancelChildren()
        runCurrent()
        repository.picks shouldContainExactly listOf("toons 7 e2")

        val again = model(repository, chapterStart())
        again.removePick(pickFrom)
        runCurrent()
        repository.picks.last() shouldBe "toons 7 removed"
    }

    @Test
    fun `without a title nothing is asked`() = runTest {
        val repository = FakeCommentsRepository()
        val model = model(repository, start = null)
        repository.observed.shouldBeEmpty()
        model.state.value.comments.phase shouldBe CommentsState.Phase.UNAVAILABLE
    }
}
