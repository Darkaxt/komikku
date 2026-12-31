package eu.kanade.domain.track.interactor

import android.content.Context
import eu.kanade.domain.track.model.entry
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.domain.track.service.DelayedTrackingUpdateJob
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.domain.track.store.DelayedTrackingStore.DelayedTrackingItem
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.auto.withTrackLock
import eu.kanade.tachiyomi.data.track.mdlist.MdList
import exh.md.utils.FollowStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.InsertTrack
import tachiyomi.domain.track.model.Track

class TrackChapter(
    private val getTracks: GetTracks,
    private val trackerManager: TrackerManager,
    private val insertTrack: InsertTrack,
    private val delayedTrackingStore: DelayedTrackingStore,
) {

    /**
     * Fetches updated tracking data from all logged in trackers.
     * Then update chapter progress to all trackers.
     * This does not update local chapters' read status.
     */
    suspend fun await(context: Context, mangaId: Long, chapterNumber: Double, setupJobOnFailure: Boolean = true) {
        withNonCancellableContext {
            // KMK -->
            getTracks.await(mangaId)
                .map { async { send(DelayedTrackingItem(it, chapterNumber), isQueued = false) } }
                .awaitAll()
                .filterNotNull()
                .also { if (it.isNotEmpty() && setupJobOnFailure) DelayedTrackingUpdateJob.setupTask(context) }
                .forEach { logcat(LogPriority.WARN, it) }
            // KMK <--
        }
    }

    // KMK -->
    /**
     * Sends a chapter that waited, to its own link only.
     *
     * @return false when it has to be tried again
     */
    suspend fun awaitQueued(item: DelayedTrackingItem): Boolean = withNonCancellableContext {
        val failure = send(item, isQueued = true)
        failure?.let { logcat(LogPriority.WARN, it) }
        failure == null
    }

    /** @return why it failed, when another try can help. It is in the queue then. */
    private suspend fun send(taken: DelayedTrackingItem, isQueued: Boolean): Throwable? =
        withTrackLock(taken.mangaId, taken.trackerId) {
            val service = trackerManager.get(taken.trackerId)
            // What waits goes on waiting until the user logs in again
            if (service?.isLoggedIn == false) return@withTrackLock null
            // The link or the progress may have been changed by hand since it was taken from the queue
            val item = if (isQueued) delayedTrackingStore.getCurrent(taken) ?: return@withTrackLock null else taken
            try {
                val track = getTracks.awaitLink(item.mangaId, item.trackerId)
                if (
                    service == null ||
                    track == null ||
                    track.entry != item.entry ||
                    (service is MdList && track.status == FollowStatus.UNFOLLOWED.long)
                ) {
                    delayedTrackingStore.remove(item)
                } else if (isQueued || item.lastChapterRead > track.lastChapterRead) {
                    // Whether one that waited is still needed, only the account can tell
                    send(item, track, service)
                }
                null
            } catch (e: Throwable) {
                delayedTrackingStore.add(item)
                e
            }
        }

    private suspend fun send(item: DelayedTrackingItem, track: Track, service: Tracker) {
        val answer = service.refresh(track.toDbTrack())
        val account = answer.toDomainTrack(idRequired = true)!!
        val updatedTrack = if (account.lastChapterRead >= item.lastChapterRead) {
            // Read further on another device
            account
        } else {
            // The answer itself, as it also says what is not stored, and no other one is needed
            answer.last_chapter_read = item.lastChapterRead
            answer.is_just_read = true
            service.update(answer, true)
            account.copy(lastChapterRead = item.lastChapterRead)
        }
        insertTrack.await(updatedTrack)
        // A later chapter may still wait
        delayedTrackingStore.remove(item, upTo = updatedTrack.lastChapterRead)
    }
    // KMK <--
}
