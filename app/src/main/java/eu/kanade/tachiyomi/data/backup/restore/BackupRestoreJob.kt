package eu.kanade.tachiyomi.data.backup.restore

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.tachiyomi.data.BackupRestoreStatus
import eu.kanade.tachiyomi.data.backup.BackupNotifier
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.sync.removableItems
import eu.kanade.tachiyomi.data.sync.syncBackupOptions
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.isRunning
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.UUID

class BackupRestoreJob(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val notifier = BackupNotifier(context)

    // KMK -->
    private val backupRestoreStatus: BackupRestoreStatus = Injekt.get()
    // KMK <--

    override suspend fun doWork(): Result {
        val uri = inputData.getString(LOCATION_URI_KEY)?.toUri()
        val options = inputData.getBooleanArray(OPTIONS_KEY)?.let { RestoreOptions.fromBooleanArray(it) }

        if (uri == null || options == null) {
            return Result.failure()
        }

        // KMK -->
        backupRestoreStatus.start()
        // KMK <--

        val isSync = inputData.getBoolean(SYNC_KEY, false)

        setForegroundSafely()

        return try {
            // KMK -->
            val restorer = BackupRestorer(context, notifier, isSync, knownItems = if (isSync) knownItems() else null)
            val isComplete = restorer.restore(uri, options)
            inputData.getString(PENDING_RESTORE_KEY)?.let { restore ->
                rememberItems(restore, restorer.items)
                if (isComplete) onSyncRestored(restore)
            }
            // KMK <--
            Result.success()
        } catch (e: Exception) {
            if (e is CancellationException) {
                notifier.showRestoreError(
                    context.stringResource(MR.strings.restoring_backup_canceled),
                    // KMK -->
                    sync = isSync,
                    // KMK <--
                )
                Result.success()
            } else {
                logcat(LogPriority.ERROR, e)
                notifier.showRestoreError(e.message, /* KMK --> */ sync = isSync /* KMK <-- */)
                Result.failure()
            }
        } finally {
            context.cancelNotification(Notifications.ID_RESTORE_PROGRESS)
            // KMK -->
            backupRestoreStatus.stop()
            // KMK <--
        }
    }

    // KMK -->
    private fun knownItemsKey(restore: String?) = restore?.split(':')?.getOrNull(3)?.ifEmpty { null }

    /** What this device had when the sync began, as the sync stored that before it started this restore */
    private fun knownItems(): Set<String> {
        val key = knownItemsKey(inputData.getString(PENDING_RESTORE_KEY)) ?: return emptySet()
        return Injekt.get<SyncPreferences>().knownItems(key).get()
    }

    /**
     * From now on, a restored item that is missing here was removed. One that couldn't be stored, like a setting of a
     * source that is not installed, never was here.
     */
    private suspend fun rememberItems(restore: String, restored: Set<String>) {
        val knownItemsKey = knownItemsKey(restore) ?: return
        val syncPreferences = Injekt.get<SyncPreferences>()
        val options = syncBackupOptions(syncPreferences.getSyncSettings())
        val itemsHere = with(BackupCreator(context, isAutoBackup = false)) {
            Backup(
                backupManga = emptyList(),
                backupCategories = backupCategories(options),
                backupPreferences = backupAppPreferences(options),
                backupSourcePreferences = backupSourcePreferences(options),
                backupExtensionStores = backupExtensionStores(options),
                backupSavedSearches = backupSavedSearches(options),
                backupFeeds = backupFeeds(options),
            )
        }.removableItems()
        val knownItems = syncPreferences.knownItems(knownItemsKey)
        knownItems.set(knownItems.get() + restored.intersect(itemsHere))
    }

    private fun onSyncRestored(restore: String) {
        val syncPreferences = Injekt.get<SyncPreferences>()
        // Another sync may have brought more in the meantime
        val pendingRestore = syncPreferences.pendingRestore
        if (pendingRestore.get() != restore) return
        pendingRestore.delete()

        val (_, hasChapters, restoreId) = restore.split(':')
        syncPreferences.googleDriveHasChapters.set(hasChapters.toBoolean())
        syncPreferences.lastRestore.set(restoreId)
    }
    // KMK <--

    override suspend fun getForegroundInfo(): ForegroundInfo {
        return ForegroundInfo(
            Notifications.ID_RESTORE_PROGRESS,
            // KMK -->
            notifier.showRestoreProgress(sync = inputData.getBoolean(SYNC_KEY, false)).build(),
            // KMK <--
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    companion object {
        fun isRunning(context: Context): Boolean {
            return context.workManager.isRunning(TAG)
        }

        // KMK -->
        suspend fun awaitFinished(context: Context) {
            context.workManager.getWorkInfosByTagFlow(TAG).first { work -> work.all { it.state.isFinished } }
        }
        // KMK <--

        fun start(
            context: Context,
            uri: Uri,
            options: RestoreOptions,
            sync: Boolean = false,
            // KMK -->
            pendingRestore: String? = null,
            id: UUID = UUID.randomUUID(),
            // KMK <--
        ): /* KMK --> */ Operation /* KMK <-- */ {
            val inputData = workDataOf(
                LOCATION_URI_KEY to uri.toString(),
                SYNC_KEY to sync,
                OPTIONS_KEY to options.asBooleanArray(),
                // KMK -->
                PENDING_RESTORE_KEY to pendingRestore,
                // KMK <--
            )
            val request = OneTimeWorkRequestBuilder<BackupRestoreJob>()
                .addTag(TAG)
                .setInputData(inputData)
                // KMK -->
                .setId(id)
                // KMK <--
                .build()
            return context.workManager.enqueueUniqueWork(TAG, ExistingWorkPolicy.KEEP, request)
        }

        fun stop(context: Context) {
            context.workManager.cancelUniqueWork(TAG)
            // KMK -->
            val backupRestoreStatus: BackupRestoreStatus = Injekt.get()
            runBlocking { backupRestoreStatus.stop() }
            // KMK <--
        }
    }
}

private const val TAG = "BackupRestore"

private const val LOCATION_URI_KEY = "location_uri" // String
private const val SYNC_KEY = "sync" // Boolean
private const val OPTIONS_KEY = "options" // BooleanArray

// KMK -->
private const val PENDING_RESTORE_KEY = "pending_restore" // String
// KMK <--
