package eu.kanade.tachiyomi.data.track

import android.app.Application
import androidx.annotation.CallSuper
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.auto.AutoTrackRemovals
import eu.kanade.tachiyomi.data.track.auto.withTrackLock
import eu.kanade.tachiyomi.data.track.model.TrackMangaMetadata
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okhttp3.OkHttpClient
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.track.interactor.InsertTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import tachiyomi.domain.track.model.Track as DomainTrack

abstract class BaseTracker(
    override val id: Long,
    override val name: String,
) : Tracker {

    val trackPreferences: TrackPreferences by injectLazy()
    val networkService: NetworkHelper by injectLazy()
    private val addTracks: AddTracks by injectLazy()
    private val insertTrack: InsertTrack by injectLazy()

    // KMK -->
    private val autoTrackRemovals: AutoTrackRemovals by injectLazy()
    private val delayedTrackingStore: DelayedTrackingStore by injectLazy()
    // KMK <--

    override val client: OkHttpClient
        get() = networkService.client

    // Application and remote support for reading dates
    override val supportsReadingDates: Boolean = false

    override val supportsPrivateTracking: Boolean = false

    // TODO: Store all scores as 10 point in the future maybe?
    override fun get10PointScore(track: DomainTrack): Double {
        return track.score
    }

    override fun indexToScore(index: Int): Double {
        return index.toDouble()
    }

    @CallSuper
    override fun logout() {
        trackPreferences.setCredentials(this, "", "")
    }

    override val isLoggedIn: Boolean
        get() = getUsername().isNotEmpty() &&
            getPassword().isNotEmpty()

    override val isLoggedInFlow: Flow<Boolean> by lazy {
        combine(
            trackPreferences.trackUsername(this).changes(),
            trackPreferences.trackPassword(this).changes(),
        ) { username, password ->
            username.isNotEmpty() && password.isNotEmpty()
        }
    }

    override fun getUsername() = trackPreferences.trackUsername(this).get()

    override fun getPassword() = trackPreferences.trackPassword(this).get()

    override fun saveCredentials(username: String, password: String) {
        trackPreferences.setCredentials(this, username, password)
    }

    override suspend fun register(item: Track, mangaId: Long) {
        item.manga_id = mangaId
        try {
            // KMK -->
            withTrackLock(mangaId, id) {
                addTracks.bind(this, item, mangaId)
                autoTrackRemovals.forget(mangaId, id)
            }
            // KMK <--
        } catch (e: Throwable) {
            withUIContext { Injekt.get<Application>().toast(e.message) }
        }
    }

    override suspend fun setRemoteStatus(track: Track, status: Long) {
        track.status = status
        if (track.status == getCompletionStatus() && track.total_chapters != 0L) {
            track.last_chapter_read = track.total_chapters.toDouble()
        }
        updateRemote(track)
    }

    override suspend fun setRemoteLastChapterRead(track: Track, chapterNumber: Int): /* KMK --> */ Track /* KMK <-- */ {
        if (
            track.last_chapter_read == 0.0 &&
            track.last_chapter_read < chapterNumber &&
            track.status != getRereadingStatus()
        ) {
            track.status = getReadingStatus()
        }
        track.last_chapter_read = chapterNumber.toDouble()
        if (track.total_chapters != 0L && track.last_chapter_read.toLong() == track.total_chapters) {
            track.status = getCompletionStatus()
            /* KMK --> */ finishToday(track) /* KMK <-- */
        }
        updateRemote(track)
        // KMK -->
        return track
        // KMK <--
    }

    override suspend fun setRemoteScore(track: Track, scoreString: String) {
        track.score = indexToScore(getScoreList().indexOf(scoreString))
        /* KMK --> */ withContext(EditedByUser.SCORE) { updateRemote(track) } /* KMK <-- */
    }

    override suspend fun setRemoteStartDate(track: Track, epochMillis: Long) {
        track.started_reading_date = epochMillis
        /* KMK --> */ withContext(EditedByUser.START_DATE) { updateRemote(track) } /* KMK <-- */
    }

    override suspend fun setRemoteFinishDate(track: Track, epochMillis: Long) {
        track.finished_reading_date = epochMillis
        /* KMK --> */ withContext(EditedByUser.FINISH_DATE) { updateRemote(track) } /* KMK <-- */
    }

    override suspend fun setRemotePrivate(track: Track, private: Boolean) {
        track.private = private
        updateRemote(track)
    }

    override suspend fun getMangaMetadata(track: DomainTrack): TrackMangaMetadata {
        throw NotImplementedError("Not implemented.")
    }

    // SY -->
    override suspend fun searchById(id: String): TrackSearch? {
        throw NotImplementedError("Not implemented.")
    }
    // SY <--

    // KMK -->
    /** The status for a title that is not in the user's list yet, by the progress it is added with. */
    protected fun newStatus(track: Track, hasReadChapters: Boolean, notStarted: Long): Long = when {
        !hasReadChapters -> notStarted
        track.total_chapters > 0L && track.last_chapter_read.toLong() == track.total_chapters -> getCompletionStatus()
        else -> getReadingStatus()
    }

    /** Gives today as the start date, only when the account is known to have none. */
    protected suspend fun startToday(track: Track) {
        if (readDates(track) && track.started_reading_date == 0L && !track.is_start_date_partial) {
            track.started_reading_date = System.currentTimeMillis()
            track.is_start_date_new = true
        }
    }

    /** Gives today as the finish date, only when the account is known to have none. */
    protected suspend fun finishToday(track: Track) {
        if (readDates(track) && track.finished_reading_date == 0L && !track.is_finish_date_partial) {
            track.finished_reading_date = System.currentTimeMillis()
            track.is_finish_date_new = true
        }
    }

    /**
     * Takes over the dates of the account: the ones here can be older, and don't tell a date without a day from none.
     * Asks for them only when [track] is not what the account just said, as a second answer can be about newer progress
     * than the one that is about to be sent.
     *
     * @return false when they can't be read
     */
    private suspend fun readDates(track: Track): Boolean {
        if (!supportsReadingDates) return false
        if (track.is_just_read) return true
        val account = try {
            // A copy, as all of it is changed
            refresh(track.toDomainTrack(idRequired = false)!!.toDbTrack())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Could not read the dates of the account, id=$id" }
            return false
        }
        track.started_reading_date = account.started_reading_date
        track.is_start_date_partial = account.is_start_date_partial
        track.finished_reading_date = account.finished_reading_date
        track.is_finish_date_partial = account.is_finish_date_partial
        return true
    }
    // KMK <--

    private suspend fun updateRemote(track: Track): Unit = withIOContext {
        try {
            update(track)
            // KMK -->
            if (EditedByUser.PROGRESS.isOn()) delayedTrackingStore.removeAll(track.manga_id, id)
            // KMK <--
            track.toDomainTrack(idRequired = false)?.let {
                insertTrack.await(it)
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to update remote track data id=$id" }
            withUIContext { Injekt.get<Application>().toast(e.message) }
        }
    }
}
