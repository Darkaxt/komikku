package mihon.domain.migration.usecases

import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreOverride
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.scores.ScoresTestBed
import eu.kanade.tachiyomi.data.track.auto.AutoTrackRemovals
import eu.kanade.tachiyomi.data.track.auto.TrackPreferenceStore
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import mihon.domain.migration.models.MigrationFlag
import mihon.domain.source.interactor.UpdateMangaFromRemote
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

/** What the user chose for the links and scores of a title goes along to another source. */
class MigrateMangaUseCaseTest {
    private lateinit var previousInjekt: InjektScope
    private val current = ScoresTestBed.manga(1)
    private val target = ScoresTestBed.manga(2).copy(source = 9L)
    private val overrides = ScoreOverridesStore(ScoresPreferences(InMemoryPreferenceStore()))
    private val removals = AutoTrackRemovals(TrackPreferences(TrackPreferenceStore())) { current }

    @BeforeEach
    fun setUp() {
        previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar()).apply {
            addSingleton(overrides)
            addSingleton(removals)
        }
    }

    @AfterEach
    fun tearDown() {
        Injekt = previousInjekt
    }

    private fun migrate(vararg flags: MigrationFlag) = runBlocking {
        val updateFromRemote = mockk<UpdateMangaFromRemote> {
            coEvery { this@mockk.invoke(any<Manga>(), any(), any(), any(), any(), any()) } returns
                Result.success(mockk())
        }
        MigrateMangaUseCase(
            sourcePreferences = mockk(),
            trackerManager = mockk { every { trackers } returns emptyList() },
            sourceManager = mockk { every { get(any<Long>()) } returns mockk() },
            downloadManager = mockk(),
            updateManga = mockk { coEvery { awaitAll(any()) } returns true },
            getChaptersByMangaId = mockk(),
            updateChapter = mockk(),
            getCategories = mockk(),
            setMangaCategories = mockk(),
            getTracks = mockk { coEvery { await(any<Long>()) } returns emptyList() },
            insertTrack = mockk(),
            coverCache = mockk(),
            updateMangaFromRemote = updateFromRemote,
            getHistory = mockk(),
            upsertHistory = mockk(),
        )(current, target, replace = true, presetFlags = flags.toSet())
    }

    private fun overrideOf(manga: Manga) = overrides.get(manga.source, manga.url)

    @Test
    fun `no scores and removed links go along with the tracking`() {
        overrides.suppress(current.source, current.url)
        runBlocking { removals.remove(1L, 2L) {} }

        migrate(MigrationFlag.NOTES)
        overrideOf(target) shouldBe null
        removals.contains(target, 2L) shouldBe false

        migrate(MigrationFlag.TRACK)
        overrideOf(target) shouldBe ScoreOverride.Suppress
        removals.contains(target, 2L) shouldBe true
        overrideOf(current) shouldBe ScoreOverride.Suppress
    }

    @Test
    fun `an entry by hand goes along, but not over a choice for the destination`() {
        overrides.link(current.source, current.url, 5L)
        migrate(MigrationFlag.TRACK)
        overrideOf(target) shouldBe ScoreOverride.Link(5L)

        overrides.link(target.source, target.url, 6L)
        migrate(MigrationFlag.TRACK)
        overrideOf(target) shouldBe ScoreOverride.Link(6L)
    }
}
