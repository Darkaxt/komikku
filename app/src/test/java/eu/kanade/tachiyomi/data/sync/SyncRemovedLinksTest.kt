package eu.kanade.tachiyomi.data.sync

import android.app.Application
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.domain.sync.models.SyncSettings
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.SyncStatus
import eu.kanade.tachiyomi.data.scores.ScoresTestBed
import eu.kanade.tachiyomi.data.track.auto.AutoTrackRemovals
import eu.kanade.tachiyomi.data.track.auto.TrackPreferenceStore
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.protobuf.ProtoBuf
import mihon.domain.extension.interactor.GetExtensionStores
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import okio.ByteString
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.Database
import tachiyomi.data.DatabaseHandler
import tachiyomi.domain.backup.service.BackupPreferences
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.GetCustomMangaInfo
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.interactor.GetFlatMetadataById
import tachiyomi.domain.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.manga.interactor.GetMergedManga
import tachiyomi.domain.manga.interactor.InsertFlatMetadata
import tachiyomi.domain.manga.interactor.SetCustomMangaInfo
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.InsertTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

/** The real [SyncManager] of two devices with the same library, and a server that keeps one file. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncRemovedLinksTest {
    private lateinit var previousInjekt: InjektScope
    private val server = MockWebServer()
    private var file: ByteString? = null
    private var version = 0
    private val title = ScoresTestBed.manga(1).copy(favorite = true, favoriteModifiedAt = 1L)

    @Before
    fun setUp() {
        previousInjekt = Injekt
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val response = MockResponse.Builder().addHeader("ETag", "v$version")
                val stored = file
                when (request.method) {
                    "GET" -> when {
                        stored == null -> response.code(404)
                        request.headers["If-None-Match"] == "v$version" -> response.code(304)
                        else -> response.body(Buffer().write(stored))
                    }
                    "PUT" -> {
                        file = request.body
                        response.setHeader("ETag", "v${++version}")
                    }
                }
                return response.build()
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
        Injekt = previousInjekt
    }

    private inner class Device(service: SyncManager.SyncService, private val syncsSettings: Boolean = true) {
        private val store = TrackPreferenceStore()
        private val syncPreferences = SyncPreferences(store).apply {
            val address = server.url("/").toString().trimEnd('/')
            syncService.set(service.value)
            clientHost.set(address)
            webDavUrl.set(address)
            webDavUsername.set("user")
            webDavPassword.set("password")
            setSyncSettings(
                SyncSettings(
                    categories = false,
                    chapters = false,
                    tracking = false,
                    history = false,
                    appSettings = syncsSettings,
                    extensionStores = false,
                    sourceSettings = false,
                    customInfo = false,
                    readEntries = false,
                    savedSearchesFeeds = false,
                ),
            )
        }
        val removals = AutoTrackRemovals(TrackPreferences(store)) { title }

        /** Fails when it starts a restore, as there is no WorkManager. */
        suspend fun sync() {
            Injekt = InjektScope(DefaultRegistrar()).apply {
                addSingleton<PreferenceStore>(store)
                addSingleton(syncPreferences)
                addSingleton(removals)
                addSingleton(SecurityPreferences(store))
                addSingleton(BackupPreferences(store))
                addSingleton(SyncStatus())
                addSingleton<ProtoBuf>(ProtoBuf)
                addSingleton(libraryWithTitle())
                addSingleton(GetCustomMangaInfo(mockk { every { this@mockk.get(any()) } returns null }))
                addSingleton(mockk<SourceManager>(relaxed = true) { every { this@mockk.get(any()) } returns null })
                addSingleton(mockk<FetchInterval> { every { getWindow(any()) } returns (0L to 0L) })
                addSingleton(mockk<GetCategories>())
                addSingleton(mockk<GetChaptersByMangaId>())
                addSingleton(mockk<GetExtensionStores>())
                addSingleton(mockk<GetFavorites>())
                addSingleton(mockk<GetFlatMetadataById>())
                addSingleton(mockk<GetMangaByUrlAndSourceId>())
                addSingleton(mockk<GetMergedManga>())
                addSingleton(mockk<GetTracks>())
                addSingleton(mockk<InsertFlatMetadata>())
                addSingleton(mockk<InsertTrack>())
                addSingleton(mockk<MangaRepository>())
                addSingleton(mockk<SetCustomMangaInfo>())
                addSingleton(mockk<UpdateManga>())
            }
            SyncManager(RuntimeEnvironment.getApplication()).syncData() shouldBe true
        }
    }

    private class AsksForTitles : Exception()

    /** Answers each question for titles with [title], and all others with nothing. */
    private fun libraryWithTitle(): DatabaseHandler {
        val database = mockk<Database> { every { mangasQueries } throws AsksForTitles() }
        return mockk(relaxed = true) {
            coEvery { awaitList<Any>(any(), any()) } coAnswers {
                val question = secondArg<suspend Database.() -> Any>()
                val asked = runCatching { question(database) }.exceptionOrNull()
                if (asked is AsksForTitles) listOf(title) else emptyList()
            }
        }
    }

    private fun forEachService(check: suspend (SyncManager.SyncService) -> Unit) = runBlocking {
        listOf(SyncManager.SyncService.WEB_DAV, SyncManager.SyncService.SYNCYOMI).forEach { service ->
            file = null
            withClue(service) { check(service) }
        }
    }

    @Test
    fun `a removed link reaches a device whose library is the same`() = forEachService { service ->
        val phone = Device(service)
        val tablet = Device(service)
        phone.sync()
        tablet.sync()
        phone.removals.remove(1, 2) {}

        phone.sync()
        tablet.removals.contains(title, 2) shouldBe false
        tablet.sync()

        tablet.removals.contains(title, 2) shouldBe true
    }

    @Test
    fun `a removed link reaches a device at its first sync, when it syncs settings`() = forEachService { service ->
        val phone = Device(service)
        phone.removals.remove(1, 2) {}
        phone.sync()

        val tablet = Device(service)
        tablet.sync()
        val withoutSettings = Device(service, syncsSettings = false)
        withoutSettings.sync()

        tablet.removals.contains(title, 2) shouldBe true
        withoutSettings.removals.contains(title, 2) shouldBe false
    }
}
