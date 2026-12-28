package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkQuery
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import com.google.api.client.http.HttpResponseException
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.tachiyomi.data.SyncStatus
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreJob
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.isOnline
import eu.kanade.tachiyomi.util.system.isRunning
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes

class SyncDataJob(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val notifier = SyncNotifier(context)

    // KMK -->
    private val syncStatus: SyncStatus = Injekt.get()

    private val isAutomatic = tags.contains(TAG_AUTO)

    override suspend fun doWork(): Result {
        if (isAutomatic && !context.isOnline()) return Result.retry()

        val requestedAt = SystemClock.elapsedRealtimeNanos()
        // One sync at a time, from reading the library to storing it, as two would overwrite each other's result
        return syncMutex.withLock {
            // A sync that began after this one was asked for has already covered it
            if (isAutomatic && lastSyncBegan > requestedAt) return@withLock Result.success()
            // The restore reads the file that a sync writes, and marks entries that a sync resets
            withTimeoutOrNull(RESTORE_TIMEOUT) { BackupRestoreJob.awaitFinished(context) }
            sync()
        }
    }

    private suspend fun sync(): Result {
        return try {
            syncStatus.start()
            setForegroundSafely()

            val began = SystemClock.elapsedRealtimeNanos()
            if (SyncManager(context).syncData()) lastSyncBegan = began
            Result.success()
        } catch (e: CancellationException) {
            // The network went away or the user stopped it, which is no error to report
            throw e
        } catch (e: Exception) {
            // A request that was under way when the job was stopped fails in its own way
            currentCoroutineContext().ensureActive()
            logcat(LogPriority.ERROR, e)
            if (isAutomatic && isWorthRetrying(e, context.isOnline(), runAttemptCount)) {
                Result.retry()
            } else {
                notifier.showSyncError(e.message)
                Result.success() // try again next time
            }
        } finally {
            withContext(NonCancellable) { syncStatus.stop() }
        }
    }
    // KMK <--

    override suspend fun getForegroundInfo(): ForegroundInfo {
        return ForegroundInfo(
            Notifications.ID_SYNC_PROGRESS,
            notifier.showSyncProgress().build(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    companion object {
        /* KMK --> */ const /* KMK <-- */ val TAG_JOB = "SyncDataJob"
        private const val TAG_AUTO = "$TAG_JOB:auto"
        const val TAG_MANUAL = "$TAG_JOB:manual"

        // KMK -->
        // The schedule and the syncs after a chapter or an app start need names of their own, as work that waits
        // under a name keeps any other from being added
        private const val WORK_NAME_SCHEDULED = "$TAG_JOB:scheduled"
        private const val WORK_NAME_TRIGGERED = "$TAG_JOB:triggered"

        private val RESTORE_TIMEOUT = 5.minutes

        private val syncMutex = Mutex()

        /** When the last sync that went through began to read the library */
        @Volatile
        private var lastSyncBegan = 0L
        // KMK <--

        fun isRunning(context: Context): Boolean {
            return context.workManager.isRunning(TAG_JOB)
        }

        // KMK -->
        /**
         * Lets an automatic sync wait for a network. Retrying without one would wake the device each time, and the
         * growing pauses between the tries would hold back the sync once there is a network again.
         *
         * Android 8 can only wait for a network with internet, which a server at home may not have, so there it retries.
         */
        private fun <B : WorkRequest.Builder<B, *>> B.waitForNetwork(): B {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return this
            val networkRequest = NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            return setConstraints(
                Constraints.Builder().setRequiredNetworkRequest(networkRequest, NetworkType.CONNECTED).build(),
            )
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
        }

        /**
         * Moves work from before the schedule and the triggered syncs had their own names.
         */
        fun replaceOldWork(context: Context, syncEnabled: Boolean) {
            val wm = context.workManager
            val oldWork = wm.getWorkInfosForUniqueWork(TAG_AUTO).get().filterNot { it.state.isFinished }
            if (oldWork.isEmpty()) return
            wm.cancelUniqueWork(TAG_AUTO)
            if (syncEnabled && oldWork.any { it.periodicityInfo == null }) startNow(context)
        }
        // KMK <--

        fun setupTask(context: Context, prefInterval: Int? = null) {
            val syncPreferences = Injekt.get<SyncPreferences>()
            val interval = prefInterval ?: syncPreferences.syncInterval().get()

            if (interval > 0) {
                val request = PeriodicWorkRequestBuilder<SyncDataJob>(
                    interval.toLong(),
                    TimeUnit.MINUTES,
                    10,
                    TimeUnit.MINUTES,
                )
                    .addTag(TAG_JOB)
                    .addTag(TAG_AUTO)
                    // KMK -->
                    .waitForNetwork()
                    // KMK <--
                    .build()

                context.workManager.enqueueUniquePeriodicWork(
                    // KMK -->
                    WORK_NAME_SCHEDULED,
                    // KMK <--
                    ExistingPeriodicWorkPolicy.UPDATE,
                    request,
                )
            } else {
                context.workManager.cancelUniqueWork(/* KMK --> */ WORK_NAME_SCHEDULED /* KMK <-- */)
            }
        }

        fun startNow(context: Context, manual: Boolean = false) {
            val wm = context.workManager
            // KMK -->
            if (manual) {
                // Already running either as a scheduled or manual job
                if (wm.isRunning(TAG_JOB)) return
                val request = OneTimeWorkRequestBuilder<SyncDataJob>()
                    .addTag(TAG_JOB)
                    .addTag(TAG_MANUAL)
                    .build()
                wm.enqueueUniqueWork(TAG_MANUAL, ExistingWorkPolicy.KEEP, request)
                return
            }

            // One that hasn't begun yet will also bring what there is to sync now. One that is running may not, so
            // another follows it.
            val isWaiting = wm.getWorkInfosForUniqueWork(WORK_NAME_TRIGGERED).get()
                .any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
            if (isWaiting) return
            val request = OneTimeWorkRequestBuilder<SyncDataJob>()
                .addTag(TAG_JOB)
                .addTag(TAG_AUTO)
                .waitForNetwork()
                .build()
            wm.enqueueUniqueWork(WORK_NAME_TRIGGERED, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
            // KMK <--
        }

        fun stop(context: Context) {
            // KMK -->
            val syncPreferences = Injekt.get<SyncPreferences>()
            val syncEnabled = syncPreferences.isSyncEnabled()
            // KMK <--
            val wm = context.workManager
            val workQuery = WorkQuery.Builder.fromTags(listOf(TAG_JOB, TAG_AUTO, TAG_MANUAL))
                .addStates(listOf(WorkInfo.State.RUNNING))
                .build()
            wm.getWorkInfos(workQuery).get()
                // Should only return one work but just in case
                .forEach {
                    wm.cancelWorkById(it.id)
                    // KMK -->
                    val syncStatus: SyncStatus = Injekt.get()
                    runBlocking { syncStatus.stop() }
                    // KMK <--

                    // Re-enqueue cancelled scheduled work
                    if (/* KMK --> */ syncEnabled /* KMK <-- */ && it.tags.contains(TAG_AUTO)) {
                        setupTask(context)
                    }
                }
        }
    }
}

// KMK -->
private const val MAX_RETRIES = 5

/**
 * Whether [e] comes from the connection, so that the same sync can work later. Without a network it waits for one, so
 * only the tries with one are limited. An answer of the server, like a refused sign-in, would be the same again.
 */
internal fun isWorthRetrying(e: Throwable, isOnline: Boolean, previousAttempts: Int): Boolean {
    val causes = generateSequence(e) { it.cause }.toList()
    return when {
        causes.any { it is HttpResponseException } -> false
        !isOnline -> causes.any { it is IOException }
        previousAttempts >= MAX_RETRIES -> false
        else -> causes.any { it is SocketException || it is SocketTimeoutException || it is UnknownHostException }
    }
}
// KMK <--
