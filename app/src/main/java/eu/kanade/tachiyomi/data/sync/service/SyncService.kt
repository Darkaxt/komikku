package eu.kanade.tachiyomi.data.sync.service

import android.content.Context
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.domain.sync.models.SyncSettings
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.backup.restore.restorers.storedIndexUrl
import eu.kanade.tachiyomi.data.sync.deletedItems
import eu.kanade.tachiyomi.data.sync.itemsToKnow
import eu.kanade.tachiyomi.data.sync.removedItems
import eu.kanade.tachiyomi.data.sync.withoutRemovedItems
import eu.kanade.tachiyomi.data.track.auto.AutoTrackRemovals
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import logcat.logcat
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.i18n.kmk.KMR

@Serializable
data class SyncData(
    val deviceId: String = "",
    val backup: Backup? = null,
    // KMK -->
    /** What [backup] was made with, as the user may switch something on or off while the sync runs */
    @Transient
    val settings: SyncSettings? = null,
    // KMK <--
)

abstract class SyncService(
    val context: Context,
    val json: Json,
    val syncPreferences: SyncPreferences,
) {
    abstract suspend fun doSync(syncData: SyncData): Backup?

    // KMK -->
    /** What this device has had from or sent to the file it syncs with, see [removedItems] */
    internal abstract val knownItems: Preference<Set<String>>

    private val deletedItems get() = syncPreferences.deletedItems(knownItems.key())

    protected fun SyncData.settingsOrCurrent(): SyncSettings = settings ?: syncPreferences.getSyncSettings()

    /** Without what this device had and has no longer, as the merge would bring it back. */
    protected fun SyncData.withoutItemsRemovedFrom(local: SyncData): SyncData {
        val known = knownItems.get() + deletedItems.get()
        val removed = local.backup?.removedItems(known, local.settingsOrCurrent()).orEmpty()
        return copy(backup = backup?.withoutRemovedItems(removed))
    }

    /** For after the upload, as only then the file has them. */
    protected fun rememberItems(local: SyncData) {
        val backup = local.backup ?: return
        val settings = local.settingsOrCurrent()
        val known = knownItems.get()
        // First, as what is no longer known can't be noticed as deleted
        deletedItems.set(backup.deletedItems(known, deletedItems.get(), settings))
        knownItems.set(backup.itemsToKnow(known, settings))
    }

    /** Fails with a message for the user, as a file that can't be read must not be taken for a missing one. */
    protected fun ProtoBuf.decodeSyncFile(bytes: ByteArray): Backup = try {
        decodeFromByteArray(Backup.serializer(), bytes)
    } catch (e: Exception) {
        throw IllegalStateException(context.stringResource(KMR.strings.sync_file_unreadable), e)
    }
    // KMK <--

    /**
     * Merges the local and remote sync data.
     *
     * @param localSyncData The SData containing the local sync data.
     * @param remoteSyncData The SData containing the remote sync data.
     * @param keepLocalChapters whether a chapter that only the remote data has was removed on this device.
     * @return The merged sync data.
     */
    protected fun mergeSyncData(
        localSyncData: SyncData,
        remoteSyncData: SyncData,
        // KMK -->
        keepLocalChapters: Boolean = false,
        // KMK <--
    ): SyncData {
        // KMK -->
        val local = localSyncData.backup ?: Backup(backupManga = emptyList())
        val remote = remoteSyncData.backup ?: Backup(backupManga = emptyList())

        val mergedCategoriesList = mergeCategoriesLists(local.backupCategories, remote.backupCategories)
            .withDistinctNumbers(local.backupCategories)

        val mergedBackup = Backup(
            backupManga = mergeMangaLists(
                local.backupManga,
                remote.backupManga,
                local.backupCategories,
                remote.backupCategories,
                mergedCategoriesList,
                keepLocalChapters = keepLocalChapters,
            ),
            backupCategories = mergedCategoriesList,
            backupSources = (local.backupSources + remote.backupSources).distinctBy { it.sourceId },
            // Nothing tells which device changed a setting last, so each one keeps its own.
            // Only the removed links have times.
            backupPreferences = (
                AutoTrackRemovals.mergeBackups(local.backupPreferences, remote.backupPreferences) +
                    local.backupPreferences +
                    remote.backupPreferences.withCategoryIds(remote.backupCategories, mergedCategoriesList)
                ).distinctBy { it.key },
            backupSourcePreferences = mergeSourcePreferencesLists(
                local.backupSourcePreferences,
                remote.backupSourcePreferences,
            ),
            backupExtensionStores = (local.backupExtensionStores + remote.backupExtensionStores)
                .distinctBy { it.storedIndexUrl },
            backupSavedSearches = (local.backupSavedSearches + remote.backupSavedSearches)
                .distinctBy { it.name to it.source },
            backupFeeds = (local.backupFeeds + remote.backupFeeds).distinct(),
        )
        // KMK <--

        // Create the merged SData object
        return SyncData(
            deviceId = syncPreferences.uniqueDeviceID(),
            backup = mergedBackup,
        )
    }

    // KMK -->
    /**
     * Devices number their categories on their own. Entries refer to a category by its order and settings by its id,
     * so two categories with the same number would be mixed up. Local ids are kept, as local settings use them.
     */
    private fun List<BackupCategory>.withDistinctNumbers(localCategories: List<BackupCategory>): List<BackupCategory> {
        val localIds = localCategories.associate { it.name to it.id }
        val usedIds = localIds.values.toMutableSet()
        val sorted = sortedBy { it.order }
        val sameOrders = sorted.distinctBy { it.order }.size < size
        var nextId = maxOf(maxOfOrNull { it.id } ?: 0, usedIds.maxOrNull() ?: 0) + 1
        return sorted.mapIndexed { index, category ->
            BackupCategory(
                name = category.name,
                order = if (sameOrders) index.toLong() else category.order,
                id = localIds[category.name] ?: category.id.takeIf(usedIds::add) ?: nextId++,
                flags = category.flags,
                hidden = category.hidden,
            )
        }
    }

    private fun List<BackupPreference>.withCategoryIds(
        from: List<BackupCategory>,
        to: List<BackupCategory>,
    ): List<BackupPreference> {
        val newIdsByName = to.associate { it.name to it.id }
        val newIds = from.mapNotNull { category -> newIdsByName[category.name]?.let { category.id to it } }.toMap()
        val categoryKeys = LibraryPreferences.categoryPreferenceKeys + DownloadPreferences.categoryPreferenceKeys
        return map { preference ->
            if (preference.key !in categoryKeys) return@map preference
            when (val value = preference.value) {
                is IntPreferenceValue -> preference.copy(
                    value = IntPreferenceValue(newIds[value.value.toLong()]?.toInt() ?: value.value),
                )
                is StringSetPreferenceValue -> preference.copy(
                    value = StringSetPreferenceValue(
                        value.value.map { id -> newIds[id.toLongOrNull()]?.toString() ?: id }.toSet(),
                    ),
                )
                else -> preference
            }
        }
    }
    // KMK <--

    /**
     * Merges two lists of BackupManga objects, selecting the most recent manga based on the lastModifiedAt value.
     * If lastModifiedAt is null for a manga, it treats that manga as the oldest possible for comparison purposes.
     * This function is designed to reconcile local and remote manga lists, ensuring the most up-to-date manga is retained.
     *
     * @param localMangaList The list of local BackupManga objects or null.
     * @param remoteMangaList The list of remote BackupManga objects or null.
     * @return A list of BackupManga objects, each representing the most recent version of the manga from either local or remote sources.
     */
    private fun mergeMangaLists(
        localMangaList: List<BackupManga>?,
        remoteMangaList: List<BackupManga>?,
        localCategories: List<BackupCategory>,
        remoteCategories: List<BackupCategory>,
        mergedCategories: List<BackupCategory>,
        // KMK -->
        keepLocalChapters: Boolean,
        // KMK <--
    ): List<BackupManga> {
        val logTag = "MergeMangaLists"

        val localMangaListSafe = localMangaList.orEmpty()
        val remoteMangaListSafe = remoteMangaList.orEmpty()

        logcat(LogPriority.DEBUG, logTag) {
            "Starting merge. Local list size: ${localMangaListSafe.size}, Remote list size: ${remoteMangaListSafe.size}"
        }

        fun mangaCompositeKey(manga: BackupManga): String {
            return "${manga.source}|${manga.url}"
        }

        // Create maps using composite keys
        val localMangaMap = localMangaListSafe.associateBy { mangaCompositeKey(it) }
        val remoteMangaMap = remoteMangaListSafe.associateBy { mangaCompositeKey(it) }

        val localCategoriesMapByOrder = localCategories.associateBy { it.order }
        val remoteCategoriesMapByOrder = remoteCategories.associateBy { it.order }
        val mergedCategoriesMapByName = mergedCategories.associateBy { it.name }

        fun updateCategories(theManga: BackupManga, theMap: Map<Long, BackupCategory>) {
            theManga.categories = theManga.categories.mapNotNull {
                theMap[it]?.let { category ->
                    mergedCategoriesMapByName[category.name]?.order
                }
            }
        }

        logcat(LogPriority.DEBUG, logTag) {
            "Starting merge. Local list size: ${localMangaListSafe.size}, Remote list size: ${remoteMangaListSafe.size}"
        }

        val mergedList = (localMangaMap.keys + remoteMangaMap.keys).distinct().mapNotNull { compositeKey ->
            val local = localMangaMap[compositeKey]
            val remote = remoteMangaMap[compositeKey]

            // New version comparison logic
            when {
                local != null && remote == null -> {
                    updateCategories(local, localCategoriesMapByOrder)
                    local
                }
                local == null && remote != null -> {
                    updateCategories(remote, remoteCategoriesMapByOrder)
                    remote
                }
                local != null && remote != null -> {
                    // Compare versions to decide which manga to keep
                    /* KMK --> */ val merged = /* KMK <-- */ if (local.version >= remote.version) {
                        logcat(LogPriority.DEBUG, logTag) {
                            "Keeping local version of ${local.title} with merged chapters."
                        }
                        // KMK -->
                        if (!keepLocalChapters) {
                            local.chapters = mergeChapters(local.chapters, remote.chapters)
                        }
                        // KMK <--
                        updateCategories(local, localCategoriesMapByOrder)
                        local
                    } else {
                        logcat(LogPriority.DEBUG, logTag) {
                            "Keeping remote version of ${remote.title} with merged chapters."
                        }
                        remote.chapters = mergeChapters(local.chapters, remote.chapters)
                        updateCategories(remote, remoteCategoriesMapByOrder)
                        remote
                    }
                    // KMK -->
                    // A library update bumps the version of an entry without touching its library state, so the
                    // version alone can undo an add or a removal made later on the other device. Take the
                    // library state from the side that changed it last.
                    val (other, otherCategoriesMap) = if (merged === local) {
                        remote to remoteCategoriesMapByOrder
                    } else {
                        local to localCategoriesMapByOrder
                    }
                    if ((other.favoriteModifiedAt ?: 0L) > (merged.favoriteModifiedAt ?: 0L)) {
                        logcat(LogPriority.DEBUG, logTag) {
                            "Taking the library state of ${merged.title} from the side that changed it last."
                        }
                        merged.favorite = other.favorite
                        merged.favoriteModifiedAt = other.favoriteModifiedAt
                        merged.dateAdded = other.dateAdded
                        updateCategories(other, otherCategoriesMap)
                        merged.categories = other.categories
                    }
                    merged
                    // KMK <--
                }
                else -> null // No manga found for key
            }
        }

        // Counting favorites and non-favorites
        val (favorites, nonFavorites) = mergedList.partition { it.favorite }

        logcat(LogPriority.DEBUG, logTag) {
            "Merge completed. Total merged manga: ${mergedList.size}, Favorites: ${favorites.size}, " +
                "Non-Favorites: ${nonFavorites.size}"
        }

        return mergedList
    }

/**
     * Merges two lists of BackupChapter objects, selecting the most recent chapter based on the lastModifiedAt value.
     * If lastModifiedAt is null for a chapter, it treats that chapter as the oldest possible for comparison purposes.
     * This function is designed to reconcile local and remote chapter lists, ensuring the most up-to-date chapter is retained.
     *
     * @param localChapters The list of local BackupChapter objects.
     * @param remoteChapters The list of remote BackupChapter objects.
     * @return A list of BackupChapter objects, each representing the most recent version of the chapter from either local or remote sources.
     *
     * - This function is used in scenarios where local and remote chapter lists need to be synchronized.
     * - It iterates over the union of the URLs from both local and remote chapters.
     * - For each URL, it compares the corresponding local and remote chapters based on the lastModifiedAt value.
     * - If only one source (local or remote) has the chapter for a URL, that chapter is used.
     * - If both sources have the chapter, the one with the more recent lastModifiedAt value is chosen.
     * - If lastModifiedAt is null or missing, the chapter is considered the oldest for safety, ensuring that any chapter with a valid timestamp is preferred.
     * - The resulting list contains the most recent chapters from the combined set of local and remote chapters.
     */
    private fun mergeChapters(
        localChapters: List<BackupChapter>,
        remoteChapters: List<BackupChapter>,
    ): List<BackupChapter> {
        val logTag = "MergeChapters"

        fun chapterCompositeKey(chapter: BackupChapter): String {
            return chapter.url
        }

        val localChapterMap = localChapters.associateBy { chapterCompositeKey(it) }
        val remoteChapterMap = remoteChapters.associateBy { chapterCompositeKey(it) }

        logcat(LogPriority.DEBUG, logTag) {
            "Starting chapter merge. Local chapters: ${localChapters.size}, Remote chapters: ${remoteChapters.size}"
        }

        // Merge both chapter maps based on version numbers
        val mergedChapters = (localChapterMap.keys + remoteChapterMap.keys).distinct().mapNotNull { compositeKey ->
            val localChapter = localChapterMap[compositeKey]
            val remoteChapter = remoteChapterMap[compositeKey]

            logcat(LogPriority.DEBUG, logTag) {
                "Processing chapter key: $compositeKey. Local chapter: ${localChapter != null}, " +
                    "Remote chapter: ${remoteChapter != null}"
            }

            when {
                localChapter != null && remoteChapter == null -> {
                    logcat(LogPriority.DEBUG, logTag) { "Keeping local chapter: ${localChapter.name}." }
                    localChapter
                }
                localChapter == null && remoteChapter != null -> {
                    logcat(LogPriority.DEBUG, logTag) { "Taking remote chapter: ${remoteChapter.name}." }
                    remoteChapter
                }
                localChapter != null && remoteChapter != null -> {
                    // Use version number to decide which chapter to keep
                    val chosenChapter = if (localChapter.version >= remoteChapter.version) {
                        // If there mare more chapter on remote, local sourceOrder will need to be updated to maintain correct source order.
                        if (localChapters.size < remoteChapters.size) {
                            localChapter.sourceOrder = remoteChapter.sourceOrder
                        }
                        localChapter
                    } else {
                        remoteChapter
                    }
                    logcat(LogPriority.DEBUG, logTag) {
                        "Merging chapter: ${chosenChapter.name}. Chosen version from: ${
                            if (localChapter.version >= remoteChapter.version) "Local" else "Remote"
                        }, Local version: ${localChapter.version}, Remote version: ${remoteChapter.version}."
                    }
                    chosenChapter
                }
                else -> {
                    logcat(LogPriority.DEBUG, logTag) {
                        "No chapter found for composite key: $compositeKey. Skipping."
                    }
                    null
                }
            }
        }

        logcat(LogPriority.DEBUG, logTag) { "Chapter merge completed. Total merged chapters: ${mergedChapters.size}" }

        return mergedChapters
    }

    /**
     * Merges two lists of SyncCategory objects, prioritizing the category with the most recent order value.
     *
     * @param localCategoriesList The list of local SyncCategory objects.
     * @param remoteCategoriesList The list of remote SyncCategory objects.
     * @return The merged list of SyncCategory objects.
     */
    private fun mergeCategoriesLists(
        localCategoriesList: List<BackupCategory>?,
        remoteCategoriesList: List<BackupCategory>?,
    ): List<BackupCategory> {
        if (localCategoriesList == null) return remoteCategoriesList ?: emptyList()
        if (remoteCategoriesList == null) return localCategoriesList
        val localCategoriesMap = localCategoriesList.associateBy { it.name }
        val remoteCategoriesMap = remoteCategoriesList.associateBy { it.name }

        val mergedCategoriesMap = mutableMapOf<String, BackupCategory>()

        localCategoriesMap.forEach { (name, localCategory) ->
            val remoteCategory = remoteCategoriesMap[name]
            if (remoteCategory != null) {
                // Compare and merge local and remote categories
                val mergedCategory = if (localCategory.order > remoteCategory.order) {
                    localCategory
                } else {
                    remoteCategory
                }
                mergedCategoriesMap[name] = mergedCategory
            } else {
                // If the category is only in the local list, add it to the merged list
                mergedCategoriesMap[name] = localCategory
            }
        }

        // Add any categories from the remote list that are not in the local list
        remoteCategoriesMap.forEach { (name, remoteCategory) ->
            if (!mergedCategoriesMap.containsKey(name)) {
                mergedCategoriesMap[name] = remoteCategory
            }
        }

        return mergedCategoriesMap.values.toList()
    }

    private fun mergeSourcePreferencesLists(
        localPreferences: List<BackupSourcePreferences>?,
        remotePreferences: List<BackupSourcePreferences>?,
    ): List<BackupSourcePreferences> {
        val logTag = "MergeSourcePreferences"

        // Create maps using sourceKey as the unique identifier
        val localPreferencesMap = localPreferences?.associateBy { it.sourceKey } ?: emptyMap()
        val remotePreferencesMap = remotePreferences?.associateBy { it.sourceKey } ?: emptyMap()

        logcat(LogPriority.DEBUG, logTag) {
            "Starting source preferences merge. Local source preferences: ${localPreferences?.size}, " +
                "Remote source preferences: ${remotePreferences?.size}"
        }

        // Merge both source preferences maps
        val mergedSourcePreferences = (localPreferencesMap.keys + remotePreferencesMap.keys).distinct()
            .mapNotNull { sourceKey ->
                val localSourcePreference = localPreferencesMap[sourceKey]
                val remoteSourcePreference = remotePreferencesMap[sourceKey]

                logcat(LogPriority.DEBUG, logTag) {
                    "Processing source preference key: $sourceKey. " +
                        "Local source preference: ${localSourcePreference != null}, " +
                        "Remote source preference: ${remoteSourcePreference != null}"
                }

                when {
                    localSourcePreference != null && remoteSourcePreference == null -> {
                        logcat(LogPriority.DEBUG, logTag) {
                            "Using local source preference: ${localSourcePreference.sourceKey}."
                        }
                        localSourcePreference
                    }
                    remoteSourcePreference != null && localSourcePreference == null -> {
                        logcat(LogPriority.DEBUG, logTag) {
                            "Using remote source preference: ${remoteSourcePreference.sourceKey}."
                        }
                        remoteSourcePreference
                    }
                    localSourcePreference != null && remoteSourcePreference != null -> {
                        // Merge the individual preferences within the source preferences
                        // KMK -->
                        // This device keeps its own values, as with the app's settings
                        val mergedPrefs =
                            mergeIndividualPreferences(remoteSourcePreference.prefs, localSourcePreference.prefs)
                        // KMK <--
                        BackupSourcePreferences(sourceKey, mergedPrefs)
                    }
                    else -> null
                }
            }

        logcat(LogPriority.DEBUG, logTag) {
            "Source preferences merge completed. Total merged source preferences: ${mergedSourcePreferences.size}"
        }

        return mergedSourcePreferences
    }

    /** The later list wins. */
    private fun mergeIndividualPreferences(
        prefs: List<BackupPreference>,
        laterPrefs: List<BackupPreference>,
    ): List<BackupPreference> {
        val mergedPrefsMap = (prefs + laterPrefs).associateBy { it.key }
        return mergedPrefsMap.values.toList()
    }
}
