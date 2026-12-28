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
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipException
import kotlin.time.Duration.Companion.minutes

class SyncDataJob(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val notifier = SyncNotifier(context)

    // KMK -->
    private val syncStatus: SyncStatus = Injekt.get()

    private val isAutomatic = tags.contains(TAG_AUTO)

    // Kept with the job, as Android can end the app between two tries
    private val failedConnections = Injekt.get<SyncPreferences>()
        .failedConnections(if (WORK_NAME_TRIGGERED in tags) WORK_NAME_TRIGGERED else WORK_NAME_SCHEDULED)

    override suspend fun doWork(): Result {
        val result = syncWhenPossible()
        // The next run of the schedule has the same id, but its tries are its own
        if (isAutomatic && result != Result.retry()) failedConnections.delete()
        return result
    }

    private suspend fun syncWhenPossible(): Result {
        if (isAutomatic) {
            if (!Injekt.get<SyncPreferences>().isSyncEnabled()) return Result.success()
            if (!context.isOnline()) return Result.retry()
        }

        val startedAt = SystemClock.elapsedRealtimeNanos()
        // One sync at a time, from reading the library to storing it, as two would overwrite each other's result
        return syncMutex.withLock {
            // Another sync may have done this one's work while it waited
            val isCovered = when {
                WORK_NAME_TRIGGERED in tags -> triggersCovered > 0 && triggersCovered == triggers.get()
                isAutomatic -> lastSyncBegan > startedAt
                else -> false
            }
            if (isCovered) return@withLock Result.success()
            // The restore reads the file that a sync writes, and marks entries that a sync resets
            withTimeoutOrNull(RESTORE_TIMEOUT) { BackupRestoreJob.awaitFinished(context) }
                ?: return@withLock Result.retry()
            sync()
        }
    }

    private suspend fun sync(): Result {
        return try {
            syncStatus.start()
            setForegroundSafely()

            val began = SystemClock.elapsedRealtimeNanos()
            val triggersBefore = triggers.get()
            if (SyncManager(context).syncData()) {
                lastSyncBegan = began
                triggersCovered = triggersBefore
            }
            Result.success()
        } catch (e: CancellationException) {
            // The network went away or the user stopped it, which is no error to report
            throw e
        } catch (_: RestoreDeclinedException) {
            // The next try waits for the other restore
            Result.retry()
        } catch (e: Exception) {
            // A request that was under way when the job was stopped fails in its own way
            currentCoroutineContext().ensureActive()
            logcat(LogPriority.ERROR, e)
            val isOnline = context.isOnline()
            val failures = failedConnectionsOf(id, failedConnections.get())
            if (isAutomatic && isWorthRetrying(e, isOnline, failures)) {
                if (isOnline) failedConnections.set("$id:${failures + 1}")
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

        // These start again with the app, after which a sync that waited is done rather than taken for covered

        /** How often a sync was asked for, each time after what it is for was saved */
        private val triggers = AtomicLong()

        /** How many of [triggers] there were when the last sync that went through began to read the library */
        @Volatile
        private var triggersCovered = 0L

        /** When that sync began */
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

            triggers.incrementAndGet()
            // One that hasn't begun yet will also bring what there is to sync now. One that is running may not, so
            // another follows it.
            synchronized(triggers) {
                val isWaiting = wm.getWorkInfosForUniqueWork(WORK_NAME_TRIGGERED).get()
                    .any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
                if (isWaiting) return
                val request = OneTimeWorkRequestBuilder<SyncDataJob>()
                    .addTag(TAG_JOB)
                    .addTag(TAG_AUTO)
                    .addTag(WORK_NAME_TRIGGERED)
                    .waitForNetwork()
                    .build()
                wm.enqueueUniqueWork(WORK_NAME_TRIGGERED, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
            }
            // KMK <--
        }

        // KMK -->
        /** Drops all automatic syncs, for when syncing is turned off. */
        fun cancelAutomatic(context: Context) {
            context.workManager.cancelUniqueWork(WORK_NAME_SCHEDULED)
            context.workManager.cancelUniqueWork(WORK_NAME_TRIGGERED)
        }
        // KMK <--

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
 * only the tries with one are limited, by [failedConnections]. A transfer that breaks off is a plain [IOException].
 * An answer of the server, like a refused sign-in, or a damaged file would be the same again.
 */
internal fun isWorthRetrying(e: Throwable, isOnline: Boolean, failedConnections: Int): Boolean {
    val causes = generateSequence(e) { it.cause }.toList()
    return causes.any { it is IOException } &&
        causes.none { it is HttpResponseException || it is ZipException } &&
        (!isOnline || failedConnections < MAX_RETRIES)
}

/** The count in [stored], which is "id:count", if it is that of the sync [id]. */
internal fun failedConnectionsOf(id: UUID, stored: String): Int {
    return stored.substringAfter("$id:", "").toIntOrNull() ?: 0
}
// KMK <--
