package eu.kanade.tachiyomi.data.comments

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.track.model.Track
import java.util.concurrent.atomic.AtomicInteger

/** From asking to the end: refreshed, joined, given up and answered late. */
@OptIn(ExperimentalCoroutinesApi::class)
class CommentsQuestionLifeTest {

    @Test
    fun `a refresh joins the same question while it is open and ends with it`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val env = commentsEnv(dispatcher) {
            gate.await()
            200 to groupJson(text = "ANSWER")
        }
        val subject = CommentsSubject.Title(testManga())
        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) { env.repo.observe(subject).collect { states += it } }
        advanceUntilIdle()

        val refreshed = async(dispatcher) { env.repo.refresh(subject) }
        advanceUntilIdle()
        env.questions shouldHaveSize 1
        refreshed.isCompleted shouldBe false

        gate.complete(Unit)
        advanceUntilIdle()
        refreshed.await() shouldBe true
        states.last().phase shouldBe CommentsState.Phase.DONE
        states.last().firstText shouldBe "ANSWER"
        env.questions shouldHaveSize 1
        job.cancel()
    }

    @Test
    fun `an answer to the question before a restored pick is neither shown nor stored`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val env = commentsEnv(dispatcher) { body ->
            if (body.contains("picked")) {
                200 to groupJson(text = "WITH_PICK")
            } else {
                gate.await()
                200 to groupJson(text = "BEFORE")
            }
        }
        val chapter = Chapter.create().copy(url = "/ch/1", chapterNumber = 1.0, name = "Ch 1")
        val subject = CommentsSubject.Chapter(testManga(url = "/title/1"), chapter, listOf(chapter))
        env.repo.pick(subject, env.offer(subject), Episode("e1", 1.0, "Ep 1", null))
        val backup = env.commentsPrefs.pickedEpisodes.get()
        env.commentsPrefs.pickedEpisodes.set("")

        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) { env.repo.observe(subject).collect { states += it } }
        advanceUntilIdle()
        env.commentsPrefs.pickedEpisodes.set(backup)
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()

        env.questions shouldHaveSize 2
        states.last().firstText shouldBe "WITH_PICK"
        states.none { it.firstText == "BEFORE" } shouldBe true
        env.cacheFile.readText().contains("WITH_PICK") shouldBe true
        env.cacheFile.readText().contains("BEFORE") shouldBe false
        job.cancel()
    }

    @Test
    fun `an answer to the question before another tracker entry is neither shown nor stored`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val tracks = MutableStateFlow(listOf(malTrack(1L)))
        val env = commentsEnv(dispatcher, tracks) { body ->
            if (body.contains(""""mal":2""")) {
                200 to groupJson(text = "SECOND")
            } else {
                gate.await()
                200 to groupJson(text = "FIRST")
            }
        }
        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) {
            env.repo.observe(CommentsSubject.Title(testManga())).collect { states += it }
        }
        advanceUntilIdle()
        tracks.value = listOf(malTrack(2L))
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()

        env.questions shouldHaveSize 2
        states.last().firstText shouldBe "SECOND"
        states.none { it.firstText == "FIRST" } shouldBe true
        env.cacheFile.readText().contains("FIRST") shouldBe false
        job.cancel()
    }

    @Test
    fun `a title that was corrected leaves the answer to another that still asks the same`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val env = commentsEnv(dispatcher) { body ->
            if (body.contains(""""mode":"linked"""")) {
                200 to groupJson(text = "CORRECTED")
            } else {
                gate.await()
                200 to groupJson(text = "SHARED")
            }
        }
        val corrected = testManga(id = 1L, url = "/title/1")
        val first = mutableListOf<CommentsState>()
        val second = mutableListOf<CommentsState>()
        val jobs = listOf(
            launch(dispatcher) { env.repo.observe(CommentsSubject.Title(corrected)).collect { first += it } },
            launch(dispatcher) {
                env.repo.observe(CommentsSubject.Title(testManga(id = 2L, url = "/title/2"))).collect { second += it }
            },
        )
        advanceUntilIdle()
        env.questions shouldHaveSize 1

        env.overrides.link(corrected.source, corrected.url, 42L)
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()
        first.last().firstText shouldBe "CORRECTED"
        first.none { it.firstText == "SHARED" } shouldBe true
        second.last().firstText shouldBe "SHARED"
        env.cacheFile.readText().contains("SHARED") shouldBe true
        jobs.forEach { it.cancel() }
    }

    @Test
    fun `after leaving the answer is remembered, unless the title was corrected meanwhile`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (isCorrected in listOf(false, true)) {
            val gate = CompletableDeferred<Unit>()
            val env = commentsEnv(dispatcher) {
                gate.await()
                200 to groupJson(text = "LATE")
            }
            val title = testManga()
            val job = launch(dispatcher) { env.repo.observe(CommentsSubject.Title(title)).collect {} }
            advanceUntilIdle()
            job.cancel()
            if (isCorrected) env.overrides.link(title.source, title.url, 42L)
            gate.complete(Unit)
            advanceUntilIdle()

            env.questions shouldHaveSize 1
            env.cacheFile.exists() shouldBe !isCorrected
        }
    }

    @Test
    fun `nothing is kept of a subject after its last visitor and whoever waited`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val calls = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        val env = commentsEnv(dispatcher) {
            if (calls.incrementAndGet() > 1) gate.await()
            200 to groupJson()
        }
        val subject = CommentsSubject.Title(testManga())
        val visits = List(2) { launch(dispatcher) { env.repo.observe(subject).collect {} } }
        advanceUntilIdle()
        env.repo.openSubjects shouldBe 1

        val waiting = async(dispatcher) { env.repo.refresh(subject) }
        advanceUntilIdle()
        visits[0].cancel()
        advanceUntilIdle()
        env.repo.openSubjects shouldBe 1
        waiting.isCompleted shouldBe false

        visits[1].cancel()
        advanceUntilIdle()
        waiting.await() shouldBe false
        env.repo.openSubjects shouldBe 0

        // Nobody looks: nothing is asked, and nothing is kept for that either
        env.repo.refresh(subject) shouldBe false
        env.repo.openSubjects shouldBe 0
        gate.complete(Unit)
    }

    @Test
    fun `a refresh that ends the pause asks for the other waiting titles too`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var isDown = true
        val env = commentsEnv(dispatcher) { if (isDown) FakeCommentsServer.NO_CONNECTION to "" else 200 to groupJson() }
        val subjects = listOf(testManga(), testManga(id = 2L, url = "/title/2", title = "Silver Garden"))
            .map { CommentsSubject.Title(it) }
        val states = subjects.map { mutableListOf<CommentsState>() }
        val jobs = subjects.mapIndexed { index, subject ->
            launch(dispatcher) { env.repo.observe(subject).collect { states[index] += it } }
        }
        // Never until idle: the pause would end by itself
        runCurrent()
        states.forEach { it.last().phase shouldBe CommentsState.Phase.UNREACHABLE }

        isDown = false
        val refreshed = async(dispatcher) { env.repo.refresh(subjects[0]) }
        runCurrent()
        refreshed.await() shouldBe true
        states.forEach { it.last().phase shouldBe CommentsState.Phase.DONE }
        jobs.forEach { it.cancel() }
    }

    @Test
    fun `another key for the same server asks again, though the question is the same`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val calls = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        val env = commentsEnv(dispatcher) {
            if (calls.incrementAndGet() == 1) {
                gate.await()
                401 to "{}"
            } else {
                200 to groupJson(text = "RIGHT_KEY")
            }
        }
        val states = mutableListOf<CommentsState>()
        val job = launch(dispatcher) {
            env.repo.observe(CommentsSubject.Title(testManga())).collect { states += it }
        }
        runCurrent()
        env.scoresPrefs.setServer("https://scores.example.test", "right-key")
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        states.last().phase shouldBe CommentsState.Phase.DONE
        states.last().firstText shouldBe "RIGHT_KEY"
        calls.get() shouldBe 2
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
