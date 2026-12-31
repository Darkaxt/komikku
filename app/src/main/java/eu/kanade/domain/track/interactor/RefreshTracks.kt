package eu.kanade.domain.track.interactor

import android.app.Application
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.NotInListException
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.auto.withTrackLock
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.InsertTrack
import tachiyomi.domain.track.model.Track
import tachiyomi.i18n.kmk.KMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap

class RefreshTracks(
    private val getTracks: GetTracks,
    private val trackerManager: TrackerManager,
    private val insertTrack: InsertTrack,
    private val syncChapterProgressWithTrack: SyncChapterProgressWithTrack,
) {

    /**
     * Fetches updated tracking data from all logged in trackers.
     * Also sync chapter progress with the [EnhancedTracker] or all trackers based on [enhancedTrackersOnly].
     *
     * @return Failed updates.
     */
    suspend fun await(
        mangaId: Long,
        // KMK -->
        enhancedTrackersOnly: Boolean = true,
        // KMK <--
    ): List<Pair<Tracker?, Throwable>> {
        return supervisorScope {
            return@supervisorScope getTracks.await(mangaId)
                .map { it to trackerManager.get(it.trackerId) }
                .filter { (_, service) -> service?.isLoggedIn == true }
                .map { (track, service) ->
                    async {
                        return@async try {
                            // KMK -->
                            val readUpTo = withTrackLock(mangaId, track.trackerId) {
                                // The one from above may be removed or replaced by now
                                getTracks.awaitLink(mangaId, track.trackerId)
                                    ?.let { refresh(it, service!!, enhancedTrackersOnly) }
                            }
                            readUpTo?.let {
                                val context = Injekt.get<Application>()
                                withUIContext {
                                    context.toast(context.stringResource(KMR.strings.sync_progress_from_trackers_up_to_chapter, it))
                                }
                            }
                            missing.remove(track.id)
                            // KMK <--
                            null
                        } catch (e: Throwable) {
                            // KMK -->
                            // Told once, not at every opening of the title
                            if (e is NotInListException && !missing.add(track.id)) return@async null
                            // KMK <--
                            service to e
                        }
                    }
                }
                .awaitAll()
                .filterNotNull()
        }
    }

    // KMK -->
    /** @return up to which chapter the local ones were marked as read, if any */
    private suspend fun refresh(link: Track, service: Tracker, enhancedTrackersOnly: Boolean): Int? {
        val updatedTrack = service.refresh(link.toDbTrack()).toDomainTrack()!!
        insertTrack.await(updatedTrack)
        return if (enhancedTrackersOnly) {
            syncChapterProgressWithTrack.await(link.mangaId, updatedTrack, service)
        } else {
            syncChapterProgressWithTrack.sync(link.mangaId, updatedTrack, service)
        }
    }

    private companion object {
        /** The links whose entry was not in the list at the last refresh. */
        val missing: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    }
    // KMK <--
}
