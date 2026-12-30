package eu.kanade.tachiyomi.data.track.auto

import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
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
import eu.kanade.tachiyomi.data.track.mangaupdates.MangaUpdates
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.source.Source
import exh.metadata.metadata.MangaDexSearchMetadata
import exh.source.EH_SOURCE_ID
import exh.source.LOCAL_SOURCE_PACKAGE
import exh.source.MERGED_SOURCE_ID
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.manga.model.Manga
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.File

class AutoTrackerTest {
    @TempDir
    lateinit var folder: File

    private lateinit var previousInjekt: InjektScope

    @BeforeEach
    fun setUp() {
        previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar())
    }

    @AfterEach
    fun tearDown() {
        Injekt = previousInjekt
    }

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
        bed.idsOf = { ALL_IDS.replace("20", "999") }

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
        check({ bed.manga = manga.copy(source = EH_SOURCE_ID) }, { bed.manga = manga })
        check({ bed.areLinksReadable = false }, { bed.areLinksReadable = true })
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
        bed.manga = renamed("Renamed")
        bed.loggedIn = listOf(ANILIST)
        bed.idsOf = { name -> if (name == "title:Original") ""","ids":{"anilist":1}""" else ""","ids":{"anilist":2}""" }
        bed.open()
        bed.linked() shouldBe mapOf(ANILIST to 1L)

        bed.links.clear()
        bed.idsOf = { name -> if (name == "title:Original") null else ""","ids":{"anilist":2}""" }
        bed.open()
        bed.linked() shouldBe mapOf(ANILIST to 2L)
    }

    /** A title that has a name by the user, as it comes from the database. */
    private fun renamed(name: String): Manga =
        spyk(bed.manga.copy(ogTitle = "Original")) { every { title } returns name }

    @Test
    fun `the entry that the scores keep of an earlier name doesn't count`() {
        bed.idsOf = { name ->
            when (name) {
                "title:Wrong" -> ""","ids":{"anilist":1}"""
                "title:Right" -> ""","ids":{"anilist":2}"""
                else -> null
            }
        }
        bed.loggedIn = listOf(ANILIST)
        bed.manga = renamed("Wrong")
        bed.scores.scope.launch { bed.scores.repository.refresh(bed.manga) }
        bed.scores.advance(1_000)

        bed.manga = renamed("Original")
        bed.open()
        bed.linked().shouldBeEmpty()

        bed.manga = renamed("Right")
        bed.open()
        bed.linked() shouldBe mapOf(ANILIST to 2L)
    }

    @Test
    fun `nothing is linked when something changes while a service is asked`() {
        val changes = mapOf<String, (AutoTrackTestBed) -> Unit>(
            "switch" to { it.preferences.autoLinkTitles.set(false) },
            "library" to { it.manga = it.manga.copy(favorite = false) },
            "incognito" to { bed -> bed.isIncognito = { true } },
            "no scores" to { it.scores.overrides.suppress(it.manga.source, it.manga.url) },
            "match" to { it.scores.overrides.link(it.manga.source, it.manga.url, 5) },
            "name" to { it.manga = it.manga.copy(ogTitle = "Another title") },
            "server" to { it.scores.preferences.setServer("https://b.example.org", "key") },
            "links" to { it.areLinksReadable = false },
            "another entry by hand" to { it.link(MAL, 999) },
        )
        for ((name, change) in changes) {
            for (isListRead in listOf(false, true)) {
                val place = File(folder, "$name $isListRead").apply { mkdirs() }
                val bed = AutoTrackTestBed(TestCoroutineScheduler(), place)
                if (isListRead) {
                    bed.readingList = { change(bed) }
                } else {
                    bed.beforeLookup = {
                        change(bed)
                        delay(1)
                    }
                }

                bed.open()

                withClue("$name, while the list is read: $isListRead") {
                    // Nor are the other services asked
                    bed.lookups shouldContainExactly listOf("$ANILIST:20")
                    bed.links.filter { it.remoteId != 999L }.shouldBeEmpty()
                }
            }
        }
    }

    @Test
    fun `titles that still wait are left alone once the switch is off`() {
        bed.otherTitles = listOf(ScoresTestBed.manga(2).copy(favorite = true))
        bed.beforeLookup = { bed.preferences.autoLinkTitles.set(false) }

        (listOf(bed.manga) + bed.otherTitles).forEach(bed.tracker::linkInBackground)
        bed.scores.advance(1_000)

        questions shouldContainExactly listOf("title:Title 1")
        bed.links.shouldBeEmpty()
    }

    @Test
    fun `a link the user removes meanwhile is not made`() {
        bed.beforeLookup = { if (it == KITSU) bed.removals.remove(bed.manga.id, KITSU) {} }

        bed.open()

        bed.linked() shouldBe ALL_LINKS - KITSU
    }

    @Test
    fun `a link by hand waits for the one that is being made, and then counts`() {
        Injekt.addSingleton(bed.preferences)
        Injekt.addSingleton(bed.addTracks)
        Injekt.addSingleton(bed.removals)
        val listIsRead = CompletableDeferred<Unit>()
        bed.loggedIn = listOf(MANGAUPDATES)
        bed.readingList = { if (QuietTracking.isOn()) listIsRead.await() }
        bed.open()

        val chosen = TrackSearch.create(MANGAUPDATES).apply { remote_id = 999 }
        bed.scores.scope.launch { MangaUpdates(MANGAUPDATES).register(chosen, bed.manga.id) }
        bed.scores.advance(1)
        bed.linked().shouldBeEmpty()

        listIsRead.complete(Unit)
        bed.scores.advance(1)
        bed.linked() shouldBe mapOf(MANGAUPDATES to 999L)
    }

    @Test
    fun `an addition that has begun is completed, and then a removal counts`() {
        val isAdded = CompletableDeferred<Unit>()
        bed.loggedIn = listOf(MANGAUPDATES)
        bed.adding = {
            bed.preferences.autoLinkTitles.set(false)
            isAdded.await()
        }
        bed.open()

        var removed = emptyMap<Long, Long>()
        bed.scores.scope.launch {
            bed.removals.remove(bed.manga.id, MANGAUPDATES) {
                removed = bed.linked()
                bed.links.clear()
            }
        }
        bed.scores.advance(1)
        isAdded.complete(Unit)
        bed.scores.advance(1)
        removed shouldBe mapOf(MANGAUPDATES to 70L)

        bed.preferences.autoLinkTitles.set(true)
        bed.open()
        bed.linked().shouldBeEmpty()
    }

    @Test
    fun `nothing is linked in incognito mode, for the app or for the source`() {
        val everywhere = bed.store.getBoolean("everywhere", false)
        val extensions = bed.store.getStringSet("extensions", emptySet())
        Injekt.addSingleton(mockk<SourcePreferences> { every { incognitoExtensions } returns extensions })
        // The local source, as it needs no extension
        val source = mockk<Source> { every { id } returns 0L }
        val state = GetIncognitoState(
            basePreferences = mockk { every { incognitoMode } returns everywhere },
            sourcePreferences = mockk(),
            sourceManager = mockk { every { get(0L) } returns source },
        )
        bed.manga = bed.manga.copy(source = 0L)
        bed.isIncognito = state::await

        everywhere.set(true)
        bed.open()
        everywhere.set(false)
        extensions.set(setOf(LOCAL_SOURCE_PACKAGE))
        bed.open()
        bed.server.questions.shouldBeEmpty()
        bed.linked().shouldBeEmpty()

        extensions.set(emptySet())
        bed.open()
        bed.linked() shouldBe ALL_LINKS
    }

    @Test
    fun `a title opened in incognito mode is not linked after it, when it had to wait`() {
        val other = ScoresTestBed.manga(2).copy(favorite = true)
        val isFound = CompletableDeferred<Unit>()
        bed.otherTitles = listOf(other)
        bed.loggedIn = listOf(ANILIST)
        bed.beforeLookup = { isFound.await() }
        bed.open()

        bed.isIncognito = { true }
        bed.tracker.linkInBackground(other)
        bed.isIncognito = { false }
        isFound.complete(Unit)
        bed.scores.advance(1_000)

        bed.links.map { it.mangaId } shouldContainExactly listOf(bed.manga.id)
    }

    @Test
    fun `a merged title is only linked when a part is known and none is a gallery`() {
        val part = ScoresTestBed.manga(2)
        val gallery = ScoresTestBed.manga(3).copy(source = EH_SOURCE_ID)
        bed.manga = bed.manga.copy(source = MERGED_SOURCE_ID)

        val refused = listOf<() -> List<Manga>>(
            { error("The database can't be read") },
            { emptyList() },
            { listOf(bed.manga) },
            { listOf(bed.manga, gallery) },
            { listOf(bed.manga, part, gallery) },
        )
        for (parts in refused) {
            bed.mergedParts = parts
            bed.open()
        }
        bed.server.questions.shouldBeEmpty()
        bed.linked().shouldBeEmpty()

        bed.mergedParts = { listOf(bed.manga, part) }
        bed.open()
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
    fun `a link to Shikimori says which entry it is on MyAnimeList, also against the source`() {
        bed.link(SHIKIMORI, 999)
        bed.sourceIds = MangaDexSearchMetadata().apply { myAnimeListId = "10" }
        bed.idsOf = { name -> if (name == "mal:999") ""","ids":{"mal":999}""" else ALL_IDS }

        bed.open()

        questions shouldContainExactly listOf("mal:999")
        bed.linked() shouldBe mapOf(SHIKIMORI to 999L, MAL to 999L)
    }

    @Test
    fun `an answer that contradicts any link there is links nothing, and is not asked for again`() {
        for (service in ALL_LINKS.keys) {
            val bed = AutoTrackTestBed(TestCoroutineScheduler(), File(folder, "$service").apply { mkdirs() })
            bed.link(service, 999)

            bed.open()
            bed.open()

            withClue(service) {
                bed.linked() shouldBe mapOf(service to 999L)
                bed.server.questions.size shouldBe 1
            }
        }
    }

    @Test
    fun `an answer without the id of a link contradicts nothing`() {
        bed.link(KITSU, 999)
        bed.idsOf = { ""","ids":{"mangabaka":77,"anilist":20,"mal":10,"mangaupdates":70}""" }

        bed.open()

        bed.linked() shouldBe ALL_LINKS + (KITSU to 999L)
    }

    @Test
    fun `against the user's own match only the contradicted service is left out`() {
        val expected = mapOf(
            ANILIST to ALL_LINKS + (ANILIST to 999L),
            SHIKIMORI to ALL_LINKS - MAL + (SHIKIMORI to 999L),
        )
        for ((service, links) in expected) {
            val bed = AutoTrackTestBed(TestCoroutineScheduler(), File(folder, "$service").apply { mkdirs() })
            bed.scores.overrides.link(bed.manga.source, bed.manga.url, 5)
            bed.link(service, 999)

            bed.open()

            withClue(service) { bed.linked() shouldBe links }
        }
    }

    @Test
    fun `nothing is linked when MyAnimeList and Shikimori contradict each other`() {
        bed.link(MAL, 10)
        bed.link(SHIKIMORI, 999)

        bed.open()

        bed.server.questions.shouldBeEmpty()
        bed.linked() shouldBe mapOf(MAL to 10L, SHIKIMORI to 999L)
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
        runBlocking { bed.removals.remove(bed.manga.id, MAL) { bed.links.removeAll { it.trackerId == MAL } } }

        bed.open()
        bed.linked() shouldBe ALL_LINKS - MAL
        bed.server.questions.size shouldBe 1

        runBlocking { bed.removals.forget(bed.manga.id, MAL) }
        bed.open()
        bed.linked() shouldBe ALL_LINKS
    }
}
