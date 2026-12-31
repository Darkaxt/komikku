package eu.kanade.domain.track.store

import android.content.Context
import androidx.core.content.edit
import eu.kanade.domain.track.model.entry
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.track.model.Track

class DelayedTrackingStore(context: Context) {

    /**
     * Preference file where queued tracking updates are stored.
     */
    private val preferences = context.getSharedPreferences("tracking_queue", Context.MODE_PRIVATE)

    // KMK -->
    /** One for each link: the highest chapter counts. */
    fun add(item: DelayedTrackingItem) {
        val chapter = item.lastChapterRead.toFloat()
        if (chapter > preferences.getFloat(item.key, 0f)) {
            logcat(LogPriority.DEBUG) { "Queuing track item: ${item.key}, last chapter read: $chapter" }
            preferences.edit { putFloat(item.key, chapter) }
        }
    }

    /** Unless a chapter after [upTo] waits for the same link. */
    fun remove(item: DelayedTrackingItem, upTo: Double = Double.MAX_VALUE) {
        if (preferences.getFloat(item.key, 0f) <= upTo.toFloat()) {
            preferences.edit { remove(item.key) }
        }
    }

    /** For a link that is removed or replaced, or whose progress the user corrected. */
    fun removeAll(mangaId: Long, trackerId: Long) {
        val keys = preferences.all.keys.filter { it.startsWith("$mangaId$SEPARATOR$trackerId$SEPARATOR") }
        if (keys.isNotEmpty()) preferences.edit { keys.forEach { remove(it) } }
    }

    /** What waits now for the link of [item]. Null when nothing does any more. */
    fun getCurrent(item: DelayedTrackingItem): DelayedTrackingItem? =
        getItems().find { it.key == item.key }

    fun getItems(): List<DelayedTrackingItem> {
        return preferences.all.mapNotNull { (key, chapter) ->
            // The entry can be an address
            val parts = key.split(SEPARATOR, limit = 3)
            val mangaId = parts[0].toLongOrNull()
            val trackerId = parts.getOrNull(1)?.toLongOrNull()
            if (parts.size != 3 || mangaId == null || trackerId == null) {
                // Of an older version, by the number of a row that can belong to another title by now
                preferences.edit { remove(key) }
                return@mapNotNull null
            }
            DelayedTrackingItem(mangaId, trackerId, parts[2], chapter.toString().toDouble())
        }
    }

    /**
     * By what a link is about, as its row gets a new number with every change.
     *
     * @param entry as in [Track.entry]
     */
    data class DelayedTrackingItem(
        val mangaId: Long,
        val trackerId: Long,
        val entry: String,
        val lastChapterRead: Double,
    ) {
        constructor(link: Track, chapter: Double) : this(link.mangaId, link.trackerId, link.entry, chapter)

        internal val key get() = listOf(mangaId, trackerId, entry).joinToString(SEPARATOR)
    }

    private companion object {
        const val SEPARATOR = "/"
    }
    // KMK <--
}
