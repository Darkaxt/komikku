package eu.kanade.domain.track.store

import android.content.Context
import androidx.core.content.edit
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

    fun getItems(): List<DelayedTrackingItem> {
        return preferences.all.mapNotNull { (key, chapter) ->
            val ids = key.split(SEPARATOR).mapNotNull(String::toLongOrNull)
            if (ids.size != 3) {
                // Of an older version, by the number of a row that can belong to another title by now
                preferences.edit { remove(key) }
                return@mapNotNull null
            }
            DelayedTrackingItem(ids[0], ids[1], ids[2], chapter.toString().toDouble())
        }
    }

    /** By what a link is about, as its row gets a new number with every change. */
    data class DelayedTrackingItem(
        val mangaId: Long,
        val trackerId: Long,
        val remoteId: Long,
        val lastChapterRead: Double,
    ) {
        constructor(link: Track, chapter: Double) : this(link.mangaId, link.trackerId, link.remoteId, chapter)

        internal val key get() = listOf(mangaId, trackerId, remoteId).joinToString(SEPARATOR)
    }

    private companion object {
        const val SEPARATOR = "/"
    }
    // KMK <--
}
