package eu.kanade.tachiyomi.data.scores

import eu.kanade.tachiyomi.data.scores.ScoresReply.Companion.detail
import eu.kanade.tachiyomi.data.scores.ScoresReply.Companion.entry
import eu.kanade.tachiyomi.data.scores.ScoresReply.Companion.match
import eu.kanade.tachiyomi.data.scores.ScoresRepository.DialogLookupResult
import eu.kanade.tachiyomi.data.scores.ScoresTestBed.Companion.keyOf
import eu.kanade.tachiyomi.data.scores.ScoresTestBed.Companion.manga
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.manga.model.Manga
import java.io.File
import kotlin.random.Random

/**
 * Many orders of what users, screens, syncs and servers do, against the real repository. Whatever happened, in the
 * end every visible title has the scores of the entry it means now. A failure names its seed and its events.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScoresRepositoryEventsTest {

    @Test
    fun `any order of events ends with the right scores and no loose ends`(@TempDir folder: File) {
        val server = FakeScoresServer()
        val failures = (1..SEQUENCES).mapNotNull { seed ->
            val sequence = EventSequence(seed, File(folder, "$seed").apply { mkdirs() }, server)
            try {
                sequence.run()
                null
            } catch (e: Throwable) {
                "seed $seed: $e\n${sequence.log.joinToString("\n")}"
            }
        }
        check(failures.isEmpty()) {
            val headlines = failures.joinToString("\n") { it.lineSequence().first() }
            "${failures.size} of $SEQUENCES sequences failed\n$headlines\n${failures.minBy { it.length }}"
        }
    }

    private class EventSequence(seed: Int, folder: File, private val server: FakeScoresServer) {
        private enum class Mood { GOOD, NONSENSE, NO_RATINGS, TIMEOUT, ERROR, WRONG_KEY }
        private class Asked(var answered: Mood? = null)
        private class Visible(val manga: Manga, val screen: ScoresTestBed.Screen)

        val log = mutableListOf<String>()
        private val random = Random(seed)
        private val scheduler = TestCoroutineScheduler()
        private val bed = ScoresTestBed(scheduler, folder, server)
        private val repository = bed.repository
        private val preferences = bed.preferences

        private var mood = Mood.GOOD
        private var latency = 10L
        private var keys = 0
        private val versions = HashMap<String, Int>()
        private val lastAsked = HashMap<String, Asked>()

        private val visible = mutableListOf<Visible>()
        private val dialogs = mutableListOf<Pair<Manga, Job>>()

        /** Titles for which a dialog may still be asking. */
        private val fromDialog = HashSet<Long>()
        private val problems = mutableListOf<String>()

        init {
            server.answer = ::answer
            server.questions.clear()
        }

        // The server: tracker 11 and 12 are of title 1, link 15 too, and 16 is a link it does not know

        private fun titleOf(identity: String): Long =
            identity.substringAfter(':').let { it.toLongOrNull()?.div(10) ?: it.substringAfter(' ').toLong() }

        private fun isKnown(identity: String) = !(identity.startsWith("link:") && identity.endsWith("6"))

        private fun idOf(identity: String): Long {
            if (identity.startsWith("link:")) return identity.substringAfter(':').toLong()
            val number = identity.substringAfter(':').toLongOrNull() ?: (titleOf(identity) * 10)
            return number * 1_000 + (versions[identity] ?: 0)
        }

        private fun identityOf(id: Long): String = when {
            id < 1_000 -> "link:$id"
            id / 1_000 % 10 == 0L -> "title:Title ${id / 10_000}"
            else -> "tracker:${id / 1_000}"
        }

        private fun answer(question: ScoresQuestion): ScoresReply {
            val identities = question.id?.let { listOf(identityOf(it)) } ?: question.items.map { nameOf(it) }
            log += "  ${scheduler.currentTime} $question $mood"
            if (identities.none { titleOf(it) in fromDialog }) {
                if (!preferences.enabled.get()) problems += "asked while off: $question"
                if (repository.isBackingOff()) problems += "asked while resting: $question"
            }
            val asked = Asked()
            identities.forEach { lastAsked["${question.host}/$it"] = asked }
            val answered = mood
            val ratings = if (answered == Mood.NO_RATINGS) "[{}]" else ScoresReply.rating(80)
            fun entryOf(identity: String) = entry(idOf(identity), "${question.host}/$identity", ratings = ratings)
            val reply = when (answered) {
                Mood.TIMEOUT -> ScoresReply.timeout
                Mood.ERROR -> ScoresReply.error(500)
                Mood.WRONG_KEY -> ScoresReply.error(403)
                Mood.NONSENSE -> ScoresReply("""{"items":[{}]}""")
                else -> when {
                    question.id == null -> match(question) { item ->
                        nameOf(item).takeIf(::isKnown)?.let(::entryOf)
                    }
                    isKnown(identities.single()) && idOf(identities.single()) == question.id ->
                        detail(entryOf(identities.single()))
                    else -> ScoresReply.error(404)
                }
            }
            val wait = latency
            return ScoresReply(reply.body, reply.code, reply.timesOut) {
                delay(wait)
                asked.answered = answered
            }
        }

        /** What the title means now. Null with "no scores". */
        private fun identityOf(manga: Manga): String? = when (val override = bed.overrides.get(keyOf(manga))) {
            is ScoreOverride.Link -> "link:${override.mangabakaId}"
            is ScoreOverride.Suppress -> null
            null -> tracked[manga.id]?.let { "tracker:$it" } ?: "title:Title ${manga.id}"
        }

        private val tracked = HashMap<Long, Long?>()

        // The events

        private fun launch(block: suspend () -> Unit) = bed.scope.launch { block() }

        private fun event() {
            val id = random.nextLong(1, 4)
            val manga = manga(id, author = "Author".takeIf { random.nextBoolean() })
            when (random.nextInt(24)) {
                0, 1, 2 -> note("open $id by ${manga.author}") { visible += Visible(manga, bed.open(manga)) }
                3 -> visible.randomOrNull(random)?.let {
                    note("close ${it.manga.id}") {
                        it.screen.close()
                        visible -= it
                    }
                }
                4, 5 -> note("refresh $id") { launch { repository.refresh(manga) } }
                6 -> note("leave a refresh of $id") {
                    val page = launch { repository.refresh(manga) }
                    launch {
                        delay(5L)
                        page.cancel()
                    }
                }
                7, 8 -> note("open dialog of $id") { openDialog(manga) }
                9 -> dialogs.removeFirstOrNull()?.let { (of, job) -> note("close dialog of ${of.id}") { job.cancel() } }
                10, 11 -> {
                    val tracker = listOf(null, id * 10 + 1, id * 10 + 2).random(random)
                    note("track $id as $tracker") {
                        tracked[id] = tracker
                        bed.track(manga, tracker)
                    }
                }
                12 -> {
                    val link = id * 10 + 5 + random.nextInt(2)
                    note("link $id to $link") { launch { repository.link(manga.source, manga.url, link) } }
                }
                13 -> note("suppress $id") { launch { repository.suppress(manga.source, manga.url) } }
                14 -> note("automatic $id") { launch { repository.automatic(manga.source, manga.url) } }
                15 -> note("off") { preferences.enabled.set(false) }
                16 -> note("on") { preferences.enabled.set(true) }
                17 -> note("another key") {
                    preferences.setServer(preferences.serverAddress.get(), "key ${++keys}")
                }
                18 -> {
                    val address = ADDRESSES.random(random)
                    note("server $address") { preferences.setServer(address, "key") }
                }
                19, 20 -> {
                    mood = if (random.nextBoolean()) Mood.GOOD else Mood.entries.random(random)
                    latency = listOf(0L, 10L, 60L, 3_000L).random(random)
                    note("server is $mood after $latency") {}
                }
                21 -> {
                    val identity = "title:Title $id".takeIf { random.nextBoolean() } ?: "tracker:${id * 10 + 1}"
                    note("$identity gets another entry") { versions[identity] = (versions[identity] ?: 0) + 1 }
                }
                22 -> note("cover") { loadCover(succeeds = random.nextBoolean()) }
                23 -> note("online again") { repository.onConnectivityRestored() }
            }
            when (random.nextInt(8)) {
                0, 1 -> Unit
                2, 3 -> scheduler.runCurrent()
                4 -> pass(random.nextLong(60))
                5 -> pass(1_000L)
                6 -> pass(10_000L)
                7 -> pass(if (random.nextInt(4) == 0) ScoresDiskCache.DEFAULT_TTL_MILLIS else 130_000L)
            }
            if (repository.openOrderRecords == 0 && dialogs.none { (_, job) -> job.isActive }) fromDialog.clear()
        }

        private fun note(what: String, action: () -> Unit) {
            log += "${scheduler.currentTime} $what"
            action()
        }

        private fun pass(millis: Long) {
            log += "${scheduler.currentTime} +$millis"
            bed.advance(millis)
        }

        private fun openDialog(manga: Manga) {
            fromDialog += manga.id
            dialogs += manga to launch {
                val identity = identityOf(manga)
                val result = repository.loadForDialog(manga)
                if (result is DialogLookupResult.Entry && result.entry.title?.substringAfter('/') != identity) {
                    problems += "the dialog of $identity shows ${result.entry.title}"
                }
            }
        }

        private fun loadCover(succeeds: Boolean) {
            if (repository.isBackingOff()) return
            val configuration = repository.configuration()
            val startedAt = repository.nowMillis()
            val wait = latency
            launch {
                delay(wait)
                if (succeeds) {
                    repository.recordCoverSuccess(startedAt, configuration)
                } else {
                    repository.recordCoverFailure(ScoresException("timeout"), startedAt, configuration)
                }
            }
        }

        fun run() {
            repeat(EVENTS) { event() }
            mood = Mood.GOOD
            latency = 10L
            log += "${scheduler.currentTime} everything finishes"
            bed.advance(4 * ScoresRepository.DEFAULT_MAX_BACKOFF_MILLIS)
            verify()
            bed.scope.cancel()
        }

        private fun verify() {
            check(problems.isEmpty()) { problems.first() }
            check(repository.openOrderRecords == 0) { "${repository.openOrderRecords} order records left" }
            val host = preferences.server()?.address?.substringAfter("://")
            for (id in 1L..3L) {
                val remembered = bed.cache.get(keyOf(manga(id)).serialize())?.entry?.title ?: continue
                check(host == null || remembered.startsWith("$host/")) { "$remembered is still remembered" }
            }
            for (title in visible) {
                val identity = identityOf(title.manga)
                val shown = title.screen.shown
                val name = "title ${title.manga.id}, which is $identity at $host,"
                if (host == null || !preferences.enabled.get()) {
                    check(shown == null) { "$name shows $shown while off" }
                } else if (identity == null || !isKnown(identity)) {
                    check(shown?.id == null) { "$name shows $shown" }
                } else if (shown?.title != "$host/$identity") {
                    // What was found by title stays until the ids that are now known have an answer
                    val isLessCertain = identity.startsWith("tracker:") && shown?.title == "$host/title:${title.manga.title}"
                    check(shown?.id == null || isLessCertain) { "$name shows ${shown?.title}" }
                    // An error of the server that starts no rest is the end of it, until the title is opened again
                    val last = lastAsked["$host/$identity"]?.answered
                    check(last == Mood.ERROR) { "$name shows ${shown?.title}, the last answer was $last" }
                }
            }
        }
    }

    private companion object {
        const val SEQUENCES = 1_000
        const val EVENTS = 30
        val ADDRESSES = listOf("https://a.example.org", "https://a.example.org", "https://b.example.org", "")
    }
}
