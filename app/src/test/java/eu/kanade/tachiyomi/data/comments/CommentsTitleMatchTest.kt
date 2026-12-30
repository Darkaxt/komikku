package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.track.TrackerManager
import exh.metadata.metadata.MangaDexSearchMetadata
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.model.Track

/** A title the user renamed: the comments belong to the entry whose scores are shown. */
@OptIn(ExperimentalCoroutinesApi::class)
class CommentsTitleMatchTest {
    private val renamed: Manga = renamedTo("Silver Garden")
    private var known = setOf("Silver Garden")
    private var isMatchDown = false

    private fun renamedTo(name: String, url: String = "/local/1"): Manga =
        spyk(testManga(url = url, title = "scans_0815")) { every { title } returns name }

    private fun TestScope.env(
        tracks: MutableStateFlow<List<Track>> = MutableStateFlow(emptyList()),
        online: MutableStateFlow<Boolean> = MutableStateFlow(true),
        mangaDex: MangaDexSearchMetadata? = null,
        sourceBaseUrl: String? = null,
    ) = buildEnv(
        StandardTestDispatcher(testScheduler),
        networkOnline = online,
        tracksFlow = tracks,
        sourceBaseUrl = { sourceBaseUrl },
        mangaDex = mangaDex,
    ) { _, path, body ->
        when (path) {
            "/comments/sites" -> 200 to "[$TOONS]"
            "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
            "/match" -> if (isMatchDown) FakeCommentsServer.NO_CONNECTION to "" else 200 to match(body)
            else -> 200 to """{"groups":[],"sites":[{"site":"toons","state":"empty"}]}"""
        }
    }

    private fun match(body: String): String {
        val items = Regex(""""ref":"(\w+)","title":"([^"]+)"""").findAll(body).joinToString(",") {
            val (ref, title) = it.destructured
            if (title in known) {
                """{"ref":"$ref","status":"unrated","id":7,"ratings":[]}"""
            } else {
                """{"ref":"$ref","status":"none"}"""
            }
        }
        return """{"items":[$items]}"""
    }

    private fun CommentsTestEnv.matches() = requests.filter { it.path == "/match" }
    private fun CommentsTestEnv.titlesAsked() =
        questions.map { Regex(""""title":"([^"]+)"""").find(it.body)!!.groupValues[1] }

    private fun TestScope.open(env: CommentsTestEnv, title: Manga): List<CommentsState> {
        val states = mutableListOf<CommentsState>()
        val job = launch(StandardTestDispatcher(testScheduler)) {
            env.repo.observe(CommentsSubject.Title(title)).collect { states += it }
        }
        runCurrent()
        job.cancel()
        runCurrent()
        return states
    }

    @Test
    fun `asks by the user's name when the server doesn't know the original, also with the scores off`() = runTest {
        val env = env()
        env.scoresPrefs.enabled.set(false)
        // No comments there: that is no reason to try the other name
        open(env, renamed).last().sites.single().result shouldBe CommentSiteState.Result.EMPTY
        env.titlesAsked() shouldBe listOf("Silver Garden")
        env.matches().single().body.contains(""""author":"Lee Writer"""") shouldBe true

        // Remembered, name and answer
        open(env, renamed).last().phase shouldBe CommentsState.Phase.DONE
        env.matches() shouldHaveSize 1
        env.questions shouldHaveSize 1
    }

    @Test
    fun `an original name that is known wins, and stays when neither is`() = runTest {
        for (names in listOf(setOf("scans_0815", "Silver Garden"), emptySet())) {
            known = names
            val env = env()
            open(env, renamed).last().phase shouldBe CommentsState.Phase.DONE
            env.titlesAsked() shouldBe listOf("scans_0815")
        }
    }

    @Test
    fun `another name by the user is another question`() = runTest {
        known = setOf("Silver Garden", "Golden Garden")
        val env = env()
        open(env, renamed)
        open(env, renamedTo("Golden Garden"))
        env.titlesAsked() shouldBe listOf("Silver Garden", "Golden Garden")
    }

    @Test
    fun `ids that lead to different entries leave the choice to the name, as for the scores`() = runTest {
        val ids = """"ids":{"anilist":11,"mal":22}"""
        val tracks = listOf(testTrack(TrackerManager.ANILIST, 11L), malTrack(22L))
        val tracked = env(tracks = MutableStateFlow(tracks))
        val fromSource = env(
            mangaDex = MangaDexSearchMetadata().apply {
                anilistId = "11"
                myAnimeListId = "22"
            },
        )
        for ((env, mode) in listOf(tracked to "linked", fromSource to "auto")) {
            open(env, renamed).last().phase shouldBe CommentsState.Phase.DONE
            env.matches().single().body.split(ids) shouldHaveSize 3
            env.titlesAsked() shouldBe listOf("Silver Garden")
            env.questions.single().body.contains(ids) shouldBe true
            env.questions.single().body.contains(""""mode":"$mode"""") shouldBe true
        }
    }

    @Test
    fun `an id that is enough keeps the original name, and another id is another question`() = runTest {
        known = setOf("scans_0815", "Silver Garden")
        val tracks = MutableStateFlow(listOf(malTrack(5L)))
        val env = env(tracks = tracks)
        open(env, renamed)
        open(env, renamed)
        env.titlesAsked() shouldBe listOf("scans_0815")
        env.matches() shouldHaveSize 1

        known = setOf("Silver Garden")
        tracks.value = listOf(malTrack(6L))
        open(env, renamed)
        env.titlesAsked() shouldBe listOf("scans_0815", "Silver Garden")
        env.matches().last().body.contains(""""ids":{"mal":6}""") shouldBe true

        // The first one's name is still remembered
        tracks.value = listOf(malTrack(5L))
        open(env, renamed).last().phase shouldBe CommentsState.Phase.DONE
        env.matches() shouldHaveSize 2
    }

    @Test
    fun `no further question for a title with one name or a correction by hand`() = runTest {
        val plain = env()
        open(plain, testManga(url = "/local/2")).last().phase shouldBe CommentsState.Phase.DONE
        plain.matches().shouldBeEmpty()

        val linked = env(tracks = MutableStateFlow(listOf(malTrack(5L))))
        linked.overrides.link(renamed.source, renamed.url, 42L)
        open(linked, renamed).last().phase shouldBe CommentsState.Phase.DONE
        linked.matches().shouldBeEmpty()

        val suppressed = env(MutableStateFlow(listOf(malTrack(5L))), sourceBaseUrl = "https://www.webtoons.com")
        val onSite = renamedTo("Silver Garden", url = "/en/fantasy/tower/list?title_no=95")
        suppressed.overrides.suppress(onSite.source, onSite.url)
        open(suppressed, onSite).last().phase shouldBe CommentsState.Phase.DONE
        suppressed.questions.single().body.contains(""""mode":"source_only"""") shouldBe true
        suppressed.matches().shouldBeEmpty()
    }

    @Test
    fun `a failing match is a failing server, asked again after the pause`() = runTest {
        isMatchDown = true
        val env = env()
        val states = mutableListOf<CommentsState>()
        val job = launch(StandardTestDispatcher(testScheduler)) {
            env.repo.observe(CommentsSubject.Title(renamed)).collect { states += it }
        }
        runCurrent()
        states.last().phase shouldBe CommentsState.Phase.UNREACHABLE
        env.questions.shouldBeEmpty()

        isMatchDown = false
        advanceTimeBy(5000L)
        runCurrent()
        states.last().phase shouldBe CommentsState.Phase.DONE
        env.titlesAsked() shouldBe listOf("Silver Garden")
        job.cancel()
    }

    @Test
    fun `offline the answer by the remembered name is shown, and an unknown name waits for the connection`() = runTest {
        val online = MutableStateFlow(true)
        val env = env(online = online)
        open(env, renamed)
        online.value = false
        runCurrent()
        open(env, renamed).last().phase shouldBe CommentsState.Phase.DONE

        known = setOf("Golden Garden")
        val states = mutableListOf<CommentsState>()
        val job = launch(StandardTestDispatcher(testScheduler)) {
            env.repo.observe(CommentsSubject.Title(renamedTo("Golden Garden"))).collect { states += it }
        }
        runCurrent()
        states.last().phase shouldBe CommentsState.Phase.OFFLINE
        online.value = true
        runCurrent()
        states.last().phase shouldBe CommentsState.Phase.DONE
        env.titlesAsked().last() shouldBe "Golden Garden"
        job.cancel()
    }
}
