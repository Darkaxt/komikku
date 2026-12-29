package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
class CommentsRepositoryTest {

    private fun testManga(url: String = "/en/fantasy/tower/list?title_no=95"): Manga =
        Manga.create().copy(id = 1L, source = 10L, url = url, title = "Secret Tower", author = "Lee Writer")

    private fun buildEnv(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        networkOnline: MutableStateFlow<Boolean> = MutableStateFlow(true),
        handler: (String, String) -> Pair<Int, String>,
    ): TestEnv {
        val store = InMemoryPreferenceStore()
        val scoresPrefs = ScoresPreferences(store)
        scoresPrefs.setServer("https://scores.example.test", "test-key")
        val commentsPrefs = CommentsPreferences(store)
        val overrides = ScoreOverridesStore(scoresPrefs)
        val pickedStore = CommentsPickedStore(commentsPrefs)
        val requests = CopyOnWriteArrayList<Pair<String, String>>()

        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                val bodyStr = buf.readUtf8()
                requests.add(req.url.encodedPath to bodyStr)
                val (code, resp) = handler(req.url.encodedPath, bodyStr)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("ok")
                    .body(resp.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val client = CommentsClient(scoresPrefs, clientFactory = { http })
        val cacheFile = File.createTempFile("comments-repo-test", ".json").apply { deleteOnExit() }
        val repo = CommentsRepositoryImpl(
            scoresPreferences = scoresPrefs,
            preferences = commentsPrefs,
            client = client,
            diskCache = CommentsDiskCache(cacheFile),
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            pickedStore = pickedStore,
            networkOnline = networkOnline,
            pendingRetryMillis = 100L,
            dispatcher = dispatcher,
        )
        return TestEnv(scoresPrefs, commentsPrefs, overrides, pickedStore, repo, requests, networkOnline)
    }

    private data class TestEnv(
        val scoresPrefs: ScoresPreferences,
        val commentsPrefs: CommentsPreferences,
        val overrides: ScoreOverridesStore,
        val pickedStore: CommentsPickedStore,
        val repo: CommentsRepositoryImpl,
        val requests: CopyOnWriteArrayList<Pair<String, String>>,
        val networkOnline: MutableStateFlow<Boolean>,
    )

    @Test
    fun `automatic, corrected, suppressed, automatic again, and drops picked episodes on override change`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = buildEnv(dispatcher) { path, _ ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["chapter"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en","ko"],"to":["en","fr"]}"""
                "/comments" -> 200 to """{"groups":[],"sites":[{"site":"toons","state":"empty"}]}"""
                else -> 404 to "{}"
            }
        }
        val manga = testManga()
        val ch = Chapter.create().copy(url = "/ch/1", chapterNumber = 1.0, name = "Ch 1")
        val subject = CommentsSubject.Chapter(manga, ch, listOf(ch))

        // Pick an episode
        env.repo.pick(subject, PickFrom("toons", "95", "en"), Episode("e1", 1.0, "Ep 1", null))
        env.pickedStore.getForTitle(manga.source, manga.url).isNotEmpty() shouldBe true

        // Collect once in auto mode
        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) { env.repo.observe(CommentsSubject.Title(manga)).collect { states.add(it) } }
        advanceUntilIdle()
        env.requests.any { it.first == "/comments" && it.second.contains(""""mode":"auto"""") } shouldBe true

        // Correct match -> linked, and picked episodes dropped
        env.overrides.link(manga.source, manga.url, 42L)
        advanceUntilIdle()
        env.pickedStore.getForTitle(manga.source, manga.url).isEmpty() shouldBe true
        env.requests.any { it.first == "/comments" && it.second.contains(""""mode":"linked"""") && it.second.contains(""""id":42""") } shouldBe true

        // Suppress -> source_only
        env.overrides.suppress(manga.source, manga.url)
        advanceUntilIdle()
        env.requests.any { it.first == "/comments" && it.second.contains(""""mode":"source_only"""") } shouldBe true

        // Back to automatic
        env.overrides.automatic(manga.source, manga.url)
        advanceUntilIdle()
        job.cancel()
    }

    @Test
    fun `pending retries at most twice, offline recovers, and 404 hides comments`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var commentsCalls = 0
        val online = MutableStateFlow(false)
        val env = buildEnv(dispatcher, online) { path, _ ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                "/comments" -> {
                    commentsCalls++
                    200 to """{"groups":[],"sites":[{"site":"toons","state":"pending","retry_after":3}]}"""
                }
                else -> 404 to "{}"
            }
        }
        val manga = testManga()
        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) { env.repo.observe(CommentsSubject.Title(manga)).collect { states.add(it) } }
        advanceUntilIdle()
        states.last().phase shouldBe CommentsState.Phase.OFFLINE

        // Come back online -> 1 initial + 2 retries = 3 calls
        online.value = true
        advanceTimeBy(1000L)
        advanceUntilIdle()
        commentsCalls shouldBe 3
        states.last().phase shouldBe CommentsState.Phase.DONE
        job.cancel()

        // 404 hides comments until server changes
        val env404 = buildEnv(dispatcher) { _, _ -> 404 to """{"error":"not found"}""" }
        env404.repo.refreshSites()
        advanceUntilIdle()
        env404.repo.isShown(CommentsPlace.TITLE_PAGE).first() shouldBe false
    }

    @Test
    fun `revealing one of two hidden passages translates and remembers only that passage`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = buildEnv(dispatcher) { path, body ->
            when (path) {
                "/comments/sites" -> 200 to "[]"
                "/comments/languages" -> 200 to """{"from":["ko","en"],"to":["en"]}"""
                "/comments/translate" -> {
                    if (body.contains(""""reveal":[1]""")) {
                        200 to """{"items":[{"id":"c1","state":"ok","from":"ko","passages":[{"n":1,"text":[{"kind":"text","spans":[{"text":"secret one"}]}]}]}]}"""
                    } else {
                        200 to """{"items":[{"id":"c1","state":"ok","from":"ko","text":[{"kind":"text","spans":[{"text":"visible "},{"hidden":1,"spans":[]},{"hidden":2,"spans":[]}]}]}]}"""
                    }
                }
                else -> 404 to "{}"
            }
        }
        val comment = Comment(
            id = "c1",
            rev = "rev1",
            author = "reader",
            text = listOf(
                CommentBlock(
                    quote = false,
                    spans = listOf(
                        CommentSpan.Text("orig "),
                        CommentSpan.Hidden(1, listOf(CommentSpan.Text("h1"))),
                        CommentSpan.Hidden(2, listOf(CommentSpan.Text("h2"))),
                    ),
                ),
            ),
            url = "https://example.test/c1",
            createdAt = 1_800_000_000_000L,
            language = "ko",
            likes = 1,
            score = null,
            recommendation = null,
            spoiler = false,
            replies = 0,
        )

        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { env.repo.translation("toons:ko:95", comment).collect { states.add(it) } }
        advanceTimeBy(200L)
        advanceUntilIdle()

        // First request must not include reveal
        val firstReq = env.requests.first { it.first == "/comments/translate" }.second
        firstReq.contains("reveal") shouldBe false
        val done1 = states.last() as Translation.Done
        val hiddenSpans1 = done1.text.first().spans.filterIsInstance<CommentSpan.Hidden>()
        hiddenSpans1 shouldHaveSize 2
        hiddenSpans1[0].spans.isEmpty() shouldBe true
        hiddenSpans1[1].spans.isEmpty() shouldBe true

        // Reveal passage 1 only
        env.repo.reveal("toons:ko:95", comment, 1)
        advanceTimeBy(200L)
        advanceUntilIdle()
        val done2 = states.last() as Translation.Done
        val hiddenSpans2 = done2.text.first().spans.filterIsInstance<CommentSpan.Hidden>()
        (hiddenSpans2[0].spans.first() as CommentSpan.Text).text shouldBe "secret one"
        hiddenSpans2[1].spans.isEmpty() shouldBe true
        job.cancel()
    }
}
