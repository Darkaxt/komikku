package eu.kanade.tachiyomi.data.track.auto

import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import tachiyomi.domain.manga.model.Manga

/**
 * The links the user removed, which [AutoTracker] doesn't make again, and those he made by hand, as the later of the
 * two counts, also between devices. Kept by source and address, as a backup needs.
 */
class AutoTrackRemovals(
    preferences: TrackPreferences,
    private val clock: () -> Long = System::currentTimeMillis,
    private val getManga: suspend (Long) -> Manga?,
) {
    private val choices = preferences.autoLinkRemoved
    private val lock = Any()

    fun contains(manga: Manga, trackerId: Long): Boolean {
        val key = keyOf(manga, trackerId)
        return choices.get()
            .any { text -> text.endsWith(key) && Choice.parse(text).let { it != null && it.isRemoved && it.key == key } }
    }

    /** Removes a link by hand, with [delete]. */
    suspend fun remove(mangaId: Long, trackerId: Long, delete: suspend () -> Unit) = withTrackLock(mangaId, trackerId) {
        remember(mangaId, trackerId, isRemoved = true)
        delete()
    }

    /** For a link that the user made by hand. */
    suspend fun forget(mangaId: Long, trackerId: Long) = remember(mangaId, trackerId, isRemoved = false)

    private suspend fun remember(mangaId: Long, trackerId: Long, isRemoved: Boolean) {
        if (trackerId !in AutoTracker.LINKABLE) return
        val manga = getManga(mangaId) ?: return
        update { listOf(it.next(keyOf(manga, trackerId), isRemoved)) }
    }

    /** For a title that moves to another source together with its links, those to [linkedTrackers]. */
    fun copy(from: Manga, to: Manga, linkedTrackers: Collection<Long>) = update { all ->
        val copies = AutoTracker.LINKABLE.mapNotNull { id ->
            all.find { it.key == keyOf(from, id) }?.let { Choice(it.time, it.isRemoved, keyOf(to, id)) }
        }
        // A link that came along is not one that was removed there before
        val links = linkedTrackers.map { keyOf(to, it) }
            .filter { key -> all.any { it.key == key && it.isRemoved } }
            .map { all.next(it, isRemoved = false) }
        copies + links
    }

    /** Later than what is known of the title and service, also when the clock was set back. */
    private fun List<Choice>.next(key: String, isRemoved: Boolean) =
        Choice(maxOf(clock(), (find { it.key == key }?.time ?: 0L) + 1L), isRemoved, key)

    private fun update(newChoices: (List<Choice>) -> List<Choice>) = synchronized(lock) {
        val before = choices.get()
        mergeIn(newChoices(before.mapNotNull(Choice::parse)).mapTo(HashSet()) { it.toString() })
    }

    /** For choices from a backup or another device. */
    fun mergeIn(others: Set<String>) = synchronized(lock) {
        val before = choices.get()
        val merged = merge(before, others)
        if (merged != before) choices.set(merged)
    }

    private fun keyOf(manga: Manga, trackerId: Long) = "$trackerId|${manga.source}|${manga.url}"

    private class Choice(val time: Long, val isRemoved: Boolean, val key: String) {
        override fun toString() = "$time ${if (isRemoved) REMOVED else LINKED} $key"

        companion object {
            private const val REMOVED = "removed"
            private const val LINKED = "linked"

            fun parse(text: String): Choice? {
                val parts = text.split(' ', limit = 3)
                val time = parts[0].toLongOrNull()
                if (time == null || parts.size < 3 || parts[1] !in setOf(REMOVED, LINKED)) return null
                return Choice(time, parts[1] == REMOVED, parts[2])
            }
        }
    }

    companion object {
        /** The last choice for each title and service. None is dropped, as the link would be made again. */
        fun merge(some: Set<String>, others: Set<String>): Set<String> = (some + others)
            .mapNotNull(Choice::parse)
            .groupBy { it.key }.values
            .map { same -> same.maxWith(compareBy({ it.time }, { it.isRemoved })) }
            .mapTo(HashSet()) { it.toString() }

        fun choicesIn(backup: List<BackupPreference>): Set<String>? {
            val value = backup.find { it.key == TrackPreferences.AUTO_LINK_REMOVED_KEY }?.value
            return (value as? StringSetPreferenceValue)?.value
        }

        /** The setting of two devices as one, when either has it. */
        fun mergeBackups(local: List<BackupPreference>, remote: List<BackupPreference>): List<BackupPreference> {
            val sets = listOf(local, remote).mapNotNull(::choicesIn)
            if (sets.isEmpty()) return emptyList()
            val merged = sets.fold(emptySet<String>()) { some, others -> merge(some, others) }
            return listOf(BackupPreference(TrackPreferences.AUTO_LINK_REMOVED_KEY, StringSetPreferenceValue(merged)))
        }
    }
}
