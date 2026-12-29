package eu.kanade.tachiyomi.data.scores

import eu.kanade.tachiyomi.data.scores.ScoresReply.Companion.detail
import eu.kanade.tachiyomi.data.scores.ScoresReply.Companion.entry
import eu.kanade.tachiyomi.data.scores.ScoresReply.Companion.match
import eu.kanade.tachiyomi.data.scores.ScoresRepository.DialogLookupResult
import eu.kanade.tachiyomi.data.scores.ScoresTestBed.Companion.keyOf
import eu.kanade.tachiyomi.data.scores.ScoresTestBed.Companion.manga
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** What becomes of a question while the title, the server or the settings change around it. */
@OptIn(ExperimentalCoroutinesApi::class)
class ScoresRepositoryLifecycleTest {

    @TempDir
    lateinit var folder: File

    private var sourceId: Long? = null
    private val bed by lazy { ScoresTestBed(TestCoroutineScheduler(), folder, sourceIds = { sourceId }) }
    private val repository get() = bed.repository
    private val server get() = bed.server
    private val title = manga(1L)
    private val key = keyOf(title)

    /** A server on which the entry of a tracker or a link has the same number. */
    private fun knowsEverything(question: ScoresQuestion): ScoresReply {
        question.id?.let { return detail(entry(it, "Detail", score = 90)) }
        return match(question) { item ->
            val identity = nameOf(item)
            entry(identity.substringAfter(':').toLongOrNull() ?: 1L, identity)
        }
    }

    private fun ScoresReply.after(gate: CompletableDeferred<Unit>) = ScoresReply(body, code, timesOut) { gate.await() }

    private fun trackedQuery(id: Long) = ScoreQuery(key, "Title 1", ids = ScoreIds(anilist = id))

    private fun remember(id: Long, query: ScoreQuery) =
        bed.cache.put(key.serialize(), ScoreEntry(ScoreStatus.MATCHED, id = id, title = "Remembered"), query)

    // Who may write

    @Test
    fun `the answer on its way is accepted by an observer that finds a wrong entry remembered, in either order`() {
        for (refreshFirst in listOf(true, false)) {
            remember(111L, trackedQuery(111L))
            val gate = CompletableDeferred<Unit>()
            server.answer = { if (it.id == null) knowsEverything(it).after(gate) else knowsEverything(it) }

            lateinit var screen: ScoresTestBed.Screen
            val steps = listOf<() -> Unit>(
                { bed.scope.launch { repository.refresh(trackedQuery(222L)) } },
                { screen = bed.open(trackedQuery(222L)) },
            )
            for (step in if (refreshFirst) steps else steps.reversed()) {
                step()
                bed.scheduler.runCurrent()
            }
            screen.shown shouldBe ScoreEntry(ScoreStatus.NONE)
            gate.complete(Unit)
            bed.advance(1_000L)
            screen.shown?.id shouldBe 222L
            screen.close()
            bed.advance(1_000L)
        }
    }

    @Test
    fun `an entry that is gone does not come back with an older batch`() {
        val query = ScoreQuery(key, "Title 1")
        remember(50L, query)
        bed.advance(ScoresDiskCache.DEFAULT_TTL_MILLIS + 1L)
        val gate = CompletableDeferred<Unit>()
        var matches = 0
        server.answer = { question ->
            when {
                question.id != null -> ScoresReply.error(404)
                ++matches == 1 -> match(question) { entry(50L, "Gone") }.after(gate)
                matches == 2 -> ScoresReply.error(500)
                else -> match(question) { entry(60L, "New") }
            }
        }
        val screen = bed.open(query)
        bed.advance(100L)
        matches shouldBe 1
        screen.shown?.id shouldBe 50L

        bed.scope.launch { repository.refresh(query) }
        bed.advance(100L)
        screen.shown?.id shouldBe null
        val seen = screen.history.size
        gate.complete(Unit)
        bed.advance(1_000L)
        screen.history.drop(seen).map { it?.id } shouldNotContain 50L
        screen.shown?.id shouldBe 60L
    }

    @Test
    fun `an observer that relied on the refresh of an entry that is gone gets the new one`() {
        val query = ScoreQuery(key, "Title 1")
        remember(50L, query)
        bed.advance(ScoresDiskCache.DEFAULT_TTL_MILLIS + 1L)
        val gate = CompletableDeferred<Unit>()
        var matches = 0
        server.answer = { question ->
            when {
                question.id != null -> ScoresReply.error(404).after(gate)
                ++matches == 1 -> ScoresReply.error(500)
                else -> match(question) { entry(60L, "New") }
            }
        }
        bed.scope.launch { repository.refresh(query) }
        bed.scheduler.runCurrent()
        val screen = bed.open(query)
        bed.advance(100L)
        gate.complete(Unit)
        bed.advance(1_000L)
        screen.shown?.id shouldBe 60L
        matches shouldBe 2
    }

    @Test
    fun `a server that changes at any moment while a batch is stored has its own answers in the end`() {
        val titles = listOf(manga(1L), manga(2L))
        val names = titles.map { "title:${it.title}" }
        var reads = 0
        do {
            val bed = ScoresTestBed(TestCoroutineScheduler(), File(folder, "$reads").apply { mkdirs() })
            var hasChanged = false
            bed.server.answer = { question ->
                val reply = match(question) { entry(1L, "${question.host}/${nameOf(it)}") }
                ScoresReply(reply.body) {
                    if (!hasChanged) {
                        bed.afterReads(reads) {
                            hasChanged = true
                            bed.preferences.setServer("https://b.example.org", "other key")
                        }
                    }
                }
            }
            val screens = titles.map { bed.open(it) }
            bed.advance(10_000L)
            if (hasChanged) {
                withClue("after $reads reads") {
                    val asked = bed.server.questions.filter { it.host == "b.example.org" }
                    asked.flatMap { it.items }.map(::nameOf) shouldContainAll names
                    asked.map { it.key }.toSet() shouldBe setOf("other key")
                    screens.map { it.shown?.title } shouldBe names.map { "b.example.org/$it" }
                    titles.map { bed.cache.get(keyOf(it).serialize())?.entry?.title } shouldBe
                        names.map { "b.example.org/$it" }
                }
            }
            bed.scope.cancel()
            reads++
        } while (hasChanged)
        // The two titles are checked one after the other
        reads shouldBeGreaterThan 2
    }

    // What a title is

    @Test
    fun `another tracker reaches the page, the list and the dialog of a title that stays open`() {
        server.answer = ::knowsEverything
        bed.track(title, 111L)
        val page = bed.open(manga(1L, author = "Author"))
        val list = bed.open(title)
        bed.advance(1_000L)
        page.shown?.id shouldBe 111L
        list.shown?.id shouldBe 111L

        bed.track(title, 222L)
        val dialog = bed.scope.async { repository.loadForDialog(title) }
        bed.advance(1_000L)
        (dialog.getCompleted() as DialogLookupResult.Entry).entry.id shouldBe 222L
        page.shown?.id shouldBe 222L
        list.shown?.id shouldBe 222L

        // Also without a dialog, and nothing is asked when a tracker only reports progress
        bed.track(title, 333L)
        bed.advance(1_000L)
        page.shown?.id shouldBe 333L
        list.shown?.id shouldBe 333L
        val asked = server.questions.size
        bed.track(title, null)
        bed.track(title, 333L)
        bed.advance(1_000L)
        server.questions.size shouldBe asked

        // Without a tracker the title counts again, not what the tracker found
        bed.track(title, null)
        bed.advance(1_000L)
        page.shown?.title shouldBe "title:Title 1"
        list.shown?.title shouldBe "title:Title 1"
    }

    @Test
    fun `an entry found with two trackers is not shown for the one that is left`() {
        server.answer = ::knowsEverything
        bed.track(title, 111L, malId = 222L)
        val page = bed.open(title)
        bed.advance(1_000L)
        page.shown?.title shouldBe "tracker:111+mal:222"

        server.answer = { ScoresReply.timeout }
        bed.track(title, null, malId = 222L)
        bed.scheduler.runCurrent()
        page.shown shouldBe ScoreEntry(ScoreStatus.NONE)
        bed.advance(FakeScoresServer.TIMEOUT_MILLIS + 1_000L)
        page.shown shouldBe ScoreEntry(ScoreStatus.NONE)

        server.answer = ::knowsEverything
        bed.advance(ScoresRepository.DEFAULT_INITIAL_BACKOFF_MILLIS)
        page.shown?.title shouldBe "mal:222"
    }

    @Test
    fun `an entry found with two trackers is not shown for the one that is left after a cold start`() {
        server.answer = ::knowsEverything
        bed.track(title, 111L, malId = 222L)
        bed.open(title)
        bed.advance(1_000L)
        bed.scope.cancel()

        val next = ScoresTestBed(TestCoroutineScheduler(), folder)
        next.cache.get(key.serialize())?.entry?.title shouldBe "tracker:111+mal:222"
        next.server.answer = { ScoresReply.timeout }
        next.track(title, null, malId = 222L)
        val first = next.scope.async { next.repository.cachedEntry(title) }
        next.scheduler.runCurrent()
        first.getCompleted() shouldBe null
        next.repository.rememberedEntry(key) shouldBe null
        val page = next.open(title)
        next.advance(FakeScoresServer.TIMEOUT_MILLIS + 1_000L)
        page.shown shouldBe null

        next.server.answer = ::knowsEverything
        next.advance(ScoresRepository.DEFAULT_INITIAL_BACKOFF_MILLIS)
        page.shown?.title shouldBe "mal:222"
    }

    @Test
    fun `a dialog that finds other ids in the source's data takes the observers along`() {
        server.answer = ::knowsEverything
        sourceId = 111L
        val list = bed.open(title)
        bed.advance(1_000L)
        list.shown?.id shouldBe 111L

        sourceId = 222L
        val dialog = bed.scope.async { repository.loadForDialog(title) }
        bed.advance(1_000L)
        (dialog.getCompleted() as DialogLookupResult.Entry).entry.id shouldBe 222L
        list.shown?.id shouldBe 222L
    }

    @Test
    fun `of two observers that know as much the newest decides`() {
        server.answer = ::knowsEverything
        val first = bed.open(trackedQuery(111L))
        bed.advance(1_000L)
        first.shown?.id shouldBe 111L
        val second = bed.open(trackedQuery(222L))
        bed.advance(1_000L)
        second.shown?.id shouldBe 222L

        // And when it leaves, the title is again what the other one knows
        second.close()
        bed.advance(1_000L)
        first.shown?.id shouldBe 111L
    }

    // Which request counts as asked

    @Test
    fun `a refresh from before scores were switched off holds nobody up`() {
        val gate = CompletableDeferred<Unit>()
        server.answer = { knowsEverything(it).after(gate) }
        bed.scope.launch { repository.refresh(title) }
        bed.scheduler.runCurrent()
        server.questions.size shouldBe 1

        bed.preferences.enabled.set(false)
        bed.scheduler.runCurrent()
        bed.preferences.enabled.set(true)
        bed.scheduler.runCurrent()
        server.answer = { question -> match(question) { entry(2L, "New question") } }
        val screen = bed.open(title)
        bed.advance(1_000L)
        screen.shown?.title shouldBe "New question"

        gate.complete(Unit)
        bed.advance(1_000L)
        screen.shown?.title shouldBe "New question"
        repository.openOrderRecords shouldBe 0
    }

    @Test
    fun `switching scores off leaves the dialog that shares a batch its answer`() {
        val gate = CompletableDeferred<Unit>()
        server.answer = { knowsEverything(it).after(gate) }
        bed.open(title)
        bed.advance(100L)
        val dialog = bed.scope.async { repository.loadForDialog(title) }
        bed.scheduler.runCurrent()
        server.questions.size shouldBe 1

        bed.preferences.enabled.set(false)
        bed.scheduler.runCurrent()
        gate.complete(Unit)
        bed.advance(1_000L)
        (dialog.getCompleted() as DialogLookupResult.Entry).entry.id shouldBe 1L
    }

    @Test
    fun `the batch asks once for an observer that relied on a dialog in vain`() {
        val gate = CompletableDeferred<Unit>()
        server.answer = { ScoresReply.error(500).after(gate) }
        val dialog = bed.scope.async { repository.loadForDialog(title) }
        bed.scheduler.runCurrent()
        val screen = bed.open(title)
        bed.advance(1_000L)
        server.questions.size shouldBe 1

        gate.complete(Unit)
        bed.advance(60_000L)
        dialog.getCompleted() shouldBe DialogLookupResult.Unreachable
        server.questions.size shouldBe 2
        screen.shown shouldBe null
        repository.isBackingOff() shouldBe false
    }

    // Failures and the rest

    @Test
    fun `a refresh whose page is gone still starts the rest, after which the list gets its scores`() {
        server.answer = { ScoresReply.timeout }
        val page = bed.scope.launch { repository.refresh(title) }
        bed.scheduler.runCurrent()
        val list = bed.open(title)
        bed.advance(100L)
        page.cancel()
        bed.advance(FakeScoresServer.TIMEOUT_MILLIS)
        repository.isBackingOff() shouldBe true
        server.questions.size shouldBe 1

        server.answer = ::knowsEverything
        bed.advance(ScoresRepository.DEFAULT_INITIAL_BACKOFF_MILLIS + 1_000L)
        list.shown?.id shouldBe 1L
    }

    @Test
    fun `a dialog's own failure starts no rest`() {
        server.answer = { ScoresReply.timeout }
        val dialog = bed.scope.async { repository.loadForDialog(title) }
        bed.advance(FakeScoresServer.TIMEOUT_MILLIS + 1L)
        dialog.getCompleted() shouldBe DialogLookupResult.Unreachable
        repository.isBackingOff() shouldBe false
    }

    @Test
    fun `a cover that was asked for before the rest does not end it`() {
        bed.advance(1_000L)
        val startedAt = bed.scheduler.currentTime
        bed.advance(1_000L)
        repository.recordCoverFailure(ScoresException("offline"), startedAt, repository.configuration())
        repository.isBackingOff() shouldBe true
        bed.advance(1_000L)
        repository.recordCoverSuccess(startedAt, repository.configuration())
        repository.isBackingOff() shouldBe true
    }

    @Test
    fun `whoever hears of another key no longer meets the rest of the old one`() {
        bed.advance(1_000L)
        val old = repository.configuration()
        repository.recordCoverFailure(ScoresException("wrong key", httpCode = 403), bed.scheduler.currentTime, old)
        repository.isBackingOff() shouldBe true
        val resting = mutableListOf<Boolean>()
        bed.scope.launch(Dispatchers.Unconfined) {
            repository.configurationFlow.drop(1).collect { resting += repository.isBackingOff() }
        }
        bed.preferences.setServer(ScoresTestBed.ADDRESS, "right key")
        bed.scheduler.runCurrent()
        resting shouldBe listOf(false)
        repository.recordCoverFailure(ScoresException("wrong key", httpCode = 403), bed.scheduler.currentTime, old)
        repository.isBackingOff() shouldBe false
    }

    @Test
    fun `an unusable answer leaves good scores in place`() {
        server.answer = ::knowsEverything
        val screen = bed.open(title)
        bed.advance(1_000L)
        screen.shown?.id shouldBe 1L

        server.answer = { detail(entry(1L, "Bad", ratings = "[{}]")) }
        bed.scope.launch { repository.refresh(title) }
        bed.advance(1_000L)
        screen.shown?.title shouldBe "title:Title 1"
        repository.isBackingOff() shouldBe true
        bed.cache.get(key.serialize())?.entry?.status shouldBe ScoreStatus.MATCHED
    }

    @Test
    fun `nothing is remembered about the order of requests that are done`() {
        server.answer = ::knowsEverything
        for (id in 1L..300L) {
            val screen = bed.open(manga(id))
            bed.scope.launch { repository.refresh(manga(id)) }
            if (id % 10 == 0L) bed.scope.launch { repository.link(1L, "/title/$id", id) }
            bed.advance(100L)
            screen.close()
        }
        bed.advance(1_000L)
        repository.openOrderRecords shouldBe 0
    }

    @Test
    fun `choosing what was already chosen asks again`() {
        server.answer = ::knowsEverything
        val screen = bed.open(title)
        bed.advance(1_000L)
        bed.scope.launch { repository.automatic(title.source, title.url) }
        bed.advance(1_000L)
        screen.shown?.id shouldBe 1L
    }
}
