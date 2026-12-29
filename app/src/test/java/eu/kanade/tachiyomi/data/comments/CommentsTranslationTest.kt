package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
class CommentsTranslationTest {

    private fun buildRepo(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        mode: CommentsTranslateMode = CommentsTranslateMode.AUTO,
        handler: (String) -> Pair<Int, String>,
    ): Triple<CommentsPreferences, CommentsRepositoryImpl, CopyOnWriteArrayList<String>> {
        val store = InMemoryPreferenceStore()
        val scoresPrefs = ScoresPreferences(store)
        scoresPrefs.setServer("https://scores.example.test", "key")
        val commentsPrefs = CommentsPreferences(store)
        commentsPrefs.translateMode.set(mode.id)
        val bodies = CopyOnWriteArrayList<String>()

        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                val body = buf.readUtf8()
                if (req.url.encodedPath == "/comments/translate") bodies.add(body)
                val (code, resp) = handler(body)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("ok")
                    .body(resp.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val dir = File.createTempFile("comments-tr-test", "").apply { delete(); mkdirs(); deleteOnExit() }
        val overrides = ScoreOverridesStore(scoresPrefs)
        val repo = CommentsRepositoryImpl(
            scoresPreferences = scoresPrefs,
            preferences = commentsPrefs,
            client = CommentsClient(scoresPrefs, clientFactory = { http }),
            diskCache = CommentsDiskCache(File(dir, "comments_cache.json"), persistDelayMillis = 0L),
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            pickedStore = CommentsPickedStore(commentsPrefs),
            dispatcher = dispatcher,
        )
        return Triple(commentsPrefs, repo, bodies)
    }

    private fun sampleComment(multiBlockHidden: Boolean = false): Comment {
        val blocks = if (multiBlockHidden) {
            listOf(
                CommentBlock(false, listOf(CommentSpan.Text("Intro "), CommentSpan.Hidden(1, listOf(CommentSpan.Text("h1a"))))),
                CommentBlock(false, listOf(CommentSpan.Hidden(1, listOf(CommentSpan.Text("h1b"))))),
            )
        } else {
            listOf(
                CommentBlock(
                    false,
                    listOf(
                        CommentSpan.Text("Visible "),
                        CommentSpan.Hidden(1, listOf(CommentSpan.Text("orig1"))),
                        CommentSpan.Hidden(2, listOf(CommentSpan.Text("orig2"))),
                    ),
                ),
            )
        }
        return Comment(
            id = "c1", rev = "rev1", author = "reader", text = blocks, url = "",
            createdAt = 1_800_000_000_000L, language = "ko", likes = 1,
            score = null, recommendation = null, spoiler = false, replies = 0,
        )
    }

    @Test
    fun `revealing passage under ON_TAP keeps original visible text and empties other hidden spans`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (_, repo, _) = buildRepo(dispatcher, CommentsTranslateMode.ON_TAP) { _ ->
            200 to """{"items":[{"id":"c1","state":"ok","from":"ko","passages":[{"n":1,"text":[{"kind":"text","spans":[{"text":"tr1"}]}]}]}]}"""
        }
        val comment = sampleComment()
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states.add(it) } }
        advanceUntilIdle()
        states.last() shouldBe Translation.Offered(chooseLanguage = false)

        // Reveal passage 1 without translating visible text (Item 14)
        repo.reveal("ref1", comment, 1)
        advanceTimeBy(200L)
        advanceUntilIdle()

        val done = states.last() as Translation.Done
        val spans = done.text.first().spans
        (spans[0] as CommentSpan.Text).text shouldBe "Visible "
        ((spans[1] as CommentSpan.Hidden).spans.first() as CommentSpan.Text).text shouldBe "tr1"
        (spans[2] as CommentSpan.Hidden).spans.isEmpty() shouldBe true
        job.cancel()
    }

    @Test
    fun `multi-block passage distributes blocks across spans instead of duplicating`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (_, repo, _) = buildRepo(dispatcher, CommentsTranslateMode.ON_TAP) { _ ->
            200 to """{"items":[{"id":"c1","state":"ok","from":"ko","passages":[{"n":1,"text":[{"kind":"text","spans":[{"text":"partA"}]},{"kind":"text","spans":[{"text":"partB"}]}]}]}]}"""
        }
        val comment = sampleComment(multiBlockHidden = true)
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states.add(it) } }
        advanceUntilIdle()

        repo.reveal("ref1", comment, 1)
        advanceTimeBy(200L)
        advanceUntilIdle()

        val done = states.last() as Translation.Done
        val firstHidden = done.text[0].spans[1] as CommentSpan.Hidden
        val secondHidden = done.text[1].spans[0] as CommentSpan.Hidden
        (firstHidden.spans.first() as CommentSpan.Text).text shouldBe "partA"
        (secondHidden.spans.first() as CommentSpan.Text).text shouldBe "partB"
        job.cancel()
    }

    @Test
    fun `visible and reveal requested together send two separate calls`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (_, repo, bodies) = buildRepo(dispatcher, CommentsTranslateMode.AUTO) { body ->
            if (body.contains("reveal")) {
                200 to """{"items":[{"id":"c1","state":"ok","from":"ko","passages":[{"n":1,"text":[{"kind":"text","spans":[{"text":"tr1"}]}]}]}]}"""
            } else {
                200 to """{"items":[{"id":"c1","state":"ok","from":"ko","text":[{"kind":"text","spans":[{"text":"trVisible "},{"hidden":1,"spans":[]},{"hidden":2,"spans":[]}]}]}]}"""
            }
        }
        val comment = sampleComment()
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states.add(it) } }
        repo.reveal("ref1", comment, 1)
        advanceTimeBy(500L)
        advanceUntilIdle()

        // Must have sent visible first, then reveal (Item 16)
        bodies.size shouldBe 2
        bodies[0].contains("reveal") shouldBe false
        bodies[1].contains(""""reveal":[1]""") shouldBe true
        val done = states.last() as Translation.Done
        (done.text.first().spans[0] as CommentSpan.Text).text shouldBe "trVisible "
        ((done.text.first().spans[1] as CommentSpan.Hidden).spans.first() as CommentSpan.Text).text shouldBe "tr1"
        job.cancel()
    }

    @Test
    fun `passage failure keeps visible translation and scroll away preserves state`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (_, repo, bodies) = buildRepo(dispatcher, CommentsTranslateMode.AUTO) { body ->
            if (body.contains("reveal")) {
                200 to """{"items":[{"id":"c1","state":"failed"}]}"""
            } else {
                200 to """{"items":[{"id":"c1","state":"ok","from":"ko","text":[{"kind":"text","spans":[{"text":"trVisible "},{"hidden":1,"spans":[]},{"hidden":2,"spans":[]}]}]}]}"""
            }
        }
        val comment = sampleComment()
        val states1 = mutableListOf<Translation>()
        val job1 = launch(dispatcher) { repo.translation("ref1", comment).collect { states1.add(it) } }
        advanceTimeBy(200L)
        advanceUntilIdle()
        (states1.last() is Translation.Done) shouldBe true

        // Passage fails: must NOT lose visible translation (Item 17)
        repo.reveal("ref1", comment, 1)
        advanceTimeBy(200L)
        advanceUntilIdle()
        (states1.last() is Translation.Done) shouldBe true

        // Scroll away and back: keeps state, does not re-ask (Item 18)
        job1.cancel()
        val callsBeforeReturn = bodies.size
        val states2 = mutableListOf<Translation>()
        val job2 = launch(dispatcher) { repo.translation("ref1", comment).collect { states2.add(it) } }
        advanceTimeBy(200L)
        advanceUntilIdle()
        (states2.last() is Translation.Done) shouldBe true
        bodies.size shouldBe callsBeforeReturn
        job2.cancel()
    }

    @Test
    fun `changing mode to NEVER updates active collector immediately`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (prefs, repo, _) = buildRepo(dispatcher, CommentsTranslateMode.AUTO) { _ ->
            200 to """{"items":[{"id":"c1","state":"ok","from":"ko","text":[{"kind":"text","spans":[{"text":"tr"}]}]}]}"""
        }
        val comment = sampleComment()
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states.add(it) } }
        advanceTimeBy(200L)
        advanceUntilIdle()
        (states.last() is Translation.Done) shouldBe true

        // Item 19: active flow follows mode change
        prefs.translateMode.set(CommentsTranslateMode.NEVER.id)
        advanceUntilIdle()
        states.last() shouldBe Translation.None
        job.cancel()
    }
}
