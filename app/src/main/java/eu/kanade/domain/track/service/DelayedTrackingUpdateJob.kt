package eu.kanade.domain.track.service

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.TimeUnit

class DelayedTrackingUpdateJob(/* KMK --> */ context: Context /* KMK <-- */, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        if (runAttemptCount > 3) {
            return Result.failure()
        }

        val trackChapter = Injekt.get<TrackChapter>()

        val delayedTrackingStore = Injekt.get<DelayedTrackingStore>()

        // KMK -->
        val isDone = withIOContext {
            delayedTrackingStore.getItems()
                .map { item ->
                    logcat(LogPriority.DEBUG) {
                        "Updating delayed track item: ${item.mangaId}, last chapter read: ${item.lastChapterRead}"
                    }
                    trackChapter.awaitQueued(item)
                }
                .all { it }
        }

        // Not by what is left in the queue: that can wait for a login
        return if (isDone) Result.success() else Result.retry()
        // KMK <--
    }

    companion object {
        private const val TAG = "DelayedTrackingUpdate"

        fun setupTask(context: Context) {
            val constraints = Constraints(
                requiredNetworkType = NetworkType.CONNECTED,
            )

            val request = OneTimeWorkRequestBuilder<DelayedTrackingUpdateJob>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
                .addTag(TAG)
                .build()

            context.workManager.enqueueUniqueWork(TAG, ExistingWorkPolicy.REPLACE, request)
        }

        // KMK -->
        /**
         * Sets up the job each time the user logs in, in whatever way, to a service for which something waits. While he
         * is logged out nothing else does it, as the job takes such items for done.
         */
        fun setupTaskAtLogins(context: Context, trackers: List<Tracker>, queue: DelayedTrackingStore): Flow<Boolean> =
            trackers.map { tracker ->
                tracker.isLoggedInFlow
                    .distinctUntilChanged()
                    // As it is when the app starts
                    .drop(1)
                    .filter { isLoggedIn -> isLoggedIn && queue.getItems().any { it.trackerId == tracker.id } }
                    .onEach { setupTask(context) }
            }.merge()
        // KMK <--
    }
}
