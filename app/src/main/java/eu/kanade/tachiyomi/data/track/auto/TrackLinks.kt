package eu.kanade.tachiyomi.data.track.auto

import eu.kanade.domain.track.model.entry
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.EditedByUser
import eu.kanade.tachiyomi.data.track.Tracker
import kotlinx.coroutines.withContext
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.model.Track
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/** For all that makes, replaces, removes or edits the link of a title to a service. */
class TrackLinks(
    private val getTracks: GetTracks,
    private val delayedTrackingStore: DelayedTrackingStore,
) {
    suspend fun find(mangaId: Long, trackerId: Long): Track? = getTracks.awaitLink(mangaId, trackerId)

    /**
     * Runs [change] with the link as it is when nothing else works on it any more. That can take as long as a request
     * to the service, so never call it inside a database transaction.
     */
    suspend fun <T> change(mangaId: Long, trackerId: Long, change: suspend (Track?) -> T): T =
        withTrackLock(mangaId, trackerId) { changeLocked(mangaId, trackerId, change) }

    /** For a caller that is in [withTrackLock] already. What waits for a link goes with it. */
    suspend fun <T> changeLocked(mangaId: Long, trackerId: Long, change: suspend (Track?) -> T): T {
        val before = find(mangaId, trackerId)
        return try {
            change(before)
        } finally {
            if (before == null || find(mangaId, trackerId)?.entry != before.entry) {
                delayedTrackingStore.removeAll(mangaId, trackerId)
            }
        }
    }

    /**
     * For a database transaction that also writes links, those to [trackerIds]: [change] starts it when nothing else
     * works on them any more. When it fails, so that all links are as before, what waits for them stays too.
     */
    suspend fun <T> changeTogether(mangaId: Long, trackerIds: Collection<Long>, change: suspend () -> T): T =
        withTrackLocks(mangaId, trackerIds) {
            val before = trackerIds.associateWith { find(mangaId, it)?.entry }
            val result = change()
            before.forEach { (trackerId, entry) ->
                if (entry == null || find(mangaId, trackerId)?.entry != entry) {
                    delayedTrackingStore.removeAll(mangaId, trackerId)
                }
            }
            result
        }

    /** For what the user changes by hand in [link]: [change] gets its newest state, and isn't called when it is gone. */
    suspend fun edit(link: Track, change: suspend (DbTrack) -> Unit): Unit =
        withTrackLock(link.mangaId, link.trackerId) {
            val current = getTracks.await(link.mangaId)
                .find { it.trackerId == link.trackerId && it.entry == link.entry }
            if (current != null) change(current.toDbTrack())
        }

    /** The user says up to where he read, also when that is less than what still waits to be sent. */
    suspend fun correctProgress(link: Track, tracker: Tracker, chapter: Int) = edit(link) {
        withContext(EditedByUser.PROGRESS) { tracker.setRemoteLastChapterRead(it, chapter) }
    }
}
