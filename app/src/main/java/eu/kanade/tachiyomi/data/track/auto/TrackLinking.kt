package eu.kanade.tachiyomi.data.track.auto

import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext

private val locks = ConcurrentHashMap<Pair<Long, Long>, Mutex>()

/**
 * For all that makes or removes the link of one title to one service, from the last look to the last write: what the
 * user does by hand waits for a link that is just being made without him, and then counts. Must not be nested.
 */
internal suspend fun <T> withTrackLock(mangaId: Long, trackerId: Long, block: suspend () -> T): T =
    locks.computeIfAbsent(mangaId to trackerId) { Mutex() }.withLock { block() }

/** In the context of a link that is made with [QuietTracking], but that the user asked for: he is told of failures. */
private object AskedFor : CoroutineContext.Element, CoroutineContext.Key<AskedFor> {
    override val key: CoroutineContext.Key<*> get() = this
}

/** Whether nothing may pop up on the screen. */
internal suspend fun isUnattended(): Boolean = QuietTracking.isOn() && currentCoroutineContext()[AskedFor] == null

/**
 * Links by hand to an entry that the user didn't see before: one that is in his list already is taken over as it is,
 * instead of with the visibility that he chooses in the search.
 */
internal suspend fun Tracker.registerAsItIs(item: TrackSearch, mangaId: Long) =
    withContext(QuietTracking + AskedFor) { register(item, mangaId) }
