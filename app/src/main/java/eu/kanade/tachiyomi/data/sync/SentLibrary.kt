package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import tachiyomi.domain.chapter.model.Chapter

/**
 * The library as this device sent it to a sync. The library can change while the sync runs, for example by reading
 * on, so the state after the sync can't tell what the sync brought. Merging changes the entries of the backup, so
 * this has to be created before.
 */
internal class SentLibrary(backup: Backup) {

    private val entries = backup.backupCategories.namesByOrder().let { categoryNames ->
        backup.backupManga.associate { (it.source to it.url) to it.state(categoryNames) }
    }

    /** Whether the merged entry is just what this device sent. */
    fun hasSame(manga: BackupManga, mergedCategoryNames: Map<Long, String>): Boolean {
        return entries[manga.source to manga.url] == manga.state(mergedCategoryNames)
    }
}

/** What makes two copies of a library entry different for a sync. */
internal data class EntryState(
    val version: Long,
    // The merge can take the library state from the other side without changing the version
    val favorite: Boolean,
    // By name, as devices can have the same categories in another order
    val categories: Set<String>,
    val chapterVersions: Map<String, Long>,
)

internal fun BackupManga.state(categoryNames: Map<Long, String>) = EntryState(
    version = version,
    favorite = favorite,
    categories = categories.mapNotNull { categoryNames[it] }.toSet(),
    chapterVersions = chapters.associate { it.url to it.version },
)

internal fun List<BackupCategory>.namesByOrder(): Map<Long, String> = associate { it.order to it.name }

/**
 * Whether this chapter of the device was read on or changed after the sync took its copy. The merge keeps the higher
 * version, so [synced] can't be older for another reason.
 */
internal fun Chapter.hasProgressSince(synced: Chapter): Boolean = version > synced.version
