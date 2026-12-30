package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreIds
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import java.io.File

/** The user's choice of an episode, from the offered list to the next question. */
@OptIn(ExperimentalCoroutinesApi::class)
class CommentsPicksTest {
    private val chapter = Chapter.create().copy(url = "/ch/1", chapterNumber = 1.0, name = "Ch 1")
    private val subject = CommentsSubject.Chapter(testManga(url = "/title/1"), chapter, listOf(chapter))
    private val episode = Episode("e1", 1.0, "Ep 1", null)
    private val episodes = Json.parseToJsonElement(
        File("src/test/resources/comments/episodes_with_releases.json").readText(),
    ).jsonObject.getValue("answer").toString()

    private fun withoutComments(state: String) = """{"groups":[],"sites":[{"site":"toons","state":"$state"}]}"""

    @Test
    fun `a choice stays known when its episode has no comments or the site fails`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (result in listOf(CommentSiteState.Result.EMPTY, CommentSiteState.Result.FAILED)) {
            val env = commentsEnv(dispatcher) {
                200 to withoutComments(result.name.lowercase())
            }
            val offer = env.offer(subject)
            env.repo.pick(subject, offer, episode)

            // Asked, then remembered
            repeat(2) {
                val states = mutableListOf<CommentsState>()
                val job = launch(dispatcher) {
                    env.repo.observe(subject).collect { states += it }
                }
                advanceUntilIdle()
                job.cancel()
                states.last().phase shouldBe CommentsState.Phase.DONE
                states.last().sites.single().result shouldBe result
                states.last().sites.single().picked shouldBe offer
            }
            env.questions shouldHaveSize 1
            env.questions.single().body.contains(""""episode":"e1"""") shouldBe true

            env.repo.removePick(subject, offer)
            env.commentsPrefs.pickedEpisodes.get() shouldBe ""
        }
    }

    @Test
    fun `a choice belongs to the tracker entry it was made under, and is back with it`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tracks = MutableStateFlow(listOf(malTrack(1L)))
        val env = buildEnv(dispatcher, tracksFlow = tracks, sourceBaseUrl = { null }) { _, path, _ ->
            when (path) {
                "/comments/sites" -> 200 to "[$TOONS]"
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                "/comments/episodes" -> 200 to episodes
                else -> 200 to withoutComments("ok")
            }
        }
        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) { env.repo.observe(subject).collect { states += it } }
        advanceUntilIdle()
        val offer = env.offer(subject, ScoreIds(mal = 1L))
        env.repo.episodes(offer).shouldNotBeNull()
        env.repo.pick(subject, offer, episode)
        advanceUntilIdle()
        states.last().sites.single().picked shouldBe offer

        tracks.value = listOf(malTrack(2L))
        advanceUntilIdle()
        env.questions.last().body.contains("picked") shouldBe false
        states.last().sites.single().picked.shouldBeNull()
        // The list that was opened before leads nowhere
        val asked = env.requests.size
        env.repo.episodes(offer).shouldBeNull()
        env.repo.removePick(subject, offer)
        env.requests shouldHaveSize asked

        tracks.value = listOf(malTrack(1L))
        advanceUntilIdle()
        states.last().sites.single().picked shouldBe offer
        job.cancel()
    }

    @Test
    fun `an offered list is dead once comments, its site, the match or the server changed`() = runTest {
        val changes: List<(CommentsTestEnv) -> Unit> = listOf(
            { it.commentsPrefs.enabled.set(false) },
            { it.commentsPrefs.sitesConfig.set("toons:0") },
            { it.overrides.link(subject.manga.source, subject.manga.url, 42L) },
            { it.scoresPrefs.setServer("https://other-server.example.test", "key2") },
        )
        for (change in changes) {
            val hold = CompletableDeferred<Unit>()
            var isHeld = false
            val env = buildEnv(StandardTestDispatcher(testScheduler)) { _, path, _ ->
                if (path == "/comments/episodes") {
                    if (isHeld) hold.await()
                    200 to episodes
                } else {
                    404 to "{}"
                }
            }
            advanceUntilIdle()
            val offer = env.offer(subject)
            env.repo.episodes(offer).shouldNotBeNull()

            // One more is on its way
            isHeld = true
            val late = async { env.repo.episodes(offer, start = 50) }
            advanceUntilIdle()
            change(env)
            advanceUntilIdle()
            hold.complete(Unit)
            late.await().shouldBeNull()

            env.repo.episodes(offer, start = 100).shouldBeNull()
            env.repo.pick(subject, offer, episode)
            env.requests shouldHaveSize 2
            env.commentsPrefs.pickedEpisodes.get() shouldBe ""
        }
    }

    @Test
    fun `no more pages of a site that was switched off`() = runTest {
        val env = commentsEnv(StandardTestDispatcher(testScheduler)) { 200 to "{}" }
        val group = CommentGroup(
            ref = "toons:en:95:e1", site = "toons", name = "Toons", ofChapter = true, label = "", count = 1, url = "",
            orders = listOf(CommentOrder.BEST), order = CommentOrder.BEST, items = emptyList(), next = "c1", stale = false,
        )
        env.commentsPrefs.sitesConfig.set("toons:0")
        env.repo.page(subject, group, CommentOrder.BEST, "c1") shouldBe CommentPage.Failed(offline = false)
        env.commentsPrefs.sitesConfig.set("toons:1")
        env.commentsPrefs.enabled.set(false)
        env.repo.page(subject, group, CommentOrder.BEST, "c1") shouldBe CommentPage.Failed(offline = false)
        env.requests.shouldBeEmpty()
    }

    @Test
    fun `the releases in the target language come first in an offered list`() = runTest {
        val env = buildEnv(StandardTestDispatcher(testScheduler)) { _, _, _ -> 200 to episodes }
        env.commentsPrefs.targetLanguage.set("fr")
        val window = env.repo.episodes(env.offer(subject)).shouldNotBeNull()
        window.releases.map { it.name } shouldBe listOf("fr · Equipe", "en · Tower Scans")
        window.episodes.first().release shouldBe "en · Tower Scans"
    }
}
