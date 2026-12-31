package eu.kanade.domain.track.service

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.work.ListenableWorker.Result
import eu.kanade.domain.track.interactor.RefreshTracks
import eu.kanade.domain.track.interactor.SyncChapterProgressWithTrack
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.domain.track.store.DelayedTrackingStore.DelayedTrackingItem
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.auto.AutoTrackRemovals
import eu.kanade.tachiyomi.data.track.auto.TrackPreferenceStore
import eu.kanade.tachiyomi.data.track.auto.withTrackLock
import eu.kanade.tachiyomi.data.track.mangaupdates.MangaUpdates
import eu.kanade.tachiyomi.data.track.shikimori.Shikimori
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.InsertTrack
import tachiyomi.domain.track.model.Track
import tachiyomi.domain.track.repository.TrackRepository
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.IOException

/** Chapters that were read offline, with the real queue, job and services between fake rows and a fake network. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class DelayedTrackingTest {
    private lateinit var previousInjekt: InjektScope
    private lateinit var trackChapter: TrackChapter
    private lateinit var refreshTracks: RefreshTracks
    private lateinit var removals: AutoTrackRemovals
    private lateinit var service: BaseTracker

    private val context: Context by lazy { RuntimeEnvironment.getApplication() }
    private val queue by lazy { DelayedTrackingStore(context) }
    private val links = Links()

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
    }

    @After
    fun tearDown() {
        Injekt = previousInjekt
    }

    private fun link(
        mangaId: Long = TITLE,
        remoteId: Long = ENTRY,
        trackerId: Long = MANGAUPDATES,
        progress: Double = 1.0,
        status: Long = MangaUpdates.READING_LIST,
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
        remoteUrl = "",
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

    @Test
    fun `a chapter read offline goes out once and leaves the queue`(): Unit = runBlocking {
        links.insert(link())
        readOffline(12.0)
        queue.getItems() shouldContainExactly listOf(DelayedTrackingItem(TITLE, MANGAUPDATES, ENTRY, 12.0))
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
        val choices = listOf<Pair<suspend () -> Unit, List<Pair<Long, Double>>>>(
            suspend { removals.remove(TITLE, MANGAUPDATES) { links.delete(TITLE, MANGAUPDATES) } } to
                emptyList<Pair<Long, Double>>(),
            suspend { withTrackLock(TITLE, MANGAUPDATES) { links.insert(link(remoteId = OTHER_ENTRY)) } } to
                listOf(OTHER_ENTRY to 1.0),
        )
        for (way in ways) {
            for ((choice, expected) in choices) {
                account[ENTRY] = 1
                links.insert(link())
                queue.add(DelayedTrackingItem(TITLE, MANGAUPDATES, ENTRY, 12.0))
                var chosen: Job? = null
                whileListIsRead = {
                    // Runs at once until it has to wait
                    if (chosen == null) chosen = launch(start = CoroutineStart.UNDISPATCHED) { choice() }
                }

                way()
                chosen!!.join()

                linked() shouldContainExactly expected
                whileListIsRead = {}
                runJob() shouldBe Result.success()
                linked() shouldContainExactly expected
                queue.getItems().shouldBeEmpty()
                links.delete(TITLE, MANGAUPDATES)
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

    private companion object {
        const val TITLE = 1L
        const val ENTRY = 5L
        const val OTHER_ENTRY = 6L
        const val SHIKIMORI = 4L
        const val MANGAUPDATES = 7L
    }
}
