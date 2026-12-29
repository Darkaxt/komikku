package eu.kanade.tachiyomi.data.scores

import eu.kanade.presentation.scores.RepositoryTile
import eu.kanade.presentation.scores.coversOf
import eu.kanade.presentation.scores.scoredIn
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
        private class Visible(val manga: Manga, val shown: () -> ScoreEntry?, val close: () -> Unit)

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
        private val covers = coversOf(bed)
        private val tiles = mutableListOf<RepositoryTile>()
        private val dialogs = mutableListOf<Pair<Manga, Job>>()

        /** Titles for which a dialog may still be asking. */
        private val fromDialog = HashSet<Long>()
        private val problems = mutableListOf<String>()

        /** Every server there was, as host and key. */
        private val servers = hashSetOf("a.example.org" to "key")

        init {
            server.answer = ::answer
            server.questions.clear()
        }

        // The server: tracker 11 and 12 are of title 1, link 15 too, and 16 is a link it does not know. It has another
        // entry for every combination of trackers

        private fun titleOf(identity: String): Long =
            if (isLink(identity)) identity.substringAfter(':').toLong() / 10 else IDENTITIES.getValue(identity)

        private fun isLink(identity: String) = identity.startsWith("link:")

        private fun isKnown(identity: String) = !(isLink(identity) && identity.endsWith("6"))

        private fun idOf(identity: String): Long {
            if (isLink(identity)) return identity.substringAfter(':').toLong()
            return (IDENTITIES.keys.indexOf(identity) + 1) * 1_000L + (versions[identity] ?: 0)
        }

        private fun identityOf(id: Long): String =
            if (id < 1_000) "link:$id" else IDENTITIES.keys.elementAt((id / 1_000).toInt() - 1)

        private fun answer(question: ScoresQuestion): ScoresReply {
            val identities = question.id?.let { listOf(identityOf(it)) } ?: question.items.map { nameOf(it) }
            log += "  ${scheduler.currentTime} $question $mood"
            if (identities.none { titleOf(it) in fromDialog }) {
                if (!preferences.enabled.get()) problems += "asked while off: $question"
                if (repository.isBackingOff()) problems += "asked while resting: $question"
            }
            if (question.host to question.key !in servers) problems += "${question.host} got the key of another"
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
            null -> tracked[manga.id] ?: "title:Title ${manga.id}"
        }

        private val tracked = HashMap<Long, String?>()

        // The events

        private fun launch(block: suspend () -> Unit) = bed.scope.launch { block() }

        private fun event() {
            val id = random.nextLong(1, 4)
            val manga = manga(id, author = "Author".takeIf { random.nextBoolean() })
            when (random.nextInt(30)) {
                0, 1, 2 -> note("open $id by ${manga.author}") { open(manga) }
                3 -> visible.randomOrNull(random)?.let {
                    note("close ${it.manga.id}") {
                        it.close()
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
                    val anilist = listOf(null, id * 10 + 1, id * 10 + 2).random(random)
                    val mal = listOf(null, id * 10 + 3).random(random)
                    note("track $id as ${trackedAs(anilist, mal)}") {
                        tracked[id] = trackedAs(anilist, mal)
                        bed.track(manga, anilist, mal)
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
                    use(preferences.serverAddress.get(), "key ${++keys}")
                }
                18 -> {
                    val address = ADDRESSES.random(random)
                    note("server $address") { use(address, "key of $address") }
                }
                19, 20 -> {
                    mood = if (random.nextBoolean()) Mood.GOOD else Mood.entries.random(random)
                    latency = listOf(0L, 10L, 60L, 3_000L).random(random)
                    note("server is $mood after $latency") {}
                }
                21 -> {
                    val identity = IDENTITIES.filterValues { it == id }.keys.random(random)
                    note("$identity gets another entry") { versions[identity] = (versions[identity] ?: 0) + 1 }
                }
                22 -> note("cover") { loadCover(succeeds = random.nextBoolean()) }
                23 -> note("online again") { repository.onConnectivityRestored() }
                24, 25 -> {
                    val address = ADDRESSES.random(random)
                    val reads = random.nextInt(40)
                    note("server $address in $reads reads") {
                        bed.afterReads(reads) {
                            note("server $address, while somebody reads") { use(address, "key of $address") }
                        }
                    }
                }
                26, 27 -> note("tiles of $id") {
                    tiles += listOf(true, false).map { RepositoryTile(bed, covers, manga, withPicture = it) }
                }
                28, 29 -> note("no tiles of $id") {
                    tiles.filter { it.manga.id == id }.forEach { it.detach() }
                    tiles.removeAll { it.manga.id == id }
                }
            }
            checkRecalled()
            val wait = random.nextInt(8)
            when (wait) {
                0, 1 -> Unit
                2, 3 -> scheduler.runCurrent()
                4 -> pass(random.nextLong(60))
                5 -> pass(1_000L)
                6 -> pass(10_000L)
                7 -> pass(if (random.nextInt(4) == 0) ScoresDiskCache.DEFAULT_TTL_MILLIS else 130_000L)
            }
            checkRecalled()
            if (wait > 1) {
                checkTiles()
                checkUnloaded()
            }
            if (repository.openOrderRecords == 0 && dialogs.none { (_, job) -> job.isActive }) fromDialog.clear()
        }

        private fun rememberedOf(manga: Manga) = bed.cache.get(keyOf(manga).serialize())?.entry

        /** A tile that comes back now shows what the repository remembers, or nothing. */
        private fun checkRecalled() = bed.uncounted {
            for (manga in (1L..3L).map { manga(it) }) {
                val title = manga.scoredIn(ScorePlacement.LIBRARY)!!
                for (withPicture in listOf(true, false)) {
                    val recalled = covers.recall(title, withPicture) ?: continue
                    check(recalled == rememberedOf(manga)) {
                        "a tile of ${manga.id} would begin with ${recalled.title}, not ${rememberedOf(manga)?.title}"
                    }
                }
            }
        }

        /** The same for tiles that are there, once everybody has heard of what happened. */
        private fun checkTiles() {
            for (tile in tiles) {
                val shown = tile.shown ?: continue
                check(shown == rememberedOf(tile.manga)) {
                    "a tile of ${tile.manga.id} shows ${shown.title}, not ${rememberedOf(tile.manga)?.title}"
                }
            }
        }

        /** With scores off or without a server nothing stays in memory, not even while something is still asked. */
        private fun checkUnloaded() = bed.uncounted {
            if (preferences.isActive()) return@uncounted
            check(!bed.cache.isLoaded) { "the cache is loaded while off" }
            check(!bed.overrides.isLoaded) { "the choices are loaded while off" }
            check(covers.rememberedTitles == 0) { "${covers.rememberedTitles} titles are remembered while off" }
        }

        private fun open(manga: Manga) {
            val screen = bed.open(manga)
            visible += Visible(manga, screen::shown) { screen.close() }
        }

        private fun note(what: String, action: () -> Unit) {
            log += "${scheduler.currentTime} $what"
            action()
        }

        private fun use(address: String, key: String) {
            servers += address.substringAfter("://") to key
            preferences.setServer(address, key)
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
            bed.ignoreReads()
            bed.advance(4 * ScoresRepository.DEFAULT_MAX_BACKOFF_MILLIS)
            checkRecalled()
            checkTiles()
            checkUnloaded()
            verify()
            bed.scope.cancel()
        }

        /** Whether [shown] was found by the title, or by some of the ids of [meant] and no other. */
        private fun isLessCertain(shown: String, meant: String): Boolean {
            val (host, identity) = shown.split('/')
            val (meantHost, meantIdentity) = meant.split('/')
            if (host != meantHost || isLink(identity) || isLink(meantIdentity)) return false
            fun idsIn(name: String) = if (name.startsWith("title:")) emptySet() else name.split('+').toSet()
            return titleOf(identity) == titleOf(meantIdentity) && idsIn(meantIdentity).containsAll(idsIn(identity))
        }

        private fun verify() {
            check(problems.isEmpty()) { problems.first() }
            check(repository.openOrderRecords == 0) { "${repository.openOrderRecords} order records left" }
            val address = preferences.server()?.address
            val host = address?.substringAfter("://")
            // As whoever needs it next does
            address?.let(bed.cache::ensureServerAddress)
            for (id in 1L..3L) {
                val remembered = bed.cache.get(keyOf(manga(id)).serialize())?.entry?.title ?: continue
                check(host == null || remembered.startsWith("$host/")) { "$remembered is still remembered" }
            }
            val all = visible + tiles.map { Visible(it.manga, it::shown, it::detach) }
            for (title in all) {
                val identity = identityOf(title.manga)
                val shown = title.shown()
                val name = "title ${title.manga.id}, which is $identity at $host,"
                if (host == null || !preferences.enabled.get()) {
                    check(shown == null) { "$name shows $shown while off" }
                } else if (identity == null || !isKnown(identity)) {
                    check(shown?.id == null) { "$name shows $shown" }
                } else if (shown?.title != "$host/$identity") {
                    // What was found when less was known stays until all ids that are now known have an answer
                    check(shown?.id == null || isLessCertain(shown.title!!, "$host/$identity")) {
                        "$name shows ${shown?.title}"
                    }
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

        /** What a title without a link can mean, and which title that is. */
        val IDENTITIES: Map<String, Long> = (1L..3L).flatMap { id ->
            listOf(null, id * 10 + 1, id * 10 + 2).flatMap { anilist ->
                listOf(null, id * 10 + 3).map { mal -> (trackedAs(anilist, mal) ?: "title:Title $id") to id }
            }
        }.toMap()
        val ADDRESSES = listOf("https://a.example.org", "https://a.example.org", "https://b.example.org", "")
    }
}
