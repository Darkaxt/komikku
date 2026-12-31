package eu.kanade.tachiyomi.data.backup.restore.restorers

import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import tachiyomi.data.Database
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

// KMK -->
/** The address under which a restore stores it. Old backups have that of the list, and no `isLegacy`. */
internal val BackupExtensionStore.storedIndexUrl: String
    get() = if (isLegacy == null) {
        indexUrl.removeSuffix("/index.min.json").removeSuffix("/index.json").removeSuffix("/repo.json") + "/repo.json"
    } else {
        indexUrl
    }
// KMK <--

class ExtensionStoreRestorer(
    private val database: Database = Injekt.get(),
) {

    suspend operator fun invoke(
        backupStore: BackupExtensionStore,
        // KMK -->
        onlyMissing: Boolean = false,
        // KMK <--
    ) {
        // KMK -->
        val indexUrl = backupStore.storedIndexUrl
        if (onlyMissing) {
            // The user may have added the store since the sync began, with newer details than the file has
            database.extension_storeQueries.insertIfMissing(
                indexUrl = indexUrl,
                name = backupStore.name,
                badgeLabel = backupStore.badgeLabel ?: backupStore.name,
                signingKey = backupStore.signingKey,
                contactWebsite = backupStore.contactWebsite,
                contactDiscord = backupStore.contactDiscord,
                isLegacy = backupStore.isLegacy ?: true,
                extensionListUrl = backupStore.extensionListUrl,
            )
            return
        }
        // KMK <--
        database.extension_storeQueries.upsert(
            indexUrl = indexUrl,
            name = backupStore.name,
            badgeLabel = backupStore.badgeLabel ?: backupStore.name,
            signingKey = backupStore.signingKey,
            contactWebsite = backupStore.contactWebsite,
            contactDiscord = backupStore.contactDiscord,
            isLegacy = backupStore.isLegacy ?: true,
            extensionListUrl = backupStore.extensionListUrl,
        )
    }
}
