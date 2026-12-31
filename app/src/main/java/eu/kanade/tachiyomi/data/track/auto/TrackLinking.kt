package eu.kanade.tachiyomi.data.track.auto

import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

private val locks = ConcurrentHashMap<Pair<Long, Long>, Mutex>()

/**
 * For all that makes or removes the link of one title to one service, from the last look to the last write: what the
 * user does by hand waits for a link that is just being made without him, and then counts. Must not be nested, other
 * than by [withTrackLocks].
 */
internal suspend fun <T> withTrackLock(mangaId: Long, trackerId: Long, block: suspend () -> T): T =
    locks.computeIfAbsent(mangaId to trackerId) { Mutex() }.withLock { block() }

/** The locks of several links of a title at once. Always in the same order, so that no two wait for each other. */
internal suspend fun <T> withTrackLocks(mangaId: Long, trackerIds: Collection<Long>, block: suspend () -> T): T {
    val first = trackerIds.minOrNull() ?: return block()
    return withTrackLock(mangaId, first) { withTrackLocks(mangaId, trackerIds.filter { it != first }, block) }
}

/**
 * Links by hand to an entry that the user didn't see before: one that is in his list already is taken over as it is,
 * instead of with the visibility that he chooses in the search.
 */
internal suspend fun Tracker.registerAsItIs(item: TrackSearch, mangaId: Long) =
    withContext(QuietTracking()) { register(item, mangaId) }
