package com.example.drivesyncfix

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/**
 * Schedules OS-persistent background automatic-backup detection using AndroidX WorkManager:
 *
 * 1. [CONTENT_TRIGGER_WORK]: One-time OS JobScheduler ContentUriTrigger request watching
 *    MediaStore (Images, Video, Files) and eligible SAF tree URIs. Works without any Activity
 *    and after process death (subject to OEM restrictions and Android force-stop).
 * 2. [RECONCILE_WORK]: Process-independent [SourceFolderReconciliationWorker] that scans
 *    only currently selected folders, applies New Files Only baseline rules, inserts new
 *    revisions atomically into Room, and enqueues [AutomaticUploadWorker].
 * 3. [PERIODIC_RECONCILE_WORK]: Persistent 15-minute [PeriodicWorkRequest] fallback that
 *    survives process death and device reboot and self-heals the content trigger if dropped.
 *
 * None of these detection jobs require network connectivity. Detection and upload are
 * completely decoupled so offline files queue safely and upload when connectivity returns.
 */
object BackgroundBackupScheduler {
    private const val TAG = "BackgroundBackup"

    const val CONTENT_TRIGGER_WORK = "automatic_backup_content_trigger"
    const val RECONCILE_WORK = "automatic_backup_reconcile"
    const val PERIODIC_RECONCILE_WORK = "automatic_backup_periodic_reconcile"

    const val KEY_REASON = "trigger_reason"
    const val KEY_RERUN_NEEDED = "reconcile_rerun_needed"
    const val KEY_LAST_RECONCILE_HEARTBEAT_AT = "last_reconcile_heartbeat_at"
    const val KEY_LAST_SCAN_AT = "last_background_scan_at"
    const val KEY_LAST_SCAN_SUMMARY = "last_background_scan_summary"
    const val KEY_LAST_SCAN_QUEUED = "last_background_scan_queued"
    const val KEY_LAST_DETECTION_ERROR = "last_background_detection_error"
    const val KEY_TRIGGER_URIS_COUNT = "trigger_uris_count"
    const val KEY_SAF_TRIGGER_FALLBACK = "saf_trigger_fallback"

    internal const val PERIODIC_INTERVAL_MINUTES = 15L
    internal const val CONTENT_UPDATE_DELAY_SECONDS = 1L
    internal const val CONTENT_MAX_DELAY_SECONDS = 5L
    internal const val MAX_SAF_TRIGGERS = 8
    internal const val STALE_RECONCILE_MS = 2L * 60L * 1000L
    internal const val MAX_RECONCILE_ATTEMPTS_BEFORE_REPLACE = 2

    data class ReadinessStatus(
        val enabled: Boolean,
        val newFilesOnly: Boolean,
        val baselinedFolderCount: Int,
        val ignoringBatteryOptimizations: Boolean,
        val jobSchedulerArmed: Boolean,
        val jobSchedulerState: String,
        val jobSchedulerUriCount: Int,
        val jobSchedulerFallback: Boolean,
        val lastJobTriggerAt: Long,
        val lastJobTriggerUris: String?,
        val periodicState: String,
        val periodicScheduled: Boolean,
        val contentTriggerState: String,
        val contentTriggerRegistered: Boolean,
        val monitoredUriCount: Int,
        val safTriggerFallback: Boolean,
        val validSafPermissions: Int,
        val totalSafFolders: Int,
        val lastScanAt: Long,
        val lastScanSummary: String?,
        val lastSuccessName: String?,
        val lastDetectionError: String?
    )

    internal fun mediaStoreTriggerUris(): List<Uri> = listOf(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        MediaStore.Files.getContentUri("external")
    )

    /**
     * Collects selected SAF tree URIs that have a valid persisted read permission.
     * Note: not all SAF providers emit reliable ContentResolver notifications, so
     * MediaStore triggers and periodic SAF reconciliation remain active alongside them.
     */
    internal fun eligibleSafTriggerUris(
        context: Context,
        selectedFolders: List<SourceFolder>,
        persistedReadUrisOverride: Set<String>? = null
    ): List<Uri> {
        val persistedReads = persistedReadUrisOverride ?: runCatching {
            context.contentResolver.persistedUriPermissions
                .filter { it.isReadPermission }
                .map { it.uri.toString() }
                .toSet()
        }.getOrDefault(emptySet())

        return selectedFolders
            .mapNotNull { it.uri?.takeIf { u -> u.startsWith("content://") } }
            .distinct()
            .filter { it in persistedReads }
            .take(MAX_SAF_TRIGGERS)
            .map(Uri::parse)
    }

    internal fun buildContentTriggerRequest(
        mediaUris: List<Uri>,
        safUris: List<Uri>
    ): OneTimeWorkRequest {
        val constraintsBuilder = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
            .setTriggerContentUpdateDelay(CONTENT_UPDATE_DELAY_SECONDS, TimeUnit.SECONDS)
            .setTriggerContentMaxDelay(CONTENT_MAX_DELAY_SECONDS, TimeUnit.SECONDS)

        for (uri in mediaUris) {
            constraintsBuilder.addContentUriTrigger(uri, /* triggerForDescendants = */ true)
        }
        for (uri in safUris) {
            constraintsBuilder.addContentUriTrigger(uri, /* triggerForDescendants = */ true)
        }

        return OneTimeWorkRequestBuilder<ContentTriggerWorker>()
            .setConstraints(constraintsBuilder.build())
            .addTag(CONTENT_TRIGGER_WORK)
            .build()
    }

    internal fun buildPeriodicReconcileRequest(): PeriodicWorkRequest {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
            .build()
        return PeriodicWorkRequestBuilder<PeriodicReconciliationWorker>(
            PERIODIC_INTERVAL_MINUTES,
            TimeUnit.MINUTES
        )
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .addTag(PERIODIC_RECONCILE_WORK)
            .build()
    }

    internal fun buildReconcileRequest(reason: String): OneTimeWorkRequest {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
            .build()
        return OneTimeWorkRequestBuilder<SourceFolderReconciliationWorker>()
            .setInputData(workDataOf(KEY_REASON to reason))
            .setConstraints(constraints)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .addTag(RECONCILE_WORK)
            .build()
    }

    /**
     * Schedules direct JobScheduler MediaStore trigger, WorkManager ContentUriTrigger,
     * and the 15-minute periodic fallback.
     * Safe to call repeatedly from Application startup, toggle enablement, boot, or folder updates.
     */
    fun scheduleAll(
        context: Context,
        replaceContentTrigger: Boolean = false,
        workManager: WorkManager = WorkManager.getInstance(context)
    ) {
        val appContext = context.applicationContext
        if (!AutomaticBackupManager.isEnabled(appContext)) {
            Log.d(TAG, "scheduleAll skipped because automatic backup is disabled")
            return
        }
        MediaStoreTriggerJobService.schedule(appContext)
        schedulePeriodicFallback(appContext, workManager)
        scheduleContentTrigger(appContext, replace = replaceContentTrigger, workManager = workManager)
    }

    fun schedulePeriodicFallback(
        context: Context,
        workManager: WorkManager = WorkManager.getInstance(context)
    ) {
        runCatching {
            workManager.enqueueUniquePeriodicWork(
                PERIODIC_RECONCILE_WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                buildPeriodicReconcileRequest()
            )
            Log.d(TAG, "Periodic 15-min background reconciliation scheduled (KEEP)")
        }.onFailure {
            Log.e(TAG, "Failed scheduling periodic reconciliation", it)
            saveDetectionError(context, "Periodic schedule failed: ${it.message ?: it::class.java.simpleName}")
        }
    }

    /**
     * Arms the OS-level ContentUriTrigger one-time job watching MediaStore and valid SAF tree URIs.
     * Uses `REPLACE` when re-arming from [SourceFolderReconciliationWorker] (safe because it is a
     * different unique work name!) or when selected source folders change.
     */
    fun scheduleContentTrigger(
        context: Context,
        replace: Boolean,
        workManager: WorkManager = WorkManager.getInstance(context)
    ) {
        val appContext = context.applicationContext
        if (!AutomaticBackupManager.isEnabled(appContext)) return

        val policy = if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        val mediaUris = mediaStoreTriggerUris()
        val selectedFolders = SourceFolderStore(appContext).load()
        val safUris = eligibleSafTriggerUris(appContext, selectedFolders)
        val statusPrefs = appContext.getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)

        try {
            val request = buildContentTriggerRequest(mediaUris, safUris)
            workManager.enqueueUniqueWork(CONTENT_TRIGGER_WORK, policy, request)
            statusPrefs.edit()
                .putInt(KEY_TRIGGER_URIS_COUNT, mediaUris.size + safUris.size)
                .putBoolean(KEY_SAF_TRIGGER_FALLBACK, false)
                .apply()
            Log.d(TAG, "ContentUriTrigger armed policy=$policy media=${mediaUris.size} saf=${safUris.size}")
        } catch (e: Exception) {
            // Fallback to MediaStore-only triggers if an OEM/provider rejects a SAF URI
            Log.w(TAG, "SAF ContentUriTrigger rejected; falling back to MediaStore-only triggers", e)
            runCatching {
                val fallbackRequest = buildContentTriggerRequest(mediaUris, emptyList())
                workManager.enqueueUniqueWork(CONTENT_TRIGGER_WORK, policy, fallbackRequest)
                statusPrefs.edit()
                    .putInt(KEY_TRIGGER_URIS_COUNT, mediaUris.size)
                    .putBoolean(KEY_SAF_TRIGGER_FALLBACK, true)
                    .apply()
            }.onFailure { fallbackErr ->
                Log.e(TAG, "Failed arming MediaStore ContentUriTrigger", fallbackErr)
                saveDetectionError(appContext, "Content trigger registration failed: ${fallbackErr.message ?: fallbackErr::class.java.simpleName}")
            }
        }
    }

    /**
     * Decides whether a new reconciliation request should `KEEP` an actively running fresh
     * worker (relying on [KEY_RERUN_NEEDED]) or `REPLACE` a missing/stale/stuck/retried worker
     * so triggers can NEVER be silently dropped behind a zombie `RUNNING` WorkSpec.
     */
    internal fun chooseReconcilePolicy(
        existingInfos: List<WorkInfo>,
        lastHeartbeatAtMs: Long,
        nowMs: Long
    ): ExistingWorkPolicy {
        val activeRunning = existingInfos.firstOrNull { it.state == WorkInfo.State.RUNNING }
            ?: return ExistingWorkPolicy.REPLACE
        val heartbeatFresh = lastHeartbeatAtMs > 0L && (nowMs - lastHeartbeatAtMs) < STALE_RECONCILE_MS
        val healthyAttempts = activeRunning.runAttemptCount < MAX_RECONCILE_ATTEMPTS_BEFORE_REPLACE
        return if (heartbeatFresh && healthyAttempts) {
            ExistingWorkPolicy.KEEP
        } else {
            ExistingWorkPolicy.REPLACE
        }
    }

    /**
     * Requests a background reconciliation scan without losing bursts that arrive mid-scan
     * AND without getting permanently blocked behind a stale/stuck `RUNNING` WorkSpec.
     * Persists [KEY_RERUN_NEEDED] so an actively running healthy worker loops once more.
     */
    fun requestReconciliation(
        context: Context,
        reason: String,
        workManager: WorkManager = WorkManager.getInstance(context),
        waitForEnqueue: Boolean = false
    ) {
        val appContext = context.applicationContext
        val statusPrefs = appContext.getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)
        statusPrefs.edit()
            .putBoolean(KEY_RERUN_NEEDED, true)
            .commit()

        val existingInfos = runCatching {
            workManager.getWorkInfosForUniqueWork(RECONCILE_WORK).get()
        }.getOrDefault(emptyList())
        val lastHeartbeat = statusPrefs.getLong(KEY_LAST_RECONCILE_HEARTBEAT_AT, 0L)
        val policy = chooseReconcilePolicy(existingInfos, lastHeartbeat, System.currentTimeMillis())

        val operation = workManager.enqueueUniqueWork(
            RECONCILE_WORK,
            policy,
            buildReconcileRequest(reason)
        )
        if (waitForEnqueue) {
            operation.result.get()
        }
        Log.d(
            TAG,
            "Requested background reconciliation reason=$reason policy=$policy waited=$waitForEnqueue existing=${existingInfos.map { "${it.state}#${it.runAttemptCount}" }}"
        )
    }

    fun cancelAll(
        context: Context,
        workManager: WorkManager = WorkManager.getInstance(context)
    ) {
        MediaStoreTriggerJobService.cancel(context)
        runCatching { workManager.cancelUniqueWork(CONTENT_TRIGGER_WORK) }
        runCatching { workManager.cancelUniqueWork(RECONCILE_WORK) }
        runCatching { workManager.cancelUniqueWork(PERIODIC_RECONCILE_WORK) }
        context.applicationContext
            .getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_RERUN_NEEDED, false)
            .putInt(KEY_TRIGGER_URIS_COUNT, 0)
            .apply()
        Log.d(TAG, "Cancelled background automatic backup detection work")
    }

    /**
     * Queries live WorkManager state and persisted SAF permission validity.
     * Call off the main thread (Dispatchers.IO).
     */
    fun readinessStatus(
        context: Context,
        db: SyncDatabase,
        workManager: WorkManager = WorkManager.getInstance(context)
    ): ReadinessStatus {
        val appContext = context.applicationContext
        val enabled = AutomaticBackupManager.isEnabled(appContext)
        val newFilesOnly = AutomaticBackupManager.isNewFilesOnly(appContext)
        val statusPrefs = appContext.getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)

        val periodicInfos = runCatching {
            workManager.getWorkInfosForUniqueWork(PERIODIC_RECONCILE_WORK).get()
        }.getOrDefault(emptyList())
        val activePeriodic = periodicInfos.firstOrNull { !it.state.isFinished }
        val periodicState = when (activePeriodic?.state) {
            WorkInfo.State.ENQUEUED -> "Scheduled (15m fallback)"
            WorkInfo.State.RUNNING -> "Running"
            WorkInfo.State.BLOCKED -> "Blocked"
            else -> if (enabled) "Not scheduled" else "Off"
        }

        val triggerInfos = runCatching {
            workManager.getWorkInfosForUniqueWork(CONTENT_TRIGGER_WORK).get()
        }.getOrDefault(emptyList())
        val activeTrigger = triggerInfos.firstOrNull { !it.state.isFinished }
        val triggerState = when (activeTrigger?.state) {
            WorkInfo.State.ENQUEUED -> "Armed (waiting for media change)"
            WorkInfo.State.RUNNING -> "Triggered"
            WorkInfo.State.BLOCKED -> "Blocked"
            else -> if (enabled) "Not armed" else "Off"
        }

        val selected = SourceFolderStore(appContext).load()
        val safFolders = selected.filter { !it.uri.isNullOrBlank() }
        val persistedReads = runCatching {
            appContext.contentResolver.persistedUriPermissions
                .filter { it.isReadPermission }
                .map { it.uri.toString() }
                .toSet()
        }.getOrDefault(emptySet())
        val validSaf = safFolders.count { it.uri in persistedReads }

        val baselinedFolders = runCatching {
            db.folderBaselineDao().distinctFolderCount()
        }.getOrDefault(0)

        val jobArmed = MediaStoreTriggerJobService.isScheduled(appContext)
        val jobState = when {
            !enabled -> "Off"
            jobArmed -> "Armed (Job ${MediaStoreTriggerJobService.JOB_ID})"
            else -> "Not scheduled"
        }
        val powerManager = appContext.getSystemService(android.os.PowerManager::class.java)
        val ignoringBattery = powerManager?.isIgnoringBatteryOptimizations(appContext.packageName) ?: false

        return ReadinessStatus(
            enabled = enabled,
            newFilesOnly = newFilesOnly,
            baselinedFolderCount = baselinedFolders,
            ignoringBatteryOptimizations = ignoringBattery,
            jobSchedulerArmed = jobArmed,
            jobSchedulerState = jobState,
            jobSchedulerUriCount = statusPrefs.getInt(MediaStoreTriggerJobService.KEY_JOB_URI_COUNT, 0),
            jobSchedulerFallback = statusPrefs.getBoolean(MediaStoreTriggerJobService.KEY_JOB_SAF_FALLBACK, false),
            lastJobTriggerAt = statusPrefs.getLong(MediaStoreTriggerJobService.KEY_LAST_JOB_TRIGGER_AT, 0L),
            lastJobTriggerUris = statusPrefs.getString(MediaStoreTriggerJobService.KEY_LAST_JOB_TRIGGER_URIS, null),
            periodicState = periodicState,
            periodicScheduled = activePeriodic != null,
            contentTriggerState = triggerState,
            contentTriggerRegistered = activeTrigger != null,
            monitoredUriCount = statusPrefs.getInt(KEY_TRIGGER_URIS_COUNT, 0),
            safTriggerFallback = statusPrefs.getBoolean(KEY_SAF_TRIGGER_FALLBACK, false),
            validSafPermissions = validSaf,
            totalSafFolders = safFolders.size,
            lastScanAt = statusPrefs.getLong(KEY_LAST_SCAN_AT, 0L),
            lastScanSummary = statusPrefs.getString(KEY_LAST_SCAN_SUMMARY, null),
            lastSuccessName = statusPrefs.getString("last_success", null),
            lastDetectionError = statusPrefs.getString(KEY_LAST_DETECTION_ERROR, null)
        )
    }

    internal fun markReconcileHeartbeat(context: Context, nowMs: Long = System.currentTimeMillis()) {
        context.applicationContext
            .getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_RECONCILE_HEARTBEAT_AT, nowMs)
            .commit()
    }

    internal fun saveScanResult(context: Context, queued: Int, summary: String) {
        val now = System.currentTimeMillis()
        context.applicationContext
            .getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_SCAN_AT, now)
            .putLong(KEY_LAST_RECONCILE_HEARTBEAT_AT, now)
            .putInt(KEY_LAST_SCAN_QUEUED, queued)
            .putString(KEY_LAST_SCAN_SUMMARY, summary)
            .remove(KEY_LAST_DETECTION_ERROR)
            .apply()
    }

    internal fun saveDetectionError(context: Context, message: String) {
        context.applicationContext
            .getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_DETECTION_ERROR, message)
            .apply()
    }
}
