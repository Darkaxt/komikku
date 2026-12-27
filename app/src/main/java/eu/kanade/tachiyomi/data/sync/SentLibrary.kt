package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupManga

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

    private fun BackupManga.state(categoryNames: Map<Long, String>) = EntryState(
        version = version,
        favorite = favorite,
        // By name, as devices can have the same categories in another order
        categories = categories.mapNotNull { categoryNames[it] }.toSet(),
        chapterVersions = chapters.associate { it.url to it.version },
    )

    private data class EntryState(
        val version: Long,
        val favorite: Boolean,
        val categories: Set<String>,
        val chapterVersions: Map<String, Long>,
    )
}

internal fun List<BackupCategory>.namesByOrder(): Map<Long, String> = associate { it.order to it.name }
