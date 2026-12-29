package eu.kanade.tachiyomi.data.scores

import eu.kanade.tachiyomi.data.scores.ScoresReply.Companion.detail
import eu.kanade.tachiyomi.data.scores.ScoresReply.Companion.entry
import eu.kanade.tachiyomi.data.scores.ScoresReply.Companion.match
import eu.kanade.tachiyomi.data.scores.ScoresRepository.DialogLookupResult
import eu.kanade.tachiyomi.data.scores.ScoresTestBed.Companion.keyOf
import eu.kanade.tachiyomi.data.scores.ScoresTestBed.Companion.manga
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** With scores off or without a server nothing is loaded or kept in memory, and nothing is lost either. */
@OptIn(ExperimentalCoroutinesApi::class)
class ScoresRepositoryInactiveTest {

    @TempDir
    lateinit var folder: File

    private val title = manga(1L)
    private val key = keyOf(title)
    private val found = "a.example.org/title:Title 1"

    private fun answer(question: ScoresQuestion): ScoresReply {
        question.id?.let { id ->
            val name = if (id == FOUND_ID) "title:Title 1" else "link:$id"
            return detail(entry(id, "${question.host}/$name"))
        }
        return match(question) { item -> entry(FOUND_ID, "${question.host}/${nameOf(item)}") }
    }

    private fun newBed(name: String = "app") =
        ScoresTestBed(TestCoroutineScheduler(), File(folder, name).apply { mkdirs() })
            .apply { server.answer = ::answer }

    /** Has shown the title and left it. */
    private fun usedBed(name: String = "app") = newBed(name).apply {
        val screen = open(title)
        advance(1_000L)
        screen.shown?.title shouldBe found
        screen.close()
        advance(1_000L)
        cache.isLoaded shouldBe true
        cache.peek(key.serialize())?.title shouldBe found
    }

    private fun ScoresTestBed.useNoServer() = preferences.setServer("", "")

    private fun ScoresTestBed.shouldKeepNothing() {
        scheduler.runCurrent()
        cache.isLoaded shouldBe false
        cache.peek(key.serialize()) shouldBe null
        overrides.isLoaded shouldBe false
    }

    /** What the file has, read by somebody else. */
    private fun ScoresTestBed.stored() = ScoresDiskCache(file).get(key.serialize())?.entry?.title

    /** Opens the title while the server can't be reached. */
    private fun ScoresTestBed.shownOffline(): Set<String?> {
        server.answer = { ScoresReply.timeout }
        val screen = open(title)
        advance(FakeScoresServer.TIMEOUT_MILLIS + 1_000L)
        screen.close()
        return screen.history.map { it?.title }.toSet()
    }

    @Test
    fun `switching off or removing the server empties the memory and keeps the file`() {
        val ways = listOf<ScoresTestBed.() -> Unit>({ preferences.enabled.set(false) }, { useNoServer() })
        ways.forEachIndexed { index, goInactive ->
            val bed = usedBed("way $index")
            val content = bed.file.readText()
            val before = bed.timesInactive
            bed.goInactive()
            bed.shouldKeepNothing()
            bed.timesInactive shouldNotBe before
            bed.file.readText() shouldBe content
        }
    }

    @Test
    fun `another key, address or no server opens nothing while scores are off after a restart`() {
        usedBed().scope.cancel()
        val bed = newBed()
        val content = bed.file.readText()
        bed.preferences.enabled.set(false)
        bed.shouldKeepNothing()

        bed.preferences.setServer(ScoresTestBed.ADDRESS, "another key")
        bed.shouldKeepNothing()
        bed.repository.onServerConfigChanged()
        bed.shouldKeepNothing()
        bed.preferences.setServer("https://b.example.org", "key")
        bed.shouldKeepNothing()
        bed.useNoServer()
        bed.shouldKeepNothing()
        bed.file.readText() shouldBe content
    }

    @Test
    fun `what is chosen without a server does not open the cache`() {
        val bed = usedBed()
        bed.useNoServer()
        bed.scheduler.runCurrent()
        bed.scope.launch { bed.repository.link(title.source, title.url, 15L) }
        bed.shouldKeepNothing()

        bed.preferences.setServer(ScoresTestBed.ADDRESS, "key")
        bed.scheduler.runCurrent()
        bed.shownOffline() shouldBe setOf(null)
        bed.cache.get(key.serialize()) shouldBe null
    }

    @Test
    fun `what was remembered for the same server is back at once, also without an answer`() {
        val switched = usedBed("switched")
        switched.preferences.enabled.set(false)
        switched.shouldKeepNothing()
        switched.preferences.enabled.set(true)
        switched.scheduler.runCurrent()
        switched.shownOffline() shouldBe setOf(found)

        val removed = usedBed("removed")
        removed.useNoServer()
        removed.shouldKeepNothing()
        removed.preferences.setServer(ScoresTestBed.ADDRESS, "key")
        removed.scheduler.runCurrent()
        removed.shownOffline() shouldBe setOf(found)

        // Another server that was only tried while scores were off
        val tried = usedBed("tried")
        tried.preferences.enabled.set(false)
        tried.scheduler.runCurrent()
        tried.preferences.setServer("https://b.example.org", "key")
        tried.shouldKeepNothing()
        tried.preferences.setServer(ScoresTestBed.ADDRESS, "key")
        tried.scheduler.runCurrent()
        tried.preferences.enabled.set(true)
        tried.scheduler.runCurrent()
        tried.shownOffline() shouldBe setOf(found)
    }

    @Test
    fun `a page that stays open is empty while scores are off, then has its score again`() {
        val bed = usedBed()
        bed.server.answer = { ScoresReply.timeout }
        val page = bed.open(title)
        bed.scheduler.runCurrent()
        bed.preferences.enabled.set(false)
        bed.shouldKeepNothing()
        page.shown shouldBe null
        bed.preferences.enabled.set(true)
        bed.scheduler.runCurrent()
        page.shown?.title shouldBe found
    }

    @Test
    fun `nothing of the old server comes back with another one`() {
        val bed = usedBed()
        bed.preferences.enabled.set(false)
        bed.scheduler.runCurrent()
        bed.preferences.setServer("https://b.example.org", "key")
        bed.scheduler.runCurrent()
        bed.preferences.enabled.set(true)
        bed.scheduler.runCurrent()
        bed.repository.rememberedEntry(key) shouldBe null
        bed.shownOffline().filterNotNull() shouldBe emptyList()
        bed.stored() shouldBe null
    }

    @Test
    fun `the Scores window works while scores are off, and leaves nothing behind`() {
        val bed = newBed()
        bed.preferences.enabled.set(false)
        bed.shouldKeepNothing()

        fun lookUp(): String? {
            val answer = bed.scope.async { bed.repository.loadForDialog(title) }
            bed.advance(1_000L)
            bed.shouldKeepNothing()
            return (answer.getCompleted() as? DialogLookupResult.Entry)?.entry?.title
        }

        fun choose(choice: suspend ScoresRepository.() -> Unit) {
            bed.scope.launch { bed.repository.choice() }
            bed.advance(1_000L)
            bed.shouldKeepNothing()
            bed.stored() shouldBe null
        }

        lookUp() shouldBe found
        bed.stored() shouldBe found
        // By the id that it finds in the file
        val asked = bed.server.questions.size
        lookUp() shouldBe found
        bed.server.questions.drop(asked).map { it.id } shouldBe listOf(FOUND_ID)

        choose { link(title.source, title.url, 15L) }
        lookUp() shouldBe "a.example.org/link:15"
        bed.stored() shouldBe "a.example.org/link:15"
        choose { suppress(title.source, title.url) }
        lookUp() shouldBe null
        choose { automatic(title.source, title.url) }
        lookUp() shouldBe found

        bed.preferences.enabled.set(true)
        bed.scheduler.runCurrent()
        bed.shownOffline() shouldBe setOf(found)
    }

    @Test
    fun `nothing stays when scores are switched off in the middle of the work`() {
        for (reads in 0..80) {
            val bed = newBed("after $reads")
            bed.afterReads(reads) { bed.preferences.enabled.set(false) }
            val page = bed.open(title)
            bed.scope.launch { bed.repository.refresh(title) }
            bed.advance(1_000L)
            bed.ignoreReads()
            if (!bed.preferences.enabled.get()) {
                bed.shouldKeepNothing()
                page.shown shouldBe null
                bed.preferences.enabled.set(true)
                bed.advance(1_000L)
            }
            page.shown?.title shouldBe found
            bed.scope.cancel()
        }
    }

    @Test
    fun `an observer that came while scores were off for a moment gets its score`() {
        for (reads in 0..40) {
            val bed = usedBed("moment $reads")
            bed.afterReads(reads) {
                bed.preferences.enabled.set(false)
                bed.afterReads(1) { bed.preferences.enabled.set(true) }
            }
            val page = bed.open(title)
            bed.advance(1_000L)
            bed.ignoreReads()
            bed.preferences.enabled.set(true)
            bed.advance(1_000L)
            page.shown?.title shouldBe found
            bed.scope.cancel()
        }
    }

    private companion object {
        const val FOUND_ID = 100L
    }
}
