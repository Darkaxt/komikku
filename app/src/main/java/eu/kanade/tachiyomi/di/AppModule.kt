package eu.kanade.tachiyomi.di

import android.app.Application
import androidx.core.content.ContextCompat
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.cash.sqldelight.db.SqlDriver
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConfiguration
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConnectionFactory
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteDatabaseType
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteDriver
import com.eygraber.sqldelight.androidx.driver.DefaultAndroidxSqliteConnectionFactory
import com.eygraber.sqldelight.androidx.driver.FileProvider
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.presentation.comments.canHaveComments
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.BackupRestoreStatus
import eu.kanade.tachiyomi.data.LibraryUpdateStatus
import eu.kanade.tachiyomi.data.SyncStatus
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.cache.PagePreviewCache
import eu.kanade.tachiyomi.data.comments.CommentsClient
import eu.kanade.tachiyomi.data.comments.CommentsDiskCache
import eu.kanade.tachiyomi.data.comments.CommentsPickedStore
import eu.kanade.tachiyomi.data.comments.CommentsRepository
import eu.kanade.tachiyomi.data.comments.CommentsRepositoryImpl
import eu.kanade.tachiyomi.data.comments.CommentsSourceParser
import eu.kanade.tachiyomi.data.connections.ConnectionsManager
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.scores.RatedCoverFreshness
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoresClient
import eu.kanade.tachiyomi.data.scores.ScoresDiskCache
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.scores.ScoresRepository
import eu.kanade.tachiyomi.data.sync.service.GoogleDriveService
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.auto.AutoTrackRemovals
import eu.kanade.tachiyomi.data.track.auto.AutoTracker
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.network.JavaScriptEngine
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.AndroidSourceManager
import eu.kanade.tachiyomi.util.system.isDebugBuildType
import eu.kanade.tachiyomi.util.system.isOnline
import eu.kanade.tachiyomi.util.system.networkStateFlow
import exh.eh.EHentaiUpdateHelper
import exh.source.MERGED_SOURCE_ID
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import mihon.core.archive.CbzCrypto
import net.zetetic.database.sqlcipher.driver.SQLCipherDriver
import nl.adaptivity.xmlutil.XmlDeclMode
import nl.adaptivity.xmlutil.core.XmlVersion
import nl.adaptivity.xmlutil.serialization.XML
import tachiyomi.core.common.storage.AndroidStorageFolderProvider
import tachiyomi.core.common.storage.UniFileTempFileManager
import tachiyomi.data.AndroidDatabaseHandler
import tachiyomi.data.Chapters
import tachiyomi.data.Database
import tachiyomi.data.DatabaseHandler
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.History
import tachiyomi.data.Mangas
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import tachiyomi.domain.manga.interactor.GetCustomMangaInfo
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.GetMergedMangaById
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.track.repository.TrackRepository
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.io.LocalSourceFileSystem
import uy.kohesive.injekt.api.InjektModule
import uy.kohesive.injekt.api.InjektRegistrar
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.addSingletonFactory
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.lang.ref.WeakReference

private val lock = Any()

class AppModule(val app: Application) : InjektModule {
    // SY -->
    private val securityPreferences: SecurityPreferences by injectLazy()
    // SY <--

    private var sqlDriverRef: WeakReference<SqlDriver>? = null

    override fun InjektRegistrar.registerInjectables() {
        addSingleton(app)

        addSingletonFactory<SqlDriver> {
            // SY -->
            val encryptDatabase = securityPreferences.encryptDatabase.get()
            if (encryptDatabase) {
                System.loadLibrary("sqlcipher")
            }
            // SY <--

            synchronized(lock) {
                sqlDriverRef?.get()?.let { return@synchronized it }

                AndroidxSqliteDriver(
                    // KMK -->
                    connectionFactory = if (encryptDatabase) {
                        // SQLCipher uses a single connection, so threads wait on it instead of hitting SQLITE_BUSY
                        DefaultAndroidxSqliteConnectionFactory(
                            SQLCipherDriver(CbzCrypto.getDecryptedPasswordSql(), null, null),
                        )
                    } else {
                        object : AndroidxSqliteConnectionFactory {
                            override val driver: SQLiteDriver = BundledSQLiteDriver()

                            override fun createConnection(name: String): SQLiteConnection {
                                return driver.open(name).apply {
                                    execSQL("PRAGMA busy_timeout = 3000")
                                }
                            }
                        }
                    },
                    databaseType = AndroidxSqliteDatabaseType.FileProvider(
                        app,
                        if (encryptDatabase) CbzCrypto.DATABASE_NAME else "tachiyomi.db",
                    ),
                    // KMK <--
                    schema = Database.Schema,
                    configuration = AndroidxSqliteConfiguration(
                        isForeignKeyConstraintsEnabled = true,
                        // KMK -->
                        // Prevent crash when using Database Inspector
                        cacheSize = if (isDebugBuildType) 0 else 25,
                        // KMK <--
                    ),
                )
                    .also { sqlDriverRef = WeakReference(it) }
            }
        }
        addSingletonFactory {
            Database(
                driver = get(),
                historyAdapter = History.Adapter(
                    last_readAdapter = DateColumnAdapter,
                ),
                mangasAdapter = Mangas.Adapter(
                    genreAdapter = StringListColumnAdapter,
                    update_strategyAdapter = UpdateStrategyColumnAdapter,
                    memoAdapter = MemoColumnAdapter,
                ),
                chaptersAdapter = Chapters.Adapter(
                    memoAdapter = MemoColumnAdapter,
                ),
            )
        }
        addSingletonFactory<DatabaseHandler> { AndroidDatabaseHandler(get(), get()) }

        addSingletonFactory {
            Json {
                ignoreUnknownKeys = true
                explicitNulls = false
            }
        }
        addSingletonFactory {
            XML {
                defaultPolicy {
                    ignoreUnknownChildren()
                }
                autoPolymorphic = true
                xmlDeclMode = XmlDeclMode.Charset
                indent = 2
                xmlVersion = XmlVersion.XML10
            }
        }
        addSingletonFactory<ProtoBuf> {
            ProtoBuf
        }

        addSingletonFactory { UniFileTempFileManager(app) }

        addSingletonFactory { ChapterCache(app, get(), get()) }
        addSingletonFactory { CoverCache(app) }

        addSingletonFactory { NetworkHelper(app, get()) }
        addSingletonFactory { JavaScriptEngine(app) }

        addSingletonFactory<SourceManager> { AndroidSourceManager(app, get(), get()) }
        addSingletonFactory { ExtensionManager(app) }

        addSingletonFactory { DownloadProvider(app) }
        addSingletonFactory { DownloadManager(app) }
        addSingletonFactory { DownloadCache(app) }

        addSingletonFactory { TrackerManager() }
        addSingletonFactory { DelayedTrackingStore(app) }

        addSingletonFactory { ImageSaver(app) }

        addSingletonFactory { AndroidStorageFolderProvider(app) }
        addSingletonFactory { LocalSourceFileSystem(get()) }
        addSingletonFactory { LocalCoverManager(app, get()) }
        addSingletonFactory { StorageManager(app, get()) }

        // SY -->
        addSingletonFactory { EHentaiUpdateHelper(app) }

        addSingletonFactory { PagePreviewCache(app) }
        // SY <--

        // KMK -->
        addSingletonFactory { BackupRestoreStatus() }
        addSingletonFactory { SyncStatus() }
        addSingletonFactory { LibraryUpdateStatus() }
        addSingletonFactory { ScoreOverridesStore(get()) }
        addSingletonFactory {
            ScoresClient(preferences = get())
        }
        addSingletonFactory {
            ScoresDiskCache(java.io.File(app.cacheDir, "scores_cache.json"))
        }
        addSingletonFactory {
            ScoreQueryResolver(
                overrides = get(),
                getTracksInteractor = get(),
                getFlatMetadataById = get(),
            )
        }
        addSingletonFactory {
            ScoresRepository(
                preferences = get(),
                client = get(),
                diskCache = get(),
                queryResolver = get(),
                overrides = get(),
                networkOnline = app.networkStateFlow().map { it.isOnline },
                onInactive = { RatedCoverFreshness.shared.forgetCovers(app) },
            )
        }
        addSingletonFactory {
            CommentsClient(scoresPreferences = get())
        }
        addSingletonFactory {
            CommentsDiskCache(java.io.File(app.cacheDir, "comments_cache.json"))
        }
        addSingletonFactory {
            CommentsPickedStore(get())
        }
        addSingletonFactory<CommentsRepository> {
            val sourceManager: SourceManager = get()
            CommentsRepositoryImpl(
                scoresPreferences = get(),
                preferences = get(),
                client = get(),
                diskCache = get(),
                queryResolver = get(),
                overrides = get(),
                pickedStore = get(),
                scoresClient = get(),
                sourceBaseUrl = { id -> CommentsSourceParser.sourceBaseUrl(sourceManager, id) },
                networkOnline = app.networkStateFlow().map { it.isOnline },
            )
        }
        addSingletonFactory {
            AutoTrackRemovals(preferences = get(), getManga = get<GetManga>()::await)
        }
        addSingletonFactory {
            val getMergedManga: GetMergedMangaById = get()
            AutoTracker(
                preferences = get(),
                removals = get(),
                loggedInTrackers = get<TrackerManager>()::loggedInTrackers,
                addTracks = get(),
                getManga = get<GetManga>()::await,
                // Not GetTracks: there a failed look into the database reads as no links
                getTracks = get<TrackRepository>()::getTracksByMangaId,
                isGallery = { manga ->
                    val parts = if (manga.source == MERGED_SOURCE_ID) getMergedManga.await(manga.id) else emptyList()
                    !canHaveComments(manga, parts)
                },
                queryResolver = get(),
                scores = get(),
                client = get(),
                isOnline = app::isOnline,
            )
        }
        // KMK <--

        // AM (CONNECTIONS) -->
        addSingletonFactory { ConnectionsManager() }
        // <-- AM (CONNECTIONS)

        // Asynchronously init expensive components for a faster cold start
        ContextCompat.getMainExecutor(app).execute {
            get<NetworkHelper>()

            get<SourceManager>()

            get<Database>()

            get<DownloadManager>()

            // SY -->
            get<GetCustomMangaInfo>()
            // SY <--
        }

        addSingletonFactory { GoogleDriveService(app) }
    }
}
