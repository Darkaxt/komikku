package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.net.Uri
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.domain.sync.models.SyncSettings
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreJob
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.sync.service.GoogleDriveService
import eu.kanade.tachiyomi.data.sync.service.GoogleDriveSyncService
import eu.kanade.tachiyomi.data.sync.service.SyncData
import eu.kanade.tachiyomi.data.sync.service.SyncYomiSyncService
import eu.kanade.tachiyomi.data.sync.service.WebDavSyncService
import eu.kanade.tachiyomi.data.track.auto.AutoTrackRemovals
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import logcat.logcat
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.DatabaseHandler
import tachiyomi.data.manga.MangaMapper.mapManga
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.kmk.KMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.util.Date
import java.util.UUID
import kotlin.system.measureTimeMillis

// KMK -->
/** The restore of what a sync brought couldn't start, as another one was under way. */
internal class RestoreDeclinedException : Exception()
// KMK <--

/**
 * A manager to handle synchronization tasks in the app, such as updating
 * sync preferences and performing synchronization with a remote server.
 *
 * @property context The application context.
 */
class SyncManager(
    private val context: Context,
    private val handler: DatabaseHandler = Injekt.get(),
    private val syncPreferences: SyncPreferences = Injekt.get(),
    private var json: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    },
    private val getCategories: GetCategories = Injekt.get(),
    // KMK -->
    private val autoTrackRemovals: AutoTrackRemovals = Injekt.get(),
    // KMK <--
) {
    private val backupCreator: BackupCreator = BackupCreator(context, false)
    private val notifier: SyncNotifier = SyncNotifier(context)
    private val mangaRestorer: MangaRestorer = MangaRestorer()

    enum class SyncService(val value: Int) {
        NONE(0),
        SYNCYOMI(1),
        GOOGLE_DRIVE(2),
        // KMK -->
        WEB_DAV(3),
        // KMK <--
        ;

        companion object {
            fun fromInt(value: Int) = entries.firstOrNull { it.value == value } ?: NONE
        }
    }

    /**
     * Syncs data with a sync service.
     *
     * This function retrieves local data (favorites, manga, extensions, and categories)
     * from the database using the BackupManager, then synchronizes the data with a sync service.
     *
     * @return whether what is on this device was synced
     */
    suspend fun syncData(): /* KMK --> */ Boolean /* KMK <-- */ {
        // Reset isSyncing in case it was left over or failed syncing during restore.
        handler.await(inTransaction = true) {
            mangasQueries.resetIsSyncing()
            chaptersQueries.resetIsSyncing()
        }

        val syncOptions = syncPreferences.getSyncSettings()
        val databaseManga = getAllMangaThatNeedsSync()

        // KMK -->
        val backupOptions = syncBackupOptions(syncOptions)
        // KMK <--

        logcat(LogPriority.DEBUG) { "Begin create backup" }
        val backupManga = backupCreator.backupMangas(databaseManga, backupOptions)
        val backup = Backup(
            backupManga = backupManga,
            backupCategories = backupCreator.backupCategories(backupOptions),
            backupSources = backupCreator.backupSources(backupManga),
            backupPreferences = backupCreator.backupAppPreferences(backupOptions),
            backupSourcePreferences = backupCreator.backupSourcePreferences(backupOptions),
            backupExtensionStores = backupCreator.backupExtensionStores(backupOptions),

            // SY -->
            backupSavedSearches = backupCreator.backupSavedSearches(backupOptions),
            // SY <--

            // KMK -->
            backupFeeds = backupCreator.backupFeeds(backupOptions),
            // KMK <--
        )
        logcat(LogPriority.DEBUG) { "End create backup" }

        // Create the SyncData object
        val syncData = SyncData(
            deviceId = syncPreferences.uniqueDeviceID(),
            backup = backup,
            // KMK -->
            settings = syncOptions,
            // KMK <--
        )

        // Handle sync based on the selected service
        val syncService = when (val syncService = SyncService.fromInt(syncPreferences.syncService.get())) {
            SyncService.SYNCYOMI -> {
                SyncYomiSyncService(
                    context,
                    json,
                    syncPreferences,
                    notifier,
                )
            }

            SyncService.GOOGLE_DRIVE -> {
                // KMK -->
                if (!GoogleDriveService.isAvailable(context)) {
                    throw IllegalStateException(context.stringResource(KMR.strings.google_drive_unavailable))
                }
                // KMK <--
                GoogleDriveSyncService(context, json, syncPreferences)
            }

            // KMK -->
            SyncService.WEB_DAV -> {
                WebDavSyncService(context, json, syncPreferences, notifier)
            }
            // KMK <--

            else -> {
                logcat(LogPriority.ERROR) { "Invalid sync service type: $syncService" }
                null
            }
        }

        // KMK -->
        val sentLibrary = SentLibrary(backup)
        // KMK <--
        val remoteBackup = syncService?.doSync(syncData)

        if (remoteBackup == null) {
            logcat(LogPriority.DEBUG) { "Skip restore due to network issues" }
            // should we call showSyncError?
            return false
        }

        // KMK -->
        // Links that were removed on another device are merged with the ones here, which needs no restore
        if (syncOptions.appSettings) {
            AutoTrackRemovals.choicesIn(remoteBackup.backupPreferences)?.let(autoTrackRemovals::mergeIn)
        }
        // KMK <--

        if (remoteBackup === syncData.backup) {
            // nothing changed
            logcat(LogPriority.DEBUG) { "Skip restore due to remote was overwrite from local" }
            syncPreferences.lastSyncTimestamp.set(Date().time)
            notifier.showSyncSuccess("Sync completed successfully")
            return true
        }

        // KMK -->
        val isGoogleDrive = syncService is GoogleDriveSyncService
        // A device that has a library only sends it at its first sync, and gets the other things. With Google Drive
        // it also gets the library: the file now counts as written by this device, so this device has to have it all.
        val onlySendsLibrary = !isGoogleDrive &&
            syncPreferences.lastSyncTimestamp.get() == 0L && databaseManga.isNotEmpty()
        val filteredFavorites = if (onlySendsLibrary) {
            emptyList()
        } else {
            val localMangaMap = getAllMangaFromDB().associateBy { Pair(it.source, it.url) }
            val (favorites, nonFavorites) = filterFavoritesAndNonFavorites(remoteBackup, sentLibrary, localMangaMap)
            // Removals from the library are library entries too, which this device may not sync
            if (syncOptions.libraryEntries) {
                updateNonFavorites(nonFavorites, localMangaMap)
            }
            favorites
        }

        val etagKey = syncPreferences.lastSyncEtag.key()
        // KMK <--
        val newSyncData = backup.copy(
            // KMK -->
            backupManga = filteredFavorites.onEach { it.dropPartsNotSynced(syncOptions) },
            // KMK <--
            backupCategories = remoteBackup.backupCategories,
            backupSources = remoteBackup.backupSources,
            // KMK -->
            // The remote device may sync private settings even when this one doesn't
            backupPreferences = remoteBackup.backupPreferences.withoutPrivate(syncOptions)
                // The removed links were stored above, and the ETag of another device means nothing here
                .filterNot { it.key == TrackPreferences.AUTO_LINK_REMOVED_KEY || it.key == etagKey },
            backupSourcePreferences = remoteBackup.backupSourcePreferences.map {
                it.copy(prefs = it.prefs.withoutPrivate(syncOptions))
            },
            // KMK <--
            backupExtensionStores = remoteBackup.backupExtensionStores,

            // SY -->
            backupSavedSearches = remoteBackup.backupSavedSearches,
            // SY <--

            // KMK -->
            backupFeeds = remoteBackup.backupFeeds,
            // KMK <--
        )
            // KMK -->
            .withoutItemsOf(backup)
        // KMK <--

        // KMK -->
        // The other things are also restored when the library is the same. Settings that can't be restored here
        // would be missing again at each sync, so the same ones are not restored twice in a row.
        val missingItems = newSyncData.itemsMissingIn(backup, syncOptions)
        val restoreId = missingItems.hashCode().toString()
        val lastRestore = syncPreferences.lastRestore
        if (missingItems.isEmpty()) lastRestore.delete()
        val isRestored = missingItems.isEmpty() || lastRestore.get() == restoreId

        // Says nothing about the file in Google Drive when another service is used
        val hasChapters = isGoogleDrive && syncOptions.libraryEntries && syncOptions.chapters
        if (isGoogleDrive && filteredFavorites.isEmpty()) {
            syncPreferences.googleDriveHasChapters.set(hasChapters)
        }
        // KMK <--

        // It's local sync no need to restore data. (just update remote data)
        if (filteredFavorites.isEmpty() && /* KMK --> */ isRestored /* KMK <-- */) {
            // update the sync timestamp
            syncPreferences.lastSyncTimestamp.set(Date().time)
            // KMK -->
            notifier.showSyncSuccess(
                if (onlySendsLibrary) "Updated remote data successfully" else "Sync completed successfully",
            )
            // KMK <--
            return true
        }

        val backupUri = writeSyncDataToCache(context, newSyncData)
        logcat(LogPriority.DEBUG) { "Got Backup Uri: $backupUri" }
        if (backupUri != null) {
            // KMK -->
            val knownItemsKey = syncService?.knownItems?.key().orEmpty()
            val pendingRestore = "${Date().time}:$hasChapters:$restoreId:$knownItemsKey"
            syncPreferences.pendingRestore.set(pendingRestore)
            val id = UUID.randomUUID()
            // KMK <--
            BackupRestoreJob.start(
                context,
                backupUri,
                sync = true,
                // KMK -->
                pendingRestore = pendingRestore,
                id = id,
                // KMK <--
                options = RestoreOptions(
                    // KMK -->
                    libraryEntries = syncOptions.libraryEntries,
                    categories = syncOptions.categories,
                    appSettings = syncOptions.appSettings,
                    extensionStores = syncOptions.extensionStores,
                    sourceSettings = syncOptions.sourceSettings,
                    savedSearchesFeeds = syncOptions.savedSearchesFeeds,
                    // KMK <--
                ),
            )
                // KMK -->
                // Until it is stored, the next sync wouldn't wait for it
                .result.get()
            if (context.workManager.getWorkInfoById(id).get() == null) {
                // A restore by the user came first, so what this sync brought is still missing here. The next one has
                // to get it again, instead of taking the server's data for known and replacing it.
                syncPreferences.lastSyncEtag.delete()
                throw RestoreDeclinedException()
            }
            // KMK <--

            // update the sync timestamp
            syncPreferences.lastSyncTimestamp.set(Date().time)
            return true
        } else {
            // KMK -->
            throw IllegalStateException("Failed to write sync data to file")
            // KMK <--
        }
    }

    // KMK -->
    private fun List<BackupPreference>.withoutPrivate(syncOptions: SyncSettings): List<BackupPreference> =
        filterRemotePreferencesForSync(this, syncOptions)

    /**
     * Drops the parts of a remote entry that this device doesn't sync, so restoring it
     * doesn't overwrite them with the remote device's copy.
     */
    private fun BackupManga.dropPartsNotSynced(syncOptions: SyncSettings) {
        if (!syncOptions.chapters) chapters = emptyList()
        if (!syncOptions.tracking) tracking = emptyList()
        if (!syncOptions.history) history = emptyList()
        if (!syncOptions.customInfo) {
            customTitle = null
            customArtist = null
            customAuthor = null
            customDescription = null
            customGenre = null
            customStatus = 0
            customThumbnailUrl = null
        }
    }
    // KMK <--

    private fun writeSyncDataToCache(context: Context, backup: Backup): Uri? {
        val cacheFile = File(context.cacheDir, "tachiyomi_sync_data.proto.gz")
        return try {
            cacheFile.outputStream().use { output ->
                output.write(ProtoBuf.encodeToByteArray(Backup.serializer(), backup))
                Uri.fromFile(cacheFile)
            }
        } catch (e: IOException) {
            logcat(LogPriority.ERROR, throwable = e) { "Failed to write sync data to cache" }
            null
        }
    }

    /**
     * Retrieves all manga from the local database.
     *
     * @return a list of all manga stored in the database
     */
    private suspend fun getAllMangaFromDB(): List<Manga> {
        return handler.awaitList { mangasQueries.getAllManga(::mapManga) }
    }

    private suspend fun getAllMangaThatNeedsSync(): List<Manga> {
        return handler.awaitList { mangasQueries.getMangasWithFavoriteTimestamp(::mapManga) }
    }

    private suspend fun isMangaDifferent(
        localManga: Manga,
        remoteManga: BackupManga,
        // KMK -->
        remoteCategoryNames: Map<Long, String>,
        // KMK <--
    ): Boolean {
        val localChapters = handler.await {
            chaptersQueries.getChaptersByMangaId(
                localManga.id,
                0,
                // KMK -->
                Manga.CHAPTER_SHOW_NOT_BOOKMARKED,
                Manga.CHAPTER_SHOW_BOOKMARKED,
                // KMK <--
            ).executeAsList()
        }
        // KMK -->
        val localState = EntryState(
            version = localManga.version,
            favorite = localManga.favorite,
            categories = getCategories.await(localManga.id).map { it.name }.toSet(),
            chapterVersions = localChapters.associate { it.url to it.version },
        )
        return localState != remoteManga.state(remoteCategoryNames)
        // KMK <--
    }

    /**
     * Filters the favorite and non-favorite manga from the backup and checks
     * if the favorite manga is different from the local database.
     * @param backup the Backup object containing the backup data.
     * @param sentLibrary what this device sent; entries that are still the same have nothing new for it.
     * @param localMangaMap the entries in the database by source and url.
     * @return a Pair of lists, where the first list contains different favorite manga
     * and the second list contains non-favorite manga.
     */
    private suspend fun filterFavoritesAndNonFavorites(
        backup: Backup,
        // KMK -->
        sentLibrary: SentLibrary,
        localMangaMap: Map<Pair<Long, String>, Manga>,
        // KMK <--
    ): Pair<List<BackupManga>, List<BackupManga>> {
        val favorites = mutableListOf<BackupManga>()
        val nonFavorites = mutableListOf<BackupManga>()
        val logTag = "filterFavoritesAndNonFavorites"
        // KMK -->
        val remoteCategoryNames = backup.backupCategories.namesByOrder()
        // KMK <--

        val elapsedTimeMillis = measureTimeMillis {
            logcat(LogPriority.DEBUG, logTag) { "Starting to filter favorites and non-favorites from backup data." }

            backup.backupManga.forEach { remoteManga ->
                val compositeKey = Pair(remoteManga.source, remoteManga.url)
                val localManga = localMangaMap[compositeKey]
                when {
                    // KMK -->
                    // Any difference was made here while the sync ran, and goes out with the next one
                    sentLibrary.hasSame(remoteManga, remoteCategoryNames) -> Unit
                    // KMK <--
                    // Checks if the manga is in favorites and needs updating or adding
                    remoteManga.favorite -> {
                        if (localManga == null || isMangaDifferent(localManga, remoteManga, remoteCategoryNames)) {
                            logcat(LogPriority.DEBUG, logTag) { "Adding to favorites: ${remoteManga.title}" }
                            favorites.add(remoteManga)
                        } else {
                            logcat(LogPriority.DEBUG, logTag) { "Already up-to-date favorite: ${remoteManga.title}" }
                        }
                    }
                    // Handle non-favorites
                    !remoteManga.favorite -> {
                        logcat(LogPriority.DEBUG, logTag) { "Adding to non-favorites: ${remoteManga.title}" }
                        nonFavorites.add(remoteManga)
                    }
                }
            }
        }

        val minutes = elapsedTimeMillis / 60000
        val seconds = (elapsedTimeMillis % 60000) / 1000
        logcat(LogPriority.DEBUG, logTag) {
            "Filtering completed in ${minutes}m ${seconds}s. Favorites found: ${favorites.size}, " +
                "Non-favorites found: ${nonFavorites.size}"
        }

        return Pair(favorites, nonFavorites)
    }

    /**
     * Updates the non-favorite manga in the local database with their favorite status from the backup.
     * @param nonFavorites the list of non-favorite BackupManga objects from the backup.
     * @param localMangaMap the entries in the database by source and url.
     */
    private suspend fun updateNonFavorites(
        nonFavorites: List<BackupManga>,
        // KMK -->
        localMangaMap: Map<Pair<Long, String>, Manga>,
        // KMK <--
    ) {
        nonFavorites.forEach { nonFavorite ->
            val key = Pair(nonFavorite.source, nonFavorite.url)
            // KMK -->
            // The whole entry is written, so it is read again in case it changed meanwhile
            val localManga = localMangaMap[key]
                ?.takeIf { it.favorite != nonFavorite.favorite }
                ?.let { manga -> handler.awaitOneOrNull { mangasQueries.getMangaById(manga.id, ::mapManga) } }
            if (localManga != null && localManga.favorite != nonFavorite.favorite) {
                // KMK <--
                val updatedManga = localManga.copy(favorite = nonFavorite.favorite)
                mangaRestorer.updateManga(updatedManga)
                // KMK -->
                // Keep the synced time of the library change rather than the one the trigger stamps
                nonFavorite.favoriteModifiedAt?.let {
                    handler.await { mangasQueries.setFavoriteModifiedAt(it, localManga.id) }
                }
                // Later changes to the entry count again
                handler.await { mangasQueries.resetIsSyncingById(localManga.id) }
                // KMK <--
            }
        }
    }
}

// KMK -->
internal fun syncBackupOptions(syncOptions: SyncSettings): BackupOptions = BackupOptions(
    libraryEntries = syncOptions.libraryEntries,
    categories = syncOptions.categories,
    chapters = syncOptions.chapters,
    tracking = syncOptions.tracking,
    history = syncOptions.history,
    extensionStores = syncOptions.extensionStores,
    appSettings = syncOptions.appSettings,
    sourceSettings = syncOptions.sourceSettings,
    privateSettings = syncOptions.privateSettings,
    // SY -->
    customInfo = syncOptions.customInfo,
    readEntries = syncOptions.readEntries,
    savedSearchesFeeds = syncOptions.savedSearchesFeeds,
    // SY <--
)

internal fun filterRemotePreferencesForSync(
    preferences: List<BackupPreference>,
    syncOptions: SyncSettings,
): List<BackupPreference> =
    if (syncOptions.privateSettings) preferences else preferences.filterNot { Preference.isPrivate(it.key) }
// KMK <--
