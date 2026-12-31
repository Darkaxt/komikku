package eu.kanade.tachiyomi.data.sync

import eu.kanade.domain.sync.models.SyncSettings
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.models.BackupFeed
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSavedSearch
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.backup.restore.restorers.storedIndexUrl
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences

// Unlike library entries, the items here leave no trace when they are removed. A device can only tell that it
// removed one by remembering that it had it.

private const val CATEGORY = "category|"
private const val STORE = "store|"
private const val SEARCH = "search|"
private const val FEED = "feed|"
private const val PRIVATE_SETTING = "private|"

internal fun BackupCategory.itemKey() = CATEGORY + name
private fun BackupExtensionStore.itemKey() = STORE + storedIndexUrl
internal fun BackupSavedSearch.itemKey() = "$SEARCH$source|$name"
private fun BackupFeed.itemKey() = "$FEED$source|$global|${savedSearch?.name}|${savedSearch?.query}"
private fun BackupPreference.itemKey(source: String = "") = "$PRIVATE_SETTING$source|$key"

/** The items this backup of the device has. */
internal fun Backup.removableItems(): Set<String> = buildSet {
    backupCategories.mapTo(this) { it.itemKey() }
    backupExtensionStores.mapTo(this) { it.itemKey() }
    backupSavedSearches.mapTo(this) { it.itemKey() }
    backupFeeds.mapTo(this) { it.itemKey() }
    backupPreferences.filter { Preference.isPrivate(it.key) }.mapTo(this) { it.itemKey() }
    backupSourcePreferences.forEach { source ->
        source.prefs.filter { Preference.isPrivate(it.key) }.mapTo(this) { it.itemKey(source.sourceKey) }
    }
}

private fun SyncSettings.selects(item: String): Boolean = when {
    item.startsWith(CATEGORY) -> categories
    item.startsWith(STORE) -> extensionStores
    item.startsWith(SEARCH) || item.startsWith(FEED) -> savedSearchesFeeds
    else -> true
}

/**
 * The [known] items, those the device had at its last sync, that it has no longer. What it just stopped syncing is
 * not removed, except for sensitive settings: turning those off means that they should not be stored elsewhere.
 */
internal fun Backup.removedItems(known: Set<String>, settings: SyncSettings): Set<String> {
    return (known - removableItems()).filterTo(mutableSetOf(), settings::selects)
}

/**
 * The [deleted] items to remember from now on: other devices may still have them and send them again. Not sensitive
 * settings, as those are also missing when they are not synced or their source is not installed.
 */
internal fun Backup.deletedItems(known: Set<String>, deleted: Set<String>, settings: SyncSettings): Set<String> {
    return deleted - removableItems() + removedItems(known, settings).filterNot { it.startsWith(PRIVATE_SETTING) }
}

/** The items to know at the next sync. What is not synced now stays known, to notice later that it was removed. */
internal fun Backup.itemsToKnow(known: Set<String>, settings: SyncSettings): Set<String> {
    return removableItems() + known.filterNot(settings::selects)
}

internal fun Backup.withoutItems(items: Set<String>): Backup {
    if (items.isEmpty()) return this
    return copy(
        backupCategories = backupCategories.filterNot { it.itemKey() in items },
        backupExtensionStores = backupExtensionStores.filterNot { it.itemKey() in items },
        backupSavedSearches = backupSavedSearches.filterNot { it.itemKey() in items },
        backupFeeds = backupFeeds.filterNot { it.itemKey() in items },
        backupPreferences = backupPreferences.filterNot { it.itemKey() in items },
        backupSourcePreferences = backupSourcePreferences.map { source ->
            source.copy(prefs = source.prefs.filterNot { it.itemKey(source.sourceKey) in items })
        },
    )
}

/** Without the [items] that were removed here, and without what refers to them. */
internal fun Backup.withoutRemovedItems(items: Set<String>): Backup {
    if (items.isEmpty()) return this
    val categoryIds = backupCategories.filter { it.itemKey() in items }.map { it.id.toString() }.toSet()
    val categoryKeys = LibraryPreferences.categoryPreferenceKeys + DownloadPreferences.categoryPreferenceKeys
    return withoutItems(items).run {
        copy(
            // Restoring a feed also creates its saved search
            backupFeeds = backupFeeds.filterNot { feed -> feed.savedSearch?.let { it.itemKey() in items } == true },
            // Another category can have the same id here
            backupPreferences = backupPreferences.mapNotNull { preference ->
                val value = preference.value
                when {
                    preference.key !in categoryKeys -> preference
                    value is IntPreferenceValue -> preference.takeIf { value.value.toString() !in categoryIds }
                    value is StringSetPreferenceValue ->
                        preference.copy(value = StringSetPreferenceValue(value.value - categoryIds))
                    else -> preference
                }
            },
        )
    }
}

/**
 * Without what [local] had when the sync began, as restoring that would undo what the user changed or removed since.
 * All categories stay, as the entries and settings refer to them.
 */
internal fun Backup.withoutItemsOf(local: Backup): Backup {
    val localKeys = local.backupPreferences.mapTo(mutableSetOf()) { it.key }
    val localSourceKeys = local.backupSourcePreferences.associate { source ->
        source.sourceKey to source.prefs.mapTo(mutableSetOf()) { it.key }
    }
    return copy(
        backupPreferences = backupPreferences.filterNot { it.key in localKeys },
        backupSourcePreferences = backupSourcePreferences
            .map { source ->
                val keys = localSourceKeys[source.sourceKey].orEmpty()
                source.copy(prefs = source.prefs.filterNot { it.key in keys })
            }
            .filter { it.prefs.isNotEmpty() },
    ).withoutItems(local.removableItems().filterNotTo(mutableSetOf()) { it.startsWith(CATEGORY) })
}

/** Everything besides the library that [settings] selects and [local] doesn't have in the same way. */
internal fun Backup.itemsMissingIn(local: Backup, settings: SyncSettings): Set<Any> {
    fun Backup.items(): Set<Any> = buildSet {
        if (settings.categories) backupCategories.mapTo(this) { it.itemKey() }
        if (settings.extensionStores) backupExtensionStores.mapTo(this) { it.itemKey() }
        if (settings.savedSearchesFeeds) {
            backupSavedSearches.mapTo(this) { it.itemKey() }
            backupFeeds.mapTo(this) { it.itemKey() }
        }
        if (settings.appSettings) addAll(backupPreferences)
        if (settings.sourceSettings) {
            backupSourcePreferences.forEach { source -> source.prefs.mapTo(this) { source.sourceKey to it } }
        }
    }
    return items() - local.items()
}
