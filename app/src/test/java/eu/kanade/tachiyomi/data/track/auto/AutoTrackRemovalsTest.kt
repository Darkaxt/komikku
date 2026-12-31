package eu.kanade.tachiyomi.data.track.auto

import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.backup.create.creators.PreferenceBackupCreator
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupTracking
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import eu.kanade.tachiyomi.data.scores.ScoresTestBed
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.track.interactor.InsertTrack
import tachiyomi.domain.track.model.Track
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

class AutoTrackRemovalsTest {
    private val store = TrackPreferenceStore()
    private val preferences = TrackPreferences(store)
    private val titles = listOf(ScoresTestBed.manga(1), ScoresTestBed.manga(11))
    private val removals = AutoTrackRemovals(preferences) { id -> titles.find { it.id == id } }

    @Test
    fun `a removal counts for one title and one service`(): Unit = runBlocking {
        removals.remove(1, 2) {}

        removals.contains(titles[0], 2) shouldBe true
        removals.contains(titles[0], 3) shouldBe false
        removals.contains(titles[1], 2) shouldBe false
        // By source and address, as another device gives the title another number
        removals.contains(titles[0].copy(id = 99), 2) shouldBe true

        removals.forget(1, 2)
        removals.contains(titles[0], 2) shouldBe false
    }

    @Test
    fun `a title that moves to another source takes its removals along`(): Unit = runBlocking {
        val target = titles[0].copy(id = 5, source = 9, url = "/new")
        removals.remove(1, 2) {}
        removals.remove(11, 3) {}

        removals.copy(titles[0], target, linkedTrackers = emptyList())

        removals.contains(target, 2) shouldBe true
        removals.contains(target, 3) shouldBe false
        removals.contains(titles[0], 2) shouldBe true
    }

    @Test
    fun `switch and removals are backed up, remembered answers are not`() {
        runBlocking { removals.remove(1, 2) {} }
        preferences.autoLinkTitles.set(false)
        preferences.autoLinkAnswers.set(setOf("x 1"))

        val keys = PreferenceBackupCreator(mockk(), store).createApp(includePrivatePreferences = false).map { it.key }

        keys shouldContain preferences.autoLinkRemoved.key()
        keys shouldContain preferences.autoLinkTitles.key()
        keys shouldNotContain preferences.autoLinkAnswers.key()
    }

    @Test
    fun `a link that comes along to another source is no longer one that was removed there`(): Unit = runBlocking {
        removals.remove(11, 2) {}
        removals.remove(11, 3) {}

        removals.copy(titles[0], titles[1], linkedTrackers = listOf(2L))

        removals.contains(titles[1], 2) shouldBe false
        removals.contains(titles[1], 3) shouldBe true
    }

    @Test
    fun `the later choice counts, also when the clock was set back`(): Unit = runBlocking {
        var now = 1_000L
        val removals = AutoTrackRemovals(preferences, clock = { now }) { id -> titles.find { it.id == id } }
        removals.forget(1, 2)
        now = 10L
        removals.remove(1, 2) {}
        removals.contains(titles[0], 2) shouldBe true

        val here = preferences.autoLinkRemoved.get()
        val linkedLater = setOf("5000 linked 2|1|/title/1")
        AutoTrackRemovals.merge(here, linkedLater) shouldBe linkedLater
        AutoTrackRemovals.merge(linkedLater, here) shouldBe linkedLater
    }

    @Test
    fun `a removal stays, however many later choices there are for other titles`(): Unit = runBlocking {
        val removals = AutoTrackRemovals(preferences, clock = { 5L }) { id -> titles.find { it.id == id } }
        removals.remove(1, 2) {}
        val others = (1..3_000).mapTo(HashSet()) { "${it + 100} removed 2|1|/$it" }

        val merged = AutoTrackRemovals.merge(preferences.autoLinkRemoved.get(), others + "not a choice")

        merged shouldBe others + "5 removed 2|1|/title/1"
        preferences.autoLinkRemoved.set(merged)
        removals.contains(titles[0], 2) shouldBe true
        // The link by hand is the later one, although the others are later still
        removals.forget(1, 2)
        removals.contains(titles[0], 2) shouldBe false
        preferences.autoLinkRemoved.get().size shouldBe others.size + 1
    }

    @Test
    fun `settings that come from a backup don't bring a removed link back`(): Unit = runBlocking {
        removals.remove(1, 2) {}
        val other = "5 removed 3|1|/title/11"
        val backup = BackupPreference(preferences.autoLinkRemoved.key(), StringSetPreferenceValue(setOf(other)))

        PreferenceRestorer(mockk(), mockk(), store, removals).restorePreferences(listOf(backup), store)

        removals.contains(titles[0], 2) shouldBe true
        removals.contains(titles[1], 3) shouldBe true
    }

    @Test
    fun `a link removed while settings are restored stays removed`(): Unit = runBlocking {
        var onRead = {}
        val watchedStore = object : PreferenceStore by store {
            override fun getStringSet(key: String, defaultValue: Set<String>): Preference<Set<String>> {
                val preference = store.getStringSet(key, defaultValue)
                return object : Preference<Set<String>> by preference {
                    override fun get() = preference.get().also { onRead() }
                }
            }
        }
        val removals = AutoTrackRemovals(TrackPreferences(watchedStore)) { id -> titles.find { it.id == id } }
        val removal = Thread { runBlocking { removals.remove(1, 2) {} } }
        onRead = {
            onRead = {}
            removal.start()
            // It either gets through between this read and the write, or has to wait for the write
            removal.join(500)
        }
        val backup = BackupPreference(
            preferences.autoLinkRemoved.key(),
            StringSetPreferenceValue(setOf("5 removed 3|1|/title/11")),
        )

        PreferenceRestorer(mockk(), mockk(), watchedStore, removals).restorePreferences(listOf(backup), watchedStore)
        removal.join()

        removals.contains(titles[0], 2) shouldBe true
        removals.contains(titles[1], 3) shouldBe true
    }

    @Test
    fun `a sync doesn't bring a removed link back, a backup that the user restores does`(): Unit = runBlocking {
        removals.remove(1, 2) {}
        val restored = mutableListOf<Long>()
        val insertTrack = mockk<InsertTrack> {
            coEvery { await(any()) } answers { restored += firstArg<Track>().trackerId }
        }
        suspend fun restore(isSync: Boolean) = MangaRestorer(
            isSync = isSync,
            handler = mockk(),
            getCategories = mockk(),
            getMangaByUrlAndSourceId = mockk(),
            getChaptersByMangaId = mockk(),
            updateManga = mockk(),
            insertTrack = insertTrack,
            fetchInterval = mockk { every { getWindow(any()) } returns (0L to 0L) },
            setCustomMangaInfo = mockk(),
            insertFlatMetadata = mockk(),
            getFlatMetadataById = mockk(),
            autoTrackRemovals = removals,
        ).restoreTracking(titles[0], listOf(2, 3).map { BackupTracking(syncId = it, libraryId = 0, mediaId = 7) })

        val previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar()).apply { addSingleton(noTrackLinks()) }
        try {
            restore(isSync = true)
            restored shouldBe listOf(3L)

            restored.clear()
            restore(isSync = false)
            restored shouldBe listOf(2L, 3L)
        } finally {
            Injekt = previousInjekt
        }
    }
}
