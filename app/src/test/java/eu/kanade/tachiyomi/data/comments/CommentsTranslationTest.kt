package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class CommentsTranslationTest {

    private fun buildRepo(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        mode: CommentsTranslateMode = CommentsTranslateMode.AUTO,
        networkOnline: MutableStateFlow<Boolean> = MutableStateFlow(true),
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
                if (code == -1) throw IOException("Network failure")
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
            networkOnline = networkOnline,
            initialBackoffMillis = 5000L,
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
    fun `ON_TAP reveal only records number until user taps translate, then translates both`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (_, repo, bodies) = buildRepo(dispatcher, CommentsTranslateMode.ON_TAP) { body ->
            if (body.contains("reveal")) {
                200 to """{"items":[{"id":"c1","state":"ok","from":"ko","passages":[{"n":1,"text":[{"kind":"text","spans":[{"text":"tr1"}]}]}]}]}"""
            } else {
                200 to """{"items":[{"id":"c1","state":"ok","from":"ko","text":[{"kind":"text","spans":[{"text":"trVisible "},{"hidden":1,"spans":[]},{"hidden":2,"spans":[]}]}]}]}"""
            }
        }
        val comment = sampleComment()
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states.add(it) } }
        advanceUntilIdle()
        states.last() shouldBe Translation.Offered(chooseLanguage = false)

        // Item 9: reveal in ON_TAP before translate must NOT send a request or hide "Translate"
        repo.reveal("ref1", comment, 1)
        advanceTimeBy(200L)
        advanceUntilIdle()
        bodies.size shouldBe 0
        states.last() shouldBe Translation.Offered(chooseLanguage = false)

        // Now user taps Translate -> translates visible text AND passage 1 (with source="ko")
        repo.translate("ref1", comment)
        advanceTimeBy(500L)
        advanceUntilIdle()
        bodies.size shouldBe 2
        bodies[1].contains(""""source":"ko"""") shouldBe true
        val done = states.last() as Translation.Done
        val spans = done.text.first().spans
        (spans[0] as CommentSpan.Text).text shouldBe "trVisible "
        ((spans[1] as CommentSpan.Hidden).spans.first() as CommentSpan.Text).text shouldBe "tr1"
        (spans[2] as CommentSpan.Hidden).spans.isEmpty() shouldBe true
        job.cancel()
    }

    @Test
    fun `multi-block passage distributes blocks across spans instead of duplicating`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (_, repo, _) = buildRepo(dispatcher, CommentsTranslateMode.AUTO) { body ->
            if (body.contains("reveal")) {
                200 to """{"items":[{"id":"c1","state":"ok","from":"ko","passages":[{"n":1,"text":[{"kind":"text","spans":[{"text":"partA"}]},{"kind":"text","spans":[{"text":"partB"}]}]}]}]}"""
            } else {
                200 to """{"items":[{"id":"c1","state":"ok","from":"ko","text":[{"kind":"text","spans":[{"text":"trIntro "},{"hidden":1,"spans":[]}]},{"kind":"text","spans":[{"hidden":1,"spans":[]}]}]}]}"""
            }
        }
        val comment = sampleComment(multiBlockHidden = true)
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states.add(it) } }
        advanceTimeBy(200L)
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

    @Test
    fun `scrolling away while Running or pending resumes on return`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val calls = AtomicInteger(0)
        val (_, repo, _) = buildRepo(dispatcher, CommentsTranslateMode.AUTO) { _ ->
            if (calls.incrementAndGet() == 1) {
                200 to """{"items":[{"id":"c1","state":"pending","retry_after":3}]}"""
            } else {
                200 to """{"items":[{"id":"c1","state":"ok","from":"ko","text":[{"kind":"text","spans":[{"text":"DONE"}]}]}]}"""
            }
        }
        val comment = sampleComment()
        val j1 = launch(dispatcher) { repo.translation("ref1", comment).collect { } }
        advanceTimeBy(100L)
        advanceUntilIdle()
        // Scroll away during pending sleep (cancels retryJob)
        j1.cancel()

        // Item 6: scroll back -> must re-queue and finish instead of staying at Running
        val states2 = mutableListOf<Translation>()
        val j2 = launch(dispatcher) { repo.translation("ref1", comment).collect { states2.add(it) } }
        advanceTimeBy(200L)
        advanceUntilIdle()
        (states2.last() is Translation.Done) shouldBe true
        j2.cancel()
    }

    @Test
    fun `offline translation wakes automatically when connection returns`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val online = MutableStateFlow(false)
        val (_, repo, _) = buildRepo(dispatcher, CommentsTranslateMode.AUTO, online) { _ ->
            200 to """{"items":[{"id":"c1","state":"ok","from":"ko","text":[{"kind":"text","spans":[{"text":"ONLINE_TR"}]}]}]}"""
        }
        val comment = sampleComment()
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states.add(it) } }
        advanceTimeBy(200L)
        advanceUntilIdle()
        states.last() shouldBe Translation.Failed

        // Item 7: connection returns -> wakes translator automatically
        online.value = true
        advanceTimeBy(200L)
        advanceUntilIdle()
        (states.last() is Translation.Done) shouldBe true
        job.cancel()
    }

    @Test
    fun `unsure passage keeps visible Done and reveal on same language asks nothing`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (_, repo, bodies) = buildRepo(dispatcher, CommentsTranslateMode.AUTO) { body ->
            if (body.contains("reveal")) {
                200 to """{"items":[{"id":"c1","state":"unsure"}]}"""
            } else {
                200 to """{"items":[{"id":"c1","state":"ok","from":"ko","text":[{"kind":"text","spans":[{"text":"trVisible "},{"hidden":1,"spans":[]}]}]}]}"""
            }
        }
        val comment = sampleComment()
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states.add(it) } }
        advanceTimeBy(200L)
        advanceUntilIdle()

        // Item 8: passage returns unsure -> must stay Done (not downgrade to Offered)
        repo.reveal("ref1", comment, 1)
        advanceTimeBy(200L)
        advanceUntilIdle()
        (states.last() is Translation.Done) shouldBe true
        job.cancel()

        // Item 10: reveal on comment already in target language ("en") asks nothing
        val callsBefore = bodies.size
        val enComment = comment.copy(id = "c2", language = "en")
        repo.reveal("ref1", enComment, 1)
        advanceTimeBy(200L)
        advanceUntilIdle()
        bodies.size shouldBe callsBefore
    }

    @Test
    fun `translate with null from keeps earlier user-chosen language`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val calls = AtomicInteger(0)
        val (_, repo, bodies) = buildRepo(dispatcher, CommentsTranslateMode.AUTO) { _ ->
            when (calls.incrementAndGet()) {
                1 -> 200 to """{"items":[{"id":"c1","state":"unsure"}]}"""
                2 -> 200 to """{"items":[{"id":"c1","state":"failed"}]}"""
                else -> 200 to """{"items":[{"id":"c1","state":"ok","from":"ja","text":[{"kind":"text","spans":[{"text":"OK_JA"}]}]}]}"""
            }
        }
        val comment = sampleComment().copy(language = null)
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states.add(it) } }
        advanceTimeBy(200L)
        advanceUntilIdle()
        states.last() shouldBe Translation.Offered(chooseLanguage = true)

        // User chooses "ja", server fails
        repo.translate("ref1", comment, from = "ja")
        advanceTimeBy(200L)
        advanceUntilIdle()
        states.last() shouldBe Translation.Failed

        // User taps "Try again" (from = null) -> must still send "source":"ja"
        repo.translate("ref1", comment, from = null)
        advanceTimeBy(200L)
        advanceUntilIdle()
        bodies.last().contains(""""source":"ja"""") shouldBe true
        (states.last() is Translation.Done) shouldBe true
        job.cancel()
    }

    @Test
    fun `whole-comment spoiler uses passage 0 alone in both orders and for failed unsure same`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var nextState = "ok"
        val (_, repo, bodies) = buildRepo(dispatcher, CommentsTranslateMode.AUTO) { _ ->
            when (nextState) {
                "ok" -> 200 to """{"items":[{"id":"s1","state":"ok","from":"ko","passages":[{"n":0,"text":[{"kind":"text","spans":[{"text":"SPOILER_TR"}]}]}]}]}"""
                "failed" -> 200 to """{"items":[{"id":"s2","state":"failed"}]}"""
                "unsure" -> 200 to """{"items":[{"id":"s3","state":"unsure"}]}"""
                else -> 200 to """{"items":[{"id":"s4","state":"same"}]}"""
            }
        }

        // Collect before reveal: None and zero requests until reveal(0)
        val s1 = sampleComment().copy(id = "s1", spoiler = true)
        val states1 = mutableListOf<Translation>()
        val j1 = launch(dispatcher) { repo.translation("ref1", s1).collect { states1.add(it) } }
        advanceTimeBy(200L)
        advanceUntilIdle()
        states1.last() shouldBe Translation.None
        bodies.size shouldBe 0

        repo.reveal("ref1", s1, 0)
        advanceTimeBy(200L)
        advanceUntilIdle()
        bodies.size shouldBe 1
        bodies[0].contains(""""reveal":[0]""") shouldBe true
        (states1.last() as Translation.Done).text.first().spans.first() shouldBe CommentSpan.Text("SPOILER_TR")
        j1.cancel()

        // Reveal before collect: passage 0 failed -> Failed
        nextState = "failed"
        val s2 = sampleComment().copy(id = "s2", spoiler = true)
        repo.reveal("ref1", s2, 0)
        advanceTimeBy(200L)
        advanceUntilIdle()
        val states2 = mutableListOf<Translation>()
        val j2 = launch(dispatcher) { repo.translation("ref1", s2).collect { states2.add(it) } }
        advanceUntilIdle()
        states2.last() shouldBe Translation.Failed
        j2.cancel()

        // Passage 0 unsure -> Offered(chooseLanguage = true)
        nextState = "unsure"
        val s3 = sampleComment().copy(id = "s3", spoiler = true)
        val states3 = mutableListOf<Translation>()
        val j3 = launch(dispatcher) { repo.translation("ref1", s3).collect { states3.add(it) } }
        repo.reveal("ref1", s3, 0)
        advanceTimeBy(200L)
        advanceUntilIdle()
        states3.last() shouldBe Translation.Offered(chooseLanguage = true)
        j3.cancel()

        // Passage 0 same -> None
        nextState = "same"
        val s4 = sampleComment().copy(id = "s4", spoiler = true)
        val states4 = mutableListOf<Translation>()
        val j4 = launch(dispatcher) { repo.translation("ref1", s4).collect { states4.add(it) } }
        repo.reveal("ref1", s4, 0)
        advanceTimeBy(200L)
        advanceUntilIdle()
        states4.last() shouldBe Translation.None
        j4.cancel()
    }
}
