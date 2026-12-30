package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.model.Track
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class CommentsRepositoryTest {

    private fun testManga(
        id: Long = 1L,
        url: String = "/en/fantasy/tower/list?title_no=95",
        title: String = "Secret Tower",
    ): Manga = Manga.create().copy(id = id, source = 10L, url = url, ogTitle = title, ogAuthor = "Lee Writer")

    private fun malTrack(remoteId: Long) = Track(
        id = 1L,
        mangaId = 1L,
        trackerId = ScoreQueryResolver.TRACKER_MAL,
        remoteId = remoteId,
        libraryId = null,
        title = "",
        lastChapterRead = 0.0,
        totalChapters = 0L,
        status = 0L,
        score = 0.0,
        remoteUrl = "",
        startDate = 0L,
        finishDate = 0L,
        private = false,
    )

    private fun groupJson(
        ref: String = "toons:en:95:e1",
        text: String = "Hello",
        freshUntil: Double = 9_999_999_999.0,
        siteState: String = "ok",
    ): String = """
        {
          "groups": [
            {
              "ref": "$ref",
              "site": "toons",
              "name": "Toons",
              "scope": "chapter",
              "label": "Ep 1",
              "url": "https://toons.test/95/e1",
              "orders": ["best"],
              "order": "best",
              "items": [
                {
                  "id": "1",
                  "rev": "r1",
                  "author": "reader1",
                  "text": [{"kind": "text", "spans": [{"text": "$text"}]}],
                  "url": "https://toons.test/c/1",
                  "created": 1800000000.0,
                  "language": "en",
                  "spoiler": false,
                  "replies": 0
                }
              ],
              "fresh_until": $freshUntil,
              "stale": false
            }
          ],
          "sites": [{"site": "toons", "state": "$siteState"}]
        }
    """.trimIndent()

    private fun buildEnv(
        dispatcher: TestDispatcher,
        networkOnline: MutableStateFlow<Boolean> = MutableStateFlow(true),
        tracksFlow: MutableStateFlow<List<Track>> = MutableStateFlow(emptyList()),
        sourceBaseUrl: (Long) -> String? = { "https://www.webtoons.com" },
        appLocale: () -> Locale = { Locale.ENGLISH },
        handler: suspend (String, String, String) -> Pair<Int, String>,
    ): TestEnv {
        val clock = dispatcher.scheduler::currentTime
        val store = InMemoryPreferenceStore()
        val scoresPrefs = ScoresPreferences(store)
        scoresPrefs.setServer("https://scores.example.test", "test-key")
        val commentsPrefs = CommentsPreferences(store)
        val overrides = ScoreOverridesStore(scoresPrefs)
        val pickedStore = CommentsPickedStore(commentsPrefs)
        val server = FakeCommentsServer(dispatcher) { handler(it.host, it.path, it.body) }
        val client = CommentsClient(scoresPrefs, clientFactory = { server.client }, clock = clock)
        val dir = File.createTempFile("comments-dir", "").apply {
            delete()
            mkdirs()
            deleteOnExit()
        }
        val cacheFile = File(dir, "comments_cache.json")
        val diskCache = CommentsDiskCache(commentsFile = cacheFile, persistDelayMillis = 0L, clock = clock)
        val resolver = ScoreQueryResolver(
            overrides = overrides,
            getTracks = { tracksFlow.value },
            getMangaDexMetadata = { null },
            trackChanges = { tracksFlow },
        )
        val repo = CommentsRepositoryImpl(
            scoresPreferences = scoresPrefs,
            preferences = commentsPrefs,
            client = client,
            diskCache = diskCache,
            queryResolver = resolver,
            overrides = overrides,
            pickedStore = pickedStore,
            sourceBaseUrl = sourceBaseUrl,
            networkOnline = networkOnline,
            pendingRetryMillis = 100L,
            initialBackoffMillis = 5000L,
            clock = clock,
            appLocale = appLocale,
            dispatcher = dispatcher,
        )
        return TestEnv(scoresPrefs, commentsPrefs, overrides, pickedStore, diskCache, repo, server.questions, cacheFile)
    }

    private data class TestEnv(
        val scoresPrefs: ScoresPreferences,
        val commentsPrefs: CommentsPreferences,
        val overrides: ScoreOverridesStore,
        val pickedStore: CommentsPickedStore,
        val diskCache: CommentsDiskCache,
        val repo: CommentsRepositoryImpl,
        val requests: List<CommentsQuestion>,
        val cacheFile: File,
    ) {
        /** Those for comments. */
        val questions get() = requests.filter { it.path == "/comments" }
    }

    @Test
    fun `sets CommentGroup picked when ref matches sent pick and stores it in cache`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = buildEnv(dispatcher) { _, path, _ ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["chapter"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                "/comments" -> 200 to groupJson(ref = "toons:en:95:e1")
                else -> 404 to "{}"
            }
        }
        val manga = testManga(url = "/other/not-webtoon")
        val ch = Chapter.create().copy(url = "/ch/1", chapterNumber = 1.0, name = "Ch 1")
        val subject = CommentsSubject.Chapter(manga, ch, listOf(ch))

        env.repo.pick(subject, PickFrom("toons", "95", "en"), Episode("e1", 1.0, "Ep 1", null))
        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) { env.repo.observe(subject).collect { states.add(it) } }
        advanceUntilIdle()

        val done = states.last()
        done.phase shouldBe CommentsState.Phase.DONE
        done.groups shouldHaveSize 1
        done.groups[0].picked shouldBe PickFrom("toons", "95", "en")
        job.cancel()
    }

    @Test
    fun `late answer after server change is neither shown nor stored`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val env = buildEnv(dispatcher) { host, path, body ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en","fr"],"to":["en","fr"]}"""
                "/comments" -> {
                    if (host == "scores.example.test" && body.contains(""""mode":"auto"""")) {
                        gate.await()
                        200 to groupJson(text = "STALE_AUTO")
                    } else {
                        200 to groupJson(text = "FRESH_NEW")
                    }
                }
                else -> 404 to "{}"
            }
        }
        val manga = testManga()
        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) { env.repo.observe(CommentsSubject.Title(manga)).collect { states.add(it) } }
        advanceUntilIdle()
        env.questions.size shouldBe 1

        // Switch server while first request is still in flight
        env.scoresPrefs.setServer("https://other-server.example.test", "key2")
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()

        states.last().groups.first().items.first().text.first().spans.first() shouldBe CommentSpan.Text("FRESH_NEW")
        states.none { st ->
            st.groups.any { g -> g.items.any { it.text.first().spans.first() == CommentSpan.Text("STALE_AUTO") } }
        } shouldBe true
        env.questions.size shouldBe 2
        env.cacheFile.readText().contains("STALE_AUTO") shouldBe false
        job.cancel()
    }

    @Test
    fun `late answer to the match before a correction is neither shown nor stored`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val env = buildEnv(dispatcher) { _, path, body ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                "/comments" -> if (body.contains(""""mode":"auto"""")) {
                    gate.await()
                    200 to groupJson(text = "OLD_MATCH")
                } else {
                    200 to groupJson(text = "CORRECTED")
                }
                else -> 404 to "{}"
            }
        }
        val manga = testManga()
        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) { env.repo.observe(CommentsSubject.Title(manga)).collect { states.add(it) } }
        advanceUntilIdle()
        env.questions.size shouldBe 1

        env.overrides.link(manga.source, manga.url, 42L)
        advanceUntilIdle()
        env.questions.size shouldBe 2
        gate.complete(Unit)
        advanceUntilIdle()

        states.last().groups.first().items.first().text.first().spans.first() shouldBe CommentSpan.Text("CORRECTED")
        states.none { it.toString().contains("OLD_MATCH") } shouldBe true
        env.cacheFile.readText().contains("CORRECTED") shouldBe true
        env.cacheFile.readText().contains("OLD_MATCH") shouldBe false
        job.cancel()
    }

    @Test
    fun `after the app's language changed a refresh asks in it and ends`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var locale = Locale.ENGLISH
        val env = buildEnv(dispatcher, appLocale = { locale }) { _, path, _ ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en","fr"]}"""
                "/comments" -> 200 to groupJson()
                else -> 404 to "{}"
            }
        }
        val subject = CommentsSubject.Title(testManga())
        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) { env.repo.observe(subject).collect { states.add(it) } }
        advanceUntilIdle()

        locale = Locale.FRENCH
        val refreshed = async(dispatcher) { env.repo.refresh(subject) }
        advanceUntilIdle()
        refreshed.isCompleted shouldBe true
        refreshed.await() shouldBe true
        states.last().phase shouldBe CommentsState.Phase.DONE
        env.questions.map { it.body.contains(""""target":"fr"""") } shouldBe listOf(false, true)
        job.cancel()
    }

    @Test
    fun `a comment in view is translated into the app's new language once a question is asked in it`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var locale = Locale.ENGLISH
        val env = buildEnv(dispatcher, appLocale = { locale }) { _, path, body ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["ko"],"to":["en","fr"]}"""
                "/comments" -> 200 to groupJson()
                "/comments/translate" -> {
                    val text = if (body.contains(""""target":"fr"""")) "Bonjour" else "Hello"
                    200 to """{"items":[{"id":"1","state":"ok","from":"ko","text":[{"kind":"text","spans":[{"text":"$text"}]}]}]}"""
                }
                else -> 404 to "{}"
            }
        }
        val subject = CommentsSubject.Title(testManga())
        val comment = Comment(
            id = "1", rev = "r1", author = "reader1", url = "", createdAt = null, language = "ko", likes = null,
            text = listOf(CommentBlock(false, listOf(CommentSpan.Text("안녕")))),
            score = null, recommendation = null, spoiler = false, replies = 0,
        )
        val shown = mutableListOf<Translation>()
        val question = launch(dispatcher) { env.repo.observe(subject).collect {} }
        advanceUntilIdle()
        val translation = launch(dispatcher) { env.repo.translation("toons:en:95:e1", comment).collect { shown += it } }
        advanceUntilIdle()
        fun last() = ((shown.last() as Translation.Done).text.single().spans.single() as CommentSpan.Text).text
        last() shouldBe "Hello"

        locale = Locale.FRENCH
        val refreshed = async(dispatcher) { env.repo.refresh(subject) }
        advanceUntilIdle()
        refreshed.await() shouldBe true
        last() shouldBe "Bonjour"
        env.requests.count { it.path == "/comments/translate" } shouldBe 2
        question.cancel()
        translation.cancel()
    }

    @Test
    fun `two collectors cause one request, one leaves, the other keeps its answer`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val calls = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        val env = buildEnv(dispatcher) { _, path, _ ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                "/comments" -> {
                    calls.incrementAndGet()
                    gate.await()
                    200 to groupJson(text = "SHARED")
                }
                else -> 404 to "{}"
            }
        }
        val subject = CommentsSubject.Title(testManga())
        val s1 = mutableListOf<CommentsState>()
        val s2 = mutableListOf<CommentsState>()
        val j1 = launch(dispatcher) { env.repo.observe(subject).collect { s1.add(it) } }
        val j2 = launch(dispatcher) { env.repo.observe(subject).collect { s2.add(it) } }
        advanceUntilIdle()

        // Not before the sites are known, so with the user's order
        env.questions.single().body.contains(""""order":["toons"]""") shouldBe true

        // First collector leaves before answer arrives
        j1.cancel()
        gate.complete(Unit)
        advanceUntilIdle()

        calls.get() shouldBe 1
        s2.last().phase shouldBe CommentsState.Phase.DONE
        s2.last().groups.first().items.first().text.first().spans.first() shouldBe CommentSpan.Text("SHARED")
        j2.cancel()
    }

    @Test
    fun `refresh bypasses fresh cache for this subject only without cancelling others`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val count = AtomicInteger(0)
        val env = buildEnv(dispatcher) { _, path, _ ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                "/comments" -> 200 to groupJson(text = "v${count.incrementAndGet()}")
                else -> 404 to "{}"
            }
        }
        val subject = CommentsSubject.Title(testManga())
        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) { env.repo.observe(subject).collect { states.add(it) } }
        advanceUntilIdle()
        count.get() shouldBe 1

        // Explicit refresh must ask again even though freshUntil is far in the future (Item 8)
        env.repo.refresh(subject)
        advanceUntilIdle()
        count.get() shouldBe 2
        states.last().groups.first().items.first().text.first().spans.first() shouldBe CommentSpan.Text("v2")
        job.cancel()
    }

    @Test
    fun `pending failure keeps newest groups and pending result is never stored as fresh`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val attempt = AtomicInteger(0)
        val env = buildEnv(dispatcher) { _, path, _ ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                "/comments" -> {
                    when (attempt.incrementAndGet()) {
                        1 -> 200 to groupJson(text = "FIRST_PENDING", siteState = "pending")
                        2 -> FakeCommentsServer.NO_CONNECTION to "" // second attempt fails
                        else -> 200 to groupJson(text = "AFTER_REOPEN", siteState = "ok")
                    }
                }
                else -> 404 to "{}"
            }
        }
        val subject = CommentsSubject.Title(testManga())
        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) { env.repo.observe(subject).collect { states.add(it) } }
        // Not until idle: that would skip the pause after the failure
        advanceTimeBy(500L)
        runCurrent()

        // Must keep FIRST_PENDING groups when second attempt fails (Item 10)
        states.last().phase shouldBe CommentsState.Phase.UNREACHABLE
        states.last().groups.first().items.first().text.first().spans.first() shouldBe CommentSpan.Text("FIRST_PENDING")

        advanceTimeBy(5000L)
        runCurrent()
        attempt.get() shouldBe 3
        states.last().phase shouldBe CommentsState.Phase.DONE
        states.last().groups.first().items.first().text.first().spans.first() shouldBe CommentSpan.Text("AFTER_REOPEN")
        job.cancel()
    }

    @Test
    fun `backoff pauses page and episodes on connection failure but not on 502`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var nextCode = 502
        val env = buildEnv(dispatcher) { _, _, _ ->
            nextCode to """{"error":"Site failed","retry_after":30}"""
        }
        val group = CommentGroup(
            ref = "toons:en:95:e1", site = "toons", name = "Toons", ofChapter = true,
            label = "Ep 1", count = 1, url = "", orders = listOf(CommentOrder.BEST),
            order = CommentOrder.BEST, items = emptyList(), next = "c1", stale = false,
        )
        val subject = CommentsSubject.Title(testManga())

        // 502 of a single site must NOT start server backoff (Item 13)
        env.repo.page(subject, group, CommentOrder.BEST, cursor = "c1") shouldBe CommentPage.Failed(offline = false)
        val callsAfter502 = env.requests.size
        env.repo.episodes(PickFrom("toons", "95", "en"), near = 1.0).shouldBeNull()
        (env.requests.size > callsAfter502) shouldBe true

        // Connection error (-1 -> IOException) starts backoff: next episodes() does not hit network
        nextCode = FakeCommentsServer.NO_CONNECTION
        env.repo.episodes(PickFrom("toons", "95", "en"), near = 1.0).shouldBeNull()
        val callsAfterIo = env.requests.size
        env.repo.episodes(PickFrom("toons", "95", "en"), near = 1.0).shouldBeNull()
        env.requests.size shouldBe callsAfterIo
    }

    @Test
    fun `tracker link change while observing triggers linked request`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tracks = MutableStateFlow<List<Track>>(emptyList())
        val env = buildEnv(dispatcher, tracksFlow = tracks) { _, path, _ ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                "/comments" -> 200 to groupJson()
                else -> 404 to "{}"
            }
        }
        val subject = CommentsSubject.Title(testManga())
        val job = launch(dispatcher) { env.repo.observe(subject).collect { } }
        advanceUntilIdle()
        env.requests.any { it.path == "/comments" && it.body.contains(""""mode":"auto"""") } shouldBe true

        // Link tracker while open -> asks again in linked mode (Item 12)
        tracks.value = listOf(malTrack(remoteId = 12345L))
        advanceUntilIdle()
        env.requests.any { it.path == "/comments" && it.body.contains(""""mode":"linked"""") } shouldBe true
        job.cancel()
    }

    @Test
    fun `disk cache writes two separate files and enforces byte size limit`() {
        val dir = File.createTempFile("comments-cache-test", "").apply {
            delete()
            mkdirs()
            deleteOnExit()
        }
        val commentsFile = File(dir, "comments_cache.json")
        val translationsFile = File(dir, "comments_translations.json")
        val cache = CommentsDiskCache(
            commentsFile = commentsFile,
            translationsFile = translationsFile,
            maxFileBytes = 600,
            persistDelayMillis = 0L,
        )
        cache.ensureServerAddress("https://scores.example.test")
        cache.putTranslation("k1", Translation.Done("ko", listOf(CommentBlock(false, listOf(CommentSpan.Text("a".repeat(300)))))))
        cache.putTranslation("k2", Translation.Done("ko", listOf(CommentBlock(false, listOf(CommentSpan.Text("b".repeat(300)))))))

        translationsFile.exists() shouldBe true
        commentsFile.exists() shouldBe false
        (translationsFile.length() <= 600L) shouldBe true
    }

    @Test
    fun `refreshSites completes getLanguages even when sites emit and preserves forced refresh`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = buildEnv(dispatcher, appLocale = { Locale.FRENCH }) { _, path, _ ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en","ko"],"to":["en","fr"]}"""
                "/comments" -> 200 to groupJson()
                else -> 404 to "{}"
            }
        }
        val subject = CommentsSubject.Title(testManga())
        val job = launch(dispatcher) { env.repo.observe(subject).collect { } }
        advanceUntilIdle()

        // Item 1: getLanguages must NOT be cancelled when _sites updates
        env.requests.any { it.path == "/comments/languages" } shouldBe true
        env.repo.languages.value.to shouldBe listOf("en", "fr")
        // Neither the sites nor the languages that arrive cause a question of their own
        env.questions.single().body.contains(""""target":"fr"""") shouldBe true
        job.cancel()
    }

    @Test
    fun `backoff wake timer wakes UNREACHABLE page automatically`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val commentsCalls = AtomicInteger(0)
        val env = buildEnv(dispatcher) { _, path, _ ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                "/comments" -> {
                    if (commentsCalls.incrementAndGet() == 1) FakeCommentsServer.NO_CONNECTION to "" else 200 to groupJson(text = "RECOVERED")
                }
                else -> 404 to "{}"
            }
        }
        val subject = CommentsSubject.Title(testManga())
        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) { env.repo.observe(subject).collect { states.add(it) } }
        runCurrent()
        states.last().phase shouldBe CommentsState.Phase.UNREACHABLE

        // Item 2: the end of initialBackoffMillis (5000ms) wakes the UNREACHABLE page, nothing before
        advanceTimeBy(4999L)
        runCurrent()
        commentsCalls.get() shouldBe 1
        advanceTimeBy(1L)
        runCurrent()
        commentsCalls.get() shouldBe 2
        states.last().phase shouldBe CommentsState.Phase.DONE
        states.last().groups.first().items.first().text.first().spans.first() shouldBe CommentSpan.Text("RECOVERED")
        job.cancel()
    }

    @Test
    fun `replaced flight after refresh does not overwrite newer answer`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val firstGate = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        val env = buildEnv(dispatcher) { _, path, _ ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                "/comments" -> {
                    if (calls.incrementAndGet() == 1) {
                        firstGate.await()
                        200 to groupJson(text = "OLD_FLIGHT")
                    } else {
                        200 to groupJson(text = "NEW_REFRESH")
                    }
                }
                else -> 404 to "{}"
            }
        }
        val subject = CommentsSubject.Title(testManga())
        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) { env.repo.observe(subject).collect { states.add(it) } }
        advanceUntilIdle()

        // Trigger refresh while first flight is still blocked -> second flight finishes first
        val refreshDeferred = async(dispatcher) { env.repo.refresh(subject) }
        advanceUntilIdle()
        refreshDeferred.await() shouldBe true
        states.last().groups.first().items.first().text.first().spans.first() shouldBe CommentSpan.Text("NEW_REFRESH")
        calls.get() shouldBe 2

        // Item 4: release old flight -> must NOT overwrite newer answer in state or cache
        firstGate.complete(Unit)
        advanceUntilIdle()
        states.last().groups.first().items.first().text.first().spans.first() shouldBe CommentSpan.Text("NEW_REFRESH")
        env.cacheFile.readText().contains("OLD_FLIGHT") shouldBe false
        job.cancel()
    }

    @Test
    fun `two collectors of one subject with one refresh send one question and both reach DONE`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val calls = AtomicInteger(0)
        val env = buildEnv(dispatcher) { _, path, _ ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                "/comments" -> 200 to groupJson(text = "v${calls.incrementAndGet()}")
                else -> 404 to "{}"
            }
        }
        val subject = CommentsSubject.Title(testManga())
        val s1 = mutableListOf<CommentsState>()
        val s2 = mutableListOf<CommentsState>()
        val j1 = launch(dispatcher) { env.repo.observe(subject).collect { s1.add(it) } }
        val j2 = launch(dispatcher) { env.repo.observe(subject).collect { s2.add(it) } }
        advanceUntilIdle()
        calls.get() shouldBe 1

        val refreshed = async(dispatcher) { env.repo.refresh(subject) }
        advanceUntilIdle()
        refreshed.await() shouldBe true
        calls.get() shouldBe 2
        s1.last().phase shouldBe CommentsState.Phase.DONE
        s2.last().phase shouldBe CommentsState.Phase.DONE
        s1.last().groups.first().items.first().text.first().spans.first() shouldBe CommentSpan.Text("v2")
        s2.last().groups.first().items.first().text.first().spans.first() shouldBe CommentSpan.Text("v2")
        j1.cancel()
        j2.cancel()
    }

    @Test
    fun `refresh returns true on answer and false on failure, offline, or when observer leaves`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val online = MutableStateFlow(true)
        var mode = "ok"
        val gate = CompletableDeferred<Unit>()
        val env = buildEnv(dispatcher, networkOnline = online) { _, path, _ ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                "/comments" -> when (mode) {
                    "ok" -> 200 to groupJson()
                    "fail" -> FakeCommentsServer.NO_CONNECTION to ""
                    else -> {
                        gate.await()
                        200 to groupJson()
                    }
                }
                else -> 404 to "{}"
            }
        }
        val subject = CommentsSubject.Title(testManga())

        // Below never until idle: a server that keeps failing is asked again without end
        // No observer -> false at once
        env.repo.refresh(subject) shouldBe false

        val job = launch(dispatcher) { env.repo.observe(subject).collect { } }
        runCurrent()

        // Answer -> true
        val rOk = async(dispatcher) { env.repo.refresh(subject) }
        runCurrent()
        rOk.await() shouldBe true

        // Failure -> false
        mode = "fail"
        val rFail = async(dispatcher) { env.repo.refresh(subject) }
        runCurrent()
        rFail.await() shouldBe false

        // Offline -> false
        online.value = false
        runCurrent()
        val rOff = async(dispatcher) { env.repo.refresh(subject) }
        runCurrent()
        rOff.await() shouldBe false

        // Observer leaves while waiting -> false
        online.value = true
        mode = "wait"
        runCurrent()
        val rLeave = async(dispatcher) { env.repo.refresh(subject) }
        runCurrent()
        rLeave.isCompleted shouldBe false
        job.cancel()
        runCurrent()
        rLeave.await() shouldBe false
        gate.complete(Unit)
    }

    @Test
    fun `refresh completes when observeSnapshot restarts mid-flight and on back-to-back refreshes`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tracks = MutableStateFlow<List<Track>>(emptyList())
        val gate = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        val env = buildEnv(dispatcher, tracksFlow = tracks) { _, path, _ ->
            when (path) {
                "/comments/sites" -> 200 to """[{"site":"toons","name":"Toons","scopes":["title"],"official":true,"orders":["best"],"default_on":true}]"""
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                "/comments" -> {
                    val n = calls.incrementAndGet()
                    if (n == 2) gate.await()
                    200 to groupJson(text = "v$n")
                }
                else -> 404 to "{}"
            }
        }
        val subject = CommentsSubject.Title(testManga())
        val job = launch(dispatcher) { env.repo.observe(subject).collect { } }
        advanceUntilIdle()

        // Start forced refresh (call #2 blocks on gate), then restart snapshot via trackIds change
        val r1 = async(dispatcher) { env.repo.refresh(subject) }
        advanceUntilIdle()
        tracks.value = listOf(malTrack(remoteId = 99L))
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()
        r1.await() shouldBe true

        // Two refreshes in quick succession: both return true
        val r2 = async(dispatcher) { env.repo.refresh(subject) }
        val r3 = async(dispatcher) { env.repo.refresh(subject) }
        advanceUntilIdle()
        r2.await() shouldBe true
        r3.await() shouldBe true
        job.cancel()
    }
}
