package eu.kanade.tachiyomi.data.track.auto

import android.app.Application
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.domain.track.store.DelayedTrackingStore.DelayedTrackingItem
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.NotInListException
import eu.kanade.tachiyomi.data.track.anilist.Anilist
import eu.kanade.tachiyomi.data.track.bangumi.Bangumi
import eu.kanade.tachiyomi.data.track.kitsu.Kitsu
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.data.track.myanimelist.MyAnimeList
import eu.kanade.tachiyomi.data.track.shikimori.Shikimori
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import org.robolectric.annotation.Config
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.model.History
import tachiyomi.domain.track.interactor.InsertTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.IOException
import java.util.Date

/** The real services, asked for a title that is paused at chapter 10 in the account, or isn't in its list. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class QuietTakeOverTest {
    private lateinit var previousInjekt: InjektScope
    private lateinit var service: Service
    private var isListed = true
    private var whileListIsRead: () -> Unit = {}
    private val insertTrack = mockk<InsertTrack>(relaxed = true)
    private var history = emptyList<History>()

    /** The bodies of all that would change something. */
    private val written = mutableListOf<String>()

    /** @param written what it answers to a change */
    private class Service(
        val create: () -> BaseTracker,
        val listed: String,
        val unlisted: String,
        val written: String,
        val score: Double = 8.0,
        val hasEntryId: Boolean = true,
    )

    private val services = listOf(
        Service(
            create = { Anilist(2L) },
            listed = """{"data":{"Page":{"mediaList":[{"id":77,"status":"PAUSED","scoreRaw":80,"progress":10,""" +
                """"private":true,"startedAt":{"year":2024,"month":1,"day":2},"completedAt":{},"media":{"id":5,""" +
                """"title":{"userPreferred":"Title"},"coverImage":{"large":""},"format":"MANGA",""" +
                """"status":"RELEASING","startDate":{},"staff":{"edges":[]}}}]}}}""",
            unlisted = """{"data":{"Page":{"mediaList":[]}}}""",
            written = """{"data":{"SaveMediaListEntry":{"id":78}}}""",
            score = 80.0,
        ),
        Service(
            create = { Kitsu(3L) },
            listed = """{"data":[{"id":"77","attributes":{"status":"on_hold","progress":10,"ratingTwenty":16,""" +
                """"private":true,"startedAt":"2024-01-02T00:00:00.000Z"}}],""" +
                """"included":[{"id":"5","attributes":{"canonicalTitle":"Title","status":"current"}}]}""",
            unlisted = """{"data":[]}""",
            written = """{"data":{"id":"78"}}""",
        ),
        Service(
            create = { MyAnimeList(1L) },
            listed = """{"num_chapters":0,"my_list_status":{"is_rereading":false,"status":"on_hold",""" +
                """"num_chapters_read":10,"score":8,"start_date":"2024-01-02"}}""",
            unlisted = """{"num_chapters":12}""",
            written = """{"is_rereading":false,"status":"plan_to_read","num_chapters_read":0,"score":0}""",
            hasEntryId = false,
        ),
        Service(
            create = { Shikimori(4L) },
            listed = """[{"id":77,"chapters":10,"score":8,"status":"on_hold"}]""",
            unlisted = "[]",
            written = """{"id":78}""",
        ),
    )
    private val bangumi = Service(
        create = { Bangumi(5L) },
        listed = """{"rate":8,"type":4,"ep_status":10,"private":true,"subject":{"volumes":0,"eps":0}}""",
        unlisted = "",
        written = "",
    )
    private val shikimoriManga = """{"id":5,"name":"Title","chapters":0,"image":{"preview":"/p.jpg"},"score":"9.2",""" +
        """"url":"/mangas/5","status":"ongoing","kind":"manga"}"""

    @Before
    fun setUp() {
        previousInjekt = Injekt
        val network = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val sent = Buffer().also { request.body?.writeTo(it) }.readUtf8()
            // AniList is also asked with a POST
            val isWrite = request.method != "GET" && !sent.contains("mediaList(")
            if (isWrite) written += sent else whileListIsRead()
            val answer = when {
                isWrite -> service.written
                request.url.encodedPath == "/api/mangas/5" -> shikimoriManga
                isListed -> service.listed
                else -> service.unlisted
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body(answer.toResponseBody()).build()
        }.build()
        val networkHelper = mockk<NetworkHelper> { every { client } returns network }
        Injekt = InjektScope(DefaultRegistrar()).apply {
            addSingleton(TrackPreferences(TrackPreferenceStore()))
            addSingleton(networkHelper)
            addSingleton(insertTrack)
            addSingleton(mockk<GetHistory> { coEvery { await(any()) } answers { history } })
            addSingleton(
                Json {
                    ignoreUnknownKeys = true
                    explicitNulls = false
                },
            )
        }
    }

    @After
    fun tearDown() {
        Injekt = previousInjekt
    }

    private fun forEach(services: List<Service> = this.services, check: suspend (BaseTracker) -> Unit) {
        services.forEach {
            service = it
            written.clear()
            val tracker = it.create().apply { saveCredentials("1", "token") }
            withClue(tracker.name) { runBlocking { check(tracker) } }
        }
    }

    /** With all twelve chapters read here since 2 January 2023, or none. */
    private suspend fun BaseTracker.bindQuietly(hasReadChapters: Boolean = true): Track {
        val entry = entry().apply {
            total_chapters = 12L
            if (hasReadChapters) {
                last_chapter_read = 12.0
                started_reading_date = 1_672_660_800_000L
            }
        }
        return withContext(QuietTracking()) { bind(entry, hasReadChapters) }
    }

    private fun BaseTracker.entry() = TrackSearch.create(id).apply {
        manga_id = 1L
        remote_id = 5L
        title = "Title"
        tracking_url = ""
    }

    @Test
    fun `without the user an entry of the account is taken over as it is and nothing is written`() = forEach { tracker ->
        val bound = tracker.bindQuietly()

        // The same number for all four
        bound.status shouldBe Anilist.ON_HOLD
        bound.last_chapter_read shouldBe 10.0
        bound.score shouldBe service.score
        bound.remote_id shouldBe 5L
        if (service.hasEntryId) bound.library_id shouldBe 77L
        (bound.started_reading_date > 0L) shouldBe tracker.supportsReadingDates
        bound.private shouldBe tracker.supportsPrivateTracking
        written.shouldBeEmpty()
    }

    @Test
    fun `an entry without progress and dates is not given those from here`() = forEach(
        services.map {
            Service(
                create = it.create,
                listed = it.listed.replace("10", "0").replace("""{"year":2024,"month":1,"day":2}""", "{}")
                    .replace(Regex(""","(startedAt|start_date)":"[^"]*""""), ""),
                unlisted = it.unlisted,
                written = it.written,
            )
        },
    ) { tracker ->
        val bound = tracker.bindQuietly()

        bound.last_chapter_read shouldBe 0.0
        bound.started_reading_date shouldBe 0L
        written.shouldBeEmpty()
    }

    @Test
    fun `a title that is not in the list is added once with all that is known here`() {
        isListed = false
        val expected = mapOf(
            2L to listOf(
                """"progress":12""",
                """"status":"COMPLETED"""",
                """"startedAt":{"year":2023,"month":1,"day":2}""",
            ),
            3L to listOf(""""progress":12""", """"status":"completed"""", """"startedAt":"2023-01-02T"""),
            1L to listOf("num_chapters_read=12", "status=completed", "start_date=2023-01-02"),
            4L to listOf(""""chapters":12""", """"status":"completed""""),
        )
        forEach { tracker ->
            tracker.bindQuietly()

            written shouldHaveSize 1
            expected.getValue(tracker.id).forEach { written.single() shouldContain it }
        }
    }

    @Test
    fun `nothing is added or stored when the title is not wanted any more once the list is read`() {
        val chapters = listOf(Chapter.create().copy(chapterNumber = 12.0, read = true))
        val addTracks = AddTracks(
            insertTrack = insertTrack,
            syncChapterProgressWithTrack = mockk(),
            getChaptersByMangaId = mockk { coEvery { await(any(), any()) } returns chapters },
            trackerManager = mockk(),
            trackLinks = noTrackLinks(),
        )
        var isWanted = true
        whileListIsRead = { isWanted = false }
        for (isInAccount in listOf(true, false)) {
            isListed = isInAccount
            forEach { tracker ->
                isWanted = true
                shouldThrow<IllegalStateException> {
                    withContext(QuietTracking { isWanted }) { addTracks.bind(tracker, tracker.entry(), 1L) }
                }
                written.shouldBeEmpty()
            }
        }
        coVerify(exactly = 0) { insertTrack.await(any()) }
    }

    @Test
    fun `a date that is not known here is left as it is, unless the user clears it`() {
        // How each service gets the start and the finish date, and how a cleared and a new one begin
        val names = mapOf(
            2L to listOf(""""startedAt":""", """"completedAt":""", """{"year":null""", """{"year":2023"""),
            3L to listOf(""""startedAt":""", """"finishedAt":""", "null", "\"2023-01-02T"),
            1L to listOf("start_date=", "finish_date=", "", "2023-01-02"),
        )
        forEach(services.filter { it.create().supportsReadingDates }) { tracker ->
            val (start, finish, cleared, given) = names.getValue(tracker.id)
            val bound = tracker.bindQuietly()
            bound.started_reading_date = 0L

            tracker.update(bound, true)
            written.single() shouldNotContain start
            written.single() shouldNotContain finish

            written.clear()
            tracker.setRemoteStartDate(bound, 0L)
            written.single() shouldContain start + cleared
            written.single() shouldNotContain finish

            written.clear()
            tracker.setRemoteFinishDate(bound, 0L)
            written.single() shouldContain finish + cleared
            written.single() shouldNotContain start

            written.clear()
            tracker.setRemoteStartDate(bound, 1_672_660_800_000L)
            written.single() shouldContain start + given
        }
    }

    @Test
    fun `a score goes out only when the user changes it`() {
        // How each service gets a score, one of 9 and none
        val names = mapOf(
            2L to listOf(""""score":""", "90", "0"),
            3L to listOf(""""ratingTwenty":""", "\"18\"", "null"),
            1L to listOf("score=", "9.0", "0.0"),
            4L to listOf(""""score":""", "9", "0"),
            5L to listOf(""""rate":""", "9", "0"),
        )
        forEach(services + bangumi) { tracker ->
            val (score, given, cleared) = names.getValue(tracker.id)

            // By hand too the entry keeps its own
            val bound = tracker.bind(tracker.entry(), true)
            if (service.hasEntryId) bound.score shouldBe service.score
            written.single() shouldNotContain score

            // As it was before the title got its score in the account
            fun oldCopy() = tracker.entry().apply {
                library_id = 77L
                status = tracker.getReadingStatus()
            }
            written.clear()
            tracker.setRemoteStatus(oldCopy(), tracker.getCompletionStatus())
            tracker.setRemoteLastChapterRead(oldCopy(), 11)
            tracker.update(oldCopy(), true)
            written shouldHaveSize 3
            written.forEach { it shouldNotContain score }

            written.clear()
            tracker.setRemoteScore(oldCopy(), "9")
            written.single() shouldContain score + given

            written.clear()
            tracker.setRemoteScore(oldCopy().apply { this.score = service.score }, "0")
            written.single() shouldContain score + cleared
        }
    }

    @Test
    fun `MyAnimeList's date with only a year or month is unknown here and stays as it is`() {
        val mal = services.single { !it.hasEntryId }
        for (date in listOf("2020", "2020-05")) {
            val dates = """"start_date":"$date","finish_date":"$date""""
            val withDates = Service(
                create = mal.create,
                listed = mal.listed.replace(""""start_date":"2024-01-02"""", dates),
                unlisted = mal.unlisted,
                written = """{"is_rereading":false,"status":"reading","num_chapters_read":11,"score":8,$dates}""",
            )
            forEach(listOf(withDates)) { tracker ->
                val link = tracker.refresh(tracker.entry())
                link.last_chapter_read shouldBe 10.0
                listOf(link.started_reading_date, link.finished_reading_date) shouldBe listOf(0L, 0L)

                link.last_chapter_read = 11.0
                tracker.update(link, true)
                written.single() shouldContain "num_chapters_read=11"
                written.single() shouldNotContain "_date="
                // What it answers is read in the same way
                listOf(link.started_reading_date, link.finished_reading_date) shouldBe listOf(0L, 0L)

                written.clear()
                tracker.setRemoteStartDate(link, 1_672_660_800_000L)
                written.single() shouldContain "start_date=2023-01-02"
                written.single() shouldNotContain "finish_date="
            }
        }
    }

    /** All that goes out for a link by hand, with twelve chapters read here since 2 January 2023. */
    private fun writtenByHand(service: Service): List<String> {
        history = listOf(mockk<History> { every { readAt } returns Date(1_672_660_800_000L) })
        val chapters = listOf(Chapter.create().copy(chapterNumber = 12.0, read = true))
        val addTracks = AddTracks(
            insertTrack = insertTrack,
            syncChapterProgressWithTrack = mockk { coEvery { await(any(), any(), any()) } returns null },
            getChaptersByMangaId = mockk { coEvery { await(any(), any()) } returns chapters },
            trackerManager = mockk(),
            trackLinks = noTrackLinks(),
        )
        forEach(listOf(service)) { tracker -> addTracks.bind(tracker, tracker.entry(), 1L) }
        return written.toList()
    }

    @Test
    fun `by hand MyAnimeList's start date gets the first day read here only when there is none`() {
        val mal = services.single { !it.hasEntryId }
        fun withDate(date: String) = Service(
            create = mal.create,
            listed = mal.listed.replace(""","start_date":"2024-01-02"""", date),
            unlisted = mal.unlisted,
            written = """{"is_rereading":false,"status":"reading","num_chapters_read":10,"score":8$date}""",
        )
        for (date in listOf("2020", "2020-05")) {
            withClue(date) {
                val sent = writtenByHand(withDate(""","start_date":"$date""""))
                // The status, and then the progress
                sent shouldHaveSize 2
                sent.last() shouldContain "num_chapters_read=12"
                sent.forEach { it shouldNotContain "start_date=" }
            }
        }

        val sent = writtenByHand(withDate(""))
        sent shouldHaveSize 3
        sent.last() shouldContain "start_date=2023-01-02"
    }

    @Test
    fun `by hand AniList's start date gets the first day read here only when there is none`() {
        val aniList = services.first()
        fun withDate(date: String) = Service(
            create = aniList.create,
            listed = aniList.listed.replace("""{"year":2024,"month":1,"day":2}""", date),
            unlisted = aniList.unlisted,
            written = aniList.written,
        )
        for (date in listOf("""{"year":2020}""", """{"year":2020,"month":5,"day":null}""")) {
            withClue(date) {
                val sent = writtenByHand(withDate(date))
                sent shouldHaveSize 2
                sent.last() shouldContain """"progress":12"""
                sent.forEach { it shouldNotContain """"startedAt":""" }
            }
        }

        val sent = writtenByHand(withDate("{}"))
        sent shouldHaveSize 3
        sent.last() shouldContain """"startedAt":{"year":2023,"month":1,"day":2}"""
    }

    /** With twelve chapters, and [date] as both the start and the finish date in the account. */
    private fun Service.withEntry(date: String?, progress: Int): Service {
        val entry = listed.replace("10", "$progress")
        val changed = when (create().id) {
            2L -> {
                val parts = listOf("year", "month", "day").zip(date?.split("-").orEmpty())
                    .joinToString(",", "{", "}") { (name, part) -> """"$name":${part.toInt()}""" }
                entry.replace("""{"year":2024,"month":1,"day":2},"completedAt":{}""", """$parts,"completedAt":$parts""")
                    .replace(""""format":""", """"chapters":12,"format":""")
            }
            3L -> {
                val text = date?.let { """"${it}T00:00:00.000Z"""" }
                entry.replace(""""2024-01-02T00:00:00.000Z"""", """$text,"finishedAt":$text""")
                    .replace(""""canonicalTitle":""", """"chapterCount":12,"canonicalTitle":""")
            }
            else -> {
                val dates = date?.let { ""","start_date":"$it","finish_date":"$it"""" }.orEmpty()
                entry.replace(""","start_date":"2024-01-02"""", dates)
                    .replace(""""num_chapters":0""", """"num_chapters":12""")
            }
        }
        return Service(create = create, listed = changed, unlisted = unlisted, written = written)
    }

    /** The row of a link before [chapter] is read, with [storedDate] as both dates. */
    private fun BaseTracker.linkBefore(chapter: Int, storedDate: Long = 0L) = entry().apply {
        started_reading_date = storedDate
        finished_reading_date = storedDate
        library_id = 77L
        status = getReadingStatus()
        total_chapters = 12L
        last_chapter_read = chapter - 1.0
    }

    /** How each service gets the start and the finish date, and how the first day of 2020 begins. */
    private val dateNames = mapOf(
        2L to listOf(""""startedAt":""", """"completedAt":""", """{"year":2020"""),
        3L to listOf(""""startedAt":""", """"finishedAt":""", "\"2020-01-01T"),
        1L to listOf("start_date=", "finish_date=", "2020-01-01"),
    )

    /** With the real sender between a row and the service. A queued chapter waited for its link. */
    private suspend fun BaseTracker.sendAutomatically(link: Track, chapter: Int, isQueued: Boolean = false) {
        val stored = link.toDomainTrack(idRequired = false)!!.copy(id = 9L)
        val item = DelayedTrackingItem(stored, chapter.toDouble())
        val sender = TrackChapter(
            getTracks = mockk {
                coEvery { await(1L) } returns listOf(stored)
                coEvery { awaitLink(any(), any()) } returns stored
            },
            trackerManager = mockk { every { get(any<Long>()) } returns this@sendAutomatically },
            insertTrack = insertTrack,
            delayedTrackingStore = mockk(relaxed = true) { every { getCurrent(any()) } returns item },
        )
        if (isQueued) {
            sender.awaitQueued(item)
        } else {
            sender.await(mockk(), mangaId = 1L, chapterNumber = chapter.toDouble(), setupJobOnFailure = false)
        }
    }

    private fun checkDates(date: String?, chapter: Int, isByHand: Boolean, storedDate: Long) {
        val isPartial = date in listOf("2020", "2020-05")
        // Kitsu has whole dates only
        val ids = if (isPartial) listOf(1L, 2L) else listOf(1L, 2L, 3L)
        forEach(services.filter { it.create().id in ids }.map { it.withEntry(date, progress = chapter - 1) }) { tracker ->
            val link = tracker.linkBefore(chapter, storedDate)
            var reads = 0
            whileListIsRead = { reads++ }
            if (isByHand) {
                tracker.setRemoteLastChapterRead(link, chapter)
            } else {
                tracker.sendAutomatically(link, chapter)
            }

            // By hand only the last chapter gives a date
            val givesDate = !isByHand || chapter == 12
            reads shouldBe if (givesDate) 1 else 0
            val (start, finish) = dateNames.getValue(tracker.id)
            val (changed, other) = if (chapter == 1) start to finish else finish to start
            val sent = written.single()
            sent shouldNotContain other
            if (date == null && givesDate) {
                sent shouldContain changed
                sent shouldNotContain changed + dateNames.getValue(tracker.id).last()
            } else {
                sent shouldNotContain changed
            }
        }
    }

    @Test
    fun `the first and the last chapter give a date only to an entry that has none`() {
        for (date in listOf("2020", "2020-05", "2024-01-02", null)) {
            for (chapter in listOf(1, 12)) {
                for (isByHand in listOf(false, true)) {
                    for (storedDate in listOf(0L, OLD_DATE)) {
                        withClue("$date, chapter $chapter, by hand: $isByHand, here: $storedDate") {
                            checkDates(date, chapter, isByHand, storedDate)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `the last chapter goes out without a date when those of the account can't be read`() {
        whileListIsRead = { throw IOException("offline") }
        forEach(services.filter { it.create().supportsReadingDates }) { tracker ->
            for (storedDate in listOf(0L, OLD_DATE)) {
                written.clear()
                tracker.setRemoteLastChapterRead(tracker.linkBefore(12, storedDate), 12)

                written.single() shouldContain "12"
                dateNames.getValue(tracker.id).take(2).forEach { written.single() shouldNotContain it }

                // Without an answer nothing goes out automatically
                written.clear()
                tracker.sendAutomatically(tracker.linkBefore(12, storedDate), 12)
                tracker.sendAutomatically(tracker.linkBefore(1, storedDate), 1)
                written.shouldBeEmpty()
            }
        }
    }

    @Test
    fun `an older date here only goes out when the user sets just this one`() =
        forEach(services.filter { it.create().supportsReadingDates }) { tracker ->
            val (start, finish, old) = dateNames.getValue(tracker.id)
            fun link() = tracker.linkBefore(5, OLD_DATE)

            tracker.setRemoteStatus(link(), Anilist.ON_HOLD)
            tracker.setRemoteScore(link(), "9")
            tracker.setRemotePrivate(link(), true)
            tracker.setRemoteLastChapterRead(link(), 5)
            tracker.setRemoteLastChapterRead(link(), 1)
            // The account is at chapter 10
            tracker.sendAutomatically(link(), 11)
            written shouldHaveSize 6
            written.forEach {
                it shouldNotContain start
                it shouldNotContain finish
            }

            written.clear()
            tracker.setRemoteStartDate(link(), OLD_DATE)
            tracker.setRemoteStartDate(link(), 0L)
            written shouldHaveSize 2
            written.first() shouldContain start + old
            written.last() shouldContain start
            written.last() shouldNotContain start + old
            written.forEach { it shouldNotContain finish }

            written.clear()
            tracker.setRemoteFinishDate(link(), OLD_DATE)
            tracker.setRemoteFinishDate(link(), 0L)
            written shouldHaveSize 2
            written.first() shouldContain finish + old
            written.last() shouldContain finish
            written.last() shouldNotContain finish + old
            written.forEach { it shouldNotContain start }
        }

    @Test
    fun `a queued chapter goes by one answer of the account and never lowers it`() {
        for (chapter in listOf(1, 12)) {
            for (progress in listOf(chapter - 1, chapter, chapter + 1)) {
                val withProgress = services.filter { it.create().supportsReadingDates }
                    .map { it.withEntry(date = null, progress = progress) }
                forEach(withProgress) { tracker ->
                    withClue("chapter $chapter, in the account $progress") {
                        clearMocks(insertTrack)
                        var reads = 0
                        whileListIsRead = { reads++ }
                        tracker.sendAutomatically(tracker.linkBefore(chapter), chapter, isQueued = true)

                        reads shouldBe 1
                        written shouldHaveSize if (progress < chapter) 1 else 0
                        coVerify(exactly = 1) {
                            insertTrack.await(match { it.lastChapterRead == maxOf(progress, chapter).toDouble() })
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `a queued chapter finds the entry of an AniList link without its id in the same answer`() {
        for (storedId in listOf(0L, null)) {
            for (progress in listOf(0, 1, 2)) {
                forEach(listOf(services.first().withEntry(date = null, progress = progress))) { tracker ->
                    withClue("id $storedId, in the account $progress") {
                        clearMocks(insertTrack)
                        var reads = 0
                        whileListIsRead = { reads++ }
                        val link = tracker.linkBefore(1).apply { library_id = storedId }
                        tracker.sendAutomatically(link, 1, isQueued = true)

                        reads shouldBe 1
                        written shouldHaveSize if (progress < 1) 1 else 0
                        written.forEach {
                            it shouldContain """"listId":77"""
                            it shouldContain """"progress":1"""
                        }
                        coVerify(exactly = 1) {
                            insertTrack.await(
                                match { it.libraryId == 77L && it.lastChapterRead == maxOf(progress, 1).toDouble() },
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `a refresh never adds what the user deleted on the site`() {
        isListed = false
        forEach { tracker ->
            shouldThrow<NotInListException> { tracker.refresh(tracker.entry()) }
            written.shouldBeEmpty()
        }
    }

    @Test
    fun `AniList deletes the entry that it finds, when its id is not known here`() =
        forEach(services.take(1)) { tracker ->
            val link = tracker.entry().toDomainTrack(idRequired = false)!!.copy(id = 9L, libraryId = null)

            (tracker as Anilist).delete(link)

            written.single() shouldContain """"listId":77"""
        }

    @Test
    fun `a private entry stays private when the progress is written later`() = forEach(services.take(2)) { tracker ->
        val bound = tracker.bindQuietly()
        bound.last_chapter_read = 11.0
        tracker.update(bound, true)
        written.single() shouldContain """"private":true"""
    }

    @Test
    fun `without the user a title that is not in the list is added`() {
        isListed = false
        forEach { tracker ->
            val bound = tracker.bindQuietly(hasReadChapters = false)
            tracker.hasNotStartedReading(bound.status) shouldBe true
            bound.last_chapter_read shouldBe 0.0
            written shouldHaveSize 1
        }
    }

    @Test
    fun `by hand too a title is only added when its list is really empty`() {
        val withoutManga = Service(
            create = { Kitsu(3L) },
            listed = """{"data":[{"id":"77","attributes":{"status":"on_hold","progress":10,"private":true}}]}""",
            unlisted = "",
            written = "",
        )
        forEach(listOf(withoutManga)) { tracker ->
            shouldThrow<IllegalStateException> { tracker.bind(tracker.entry(), false) }
                .message shouldBe "Unreadable list entry"
            written.shouldBeEmpty()
        }

        isListed = false
        forEach { tracker ->
            tracker.hasNotStartedReading(tracker.bind(tracker.entry(), false).status) shouldBe true
            written shouldHaveSize 1
        }
    }

    @Test
    fun `by hand a paused entry is read again and gets the visibility that was chosen`() = forEach { tracker ->
        val bound = tracker.bind(tracker.entry(), true)
        // What MyAnimeList answers is taken over in turn
        if (service.hasEntryId) bound.status shouldBe Anilist.READING
        bound.private shouldBe false
        written shouldHaveSize 1
    }

    private companion object {
        /** 1 January 2020, which an earlier version also stored for a date with only this year. */
        const val OLD_DATE = 1_577_836_800_000L
    }
}
