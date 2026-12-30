package eu.kanade.tachiyomi.data.track.auto

import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.scores.ScoresTestBed
import eu.kanade.tachiyomi.data.track.mangaupdates.MangaUpdates
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.model.History
import tachiyomi.domain.track.interactor.InsertTrack
import tachiyomi.domain.track.model.Track
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.IOException
import java.util.Date
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/** What the real [AddTracks] and tracker write to an entry, when three chapters are read here. */
class TakeOverTest {
    private lateinit var previousInjekt: InjektScope
    private lateinit var addTracks: AddTracks
    private lateinit var removals: AutoTrackRemovals
    private val manga = ScoresTestBed.manga(1)

    private var lastRead = 3.0

    /** Makes the entry as it is in the account. */
    private var account: DbTrack.() -> Unit = {}
    private var isOffline = false
    private var wasQuiet: Boolean? = null
    private val sent = mutableListOf<Track>()
    private val stored = mutableListOf<Track>()

    private val tracker by lazy {
        spyk(MangaUpdates(7L)).also { tracker ->
            coEvery { tracker.bind(any(), any()) } coAnswers {
                wasQuiet = QuietTracking.isOn()
                firstArg<DbTrack>().apply(account)
            }
            coEvery { tracker.update(any(), any()) } answers {
                if (isOffline) throw IOException("offline")
                firstArg<DbTrack>().also { sent += it.toDomainTrack(idRequired = false)!! }
            }
        }
    }

    @BeforeEach
    fun setUp() {
        previousInjekt = Injekt
        val insertTrack = mockk<InsertTrack> {
            coEvery { await(any()) } answers {
                stored += firstArg<Track>()
            }
        }
        val getChapters = mockk<GetChaptersByMangaId> {
            coEvery { await(any(), any()) } answers {
                listOf(Chapter.create().copy(chapterNumber = lastRead, read = true))
            }
        }
        val readOnce = mockk<History> { every { readAt } returns Date(1_000L) }
        val getHistory = mockk<GetHistory> { coEvery { await(any()) } returns listOf(readOnce) }
        addTracks = AddTracks(
            insertTrack = insertTrack,
            syncChapterProgressWithTrack = mockk { coEvery { await(any(), any(), any()) } returns null },
            getChaptersByMangaId = getChapters,
            trackerManager = mockk(),
        )
        val preferences = TrackPreferences(TrackPreferenceStore())
        removals = AutoTrackRemovals(preferences) { manga }
        // No Application, so that whatever wants to show something fails
        Injekt = InjektScope(DefaultRegistrar()).apply {
            addSingleton(preferences)
            addSingleton(insertTrack)
            addSingleton(getHistory)
            addSingleton(addTracks)
            addSingleton(removals)
        }
    }

    @AfterEach
    fun tearDown() {
        Injekt = previousInjekt
    }

    private fun entry() = TrackSearch.create(7L).apply {
        manga_id = 1L
        remote_id = 5L
        title = "Title"
        tracking_url = ""
    }

    private fun bindQuietly(status: Long, progress: Double, total: Long = 0L) = runBlocking {
        sent.clear()
        stored.clear()
        account = {
            this.status = status
            last_chapter_read = progress
            total_chapters = total
            score = 0.0
        }
        withContext(QuietTracking) { addTracks.bind(tracker, entry(), 1L) }
    }

    @Test
    fun `an entry with as much read in the account is left as it is`() {
        bindQuietly(MangaUpdates.ON_HOLD_LIST, progress = 10.0)
        sent.shouldBeEmpty()
        stored.map { it.status to it.lastChapterRead } shouldBe listOf(MangaUpdates.ON_HOLD_LIST to 10.0)

        // The half chapter can't be sent
        lastRead = 3.5
        bindQuietly(MangaUpdates.READING_LIST, progress = 3.0)
        sent.shouldBeEmpty()
    }

    @Test
    fun `more that is read here raises the progress and only starts what was not started`() {
        val statuses = mapOf(
            MangaUpdates.ON_HOLD_LIST to MangaUpdates.ON_HOLD_LIST,
            MangaUpdates.UNFINISHED_LIST to MangaUpdates.UNFINISHED_LIST,
            MangaUpdates.COMPLETE_LIST to MangaUpdates.COMPLETE_LIST,
            MangaUpdates.READING_LIST to MangaUpdates.READING_LIST,
            MangaUpdates.WISH_LIST to MangaUpdates.READING_LIST,
        )
        for ((before, after) in statuses) {
            // Also nothing read there, which by hand means that it is being read from now on
            for (progress in listOf(0.0, 1.0)) {
                if (before == MangaUpdates.READING_LIST && progress == 0.0) continue
                bindQuietly(before, progress, total = 10L)
                withClue("$before at $progress") {
                    sent.map { it.status to it.lastChapterRead } shouldBe listOf(after to 3.0)
                    sent.single().startDate shouldBe 0L
                    stored.last().status shouldBe after
                }
            }
        }
    }

    @Test
    fun `the last chapter completes what is being read, not what is paused`() {
        bindQuietly(MangaUpdates.READING_LIST, progress = 1.0, total = 3L)
        sent.single().status shouldBe MangaUpdates.COMPLETE_LIST

        bindQuietly(MangaUpdates.ON_HOLD_LIST, progress = 1.0, total = 3L)
        sent.single().status shouldBe MangaUpdates.ON_HOLD_LIST
        sent.single().finishDate shouldBe 0L
    }

    @Test
    fun `an entry that was just added gets the progress and the start date`() {
        bindQuietly(MangaUpdates.READING_LIST, progress = 0.0)

        sent.last().lastChapterRead shouldBe 3.0
        sent.last().startDate shouldBe 1_000L
    }

    @Test
    fun `by hand a paused entry without progress is being read from now on`(): Unit = runBlocking {
        account = { status = MangaUpdates.ON_HOLD_LIST }

        addTracks.bind(tracker, entry(), 1L)

        sent.first().status shouldBe MangaUpdates.READING_LIST
    }

    @Test
    fun `an entry by the ids of the source is taken over as it is, and counts as linked by hand`(): Unit = runBlocking {
        removals.remove(1L, 7L) {}
        account = {
            status = MangaUpdates.ON_HOLD_LIST
            last_chapter_read = 10.0
            private = true
        }

        tracker.registerAsItIs(entry(), 1L)

        wasQuiet shouldBe true
        sent.shouldBeEmpty()
        stored.map { it.status to it.private } shouldBe listOf(MangaUpdates.ON_HOLD_LIST to true)
        removals.contains(manga, 7L) shouldBe false
    }

    @Test
    fun `an entry from the search goes out with the visibility the user chose`(): Unit = runBlocking {
        lastRead = 12.0
        account = { last_chapter_read = 10.0 }

        tracker.register(entry().apply { private = true }, 1L)

        wasQuiet shouldBe false
        sent.first().private shouldBe true
    }

    @Test
    fun `the user is told when a link he asked for fails`(): Unit = runBlocking {
        account = { last_chapter_read = 1.0 }
        isOffline = true

        // It reaches for the Application, to show a message
        shouldThrow<Throwable> { tracker.registerAsItIs(entry(), 1L) }

        withContext(QuietTracking) { tracker.register(entry(), 1L) }
    }
}
