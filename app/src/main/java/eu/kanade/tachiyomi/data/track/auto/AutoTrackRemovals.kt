package eu.kanade.tachiyomi.data.track.auto

import eu.kanade.domain.track.service.TrackPreferences
import tachiyomi.domain.manga.model.Manga

/** The links the user removed, which [AutoTracker] doesn't make again. Kept by source and address, as a backup needs. */
class AutoTrackRemovals(
    preferences: TrackPreferences,
    private val getManga: suspend (Long) -> Manga?,
) {
    private val removed = preferences.autoLinkRemoved
    private val lock = Any()

    fun contains(manga: Manga, trackerId: Long): Boolean = keyOf(manga, trackerId) in removed.get()

    suspend fun remember(mangaId: Long, trackerId: Long) {
        val manga = getManga(mangaId) ?: return
        update { it + keyOf(manga, trackerId) }
    }

    /** For a title that the user links by hand after all. */
    suspend fun forget(mangaId: Long, trackerId: Long) {
        val manga = getManga(mangaId) ?: return
        update { it - keyOf(manga, trackerId) }
    }

    /** For a title that moves to another source together with its links. */
    fun copy(from: Manga, to: Manga) {
        val ending = endingOf(from)
        update { all -> all + all.filter { it.endsWith(ending) }.map { it.removeSuffix(ending) + endingOf(to) } }
    }

    private fun update(change: (Set<String>) -> Set<String>) = synchronized(lock) {
        val before = removed.get()
        val after = change(before)
        if (after != before) removed.set(after)
    }

    private fun keyOf(manga: Manga, trackerId: Long) = "$trackerId${endingOf(manga)}"

    private fun endingOf(manga: Manga) = "|${manga.source}|${manga.url}"
}
