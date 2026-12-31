package eu.kanade.tachiyomi.data.sync

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.cash.sqldelight.db.QueryResult
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.domain.sync.models.SyncSettings
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.BackupRestoreStatus
import eu.kanade.tachiyomi.data.SyncStatus
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSavedSearch
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.backupFeedMapper
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreJob
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.scores.ScoresTestBed
import eu.kanade.tachiyomi.data.track.auto.AutoTrackRemovals
import eu.kanade.tachiyomi.data.track.auto.TrackPreferenceStore
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.Source
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.MockKException
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.protobuf.ProtoBuf
import mihon.domain.extension.interactor.GetExtensionStores
import mihon.domain.extension.model.ExtensionStore
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.CategoriesQueries
import tachiyomi.data.Database
import tachiyomi.data.DatabaseHandler
import tachiyomi.data.Extension_store
import tachiyomi.data.Extension_storeQueries
import tachiyomi.data.Feed_saved_searchQueries
import tachiyomi.data.MangasQueries
import tachiyomi.data.Mangas_categoriesQueries
import tachiyomi.data.Saved_search
import tachiyomi.data.Saved_searchQueries
import tachiyomi.data.SelectAllFeedWithSavedSearch
import tachiyomi.domain.backup.service.BackupPreferences
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.library.service.LibraryPreferences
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
import tachiyomi.i18n.kmk.KMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID

/** The real [SyncManager] and restore of two devices with the same library, and a server that keeps one file. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncRemovedLinksTest {
    private lateinit var previousInjekt: InjektScope
    private val server = MockWebServer()
    private var file: ByteString? = null
    private var version = 0
    private var uploads = 0
    private var sendsETags = true
    private var refusesUploads = false
    private var afterDownload: () -> Unit = {}
    private val restores = mutableListOf<OneTimeWorkRequest>()
    private val title = ScoresTestBed.manga(1).copy(favorite = true, favoriteModifiedAt = 1L)

    @Before
    fun setUp() {
        previousInjekt = Injekt
        val workManager = mockk<WorkManager>(relaxed = true) {
            every { enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>()) } answers {
                restores += thirdArg<OneTimeWorkRequest>()
                mockk { every { result } returns mockk { every { get() } returns mockk() } }
            }
            every { getWorkInfoById(any()) } returns mockk { every { get() } returns mockk<WorkInfo>() }
        }
        mockkObject(WorkManager.Companion)
        every { WorkManager.getInstance(any()) } returns workManager
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val response = MockResponse.Builder()
                if (sendsETags) response.addHeader("ETag", "v$version")
                val stored = file
                when (request.method) {
                    "GET" -> when {
                        stored == null -> response.code(404)
                        !sendsETags -> response.body(Buffer().write(stored)).also { afterDownload() }
                        request.headers["If-None-Match"] == "v$version" -> response.code(304)
                        else -> response.body(Buffer().write(stored)).also { afterDownload() }
                    }
                    "PUT" -> if (refusesUploads) {
                        response.code(412)
                    } else {
                        uploads++
                        file = request.body
                        version++
                        if (sendsETags) response.setHeader("ETag", "v$version")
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
        unmockkObject(WorkManager.Companion)
        Injekt = previousInjekt
    }

    private inner class Device(service: SyncManager.SyncService, private val syncsSettings: Boolean = true) {
        val store = TrackPreferenceStore()
        val searches = mutableListOf<Saved_search>()
        val feeds = mutableListOf<SelectAllFeedWithSavedSearch>()
        val categories = mutableListOf<Category>()
        private val storeQueries = inMemoryExtensionStores()
        val stores: List<Extension_store> get() = storeQueries.getAll().executeAsList()

        /** Of the title that a sync brought */
        val categoriesOfNewTitle = mutableListOf<Long>()
        var lastId = 10L
        var installedSources = emptyList<Source>()
        var restoreCount = 0
        val syncPreferences = SyncPreferences(store).apply {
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
                    sourceSettings = syncsSettings,
                    customInfo = false,
                    readEntries = false,
                    savedSearchesFeeds = syncsSettings,
                ),
            )
        }
        val removals = AutoTrackRemovals(TrackPreferences(store)) { title }

        val library get() = LibraryPreferences(store)

        fun setting(key: String) = store.getString(key, "")

        fun changeSettings(change: (SyncSettings) -> SyncSettings) =
            syncPreferences.setSyncSettings(change(syncPreferences.getSyncSettings()))

        fun add(store: Extension_store) = with(store) {
            storeQueries.upsert(
                index_url,
                name,
                badge_label,
                signing_key,
                contact_website,
                contact_discord,
                is_legacy,
                extension_list_url,
            )
        }

        fun remove(store: Extension_store) = storeQueries.delete(store.index_url)

        /** For after its own [sync]. */
        suspend fun restoreByHand(backup: Backup) {
            val app = RuntimeEnvironment.getApplication()
            val backupFile = File(app.cacheDir, "by_hand.proto")
            backupFile.writeBytes(ProtoBuf.encodeToByteArray(Backup.serializer(), backup))
            val options = RestoreOptions(
                libraryEntries = false,
                categories = false,
                appSettings = false,
                extensionStores = true,
                sourceSettings = false,
                savedSearchesFeeds = false,
            )
            restores.clear()
            BackupRestoreJob.start(app, Uri.fromFile(backupFile), options)
            restore(restores.single())
        }

        /** Also runs the restore that the sync starts. */
        suspend fun sync(succeeds: Boolean = true) {
            Injekt = InjektScope(DefaultRegistrar()).apply {
                addSingleton<Application>(RuntimeEnvironment.getApplication())
                addSingleton<PreferenceStore>(store)
                addSingleton(syncPreferences)
                addSingleton(removals)
                addSingleton(SecurityPreferences(store))
                addSingleton(BackupPreferences(store))
                addSingleton(SyncStatus())
                addSingleton(BackupRestoreStatus())
                addSingleton(LibraryPreferences(store))
                addSingleton<ProtoBuf>(ProtoBuf)
                val database = databaseOf(this@Device, storeQueries)
                addSingleton(database)
                addSingleton(handlerOf(this@Device, database))
                addSingleton(GetCustomMangaInfo(mockk { every { this@mockk.get(any()) } returns null }))
                addSingleton(
                    mockk<SourceManager>(relaxed = true) {
                        every { this@mockk.get(any()) } returns null
                        every { getAll() } returns installedSources
                    },
                )
                addSingleton(mockk<FetchInterval> { every { getWindow(any()) } returns (0L to 0L) })
                addSingleton(
                    mockk<GetCategories> {
                        coEvery { await() } answers { categories.toList() }
                        coEvery { await(any()) } returns emptyList()
                    },
                )
                addSingleton(mockk<GetChaptersByMangaId>())
                addSingleton(
                    mockk<GetExtensionStores> {
                        coEvery { this@mockk.get() } answers {
                            stores.map {
                                val contact = ExtensionStore.Contact(it.contact_website, it.contact_discord)
                                ExtensionStore(
                                    indexUrl = it.index_url,
                                    name = it.name,
                                    badgeLabel = it.badge_label,
                                    signingKey = it.signing_key,
                                    contact = contact,
                                    isLegacy = it.is_legacy,
                                    extensionListUrl = it.extension_list_url,
                                )
                            }
                        }
                    },
                )
                addSingleton(mockk<GetFavorites>())
                addSingleton(mockk<GetFlatMetadataById>())
                addSingleton(mockk<GetMangaByUrlAndSourceId> { coEvery { await(any(), any()) } returns null })
                addSingleton(mockk<GetMergedManga>())
                addSingleton(mockk<GetTracks>())
                addSingleton(mockk<InsertFlatMetadata>())
                addSingleton(mockk<InsertTrack>())
                addSingleton(mockk<MangaRepository>())
                addSingleton(mockk<SetCustomMangaInfo>())
                addSingleton(mockk<UpdateManga>())
            }
            restores.clear()
            SyncManager(RuntimeEnvironment.getApplication()).syncData() shouldBe succeeds
            restoreCount += restores.size
            restores.toList().forEach { restore(it) }
        }

        private suspend fun restore(request: OneTimeWorkRequest) {
            val parameters = mockk<WorkerParameters>(relaxed = true) {
                every { id } returns UUID.randomUUID()
                every { inputData } returns request.workSpec.input
                // As when Android doesn't allow it, which the job accepts
                every { foregroundUpdater } returns mockk {
                    every { setForegroundAsync(any(), any(), any()) } throws IllegalStateException()
                }
            }
            BackupRestoreJob(RuntimeEnvironment.getApplication(), parameters).doWork() shouldBe
                ListenableWorker.Result.success()
        }
    }

    /** Not a real QueryResult.Value, as MockK can't return one: it is a value class with a type parameter. */
    @Suppress("UNCHECKED_CAST")
    private val inserted = Proxy.newProxyInstance(
        QueryResult::class.java.classLoader,
        arrayOf(QueryResult::class.java),
    ) { _, _, _ -> null } as QueryResult<Long>

    /** Thrown by a query, as only its result could be made from a real one. */
    private class Answer(val rows: () -> List<Any>) : Exception()

    /** Has [title] and the lists of the [device], and nothing else. */
    private fun databaseOf(device: Device, stores: Extension_storeQueries): Database {
        val searches = device.searches
        val feeds = device.feeds
        // All its other queries fail with a MockKException, which stands for a question for titles
        val titles = mockk<MangasQueries> { every { getAllMangaSourceAndUrl() } throws Answer { emptyList() } }
        val savedSearches = mockk<Saved_searchQueries>(relaxed = true) {
            every { selectAll() } throws Answer { searches.toList() }
            every { selectAll<Any>(any()) } throws Answer {
                searches.map { BackupSavedSearch(it.name, it.query.orEmpty(), it.filters_json ?: "[]", it.source) }
            }
            every { insert(any(), any(), any(), any()) } answers {
                searches += Saved_search(++device.lastId, firstArg(), secondArg(), thirdArg(), arg(3))
                inserted
            }
        }
        val savedFeeds = mockk<Feed_saved_searchQueries>(relaxed = true) {
            every { selectAllFeedWithSavedSearch() } throws Answer { feeds.toList() }
            every { selectAllFeedWithSavedSearch<Any>(any()) } throws Answer {
                feeds.map {
                    backupFeedMapper(it.source, it.global, it.saved_search, it.name, it.query, it.filters_json)
                }
            }
            every { insert(any(), any(), any()) } answers {
                val search = searches.find { it._id == secondArg<Long?>() }
                feeds += feed(firstArg(), thirdArg(), search)
                inserted
            }
        }
        val savedCategories = mockk<CategoriesQueries>(relaxed = true) {
            every { insert(any(), any(), any(), any()) } answers {
                device.categories += category(++device.lastId, firstArg())
                inserted
            }
        }
        val categoriesOfTitles = mockk<Mangas_categoriesQueries>(relaxed = true) {
            every { deleteMangaCategoryByMangaId(any()) } returns inserted
            every { insert(any(), any()) } answers {
                device.categoriesOfNewTitle += secondArg<Long>()
                inserted
            }
        }
        return mockk(relaxed = true) {
            every { extension_storeQueries } returns stores
            every { categoriesQueries } returns savedCategories
            every { mangas_categoriesQueries } returns categoriesOfTitles
            every { feed_saved_searchQueries } returns savedFeeds
            every { mangasQueries } returns titles
            every { saved_searchQueries } returns savedSearches
        }
    }

    private fun feed(source: Long, global: Boolean, search: Saved_search?) =
        SelectAllFeedWithSavedSearch(source, global, search?._id, search?.name, search?.query, search?.filters_json)

    private fun category(id: Long, name: String) = Category(id, name, order = id, flags = 0L, hidden = false)

    private fun handlerOf(device: Device, database: Database): DatabaseHandler = mockk(relaxed = true) {
        coEvery { awaitOneExecutable<Any>(any(), any()) } coAnswers {
            val insertion = secondArg<suspend Database.() -> Any>()
            try {
                insertion(database)
                device.lastId
            } catch (_: MockKException) {
                // A new title. Its categories are stored next, and the rest of it fails.
                100L
            }
        }
        coEvery { await<Any>(any(), any()) } coAnswers {
            val work = secondArg<suspend Database.() -> Any>()
            try {
                work(database)
            } catch (_: MockKException) {
                // Only marks titles, which this database can't
            }
        }
        coEvery { awaitList<Any>(any(), any()) } coAnswers {
            val question = secondArg<suspend Database.() -> Any>()
            when (val asked = runCatching { question(database) }.exceptionOrNull()) {
                is Answer -> asked.rows()
                is MockKException -> listOf(title)
                else -> emptyList()
            }
        }
    }

    private fun forEachService(check: suspend (SyncManager.SyncService) -> Unit) = runBlocking {
        listOf(SyncManager.SyncService.WEB_DAV, SyncManager.SyncService.SYNCYOMI).forEach { service ->
            file = null
            uploads = 0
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

    private fun Device.addOwnThings() {
        setting("theme").set("phone")
        setting("only_on_phone").set("yes")
        searches += Saved_search(1L, 7L, "New", "query", null)
    }

    @Test
    fun `settings and saved searches reach a device whose library is the same`() = forEachService { service ->
        val phone = Device(service)
        val tablet = Device(service)
        phone.sync()
        tablet.sync()
        tablet.restoreCount shouldBe 0
        tablet.setting("theme").set("tablet")
        phone.addOwnThings()

        phone.sync()
        tablet.sync()

        tablet.restoreCount shouldBe 1
        tablet.setting("only_on_phone").get() shouldBe "yes"
        tablet.setting("theme").get() shouldBe "tablet"
        tablet.searches.map { it.name to it.source } shouldBe listOf("New" to 7L)

        // The file is a new one for the tablet, but has nothing new
        phone.sync()
        tablet.sync()
        tablet.restoreCount shouldBe 1
        tablet.searches.size shouldBe 1
    }

    @Test
    fun `settings and saved searches reach a device at its first sync, if it syncs them`() =
        forEachService { service ->
            val phone = Device(service)
            phone.addOwnThings()
            // The second time, the ETag is among its settings
            repeat(2) { phone.sync() }

            val tablet = Device(service)
            tablet.setting("theme").set("tablet")
            tablet.sync()
            val withoutSettings = Device(service, syncsSettings = false)
            withoutSettings.sync()

            tablet.restoreCount shouldBe 1
            tablet.setting("only_on_phone").get() shouldBe "yes"
            tablet.setting("theme").get() shouldBe "tablet"
            tablet.searches.map { it.name } shouldBe listOf("New")
            tablet.syncPreferences.lastSyncEtag.get() shouldBe "v${version - 1}"
            withoutSettings.restoreCount shouldBe 0
            withoutSettings.setting("only_on_phone").isSet() shouldBe false
            withoutSettings.searches.size shouldBe 0
        }

    @Test
    fun `a first sync with nothing missing starts no restore`() = forEachService { service ->
        val phone = Device(service)
        repeat(2) { phone.sync() }

        val tablet = Device(service)
        tablet.sync()

        tablet.restoreCount shouldBe 0
    }

    @Test
    fun `a setting of a source that is not installed is restored only once`() = forEachService { service ->
        val setting = BackupPreference("quality", StringPreferenceValue("high"))
        val stored = Backup(
            backupManga = emptyList(),
            backupSourcePreferences = listOf(BackupSourcePreferences("source_7", listOf(setting))),
        )
        val tablet = Device(service)

        repeat(2) {
            file = ProtoBuf.encodeToByteArray(Backup.serializer(), stored).toByteString()
            version++
            tablet.sync()
        }

        tablet.restoreCount shouldBe 1
    }

    @Test
    fun `a file that can't be decoded is left alone`() = forEachService { service ->
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val tablet = Device(service)
        tablet.sync()
        val etag = tablet.syncPreferences.lastSyncEtag.get()
        val timestamp = tablet.syncPreferences.lastSyncTimestamp.get()
        val readable = file
        val unreadable = "not a backup".encodeUtf8()
        file = unreadable
        version++
        uploads = 0

        repeat(2) { tablet.sync(succeeds = false) }

        uploads shouldBe 0
        file shouldBe unreadable
        tablet.syncPreferences.lastSyncEtag.get() shouldBe etag
        tablet.syncPreferences.lastSyncTimestamp.get() shouldBe timestamp
        tablet.restoreCount shouldBe 0
        shadowOf(app.getSystemService(NotificationManager::class.java))
            .getNotification(Notifications.ID_SYNC_COMPLETE)
            .extras.getCharSequence(Notification.EXTRA_TEXT).toString() shouldBe
            app.stringResource(KMR.strings.sync_file_unreadable)

        file = readable
        version++
        tablet.sync()
        uploads shouldBe 1
    }

    @Test
    fun `a server without ETags works, but a file that changes meanwhile is not replaced`() = runBlocking<Unit> {
        sendsETags = false
        val phone = Device(SyncManager.SyncService.WEB_DAV)
        val tablet = Device(SyncManager.SyncService.WEB_DAV)
        phone.addOwnThings()
        phone.sync()
        tablet.sync()
        uploads shouldBe 2
        tablet.setting("only_on_phone").get() shouldBe "yes"

        val ofAnotherDevice = ProtoBuf.encodeToByteArray(Backup.serializer(), Backup(emptyList())).toByteString()
        afterDownload = { file = ofAnotherDevice }
        tablet.sync(succeeds = false)

        uploads shouldBe 2
        file shouldBe ofAnotherDevice
    }

    @Test
    fun `a global feed arrives beside the source's own feed with a saved search`() = forEachService { service ->
        val phone = Device(service)
        val tablet = Device(service)
        val search = Saved_search(1L, 7L, "Own", null, null)
        tablet.searches += search
        tablet.feeds += feed(7L, global = false, search)
        phone.feeds += feed(7L, global = true, null)
        phone.sync()

        tablet.sync()
        phone.sync()
        // Everything is here now, so nothing is added again
        tablet.sync()
        phone.sync()

        listOf(phone, tablet).forEach { device ->
            device.feeds.map { Triple(it.source, it.global, it.name) }.toSet() shouldBe
                setOf(Triple(7L, false, "Own"), Triple(7L, true, null))
            device.feeds.size shouldBe 2
            device.restoreCount shouldBe 1
        }
    }

    /** Changes the file as another device would. */
    private fun editFile(change: (Backup) -> Backup) {
        val backup = ProtoBuf.decodeFromByteArray(Backup.serializer(), file!!.toByteArray())
        file = ProtoBuf.encodeToByteArray(Backup.serializer(), change(backup)).toByteString()
        version++
    }

    @Test
    fun `what the user changes during a sync stays when the sync starts a restore`() = forEachService { service ->
        val sourceSettings = RuntimeEnvironment.getApplication().getSharedPreferences("source_7", Context.MODE_PRIVATE)
        sourceSettings.edit().clear().putString("quality", "low").commit()
        val phone = Device(service)
        val tablet = Device(service)
        tablet.installedSources = listOf(mockk<ConfigurableSource> { every { id } returns 7L })
        tablet.searches += Saved_search(1L, 7L, "Removed", null, null)
        tablet.sync()
        phone.addOwnThings()
        phone.sync()
        val ofPhone = listOf("quality", "volume", "added").map { BackupPreference(it, StringPreferenceValue("phone")) }
        editFile { it.copy(backupSourcePreferences = listOf(BackupSourcePreferences("source_7", ofPhone))) }

        afterDownload = {
            sourceSettings.edit().putString("quality", "high").putString("volume", "loud").commit()
            tablet.setting("theme").set("tablet")
            tablet.searches.clear()
        }
        tablet.sync()
        afterDownload = {}

        tablet.restoreCount shouldBe 1
        tablet.searches.map { it.name } shouldBe listOf("New")
        tablet.setting("only_on_phone").get() shouldBe "yes"
        tablet.setting("theme").get() shouldBe "tablet"
        sourceSettings.all shouldBe mapOf("quality" to "high", "volume" to "loud", "added" to "phone")
    }

    private fun backupInFile() = ProtoBuf.decodeFromByteArray(Backup.serializer(), file!!.toByteArray())

    private fun namesInFile() = backupInFile().backupSavedSearches.map { it.name }.toSet()

    private fun search(name: String) = Saved_search(1L, 7L, name, null, null)

    /** Both have "Old", which the tablet got from the phone and removes. The phone has "New" in the file since. */
    private suspend fun removeOnTablet(phone: Device, tablet: Device) {
        phone.searches += search("Old")
        phone.sync()
        tablet.sync()
        tablet.searches.map { it.name } shouldBe listOf("Old")
        tablet.searches.clear()
        phone.searches += search("New")
        phone.sync()
        namesInFile() shouldBe setOf("Old", "New")
    }

    @Test
    fun `what was removed here doesn't come back with something new`() = forEachService { service ->
        val phone = Device(service)
        val tablet = Device(service)
        removeOnTablet(phone, tablet)

        tablet.sync()

        tablet.searches.map { it.name } shouldBe listOf("New")
        namesInFile() shouldBe setOf("New")
    }

    @Test
    fun `what a device stopped syncing is not removed from the file`() = forEachService { service ->
        val phone = Device(service)
        val tablet = Device(service)
        removeOnTablet(phone, tablet)
        tablet.changeSettings { it.copy(savedSearchesFeeds = false) }

        tablet.sync()

        tablet.searches.size shouldBe 0
        namesInFile() shouldBe setOf("Old", "New")
    }

    @Test
    fun `nothing counts as removed at another address`() = forEachService { service ->
        val phone = Device(service)
        val tablet = Device(service)
        removeOnTablet(phone, tablet)
        with(tablet.syncPreferences) {
            listOf(clientHost, webDavUrl).forEach { it.set(it.get() + "/other") }
        }

        tablet.sync()

        tablet.searches.map { it.name }.toSet() shouldBe setOf("Old", "New")
        namesInFile() shouldBe setOf("Old", "New")
    }

    @Test
    fun `what was removed here stays away until the user adds it again`() = forEachService { service ->
        val phone = Device(service)
        val tablet = Device(service)
        removeOnTablet(phone, tablet)

        // The second one finds its own file unchanged
        repeat(2) { tablet.sync() }
        repeat(2) {
            phone.sync()
            namesInFile() shouldBe setOf("Old", "New")
            tablet.sync()
            tablet.searches.map { it.name } shouldBe listOf("New")
        }
        phone.searches.map { it.name } shouldBe listOf("Old", "New")
        phone.sync()
        val third = Device(service)
        third.sync()
        third.searches.map { it.name }.toSet() shouldBe setOf("Old", "New")

        tablet.searches += search("Old")
        tablet.sync()
        phone.searches.clear()
        phone.sync()
        namesInFile() shouldBe emptySet()
        tablet.sync()
        namesInFile() shouldBe setOf("Old", "New")
        tablet.searches.map { it.name }.toSet() shouldBe setOf("Old", "New")
    }

    @Test
    fun `switching a section off neither forgets nor hides what was removed`() = forEachService { service ->
        val phone = Device(service)
        val tablet = Device(service)
        removeOnTablet(phone, tablet)
        tablet.sync()
        phone.sync()

        tablet.changeSettings { it.copy(savedSearchesFeeds = false) }
        tablet.searches.map { it.name } shouldBe listOf("New")
        tablet.searches.clear()
        tablet.sync()
        namesInFile() shouldBe setOf("Old", "New")
        tablet.changeSettings { it.copy(savedSearchesFeeds = true) }

        repeat(2) {
            phone.sync()
            tablet.sync()
            tablet.searches.size shouldBe 0
        }
        phone.searches.map { it.name } shouldBe listOf("Old", "New")
    }

    @Test
    fun `a section that is switched on during a sync doesn't count as emptied`() = forEachService { service ->
        val phone = Device(service)
        val tablet = Device(service)
        phone.searches += search("Same")
        phone.sync()
        tablet.sync()
        tablet.changeSettings { it.copy(savedSearchesFeeds = false) }
        phone.sync()

        afterDownload = { tablet.changeSettings { it.copy(savedSearchesFeeds = true) } }
        tablet.sync()
        afterDownload = {}

        namesInFile() shouldBe setOf("Same")
        phone.sync()
        tablet.sync()
        tablet.searches.map { it.name } shouldBe listOf("Same")
    }

    @Test
    fun `what was removed from one file still arrives from another`() = forEachService { service ->
        val phone = Device(service)
        val tablet = Device(service)
        removeOnTablet(phone, tablet)
        tablet.sync()
        phone.sync()
        with(tablet.syncPreferences) {
            listOf(clientHost, webDavUrl).forEach { it.set(it.get() + "/other") }
        }

        tablet.sync()

        tablet.searches.map { it.name }.toSet() shouldBe setOf("Old", "New")
    }

    @Test
    fun `a feed doesn't bring back a saved search that was removed here`() = forEachService { service ->
        for (duringSync in listOf(false, true)) {
            file = null
            val phone = Device(service)
            val tablet = Device(service)
            phone.searches += search("Old")
            phone.sync()
            tablet.sync()
            phone.feeds += feed(7L, global = true, phone.searches.single())
            phone.feeds += feed(7L, global = true, null)
            phone.sync()

            if (duringSync) afterDownload = tablet.searches::clear else tablet.searches.clear()
            tablet.sync()
            afterDownload = {}
            phone.sync()
            tablet.sync()

            withClue("during the sync: $duringSync") {
                tablet.searches.size shouldBe 0
                tablet.feeds.map { it.name } shouldBe listOf(null)
            }
        }
    }

    @Test
    fun `a category that is deleted during a sync is not created again`() = forEachService { service ->
        val phone = Device(service)
        val tablet = Device(service)
        listOf(phone, tablet).forEach { device ->
            device.changeSettings { it.copy(categories = true) }
            device.categories += listOf(category(1L, "Old"), category(2L, "Kept"))
        }
        tablet.sync()
        phone.categories += category(3L, "New")
        phone.library.updateCategories.set(setOf("1", "2", "3"))
        phone.library.defaultCategory.set(1)
        phone.sync()
        editFile { backup ->
            val inAll = backup.backupCategories.map { it.order }
            val title = BackupManga(source = 7L, url = "/new", title = "New", favorite = true, categories = inAll)
            backup.copy(backupManga = backup.backupManga + title)
        }

        afterDownload = { tablet.categories.removeAll { it.name == "Old" } }
        tablet.sync()
        afterDownload = {}

        tablet.categories.map { it.name } shouldBe listOf("Kept", "New")
        val ids = tablet.categories.map { it.id }
        tablet.categoriesOfNewTitle.toSet() shouldBe ids.toSet()
        tablet.library.updateCategories.get() shouldBe ids.map { it.toString() }.toSet()
        tablet.library.defaultCategory.isSet() shouldBe false

        phone.sync()
        tablet.sync()
        tablet.categories.map { it.name } shouldBe listOf("Kept", "New")
        phone.categories.map { it.name } shouldBe listOf("Old", "Kept", "New")
    }

    @Test
    fun `a sync takes the display per category from the app settings only`() = forEachService { service ->
        for (syncsAppSettings in listOf(true, false)) {
            for (isSetHere in listOf(true, false)) {
                file = null
                val phone = Device(service)
                val tablet = Device(service)
                listOf(phone, tablet).forEach { device ->
                    device.changeSettings { it.copy(categories = true, appSettings = syncsAppSettings) }
                    device.categories += listOf(category(1L, "One"), category(2L, "Two"))
                }
                val display = tablet.library.categorizedDisplaySettings
                (if (isSetHere) display else phone.library.categorizedDisplaySettings).set(true)
                phone.searches += search("New")
                phone.sync()

                tablet.sync()

                withClue("app settings: $syncsAppSettings, set here: $isSetHere") {
                    tablet.restoreCount shouldBe 1
                    tablet.searches.map { it.name } shouldBe listOf("New")
                    display.isSet() shouldBe (isSetHere || syncsAppSettings)
                    display.get() shouldBe (isSetHere || syncsAppSettings)
                }
            }
        }
    }

    /** All its fields besides the address differ with the [list]. */
    private fun store(address: String, list: String) = Extension_store(
        index_url = "https://example.org/$address",
        name = "Name $list",
        badge_label = "Badge $list",
        signing_key = "Key $list",
        contact_website = "https://example.org/$list",
        contact_discord = list,
        is_legacy = list == "retired",
        extension_list_url = "https://example.org/$list/list",
    )

    @Test
    fun `a store that the user adds during a sync is only replaced by a restore by hand`() =
        forEachService { service ->
            val phone = Device(service)
            val tablet = Device(service)
            listOf(phone, tablet).forEach { device -> device.changeSettings { it.copy(extensionStores = true) } }
            val outdated = store("same", "retired")
            val current = store("same", "current")
            val missing = store("missing", "other")
            listOf(outdated, missing).forEach(phone::add)
            phone.sync()

            afterDownload = { tablet.add(current) }
            tablet.sync()
            afterDownload = {}

            tablet.restoreCount shouldBe 1
            tablet.stores.toSet() shouldBe setOf(current, missing)

            tablet.restoreByHand(backupInFile())
            tablet.stores.toSet() shouldBe setOf(outdated, missing)
        }

    @Test
    fun `a store that was removed here stays away until the user adds it again`() = forEachService { service ->
        val phone = Device(service)
        val tablet = Device(service)
        listOf(phone, tablet).forEach { device -> device.changeSettings { it.copy(extensionStores = true) } }
        val old = store("old", "one")
        val kept = store("kept", "two")
        listOf(old, kept).forEach(phone::add)
        phone.sync()
        tablet.sync()
        tablet.stores.toSet() shouldBe setOf(old, kept)
        tablet.remove(old)

        repeat(2) {
            tablet.sync()
            phone.sync()
            backupInFile().backupExtensionStores.size shouldBe 2
        }
        tablet.sync()
        tablet.stores shouldBe listOf(kept)
        backupInFile().backupExtensionStores.map { it.indexUrl } shouldBe listOf(kept.index_url)
        phone.stores.toSet() shouldBe setOf(old, kept)

        tablet.add(old)
        tablet.sync()
        backupInFile().backupExtensionStores.size shouldBe 2
        tablet.stores.toSet() shouldBe setOf(old, kept)
    }

    @Test
    fun `a store of an old file counts as the one that is stored under its new address`() = forEachService { service ->
        val old = BackupExtensionStore(
            indexUrl = "https://example.org/index.min.json",
            name = "Old",
            badgeLabel = null,
            signingKey = "key",
            contactWebsite = "https://example.org",
            contactDiscord = null,
            isLegacy = null,
            extensionListUrl = null,
        )
        val oldFile = ProtoBuf.encodeToByteArray(
            Backup.serializer(),
            Backup(backupManga = emptyList(), backupExtensionStores = listOf(old)),
        ).toByteString()
        val tablet = Device(service)
        tablet.changeSettings { it.copy(extensionStores = true) }
        suspend fun syncWithOldFile() {
            file = oldFile
            version++
            tablet.sync()
        }

        syncWithOldFile()
        tablet.stores.map { it.index_url to it.is_legacy } shouldBe listOf("https://example.org/repo.json" to true)
        syncWithOldFile()
        tablet.restoreCount shouldBe 1
        backupInFile().backupExtensionStores.map { it.indexUrl } shouldBe listOf("https://example.org/repo.json")

        tablet.remove(tablet.stores.single())
        repeat(2) { syncWithOldFile() }
        tablet.stores.size shouldBe 0
        tablet.restoreCount shouldBe 1
    }

    @Test
    fun `what the server refused doesn't count as removed later`() = forEachService { service ->
        val phone = Device(service)
        val tablet = Device(service)
        phone.searches += search("Same")
        phone.sync()
        tablet.searches += search("Same")
        refusesUploads = true
        tablet.sync(succeeds = false)
        refusesUploads = false
        tablet.searches.clear()

        tablet.sync()

        tablet.searches.map { it.name } shouldBe listOf("Same")
        namesInFile() shouldBe setOf("Same")
    }
}
