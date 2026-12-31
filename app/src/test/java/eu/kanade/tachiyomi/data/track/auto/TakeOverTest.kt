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
import io.kotest.matchers.shouldNotBe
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
import java.util.Date
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/** What the real [AddTracks] gives to a service, stores and writes, when three chapters are read here. */
class TakeOverTest {
    private lateinit var previousInjekt: InjektScope
    private lateinit var addTracks: AddTracks
    private lateinit var removals: AutoTrackRemovals
    private val manga = ScoresTestBed.manga(1)

    private var chapters = listOf(read(3.0))

    /** Makes the entry as it is in the account. */
    private var account: DbTrack.() -> Unit = {}
    private var wasQuiet: Boolean? = null
    private var given: Pair<Double, Long>? = null
    private val sent = mutableListOf<Track>()
    private val stored = mutableListOf<Track>()

    private val tracker by lazy {
        spyk(MangaUpdates(7L)).also { tracker ->
            coEvery { tracker.bind(any(), any()) } coAnswers {
                wasQuiet = QuietTracking.isOn()
                firstArg<DbTrack>().also { given = it.last_chapter_read to it.started_reading_date }.apply(account)
            }
            coEvery { tracker.update(any(), any()) } answers {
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
            coEvery { await(any(), any()) } answers { chapters }
        }
        val readOnce = mockk<History> { every { readAt } returns Date(1_000L) }
        val getHistory = mockk<GetHistory> { coEvery { await(any()) } returns listOf(readOnce) }
        addTracks = AddTracks(
            insertTrack = insertTrack,
            syncChapterProgressWithTrack = mockk { coEvery { await(any(), any(), any()) } returns null },
            getChaptersByMangaId = getChapters,
            trackerManager = mockk(),
            trackLinks = noTrackLinks(),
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

    private fun read(number: Double, isRead: Boolean = true) =
        Chapter.create().copy(chapterNumber = number, read = isRead)

    private fun bindQuietly() = runBlocking { withContext(QuietTracking()) { addTracks.bind(tracker, entry(), 1L) } }

    @Test
    fun `an entry that the account has is stored as it is, whatever is read here`() {
        val statuses = listOf(
            MangaUpdates.READING_LIST,
            MangaUpdates.WISH_LIST,
            MangaUpdates.COMPLETE_LIST,
            MangaUpdates.UNFINISHED_LIST,
            MangaUpdates.ON_HOLD_LIST,
        )
        for (inAccount in statuses) {
            for (progress in listOf(0.0, 1.0, 10.0)) {
                stored.clear()
                account = {
                    status = inAccount
                    last_chapter_read = progress
                    started_reading_date = 0L
                    total_chapters = 3L
                }

                bindQuietly()

                withClue("$inAccount at $progress") {
                    sent.shouldBeEmpty()
                    stored.map { Triple(it.status, it.lastChapterRead, it.startDate) } shouldBe
                        listOf(Triple(inAccount, progress, 0L))
                }
            }
        }
    }

    @Test
    fun `the service gets what is read here, for an entry that it has to add`() {
        bindQuietly()
        given shouldBe (3.0 to 1_000L)

        // The half chapter can't be sent, and the last one comes after a gap
        chapters = listOf(read(1.0), read(2.5), read(3.0, isRead = false), read(4.0))
        bindQuietly()
        given shouldBe (2.0 to 1_000L)

        chapters = listOf(read(1.0, isRead = false), read(2.0))
        bindQuietly()
        given shouldBe (0.0 to 1_000L)

        chapters = listOf(read(1.0, isRead = false))
        bindQuietly()
        given shouldBe (0.0 to 0L)
        sent.shouldBeEmpty()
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
        chapters = listOf(read(12.0))
        account = { last_chapter_read = 10.0 }

        tracker.register(entry().apply { private = true }, 1L)

        wasQuiet shouldBe false
        sent.first().private shouldBe true
    }

    @Test
    fun `the user is told when a link he asked for fails`(): Unit = runBlocking {
        account = { error("offline") }

        // It reaches for the Application, to show a message
        shouldThrow<Throwable> { tracker.registerAsItIs(entry(), 1L) }
            .message shouldNotBe "offline"
    }
}
