package eu.kanade.domain.track.service

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.work.ListenableWorker.Result
import app.cash.sqldelight.ExecutableQuery
import app.cash.sqldelight.Query
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.domain.track.interactor.RefreshTracks
import eu.kanade.domain.track.interactor.SyncChapterProgressWithTrack
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.model.entry
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.domain.track.store.DelayedTrackingStore.DelayedTrackingItem
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupTracking
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.scores.ScoresTestBed
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.auto.AutoTrackRemovals
import eu.kanade.tachiyomi.data.track.auto.QuietTracking
import eu.kanade.tachiyomi.data.track.auto.TrackLinks
import eu.kanade.tachiyomi.data.track.auto.TrackPreferenceStore
import eu.kanade.tachiyomi.data.track.auto.withTrackLock
import eu.kanade.tachiyomi.data.track.mangaupdates.MangaUpdates
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.data.track.shikimori.Shikimori
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.Source
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import mihon.domain.migration.models.MigrationFlag
import mihon.domain.migration.usecases.MigrateMangaUseCase
import mihon.domain.source.interactor.UpdateMangaFromRemote
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tachiyomi.data.Database
import tachiyomi.data.DatabaseHandler
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.InsertTrack
import tachiyomi.domain.track.model.Track
import tachiyomi.domain.track.repository.TrackRepository
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.IOException
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/** Chapters that were read offline, with the real queue, job and services between fake rows and a fake network. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class DelayedTrackingTest {
    private lateinit var previousInjekt: InjektScope
    private lateinit var trackChapter: TrackChapter
    private lateinit var refreshTracks: RefreshTracks
    private lateinit var removals: AutoTrackRemovals
    private lateinit var service: BaseTracker
    private lateinit var addTracks: AddTracks

    private val context: Context by lazy { RuntimeEnvironment.getApplication() }
    private val queue by lazy { DelayedTrackingStore(context) }
    private val links = Links()
    private val trackLinks by lazy { TrackLinks(GetTracks(links), queue) }

    /** Address and chapter of all that was sent to the services whose entries have no number. */
    private val sentTo = mutableListOf<Pair<String, Double>>()
    private val servicesByAddress = listOf(KOMGA, KAVITA).associateWith { trackerId ->
        mockk<BaseTracker>(moreInterfaces = arrayOf(EnhancedTracker::class)) {
            every { id } returns trackerId
            every { isLoggedIn } returns true
            coEvery { refresh(any()) } answers { firstArg() }
            coEvery { bind(any(), any()) } answers { firstArg() }
            coEvery { update(any(), any()) } answers {
                firstArg<DbTrack>().also { sentTo += it.tracking_url to it.last_chapter_read }
            }
            every { (this@mockk as EnhancedTracker).accept(any<Source>()) } returns true
        }
    }

    /** MangaUpdates' progress by the number of the entry. */
    private val account = mutableMapOf(ENTRY to 1, OTHER_ENTRY to 1)
    private var isOffline = false
    private var whileListIsRead: () -> Unit = {}

    /** Hosts of all that was asked, and entry and chapter of all that was sent to MangaUpdates. */
    private val asked = mutableSetOf<String>()
    private val sent = mutableListOf<Pair<Long, Int>>()

    /** As the table does it, a row that is replaced gets another number, and a number that is free is used again. */
    private class Links : TrackRepository {
        val rows = mutableMapOf<Long, Track>()
        var isReadable = true

        override suspend fun insert(track: Track): Unit = synchronized(rows) {
            val id = (rows.keys.maxOrNull() ?: 0L) + 1L
            rows.values.removeAll { it.mangaId == track.mangaId && it.trackerId == track.trackerId }
            rows[id] = track.copy(id = id)
        }

        override suspend fun insertAll(tracks: List<Track>) = tracks.forEach { insert(it) }

        override suspend fun delete(mangaId: Long, trackerId: Long): Unit = synchronized(rows) {
            rows.values.removeAll { it.mangaId == mangaId && it.trackerId == trackerId }
        }

        override suspend fun getTracks(): List<Track> = synchronized(rows) {
            check(isReadable) { "The database can't be read" }
            rows.values.toList()
        }

        override suspend fun getTrackById(id: Long) = getTracks().find { it.id == id }
        override suspend fun getTracksByMangaIds(mangaIds: List<Long>) = getTracks().filter { it.mangaId in mangaIds }
        override suspend fun getTracksByMangaId(mangaId: Long) = getTracks().filter { it.mangaId == mangaId }
        override fun getTracksAsFlow(): Flow<List<Track>> = emptyFlow()
        override fun getTracksByMangaIdAsFlow(mangaId: Long): Flow<List<Track>> = emptyFlow()
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        previousInjekt = Injekt
        val network = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            asked += request.url.host
            if (isOffline) throw IOException("offline")
            val path = request.url.encodedPath
            val (code, answer) = when {
                request.method != "GET" -> {
                    val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                    val (entry, chapter) = listOf(""""id":(\d+)""", """"chapter":(\d+)""")
                        .map { Regex(it).find(body)!!.groupValues[1] }
                    sent += entry.toLong() to chapter.toInt()
                    account[entry.toLong()] = chapter.toInt()
                    200 to "{}"
                }
                path.endsWith("/rating") -> 404 to "{}"
                else -> {
                    whileListIsRead()
                    200 to """{"list_id":0,"status":{"chapter":${account[path.substringAfterLast('/').toLong()]}}}"""
                }
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(answer.toResponseBody()).build()
        }.build()
        val preferences = TrackPreferences(TrackPreferenceStore())
        val networkHelper = mockk<NetworkHelper> { every { client } returns network }
        Injekt = InjektScope(DefaultRegistrar()).apply {
            addSingleton(preferences)
            addSingleton(networkHelper)
            addSingleton(queue)
            addSingleton(
                Json {
                    ignoreUnknownKeys = true
                    explicitNulls = false
                },
            )
        }
        service = MangaUpdates(MANGAUPDATES).apply { saveCredentials("1", "token") }
        val otherService = Shikimori(SHIKIMORI).apply { saveCredentials("1", "token") }
        val trackers = mockk<TrackerManager> {
            every { get(MANGAUPDATES) } returns service
            every { get(SHIKIMORI) } returns otherService
            servicesByAddress.forEach { (id, service) -> every { get(id) } returns service }
            every { loggedInTrackers() } returns listOf(servicesByAddress.getValue(KAVITA))
        }
        val getChapters = mockk<GetChaptersByMangaId> { coEvery { await(any(), any()) } returns emptyList() }
        val insertTrack = InsertTrack(links)
        trackChapter = TrackChapter(GetTracks(links), trackers, insertTrack, queue)
        Injekt.addSingleton(trackChapter)
        refreshTracks = RefreshTracks(
            getTracks = GetTracks(links),
            trackerManager = trackers,
            insertTrack = insertTrack,
            syncChapterProgressWithTrack = SyncChapterProgressWithTrack(mockk(), insertTrack, getChapters),
        )
        removals = AutoTrackRemovals(preferences) { null }
        addTracks = AddTracks(
            insertTrack = insertTrack,
            syncChapterProgressWithTrack = mockk { coEvery { await(any(), any(), any()) } returns null },
            getChaptersByMangaId = getChapters,
            trackerManager = trackers,
            trackLinks = trackLinks,
        )
        Injekt.addSingleton(insertTrack)
        Injekt.addSingleton(trackLinks)
        Injekt.addSingleton(removals)
        Injekt.addSingleton(ScoreOverridesStore(ScoresPreferences(InMemoryPreferenceStore())))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        Injekt = previousInjekt
    }

    private fun link(
        mangaId: Long = TITLE,
        remoteId: Long = ENTRY,
        trackerId: Long = MANGAUPDATES,
        progress: Double = 1.0,
        status: Long = MangaUpdates.READING_LIST,
        url: String = "",
    ) = Track(
        id = -1L,
        mangaId = mangaId,
        trackerId = trackerId,
        remoteId = remoteId,
        libraryId = null,
        title = "Title",
        lastChapterRead = progress,
        totalChapters = 0L,
        status = status,
        score = 0.0,
        remoteUrl = url,
        startDate = 0L,
        finishDate = 0L,
        private = false,
    )

    private suspend fun read(chapter: Double) =
        trackChapter.await(context, TITLE, chapter, setupJobOnFailure = false)

    private suspend fun readOffline(chapter: Double) {
        isOffline = true
        read(chapter)
        isOffline = false
        asked.clear()
    }

    private suspend fun runJob(): Result = DelayedTrackingUpdateJob(context, mockk(relaxed = true)).doWork()

    private fun linked() = links.rows.values.map { it.remoteId to it.lastChapterRead }

    private suspend fun entryOfTitle() =
        links.getTracksByMangaId(TITLE).filter { it.trackerId == MANGAUPDATES }.map { it.remoteId }

    private suspend fun unlink() = removals.remove(TITLE, MANGAUPDATES) {
        trackLinks.changeLocked(TITLE, MANGAUPDATES) { links.delete(TITLE, MANGAUPDATES) }
    }

    private suspend fun linkTo(entry: Long) = withTrackLock(TITLE, MANGAUPDATES) {
        val item = TrackSearch.create(MANGAUPDATES).apply {
            manga_id = TITLE
            remote_id = entry
            title = "Title"
            tracking_url = ""
        }
        withContext(QuietTracking()) { addTracks.bind(service, item, TITLE) }
    }

    /** Runs the transaction of a title, and takes back its links when it fails. Nothing else is stored. */
    private inner class Transactions(
        private val onStart: suspend () -> Unit,
    ) : DatabaseHandler by mockk<DatabaseHandler>() {
        private var isRunning = false

        @Suppress("UNCHECKED_CAST")
        override suspend fun <T> await(inTransaction: Boolean, block: suspend Database.() -> T): T {
            if (isRunning) return Unit as T
            onStart()
            val before = links.rows.toMap()
            isRunning = true
            return try {
                block(mockk())
            } catch (e: Throwable) {
                links.rows.clear()
                links.rows.putAll(before)
                throw e
            } finally {
                isRunning = false
            }
        }

        override suspend fun <T : Any> awaitList(
            inTransaction: Boolean,
            block: suspend Database.() -> Query<T>,
        ): List<T> = emptyList()

        @Suppress("UNCHECKED_CAST")
        override suspend fun <T : Any> awaitOneExecutable(
            inTransaction: Boolean,
            block: suspend Database.() -> ExecutableQuery<T>,
        ): T = TITLE as T
    }

    /** Restores the title with links to [OTHER_ENTRY] and to Shikimori. It fails after its links, when it [fails]. */
    private suspend fun restore(
        isKnown: Boolean = true,
        fails: Boolean = false,
        onTransaction: suspend () -> Unit = {},
    ) = MangaRestorer(
        isSync = false,
        handler = Transactions(onTransaction),
        getCategories = mockk { coEvery { await() } returns emptyList() },
        getMangaByUrlAndSourceId = mockk {
            coEvery { await(any(), any()) } returns ScoresTestBed.manga(TITLE).takeIf { isKnown }
        },
        getChaptersByMangaId = mockk { coEvery { await(any(), any()) } returns emptyList() },
        updateManga = mockk {
            coEvery { awaitUpdateFetchInterval(any(), any(), any()) } answers {
                check(!fails) { "The title can't be written" }
                true
            }
        },
        insertTrack = InsertTrack(links),
        fetchInterval = mockk { every { getWindow(any()) } returns (0L to 0L) },
        setCustomMangaInfo = mockk(),
        insertFlatMetadata = mockk(),
        getFlatMetadataById = mockk(),
        autoTrackRemovals = removals,
    ).restore(
        BackupManga(
            source = 1L,
            url = "/title/$TITLE",
            favorite = false,
            tracking = listOf(
                BackupTracking(MANGAUPDATES.toInt(), libraryId = 0L, mediaId = OTHER_ENTRY),
                BackupTracking(SHIKIMORI.toInt(), libraryId = 0L, mediaId = 8L),
            ),
        ),
        emptyList(),
    )

    private suspend fun migrateFromOtherTitle() {
        links.insert(link(mangaId = OTHER_TITLE, remoteId = OTHER_ENTRY))
        val updateFromRemote = mockk<UpdateMangaFromRemote> {
            coEvery { this@mockk.invoke(any<Manga>(), any(), any(), any(), any(), any()) } returns
                kotlin.Result.success(mockk())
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
            getTracks = GetTracks(links),
            insertTrack = InsertTrack(links),
            coverCache = mockk(),
            updateMangaFromRemote = updateFromRemote,
            getHistory = mockk(),
            upsertHistory = mockk(),
        )(ScoresTestBed.manga(OTHER_TITLE), ScoresTestBed.manga(TITLE), true, setOf(MigrationFlag.TRACK))
    }

    @Test
    fun `a chapter read offline goes out once and leaves the queue`(): Unit = runBlocking {
        links.insert(link())
        readOffline(12.0)
        queue.getItems() shouldContainExactly listOf(DelayedTrackingItem(TITLE, MANGAUPDATES, "$ENTRY", 12.0))
        sent.shouldBeEmpty()

        isOffline = true
        runJob() shouldBe Result.retry()
        isOffline = false
        runJob() shouldBe Result.success()
        runJob() shouldBe Result.success()

        sent shouldContainExactly listOf(ENTRY to 12)
        linked() shouldContainExactly listOf(ENTRY to 12.0)
        queue.getItems().shouldBeEmpty()
    }

    @Test
    fun `progress in the account that is further is stored and not lowered`(): Unit = runBlocking {
        links.insert(link())
        readOffline(12.0)
        account[ENTRY] = 15

        runJob() shouldBe Result.success()

        sent.shouldBeEmpty()
        linked() shouldContainExactly listOf(ENTRY to 15.0)
        queue.getItems().shouldBeEmpty()

        // The same with a chapter that is read online
        links.insert(link())
        read(12.0)
        sent.shouldBeEmpty()
        linked() shouldContainExactly listOf(ENTRY to 15.0)
    }

    @Test
    fun `a chapter arrives also when the row of its link has another number by now`(): Unit = runBlocking {
        links.insert(link())
        val row = links.rows.keys.single()
        readOffline(12.0)
        links.insert(link())
        links.rows.keys.single() shouldNotBe row

        runJob() shouldBe Result.success()

        sent shouldContainExactly listOf(ENTRY to 12)
        queue.getItems().shouldBeEmpty()
    }

    @Test
    fun `another title in the row of a removed link gets nothing`(): Unit = runBlocking {
        links.insert(link())
        val row = links.rows.keys.single()
        readOffline(12.0)
        links.delete(TITLE, MANGAUPDATES)
        links.insert(link(mangaId = 2L, remoteId = OTHER_ENTRY))
        links.rows.keys.single() shouldBe row

        runJob() shouldBe Result.success()

        asked.shouldBeEmpty()
        linked() shouldContainExactly listOf(OTHER_ENTRY to 1.0)
        queue.getItems().shouldBeEmpty()
    }

    @Test
    fun `a link to another entry gets nothing of what waited for the one before`(): Unit = runBlocking {
        links.insert(link())
        readOffline(12.0)
        links.insert(link(remoteId = OTHER_ENTRY))

        runJob() shouldBe Result.success()

        asked.shouldBeEmpty()
        linked() shouldContainExactly listOf(OTHER_ENTRY to 1.0)
        queue.getItems().shouldBeEmpty()
    }

    @Test
    fun `a link that the user removes or replaces while the list is read doesn't come back`(): Unit = runBlocking {
        val ways = listOf<suspend () -> Unit>(
            { read(12.0) },
            { runJob() shouldBe Result.success() },
            { refreshTracks.await(TITLE, enhancedTrackersOnly = false).shouldBeEmpty() },
        )
        val choices = listOf<Pair<suspend () -> Unit, List<Long>>>(
            suspend { unlink() } to emptyList<Long>(),
            suspend { linkTo(OTHER_ENTRY) } to listOf(OTHER_ENTRY),
            suspend { restore() } to listOf(OTHER_ENTRY),
            suspend { migrateFromOtherTitle() } to listOf(OTHER_ENTRY),
        )
        for ((wayIndex, way) in ways.withIndex()) {
            for ((choiceIndex, chosenWay) in choices.withIndex()) {
                withClue("way $wayIndex, choice $choiceIndex") {
                    val (choice, expected) = chosenWay
                    account[ENTRY] = 1
                    links.insert(link())
                    queue.add(DelayedTrackingItem(TITLE, MANGAUPDATES, "$ENTRY", 12.0))
                    var chosen: Job? = null
                    whileListIsRead = {
                        // Runs at once until it has to wait
                        if (chosen == null) chosen = launch(start = CoroutineStart.UNDISPATCHED) { choice() }
                    }

                    way()
                    chosen!!.join()

                    entryOfTitle() shouldContainExactly expected
                    queue.getItems().shouldBeEmpty()
                    whileListIsRead = {}
                    runJob() shouldBe Result.success()
                    entryOfTitle() shouldContainExactly expected
                    sent.map { it.first } shouldNotContain OTHER_ENTRY
                    links.delete(TITLE, MANGAUPDATES)
                    links.delete(TITLE, SHIKIMORI)
                }
            }
        }
    }

    @Test
    fun `the job leaves the title's links to other services alone`(): Unit = runBlocking {
        links.insert(link())
        readOffline(12.0)
        links.insert(link(remoteId = 8L, trackerId = SHIKIMORI, progress = 3.0, status = Shikimori.ON_HOLD))
        val paused = links.rows.values.single { it.trackerId == SHIKIMORI }

        runJob() shouldBe Result.success()

        sent shouldContainExactly listOf(ENTRY to 12)
        asked shouldBe setOf("api.mangaupdates.com")
        links.rows.values.single { it.trackerId == SHIKIMORI } shouldBe paused
    }

    @Test
    fun `the highest chapter waits, also when an earlier one goes out meanwhile`(): Unit = runBlocking {
        links.insert(link())
        readOffline(12.0)
        readOffline(10.0)
        queue.getItems().map { it.lastChapterRead } shouldBe listOf(12.0)

        read(5.0)
        sent shouldContainExactly listOf(ENTRY to 5)

        runJob() shouldBe Result.success()
        sent shouldContainExactly listOf(ENTRY to 5, ENTRY to 12)
        queue.getItems().shouldBeEmpty()
    }

    @Test
    fun `what waits for a login doesn't keep the job busy, and goes out after it`(): Unit = runBlocking {
        links.insert(link())
        readOffline(12.0)
        service.logout()

        runJob() shouldBe Result.success()
        asked.shouldBeEmpty()

        service.saveCredentials("1", "token")
        runJob() shouldBe Result.success()
        sent shouldContainExactly listOf(ENTRY to 12)
        queue.getItems().shouldBeEmpty()
    }

    @Test
    fun `links that can't be read are not taken for removed ones`(): Unit = runBlocking {
        links.insert(link())
        readOffline(12.0)
        links.isReadable = false
        runJob() shouldBe Result.retry()
        links.isReadable = true

        runJob() shouldBe Result.success()
        sent shouldContainExactly listOf(ENTRY to 12)
    }

    @Test
    fun `what an older version left in the queue is dropped`(): Unit = runBlocking {
        links.insert(link())
        val preferences = context.getSharedPreferences("tracking_queue", Context.MODE_PRIVATE)
        preferences.edit { putFloat(links.rows.keys.single().toString(), 12f) }

        runJob() shouldBe Result.success()

        asked.shouldBeEmpty()
        preferences.all.keys.shouldBeEmpty()
    }

    @Test
    fun `entries without a number are told apart by their address`(): Unit = runBlocking {
        for (trackerId in listOf(KOMGA, KAVITA)) {
            withClue(trackerId) {
                fun linkTo(url: String) = link(trackerId = trackerId, remoteId = 0L, url = url)
                suspend fun wait(url: String) {
                    links.insert(linkTo(url))
                    queue.add(DelayedTrackingItem(links.getTracksByMangaId(TITLE).single(), 12.0))
                }
                sentTo.clear()
                wait(SERIES)
                queue.getItems().single().entry shouldNotBe linkTo(OTHER_SERIES).entry

                links.insert(linkTo(OTHER_SERIES))
                runJob() shouldBe Result.success()
                sentTo.shouldBeEmpty()
                queue.getItems().shouldBeEmpty()

                wait(SERIES)
                runJob() shouldBe Result.success()
                sentTo shouldContainExactly listOf(SERIES to 12.0)
                queue.getItems().shouldBeEmpty()

                // Komga's own server under another address, but maybe another server of Kavita
                wait(SERIES)
                links.insert(linkTo(MOVED_SERIES))
                sentTo.clear()
                runJob() shouldBe Result.success()
                sentTo shouldContainExactly if (trackerId == KOMGA) listOf(MOVED_SERIES to 12.0) else emptyList()
                queue.getItems().shouldBeEmpty()
                links.delete(TITLE, trackerId)
            }
        }
    }

    @Test
    fun `a chapter that a job holds doesn't go to a new link to the same entry`(): Unit = runBlocking {
        links.insert(link())
        readOffline(12.0)
        val taken = queue.getItems().single()
        lateinit var retry: Job
        withTrackLock(TITLE, MANGAUPDATES) {
            retry = launch(start = CoroutineStart.UNDISPATCHED) { trackChapter.awaitQueued(taken) shouldBe true }
            trackLinks.changeLocked(TITLE, MANGAUPDATES) { links.delete(TITLE, MANGAUPDATES) }
            trackLinks.changeLocked(TITLE, MANGAUPDATES) { links.insert(link()) }
        }
        retry.join()

        asked.shouldBeEmpty()
        linked() shouldContainExactly listOf(ENTRY to 1.0)
        queue.getItems().shouldBeEmpty()
    }

    @Test
    fun `what waits goes with its link when the user removes it and links the same entry again`(): Unit = runBlocking {
        linkTo(ENTRY)
        readOffline(12.0)
        queue.getItems().size shouldBe 1

        unlink()
        queue.getItems().shouldBeEmpty()
        linkTo(ENTRY)
        runJob() shouldBe Result.success()

        sent.shouldBeEmpty()
        linked() shouldContainExactly listOf(ENTRY to 1.0)
    }

    @Test
    fun `an ordinary refresh keeps what waits`(): Unit = runBlocking {
        links.insert(link())
        readOffline(12.0)

        refreshTracks.await(TITLE, enhancedTrackersOnly = false).shouldBeEmpty()
        trackLinks.change(TITLE, MANGAUPDATES) { links.insert(it!!.copy(title = "New name")) }

        queue.getItems().map { it.lastChapterRead } shouldBe listOf(12.0)
        runJob() shouldBe Result.success()
        sent shouldContainExactly listOf(ENTRY to 12)
    }

    @Test
    fun `a restore waits for a link in use before its transaction, not inside it`(): Unit = runBlocking {
        links.insert(link())
        val linkedAtTransaction = mutableListOf<List<Long>>()
        for (used in listOf(MANGAUPDATES, SHIKIMORI)) {
            linkedAtTransaction.clear()
            links.insert(link())
            lateinit var restoring: Job
            withTrackLock(TITLE, used) {
                restoring = launch(start = CoroutineStart.UNDISPATCHED) {
                    restore(onTransaction = { linkedAtTransaction += entryOfTitle() })
                }
                linkedAtTransaction.shouldBeEmpty()
                entryOfTitle() shouldBe listOf(ENTRY)
            }
            restoring.join()

            linkedAtTransaction shouldBe listOf(listOf(ENTRY))
            entryOfTitle() shouldBe listOf(OTHER_ENTRY)
        }
    }

    @Test
    fun `a title that is restored takes its links along and drops what waited for the ones before`(): Unit =
        runBlocking {
            links.insert(link())
            readOffline(12.0)
            // Nothing is changed before the transaction
            restore(onTransaction = { queue.getItems().size shouldBe 1 })

            links.rows.values.map { it.trackerId to it.remoteId } shouldContainExactlyInAnyOrder
                listOf(MANGAUPDATES to OTHER_ENTRY, SHIKIMORI to 8L)
            queue.getItems().shouldBeEmpty()
            runJob() shouldBe Result.success()
            sent.shouldBeEmpty()
        }

    @Test
    fun `a title that can't be restored keeps its link and what waits for it`(): Unit = runBlocking {
        links.insert(link())
        readOffline(12.0)
        shouldThrow<IllegalStateException> { restore(fails = true) }

        linked() shouldContainExactly listOf(ENTRY to 1.0)
        queue.getItems().map { it.lastChapterRead } shouldBe listOf(12.0)

        // Also while the job sends it
        var restoring: Job? = null
        whileListIsRead = {
            if (restoring == null) {
                restoring = launch(start = CoroutineStart.UNDISPATCHED) {
                    shouldThrow<IllegalStateException> { restore(fails = true) }
                }
            }
        }
        runJob() shouldBe Result.success()
        restoring!!.join()
        sent shouldContainExactly listOf(ENTRY to 12)
        linked() shouldContainExactly listOf(ENTRY to 12.0)
        queue.getItems().shouldBeEmpty()
    }

    @Test
    fun `a new title gets its links in its transaction or not at all`(): Unit = runBlocking {
        shouldThrow<IllegalStateException> { restore(isKnown = false, fails = true) }
        links.rows.values.shouldBeEmpty()

        restore(isKnown = false)
        entryOfTitle() shouldBe listOf(OTHER_ENTRY)
    }

    @Test
    fun `the automatic link of a source service leaves one alone that was made meanwhile`(): Unit = runBlocking {
        val kavita = servicesByAddress.getValue(KAVITA)
        fun linkTo(url: String) = link(trackerId = KAVITA, remoteId = 0L, url = url)
        var meanwhile: suspend () -> Unit = {}
        coEvery { (kavita as EnhancedTracker).match(any()) } coAnswers {
            meanwhile()
            TrackSearch.create(KAVITA).apply {
                title = "Title"
                tracking_url = SERIES
            }
        }

        addTracks.bindEnhancedTrackers(ScoresTestBed.manga(TITLE), mockk())
        links.rows.values.map { it.remoteUrl } shouldBe listOf(SERIES)

        links.delete(TITLE, KAVITA)
        meanwhile = { trackLinks.change(TITLE, KAVITA) { links.insert(linkTo(OTHER_SERIES)) } }
        addTracks.bindEnhancedTrackers(ScoresTestBed.manga(TITLE), mockk())
        links.rows.values.map { it.remoteUrl } shouldBe listOf(OTHER_SERIES)
        coVerify(exactly = 1) { kavita.bind(any(), any()) }
    }

    @Test
    fun `a chapter set by hand drops what waits, also when a job holds it`(): Unit = runBlocking {
        links.insert(link())
        readOffline(12.0)
        val row = links.rows.values.single()
        trackLinks.correctProgress(row, service, 5)
        queue.getItems().shouldBeEmpty()
        runJob() shouldBe Result.success()
        sent shouldContainExactly listOf(ENTRY to 5)
        linked() shouldContainExactly listOf(ENTRY to 5.0)

        readOffline(12.0)
        val taken = queue.getItems().single()
        sent.clear()
        lateinit var correction: Job
        lateinit var retry: Job
        withTrackLock(TITLE, MANGAUPDATES) {
            correction = launch(start = CoroutineStart.UNDISPATCHED) { trackLinks.correctProgress(row, service, 6) }
            retry = launch(start = CoroutineStart.UNDISPATCHED) { trackChapter.awaitQueued(taken) }
        }
        correction.join()
        retry.join()
        sent shouldContainExactly listOf(ENTRY to 6)
        linked() shouldContainExactly listOf(ENTRY to 6.0)
        queue.getItems().shouldBeEmpty()
    }

    @Test
    fun `a chapter set by hand that doesn't arrive leaves what waits`(): Unit = runBlocking {
        links.insert(link())
        readOffline(12.0)
        isOffline = true
        // There is no Application to show the message with
        shouldThrow<Exception> { trackLinks.correctProgress(links.rows.values.single(), service, 5) }
        isOffline = false

        queue.getItems().map { it.lastChapterRead } shouldBe listOf(12.0)
        linked() shouldContainExactly listOf(ENTRY to 1.0)
        runJob() shouldBe Result.success()
        sent shouldContainExactly listOf(ENTRY to 12)
    }

    private companion object {
        const val SERIES = "https://one.example.org/api/v1/series/1"
        const val OTHER_SERIES = "https://one.example.org/api/v1/series/2"
        const val MOVED_SERIES = "https://two.example.org/api/v1/series/1"
        const val OTHER_TITLE = 2L
        const val KOMGA = 6L
        const val KAVITA = 8L
        const val TITLE = 1L
        const val ENTRY = 5L
        const val OTHER_ENTRY = 6L
        const val SHIKIMORI = 4L
        const val MANGAUPDATES = 7L
    }
}
