package eu.kanade.domain.track.interactor

import android.app.Application
import eu.kanade.domain.track.model.entry
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.auto.QuietTracking
import eu.kanade.tachiyomi.data.track.auto.TrackLinks
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.util.system.toast
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.interactor.InsertTrack
import tachiyomi.i18n.kmk.KMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class AddTracks(
    private val insertTrack: InsertTrack,
    private val syncChapterProgressWithTrack: SyncChapterProgressWithTrack,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val trackerManager: TrackerManager,
    // KMK -->
    private val trackLinks: TrackLinks,
    // KMK <--
) {

    // TODO: update all trackers based on common data
    // KMK -->
    /**
     * With [QuietTracking] in the context, all goes out with the addition, and nothing to an entry that was there.
     * To be called in [eu.kanade.tachiyomi.data.track.auto.withTrackLock].
     */
    // KMK <--
    suspend fun bind(tracker: Tracker, item: Track, mangaId: Long) = withNonCancellableContext {
        // KMK -->
        trackLinks.changeLocked(mangaId, tracker.id) { link(tracker, item, mangaId) }
    }

    private suspend fun link(tracker: Tracker, item: Track, mangaId: Long) {
        // KMK <--
        withIOContext {
            val allChapters = getChaptersByMangaId.await(mangaId)
            val hasReadChapters = allChapters.any { it.read }
            // KMK -->
            if (QuietTracking.isOn()) {
                item.last_chapter_read = maxOf(allChapters.lastReadInARow().toInt(), 0).toDouble()
                item.started_reading_date = if (hasReadChapters) firstReadDate(mangaId) ?: 0L else 0L
                tracker.bind(item, hasReadChapters)
                insertTrack.await(item.toDomainTrack(idRequired = false) ?: return@withIOContext)
                return@withIOContext
            }
            // KMK <--
            tracker.bind(item, hasReadChapters)

            var track = item.toDomainTrack(idRequired = false) ?: return@withIOContext

            insertTrack.await(track)

            // TODO: merge into [SyncChapterProgressWithTrack]?
            // Update chapter progress if newer chapters marked read locally
            if (hasReadChapters) {
                // KMK -->
                // One without a day is the user's own too. It is not stored, so [track] doesn't know of it.
                var isStartDatePartial = item.is_start_date_partial
                // KMK <--
                val latestLocalReadChapterNumber = /* KMK --> */ allChapters.lastReadInARow() /* KMK <-- */

                if (latestLocalReadChapterNumber > track.lastChapterRead) {
                    /* KMK -->
                    // This code causes issue NOT settings remote-track's status
                    track = track.copy(
                        lastChapterRead = latestLocalReadChapterNumber,
                    )
                    KMK <-- */
                    tracker.setRemoteLastChapterRead(track.toDbTrack(), latestLocalReadChapterNumber.toInt())
                        // KMK -->
                        // The last chapter reads the dates again
                        .also { if (it.is_start_date_partial) isStartDatePartial = true }
                        .toDomainTrack(idRequired = false)
                        ?.let { track = it }
                    // KMK <--
                }

                // KMK -->
                if (track.startDate <= 0 && !isStartDatePartial) {
                    firstReadDate(mangaId)?.let { startDate ->
                        // KMK <--
                        track = track.copy(
                            startDate = startDate,
                        )
                        tracker.setRemoteStartDate(track.toDbTrack(), startDate)
                    }
                }
            }

            syncChapterProgressWithTrack.await(mangaId, track, tracker)
                // KMK -->
                ?.let {
                    val context = Injekt.get<Application>()
                    withUIContext {
                        context.toast(context.stringResource(KMR.strings.sync_progress_from_trackers_up_to_chapter, it))
                    }
                }
            // KMK <--
        }
    }

    // KMK -->
    private fun List<Chapter>.lastReadInARow(): Double =
        sortedBy { it.chapterNumber }.takeWhile { it.read }.lastOrNull()?.chapterNumber ?: -1.0

    private suspend fun firstReadDate(mangaId: Long): Long? =
        Injekt.get<GetHistory>().await(mangaId).mapNotNull { it.readAt?.time?.takeIf { time -> time > 0 } }.minOrNull()
    // KMK <--

    suspend fun bindEnhancedTrackers(manga: Manga, source: Source) = withNonCancellableContext {
        withIOContext {
            trackerManager.loggedInTrackers()
                .filterIsInstance<EnhancedTracker>()
                .filter { it.accept(source) }
                .forEach { service ->
                    try {
                        // KMK -->
                        val trackerId = (service as Tracker).id
                        val before = trackLinks.find(manga.id, trackerId)
                        // KMK <--
                        service.match(manga)?.let { track ->
                            track.manga_id = manga.id
                            // KMK -->
                            trackLinks.change(manga.id, trackerId) { link ->
                                // Linked or unlinked in another way while the service was asked
                                if (link?.entry != before?.entry) return@change null
                                // KMK <--
                                service.bind(track)
                                insertTrack.await(track.toDomainTrack(idRequired = false)!!)

                                syncChapterProgressWithTrack.await(
                                    manga.id,
                                    track.toDomainTrack(idRequired = false)!!,
                                    service,
                                )
                                // KMK -->
                            }
                                ?.let {
                                    val context = Injekt.get<Application>()
                                    withUIContext {
                                        context.toast(context.stringResource(KMR.strings.sync_progress_from_trackers_up_to_chapter, it))
                                    }
                                }
                            // KMK <--
                        }
                    } catch (e: Exception) {
                        logcat(
                            LogPriority.WARN,
                            e,
                        ) { "Could not match manga: ${manga.title} with service $service" }
                    }
                }
        }
    }
}
