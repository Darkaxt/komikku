package eu.kanade.presentation.comments

import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.tachiyomi.data.comments.CommentOrder
import eu.kanade.tachiyomi.data.comments.CommentPage
import eu.kanade.tachiyomi.data.comments.CommentSiteState.Result
import eu.kanade.tachiyomi.data.comments.CommentsPreferences
import eu.kanade.tachiyomi.data.comments.CommentsState
import eu.kanade.tachiyomi.data.comments.CommentsSubject
import eu.kanade.tachiyomi.data.comments.Episode
import eu.kanade.tachiyomi.data.comments.EpisodeWindow
import eu.kanade.tachiyomi.data.comments.Release
import eu.kanade.tachiyomi.data.comments.Translation
import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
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
    fun `a place the site forgot is never asked for again`() = runTest {
        val repository = FakeCommentsRepository(done(reviews))
        repository.onPage = { _, cursor, _ ->
            if (cursor == null) CommentPage.Failed(false) else CommentPage.StartAgain
        }
        val model = model(repository)
        model.loadMore()
        runCurrent()
        model.state.value.listOf(reviews).failed shouldBe true
        model.shown shouldContainExactly listOf("1", "2")

        repository.onPage = { _, _, _ -> CommentPage.Loaded(listOf(comment("9")), null) }
        model.loadMore(again = true)
        runCurrent()
        model.shown shouldContainExactly listOf("9")
        repository.pages shouldContainExactly
            listOf("reviews:7 best p2 null", "reviews:7 best null null", "reviews:7 best null null")
    }

    @Test
    fun `a second forgotten place leads to the first page too`() = runTest {
        val repository = FakeCommentsRepository(done(reviews))
        repository.onPage = { _, cursor, _ ->
            if (cursor == null) CommentPage.Loaded(listOf(comment("9")), "dead") else CommentPage.StartAgain
        }
        val model = model(repository)
        repeat(2) {
            model.loadMore()
            runCurrent()
        }
        model.loadMore(again = true)
        runCurrent()
        repository.pages.last() shouldBe "reviews:7 best null null"
        model.shown shouldContainExactly listOf("9")
    }

    @Test
    fun `replies whose place is forgotten start anew`() = runTest {
        val repository = FakeCommentsRepository(done(reviews))
        repository.onPage = { _, _, _ -> CommentPage.Loaded(listOf(comment("old")), "r2") }
        val model = model(repository)
        val parent = reviews.items.first()
        model.toggleReplies(parent)
        runCurrent()

        repository.onPage = { _, cursor, _ ->
            if (cursor == null) CommentPage.Failed(false) else CommentPage.StartAgain
        }
        model.loadMoreReplies(parent)
        runCurrent()
        model.state.value.listOf(reviews).replies["1"]?.failed shouldBe true

        repository.onPage = { _, _, _ -> CommentPage.Loaded(listOf(comment("new")), null) }
        model.loadMoreReplies(parent)
        runCurrent()
        model.state.value.listOf(reviews).replies["1"]?.items?.map { it.id } shouldBe listOf("new")
        repository.pages shouldContainExactly listOf(
            "reviews:7 best null 1",
            "reviews:7 best r2 1",
            "reviews:7 best null 1",
            "reviews:7 best null 1",
        )
        model.shown shouldContainExactly listOf("1", "2")
    }

    @Test
    fun `try again works after the comments ended with an error`() = runTest {
        val repository = FakeCommentsRepository(done(reviews))
        repository.observeFailure = IllegalStateException("broken")
        val model = model(repository)
        model.state.value.comments.phase shouldBe CommentsState.Phase.UNREACHABLE

        repository.observeFailure = null
        model.refresh()
        runCurrent()
        model.shown shouldContainExactly listOf("1", "2")
        repository.observed.size shouldBe 2
        model.refresh()
        runCurrent()
        repository.observed.size shouldBe 2
        repository.refreshes shouldBe 2
    }

    @Test
    fun `only an answer of the server drops what was loaded`() = runTest {
        val repository = FakeCommentsRepository(done(reviews))
        repository.onPage = { _, _, parent ->
            CommentPage.Loaded(listOf(comment(if (parent == null) "3" else "1-1")), null)
        }
        val model = model(repository)
        model.loadMore()
        model.toggleReplies(reviews.items.first())
        runCurrent()

        val answer = CompletableDeferred<Boolean>()
        repository.onRefresh = { answer.await() }
        model.refresh()
        runCurrent()
        model.state.value.refreshing shouldBe true
        answer.complete(false)
        runCurrent()
        model.state.value.refreshing shouldBe false
        model.shown shouldContainExactly listOf("1", "2", "3")
        model.state.value.listOf(reviews).replies["1"]?.items?.map { it.id } shouldBe listOf("1-1")

        repository.onRefresh = { true }
        model.refresh()
        runCurrent()
        model.state.value.refreshing shouldBe false
        model.shown shouldContainExactly listOf("1", "2")
        model.state.value.listOf(reviews).replies.isEmpty() shouldBe true
    }

    @Test
    fun `a translation that breaks says so and can be tried again`() = runTest {
        val repository = FakeCommentsRepository(done(reviews))
        repository.translationFailure = IllegalStateException("broken")
        val model = model(repository)
        val comment = reviews.items.first()
        val seen = mutableListOf<Translation>()
        backgroundScope.launch { model.translation(reviews.ref, comment).collect { seen += it } }
        runCurrent()
        seen shouldContainExactly listOf(Translation.Failed)

        repository.translationFailure = null
        repository.translationOf("1").value = Translation.Running
        model.translate(reviews.ref, comment)
        runCurrent()
        seen shouldContainExactly listOf(Translation.Failed, Translation.Running)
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
    fun `an open list of episodes closes once it is offered no more`() = runTest {
        val offered = done(sites = listOf(siteState(Result.NO_CHAPTER, pickFrom)))
        val gone = listOf(
            CommentsState(phase = CommentsState.Phase.UNAVAILABLE),
            done(sites = listOf(siteState(Result.NO_CHAPTER, pickFrom.copy(match = "another server")))),
            done(reviews),
            CommentsState(),
        )
        gone.forEach { now ->
            val repository = FakeCommentsRepository(offered)
            var cancelled = false
            repository.onEpisodes = { _, _, _ ->
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            val model = model(repository, chapterStart())
            model.openEpisodes(pickFrom, "Toons")
            runCurrent()

            repository.comments.value = now
            runCurrent()
            model.state.value.view shouldBe CommentsView.COMMENTS
            model.picker.state.value shouldBe null
            cancelled shouldBe true
            model.picker.loadMore(EpisodePart.LATER, again = true)
            model.pick(Episode("e2", 2.0, "Episode 2", null))
            runCurrent()
            repository.episodeQuestions.size shouldBe 1
            repository.picks.shouldBeEmpty()
        }
    }

    @Test
    fun `an open list of episodes stays while it is offered or nobody answers`() = runTest {
        val repository = FakeCommentsRepository(done(sites = listOf(siteState(Result.NO_CHAPTER, pickFrom))))
        val model = model(repository, chapterStart())
        model.openEpisodes(pickFrom, "Toons")
        runCurrent()
        listOf(
            CommentsState(phase = CommentsState.Phase.UNREACHABLE),
            CommentsState(phase = CommentsState.Phase.OFFLINE),
            done(sites = listOf(siteState(Result.EMPTY, picked = pickFrom))),
            done(group("toons:en", listOf(comment("t1")), ofChapter = true, picked = pickFrom)),
        ).forEach {
            repository.comments.value = it
            runCurrent()
            model.state.value.comments shouldBe it
            model.state.value.view shouldBe CommentsView.EPISODES
        }
        repository.comments.value =
            CommentsState(sites = listOf(siteState(Result.EMPTY)), phase = CommentsState.Phase.UNREACHABLE)
        runCurrent()
        model.state.value.view shouldBe CommentsView.COMMENTS
    }

    @Test
    fun `without a title nothing is asked`() = runTest {
        val repository = FakeCommentsRepository()
        val model = model(repository, start = null)
        repository.observed.shouldBeEmpty()
        model.state.value.comments.phase shouldBe CommentsState.Phase.UNAVAILABLE
    }
}
