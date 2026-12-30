package eu.kanade.tachiyomi.data.track.auto

import eu.kanade.tachiyomi.data.scores.ScoresReply
import eu.kanade.tachiyomi.data.scores.ScoresTestBed
import eu.kanade.tachiyomi.data.scores.nameOf
import eu.kanade.tachiyomi.data.track.auto.AutoTrackTestBed.Companion.ALL_IDS
import eu.kanade.tachiyomi.data.track.auto.AutoTrackTestBed.Companion.ALL_LINKS
import eu.kanade.tachiyomi.data.track.auto.AutoTrackTestBed.Companion.ANILIST
import eu.kanade.tachiyomi.data.track.auto.AutoTrackTestBed.Companion.BANGUMI
import eu.kanade.tachiyomi.data.track.auto.AutoTrackTestBed.Companion.DAY
import eu.kanade.tachiyomi.data.track.auto.AutoTrackTestBed.Companion.KITSU
import eu.kanade.tachiyomi.data.track.auto.AutoTrackTestBed.Companion.MAL
import eu.kanade.tachiyomi.data.track.auto.AutoTrackTestBed.Companion.MANGAUPDATES
import eu.kanade.tachiyomi.data.track.auto.AutoTrackTestBed.Companion.SHIKIMORI
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class AutoTrackerTest {
    @TempDir
    lateinit var folder: File

    private val bed by lazy { AutoTrackTestBed(TestCoroutineScheduler(), folder) }
    private val questions get() = bed.server.questions.flatMap { it.items }.map(::nameOf)

    @Test
    fun `a title in the library is linked to every service by its id, quietly`() {
        bed.open()

        bed.linked() shouldBe ALL_LINKS
        bed.wasQuiet shouldBe true
        questions shouldContainExactly listOf("title:Title 1")

        // Nothing is left but Bangumi, which has no known id: no question at all
        bed.open()
        bed.server.questions.size shouldBe 1
    }

    @Test
    fun `an existing link stays, and only the others are looked up`() {
        bed.link(ANILIST, 999)

        bed.open()

        bed.linked() shouldBe ALL_LINKS + (ANILIST to 999L)
        bed.lookups.none { it.startsWith("$ANILIST:") } shouldBe true
        questions shouldContainExactly listOf("tracker:999")
    }

    @Test
    fun `a link the user makes meanwhile is not replaced`() {
        bed.beforeLookup = { if (it == KITSU) bed.link(KITSU, 999) }

        bed.open()

        bed.links.filter { it.trackerId == KITSU }.map { it.remoteId } shouldContainExactly listOf(999L)
    }

    @Test
    fun `nothing happens without the switch, a server, a connection, the library, a service or for a gallery`() {
        fun check(change: () -> Unit, undo: () -> Unit) {
            change()
            bed.scores.advance(1)
            bed.open()
            bed.server.questions.shouldBeEmpty()
            bed.linked().shouldBeEmpty()
            undo()
            bed.scores.advance(1)
        }
        val manga = bed.manga
        val services = bed.loggedIn
        check({ bed.preferences.autoLinkTitles.set(false) }, { bed.preferences.autoLinkTitles.set(true) })
        check({ bed.isOnline = false }, { bed.isOnline = true })
        check({ bed.manga = manga.copy(favorite = false) }, { bed.manga = manga })
        check({ bed.isGallery = true }, { bed.isGallery = false })
        check({ bed.loggedIn = listOf(BANGUMI) }, { bed.loggedIn = services })
        check(
            { bed.scores.preferences.setServer("", "") },
            { bed.scores.preferences.setServer(ScoresTestBed.ADDRESS, "key") },
        )

        bed.open()
        bed.linked() shouldBe ALL_LINKS
    }

    @Test
    fun `titles are linked with the scores switched off`() {
        bed.scores.preferences.enabled.set(false)

        bed.open()

        bed.linked() shouldBe ALL_LINKS
    }

    @Test
    fun `a title without scores by the user's choice is left alone`() {
        bed.scores.overrides.suppress(bed.manga.source, bed.manga.url)

        bed.open()

        bed.server.questions.shouldBeEmpty()
        bed.linked().shouldBeEmpty()
    }

    @Test
    fun `an entry linked by hand decides`() {
        bed.scores.overrides.link(bed.manga.source, bed.manga.url, 5)
        bed.idsOf = { name -> ALL_IDS.takeIf { name == "link:5" } }

        bed.open()

        questions shouldContainExactly listOf("link:5")
        bed.linked() shouldBe ALL_LINKS
    }

    @Test
    fun `the user's title counts only when the original one has no match`() {
        bed.manga = bed.manga.copy(ogTitle = "Original").let { original ->
            // As a renamed title comes from the database
            spyk(original) { every { title } returns "Renamed" }
        }
        bed.loggedIn = listOf(ANILIST)
        bed.idsOf = { name -> if (name == "title:Original") ""","ids":{"anilist":1}""" else ""","ids":{"anilist":2}""" }
        bed.open()
        bed.linked() shouldBe mapOf(ANILIST to 1L)

        bed.links.clear()
        bed.idsOf = { name -> if (name == "title:Original") null else ""","ids":{"anilist":2}""" }
        bed.open()
        bed.linked() shouldBe mapOf(ANILIST to 2L)
    }

    @Test
    fun `the entry that the scores keep is used without a question`() {
        bed.scores.scope.launch { bed.scores.repository.refresh(bed.manga) }
        bed.scores.advance(1_000)
        // Which it is, and what is known of it now
        bed.server.questions.map { it.toString() } shouldContainExactly listOf("MATCH [title:Title 1]", "GET 77")

        bed.open()

        bed.server.questions.size shouldBe 2
        bed.linked() shouldBe ALL_LINKS
    }

    @Test
    fun `no match is not asked again for a day, unless the title or the services change`() {
        bed.idsOf = { null }
        bed.loggedIn = listOf(ANILIST)
        bed.open()
        bed.open()
        bed.server.questions.size shouldBe 1

        bed.loggedIn = listOf(ANILIST, MAL)
        bed.open()
        bed.server.questions.size shouldBe 2

        bed.manga = bed.manga.copy(ogTitle = "Another title")
        bed.open()
        bed.server.questions.size shouldBe 3

        bed.scores.overrides.link(bed.manga.source, bed.manga.url, 5)
        bed.open()
        bed.open()
        bed.server.questions.size shouldBe 4

        bed.scores.advance(DAY)
        bed.open()
        bed.server.questions.size shouldBe 5
        bed.linked().shouldBeEmpty()
    }

    @Test
    fun `a service without an id is left out and not asked for again`() {
        bed.idsOf = { ""","ids":{"anilist":20,"mal":null,"mangaupdates":70}""" }

        bed.open()
        bed.open()

        bed.linked() shouldBe mapOf(ANILIST to 20L, MANGAUPDATES to 70L)
        bed.server.questions.size shouldBe 1
    }

    @Test
    fun `a server that gives no ids does nothing`() {
        bed.idsOf = { "" }

        bed.open()
        bed.open()

        bed.lookups.shouldBeEmpty()
        bed.linked().shouldBeEmpty()
        bed.server.questions.size shouldBe 1
    }

    @Test
    fun `Shikimori uses the id of MyAnimeList`() {
        bed.loggedIn = listOf(SHIKIMORI)

        bed.open()

        bed.lookups shouldContainExactly listOf("$SHIKIMORI:10")
        bed.linked() shouldBe mapOf(SHIKIMORI to 10L)
    }

    @Test
    fun `a service that fails doesn't stop the others and is tried again at the next opening`() {
        bed.failing += ANILIST

        bed.open()
        bed.linked() shouldBe ALL_LINKS - ANILIST

        bed.failing.clear()
        bed.open()
        bed.linked() shouldBe ALL_LINKS
    }

    @Test
    fun `a service that fails while the list is read is tried again at the next opening`() {
        bed.failingBinds += MANGAUPDATES

        bed.open()
        bed.linked() shouldBe ALL_LINKS - MANGAUPDATES

        bed.failingBinds.clear()
        bed.open()
        bed.linked() shouldBe ALL_LINKS
    }

    @Test
    fun `a service that throws doesn't stop the others`() {
        bed.beforeLookup = { if (it == ANILIST) error("broken") }

        bed.open()

        bed.linked() shouldBe ALL_LINKS - ANILIST
    }

    @Test
    fun `a server that doesn't answer rests, and is asked again afterwards`() {
        bed.reply = { ScoresReply.timeout }
        bed.open()
        bed.reply = null
        bed.open()
        bed.server.questions.size shouldBe 1

        bed.scores.advance(3 * 60_000)
        bed.open()
        bed.linked() shouldBe ALL_LINKS
    }

    @Test
    fun `two calls at once make one question and one link for each service`() {
        repeat(2) { bed.tracker.linkInBackground(bed.manga) }
        bed.scores.advance(1)
        bed.tracker.linkInBackground(bed.manga)
        bed.scores.advance(1)

        bed.server.questions.size shouldBe 1
        bed.links.size shouldBe ALL_LINKS.size
    }

    @Test
    fun `a removed link is not made again until the user links it by hand`() {
        bed.open()
        runBlocking { bed.removals.remember(bed.manga.id, MAL) }
        bed.links.removeAll { it.trackerId == MAL }

        bed.open()
        bed.linked() shouldBe ALL_LINKS - MAL
        bed.server.questions.size shouldBe 1

        runBlocking { bed.removals.forget(bed.manga.id, MAL) }
        bed.open()
        bed.linked() shouldBe ALL_LINKS
    }
}
