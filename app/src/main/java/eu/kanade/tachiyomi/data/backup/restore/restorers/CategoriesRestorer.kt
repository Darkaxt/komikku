package eu.kanade.tachiyomi.data.backup.restore.restorers

import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.sync.itemKey
import tachiyomi.data.DatabaseHandler
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.library.service.LibraryPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class CategoriesRestorer(
    private val handler: DatabaseHandler = Injekt.get(),
    private val getCategories: GetCategories = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
) {

    suspend operator fun invoke(
        backupCategories: List<BackupCategory>,
        // KMK -->
        // For a sync, what was here when it began
        knownItems: Set<String>? = null,
        // KMK <--
    ) {
        if (backupCategories.isNotEmpty()) {
            val dbCategories = getCategories.await()
            val dbCategoriesByName = dbCategories.associateBy { it.name }
            var nextOrder = dbCategories.maxOfOrNull { it.order }?.plus(1) ?: 0

            val categories = backupCategories
                .sortedBy { it.order }
                // KMK -->
                .mapNotNull {
                    // KMK <--
                    val dbCategory = dbCategoriesByName[it.name]
                    if (dbCategory != null) return@mapNotNull dbCategory
                    // KMK -->
                    // The user deleted it since
                    if (knownItems != null && it.itemKey() in knownItems) return@mapNotNull null
                    // KMK <--
                    val order = nextOrder++
                    handler.awaitOneExecutable(
                        // KMK -->
                        inTransaction = true,
                        // KMK <--
                    ) {
                        categoriesQueries.insert(
                            it.name,
                            order,
                            it.flags,
                            // KMK -->
                            hidden = if (it.hidden) 1L else 0L,
                            // KMK <--
                        )
                        categoriesQueries.selectLastInsertedRowId()
                    }
                        .let { id -> it.toCategory(id).copy(order = order) }
                }

            // KMK -->
            // A sync has this setting among the app settings, if they are synced
            if (knownItems != null) return
            // KMK <--

            libraryPreferences.categorizedDisplaySettings.set(
                (dbCategories + categories)
                    .distinctBy { it.flags }
                    .size > 1,
            )
        }
    }
}
