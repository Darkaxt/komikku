package eu.kanade.domain.track.interactor

import android.app.Application
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.domain.track.service.DelayedTrackingUpdateJob
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.auto.QuietTracking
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
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.InsertTrack
import tachiyomi.i18n.kmk.KMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class AddTracks(
    private val insertTrack: InsertTrack,
    private val syncChapterProgressWithTrack: SyncChapterProgressWithTrack,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val trackerManager: TrackerManager,
) {

    // TODO: update all trackers based on common data
    // KMK -->
    /** With [QuietTracking] in the context, all goes out with the addition, and nothing to an entry that was there. */
    // KMK <--
    suspend fun bind(tracker: Tracker, item: Track, mangaId: Long) = withNonCancellableContext {
        withIOContext {
            val allChapters = getChaptersByMangaId.await(mangaId)
            val hasReadChapters = allChapters.any { it.read }
            // KMK -->
            QuietTracking.current()?.let { quiet ->
                item.last_chapter_read = maxOf(allChapters.lastReadInARow().toInt(), 0).toDouble()
                item.started_reading_date = if (hasReadChapters) firstReadDate(mangaId) ?: 0L else 0L
                tracker.bind(item, hasReadChapters)
                insertTrack.await(item.toDomainTrack(idRequired = false) ?: return@withIOContext)
                quiet.unsentProgress?.let { sendLater(tracker, mangaId, it) }
                return@withIOContext
            }
            // KMK <--
            tracker.bind(item, hasReadChapters)

            var track = item.toDomainTrack(idRequired = false) ?: return@withIOContext

            insertTrack.await(track)

            // TODO: merge into [SyncChapterProgressWithTrack]?
            // Update chapter progress if newer chapters marked read locally
            if (hasReadChapters) {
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
                        .toDomainTrack(idRequired = false)
                        ?.let { track = it }
                    // KMK <--
                }

                if (track.startDate <= 0) {
                    // KMK -->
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

    /** Like the progress of a chapter that is read offline. */
    private suspend fun sendLater(tracker: Tracker, mangaId: Long, progress: Double) {
        val link = Injekt.get<GetTracks>().await(mangaId).find { it.trackerId == tracker.id } ?: return
        Injekt.get<DelayedTrackingStore>().add(link.id, progress)
        DelayedTrackingUpdateJob.setupTask(Injekt.get<Application>())
    }
    // KMK <--

    suspend fun bindEnhancedTrackers(manga: Manga, source: Source) = withNonCancellableContext {
        withIOContext {
            trackerManager.loggedInTrackers()
                .filterIsInstance<EnhancedTracker>()
                .filter { it.accept(source) }
                .forEach { service ->
                    try {
                        service.match(manga)?.let { track ->
                            track.manga_id = manga.id
                            (service as Tracker).bind(track)
                            insertTrack.await(track.toDomainTrack(idRequired = false)!!)

                            syncChapterProgressWithTrack.await(
                                manga.id,
                                track.toDomainTrack(idRequired = false)!!,
                                service,
                            )
                                // KMK -->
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
