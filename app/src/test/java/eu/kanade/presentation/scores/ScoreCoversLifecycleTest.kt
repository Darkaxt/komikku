package eu.kanade.presentation.scores

import eu.kanade.tachiyomi.data.scores.ChipPosition
import eu.kanade.tachiyomi.data.scores.FakeScoresServer
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScorePlacement
import eu.kanade.tachiyomi.data.scores.ScoresDiskCache
import eu.kanade.tachiyomi.data.scores.ScoresQuestion
import eu.kanade.tachiyomi.data.scores.ScoresReply
import eu.kanade.tachiyomi.data.scores.ScoresReply.Companion.detail
import eu.kanade.tachiyomi.data.scores.ScoresReply.Companion.entry
import eu.kanade.tachiyomi.data.scores.ScoresReply.Companion.match
import eu.kanade.tachiyomi.data.scores.ScoresRepository
import eu.kanade.tachiyomi.data.scores.ScoresTestBed
import eu.kanade.tachiyomi.data.scores.ScoresTestBed.Companion.manga
import eu.kanade.tachiyomi.data.scores.nameOf
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Tiles that come back after their title changed while none of them was there to hear of it. */
class ScoreCoversLifecycleTest {

    @TempDir
    lateinit var folder: File

    private val bed by lazy { ScoresTestBed(TestCoroutineScheduler(), folder) }
    private val covers by lazy { coversOf(bed) }
    private val title = manga(1L)

    private fun answer(question: ScoresQuestion): ScoresReply {
        question.id?.let { return detail(entry(it, "${question.host}/detail")) }
        return match(question) { item -> entry(1L, "${question.host}/${nameOf(item)}") }
    }

    private fun attach() = listOf(true, false).map { RepositoryTile(bed, covers, title, withPicture = it) }

    private fun recalled() =
        listOf(true, false).map { covers.recall(title.scoredIn(ScorePlacement.LIBRARY)!!, it)?.title }

    /** Shows the title in a grid and in a list, and leaves both. */
    private fun showAndLeave(name: String) {
        bed.server.answer = ::answer
        val tiles = attach()
        bed.advance(1_000L)
        tiles.map { it.shown?.title } shouldBe listOf(name, name)
        recalled() shouldBe listOf(name, name)
        tiles.forEach { it.detach() }
        bed.advance(1_000L)
    }

    /** The tiles come back while the server can't be reached: they show nothing, and [name] once it can. */
    private fun comeBackTo(name: String) {
        recalled() shouldBe listOf(null, null)
        bed.server.answer = { ScoresReply.timeout }
        val tiles = attach()
        bed.advance(FakeScoresServer.TIMEOUT_MILLIS + 1_000L)
        tiles.flatMap { it.history }.toSet() shouldBe setOf(null)
        recalled() shouldBe listOf(null, null)

        bed.server.answer = ::answer
        bed.advance(ScoresRepository.DEFAULT_INITIAL_BACKOFF_MILLIS + 1_000L)
        tiles.map { it.shown?.title } shouldBe listOf(name, name)
    }

    @Test
    fun `an entry of two trackers does not come back after one was removed on the title page`() {
        bed.track(title, 111L, malId = 222L)
        showAndLeave("a.example.org/tracker:111+mal:222")

        val page = bed.open(title)
        bed.advance(1_000L)
        bed.server.answer = { ScoresReply.timeout }
        bed.track(title, null, malId = 222L)
        bed.advance(FakeScoresServer.TIMEOUT_MILLIS + 1_000L)
        page.shown?.id shouldBe null
        page.close()
        bed.advance(1_000L)
        comeBackTo("a.example.org/mal:222")
    }

    @Test
    fun `an entry whose tracker was removed while nobody looked is gone after the first frame`() {
        bed.track(title, 111L, malId = 222L)
        showAndLeave("a.example.org/tracker:111+mal:222")
        bed.server.answer = { ScoresReply.timeout }
        bed.track(title, null, malId = 222L)

        val tiles = attach()
        bed.scheduler.runCurrent()
        tiles.map { it.shown } shouldBe listOf(null, null)
        tiles.forEach { it.detach() }
        bed.advance(FakeScoresServer.TIMEOUT_MILLIS + 1_000L)
        comeBackTo("a.example.org/mal:222")
    }

    @Test
    fun `an entry does not come back after another one was linked`() {
        showAndLeave("a.example.org/title:Title 1")
        bed.scope.launch { bed.repository.link(title.source, title.url, 15L) }
        bed.advance(1_000L)
        comeBackTo("a.example.org/link:15")
    }

    @Test
    fun `an entry does not come back after no scores was chosen, here or on another device`() {
        for (isHere in listOf(true, false)) {
            showAndLeave("a.example.org/title:Title 1")
            // A restore or a sync writes the setting without asking the repository
            val elsewhere = ScoreOverridesStore(bed.preferences)
            if (isHere) {
                bed.scope.launch { bed.repository.suppress(title.source, title.url) }
            } else {
                elsewhere.suppress(title.source, title.url)
            }
            bed.advance(1_000L)
            if (isHere) recalled() shouldBe listOf(null, null)

            val tiles = attach()
            bed.advance(1_000L)
            tiles.map { it.shown } shouldBe listOf(null, null)
            recalled() shouldBe listOf(null, null)
            tiles.forEach { it.detach() }
            elsewhere.automatic(title.source, title.url)
            bed.advance(1_000L)
        }
    }

    @Test
    fun `an entry that is gone from the server does not come back`() {
        showAndLeave("a.example.org/title:Title 1")
        bed.server.answer = { if (it.id != null) ScoresReply.error(404) else ScoresReply.error(500) }
        bed.scope.launch { bed.repository.refresh(title) }
        bed.advance(1_000L)
        comeBackTo("a.example.org/title:Title 1")
    }

    @Test
    fun `an entry of another server does not come back`() {
        showAndLeave("a.example.org/title:Title 1")
        bed.preferences.setServer("https://b.example.org", "key")
        bed.advance(1_000L)
        comeBackTo("b.example.org/title:Title 1")
    }

    @Test
    fun `nothing of a title is remembered once scores are off, also when it was just being worked out`() {
        val place = CoverPlace(aspect = 2f / 3f, widthPx = 384, widthDp = 100, chips = ChipPosition.BOTTOM)
        val scored = title.scoredIn(ScorePlacement.LIBRARY)!!
        for (reads in 0..40) {
            bed.preferences.enabled.set(true)
            showAndLeave("a.example.org/title:Title 1")
            val entry = covers.recall(scored, withPicture = true)!!
            val settings = covers.settings.value!!
            bed.afterReads(reads) { bed.preferences.enabled.set(false) }
            val tiles = attach()
            bed.scope.launch { covers.address(scored, entry, settings, place) }
            bed.advance(1_000L)
            bed.ignoreReads()
            bed.preferences.enabled.set(false)
            bed.advance(1_000L)
            covers.rememberedTitles shouldBe 0
            tiles.map { it.shown } shouldBe listOf(null, null)
            tiles.forEach { it.detach() }
        }
    }

    @Test
    fun `an entry stays while it is asked for again`() {
        val name = "a.example.org/title:Title 1"
        showAndLeave(name)
        bed.advance(ScoresDiskCache.DEFAULT_TTL_MILLIS)
        bed.server.answer = { ScoresReply.timeout }
        val asked = bed.server.questions.size
        val tiles = attach()
        bed.advance(FakeScoresServer.TIMEOUT_MILLIS + 1_000L)
        bed.server.questions.size shouldBe asked + 1
        tiles.flatMap { it.history }.map { it?.title }.toSet() shouldBe setOf(name)
    }
}
