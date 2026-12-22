package com.example.drivesyncfix

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * OS-triggered lightweight worker fired by WorkManager `ContentUriTrigger` when MediaStore
 * (Images, Video, Files) or a supported SAF tree URI notifies a change—even while PhotoBackup's
 * process is dead or in the background.
 *
 * Delegates actual scanning to [SourceFolderReconciliationWorker] so re-arming the trigger
 * never cancels an in-flight scan and burst changes are coalesced cleanly.
 */
class ContentTriggerWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!AutomaticBackupManager.isEnabled(applicationContext)) {
            return@withContext Result.success()
        }
        Log.d("BackgroundBackup", "ContentTriggerWorker fired (uris=${triggeredContentUris.size})")
        BackgroundBackupScheduler.requestReconciliation(applicationContext, reason = "content_uri")
        Result.success()
    }
}

/**
 * Persistent 15-minute fallback worker scheduled via [androidx.work.PeriodicWorkRequest].
 * Survives process death and device reboots, requests reconciliation for selected folders only,
 * and self-heals the OS content-URI trigger if Android ever cleared it.
 */
class PeriodicReconciliationWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!AutomaticBackupManager.isEnabled(applicationContext)) {
            BackgroundBackupScheduler.cancelAll(applicationContext)
            return@withContext Result.success()
        }
        Log.d("BackgroundBackup", "PeriodicReconciliationWorker fired")
        if (!MediaStoreTriggerJobService.isScheduled(applicationContext)) {
            MediaStoreTriggerJobService.schedule(applicationContext)
        }
        BackgroundBackupScheduler.scheduleContentTrigger(applicationContext, replace = false)
        BackgroundBackupScheduler.requestReconciliation(applicationContext, reason = "periodic")
        Result.success()
    }
}

/**
 * Process-independent background reconciliation worker.
 *
 * Runs with NO Activity required and NO network constraint so newly captured photos, videos,
 * and documents are always discovered and queued safely into Room even while offline.
 * Re-arms [ContentTriggerWorker] immediately on a separate unique work name so any media
 * change arriving mid-scan triggers another loop without being lost.
 */
class SourceFolderReconciliationWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {
    companion object {
        private const val TAG = "BackgroundReconcile"
        private const val MAX_DRAIN_PASSES = 5
        private const val CHANNEL = "automatic_upload"
        private const val NOTIFICATION_ID = 1003
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = applicationContext.getSystemService(NotificationManager::class.java)
            if (manager != null && manager.getNotificationChannel(CHANNEL) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Automatic uploads", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setContentTitle("PhotoBackup checking for new files")
            .setContentText("Scanning selected folders")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val appContext = applicationContext
        val reason = inputData.getString(BackgroundBackupScheduler.KEY_REASON) ?: "manual"
        Log.d(TAG, "Worker started reason=$reason id=$id")
        if (!AutomaticBackupManager.isEnabled(appContext)) {
            BackgroundBackupScheduler.cancelAll(appContext)
            return@withContext Result.success()
        }

        val statusPrefs = appContext.getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)
        val manager = AutomaticBackupManager(appContext)
        BackgroundBackupScheduler.markReconcileHeartbeat(appContext)

        // Ensure the WorkManager ContentUriTrigger stays armed without churning an already-armed
        // trigger (prevents immediate self-trigger loops right after startup/reconciliation).
        BackgroundBackupScheduler.scheduleContentTrigger(appContext, replace = false)

        try {
            val account = AuthManager.getLastSignedInAccount(appContext)?.email
            val folderManager = DeviceDriveFolderManager(appContext)
            val cachedFolder = account?.let { folderManager.getCached(it) }
            if (account.isNullOrBlank() || cachedFolder == null || !folderManager.isVerified(account)) {
                val msg = "Account or verified device Drive folder unavailable"
                BackgroundBackupScheduler.saveDetectionError(appContext, msg)
                Log.w(TAG, "Reconciliation skipped: $msg")
                return@withContext Result.success()
            }

            val db = SyncDatabase.getInstance(appContext)
            val selectedFolders = SourceFolderStore(appContext).load()
            if (selectedFolders.isEmpty()) {
                BackgroundBackupScheduler.saveScanResult(appContext, 0, "No source folders selected ($reason)")
                return@withContext Result.success()
            }

            // Validate persisted SAF read grants for selected SAF folders
            val persistedReads = runCatching {
                appContext.contentResolver.persistedUriPermissions
                    .filter { it.isReadPermission }
                    .map { it.uri.toString() }
                    .toSet()
            }.getOrDefault(emptySet())
            val revokedFolders = selectedFolders.filter { !it.uri.isNullOrBlank() && it.uri !in persistedReads }
            if (revokedFolders.isNotEmpty()) {
                Log.w(TAG, "Missing persisted SAF read permission for: ${revokedFolders.joinToString { it.name }}")
            }

            var totalQueued = 0
            var passes = 0
            do {
                BackgroundBackupScheduler.markReconcileHeartbeat(appContext)
                statusPrefs.edit().putBoolean(BackgroundBackupScheduler.KEY_RERUN_NEEDED, false).commit()
                passes++
                manager.pauseEntriesOutsideSelectedFolders(db)
                manager.consolidateQueue(db)
                totalQueued += manager.runBackgroundReconciliation(db)
                val rerunNeeded = statusPrefs.getBoolean(BackgroundBackupScheduler.KEY_RERUN_NEEDED, false)
            } while (rerunNeeded && passes < MAX_DRAIN_PASSES && !isStopped)

            // Schedule the separate network-constrained upload worker if eligible rows exist
            val hasEligible = db.automaticUploadQueueDao().getPending().any { entry ->
                SourceIdentity.belongsToAnySelectedFolder(
                    entry.sourceUri,
                    entry.sourcePath,
                    SourceFolderStore(appContext).load()
                )
            }
            if (hasEligible) {
                AutomaticUploadWorker.enqueue(appContext)
            }

            val permissionNote = if (revokedFolders.isNotEmpty()) {
                " (${revokedFolders.size} folder permission missing)"
            } else {
                ""
            }
            val summary = "[$reason] scanned ${selectedFolders.size} folder(s), queued $totalQueued new$permissionNote"
            BackgroundBackupScheduler.saveScanResult(appContext, totalQueued, summary)
            Log.d(TAG, "Background reconciliation complete: $summary")
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = "Reconciliation failed ($reason): ${e.message ?: e::class.java.simpleName}"
            BackgroundBackupScheduler.saveDetectionError(appContext, msg)
            Log.e(TAG, msg, e)
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        } finally {
            // Self-heal both OS trigger registrations even if an exception occurred
            if (AutomaticBackupManager.isEnabled(appContext)) {
                BackgroundBackupScheduler.scheduleContentTrigger(appContext, replace = false)
                if (!MediaStoreTriggerJobService.isScheduled(appContext)) {
                    MediaStoreTriggerJobService.schedule(appContext)
                }
            }
        }
    }
}
