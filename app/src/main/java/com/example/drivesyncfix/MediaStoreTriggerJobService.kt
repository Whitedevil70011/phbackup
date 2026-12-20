package com.example.drivesyncfix

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Direct Android [JobScheduler] content-URI trigger service for fast MediaStore change detection
 * even when PhotoBackup's UI is closed or its process has been terminated by Android (excluding
 * explicit user Force Stop).
 *
 * Strictly follows Android's official `JobInfo.TriggerContentUri` lifecycle:
 * 1. Fixed job ID ([JOB_ID]).
 * 2. NEVER calls `setPersisted(true)` or `setPeriodic(...)` (forbidden for TriggerContentUri jobs).
 * 3. `onStartJob()` immediately hands off work to a background executor and returns `true` so
 *    main-thread blocking never occurs and the job stays alive until the durable handoff completes.
 * 4. On the background thread, IN ORDER:
 *    a. Persist `reconcile_rerun_needed = true` synchronously (`commit()`).
 *    b. Durably enqueue [SourceFolderReconciliationWorker] via WorkManager and await enqueue
 *       completion (`waitForEnqueue = true`) so process death or termination cannot lose the work.
 *    c. At the completion point, schedule the replacement [JobInfo] using the SAME [JOB_ID]
 *       **in place of** calling `jobFinished()`. Scheduling the replacement atomically replaces
 *       and terminates the currently running job without leaving an unmonitored `jobFinished -> post` gap.
 *    d. Only call `jobFinished(params, false)` if backup is disabled OR replacement scheduling fails
 *       (never after a successful replacement schedule!).
 * 5. Re-registered on boot and package replace by [MediaStoreTriggerBootReceiver].
 */
class MediaStoreTriggerJobService : JobService() {
    private val activeExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val jobTerminatedByReplacement = AtomicBoolean(false)

    companion object {
        const val TAG = "MediaStoreTriggerJob"
        const val JOB_ID = 61001
        const val UPDATE_DELAY_MS = 1_000L
        const val MAX_DELAY_MS = 5_000L
        const val KEY_LAST_JOB_TRIGGER_AT = "last_job_trigger_at"
        const val KEY_LAST_JOB_TRIGGER_URIS = "last_job_trigger_uris"
        const val KEY_JOB_URI_COUNT = "job_scheduler_uri_count"
        const val KEY_JOB_SAF_FALLBACK = "job_scheduler_saf_fallback"

        internal fun mediaStoreUris(): List<Uri> = listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Files.getContentUri("external")
        )

        internal fun buildJobInfo(
            context: Context,
            mediaUris: List<Uri>,
            safUris: List<Uri>
        ): JobInfo {
            val component = ComponentName(context, MediaStoreTriggerJobService::class.java)
            val builder = JobInfo.Builder(JOB_ID, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                .setTriggerContentUpdateDelay(UPDATE_DELAY_MS)
                .setTriggerContentMaxDelay(MAX_DELAY_MS)

            for (uri in mediaUris) {
                builder.addTriggerContentUri(
                    JobInfo.TriggerContentUri(
                        uri,
                        JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS
                    )
                )
            }
            for (uri in safUris) {
                builder.addTriggerContentUri(
                    JobInfo.TriggerContentUri(
                        uri,
                        JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS
                    )
                )
            }
            return builder.build()
        }

        /**
         * Executes the documented TriggerContentUri completion sequence:
         * persist -> durably enqueue WorkManager -> schedule replacement job in place of jobFinished().
         *
         * Returns `true` if a replacement job was scheduled (and therefore terminated the current job),
         * or `false` if [finishJob] was called instead (disabled or scheduling failure).
         */
        internal fun executeTriggerHandoff(
            enabled: Boolean,
            persistAndEnqueue: () -> Unit,
            scheduleReplacement: () -> Boolean,
            finishJob: () -> Unit,
            onError: (Exception) -> Unit
        ): Boolean {
            if (!enabled) {
                finishJob()
                return false
            }

            var enqueueError: Exception? = null
            try {
                // Steps 1 & 2: persist reconcile_rerun_needed and wait for durable WorkManager enqueue
                // BEFORE replacing/terminating this JobService.
                persistAndEnqueue()
            } catch (e: Exception) {
                enqueueError = e
                onError(e)
            }

            // Step 3: schedule replacement job with the same JOB_ID in place of jobFinished().
            // If scheduling succeeds, Android has already terminated the current job—do NOT call jobFinished().
            val replaced = try {
                scheduleReplacement()
            } catch (e: Exception) {
                onError(e)
                false
            }

            if (!replaced) {
                // Step 4 (fallback only): if scheduling the replacement failed, finish cleanly.
                finishJob()
                if (enqueueError != null) {
                    Log.w(TAG, "Trigger handoff failed to enqueue and failed to re-arm; worker fallback will recover")
                }
            }
            return replaced
        }

        /**
         * Registers (or re-registers) the fixed-ID content-URI trigger job.
         * Falls back to MediaStore-only triggers if the platform/OEM rejects any SAF tree URI.
         */
        fun schedule(context: Context): Boolean {
            val appContext = context.applicationContext
            if (!AutomaticBackupManager.isEnabled(appContext)) {
                cancel(appContext)
                return false
            }
            val scheduler = appContext.getSystemService(JobScheduler::class.java) ?: return false
            val mediaUris = mediaStoreUris()
            val selectedFolders = SourceFolderStore(appContext).load()
            val safUris = BackgroundBackupScheduler.eligibleSafTriggerUris(appContext, selectedFolders)
            val statusPrefs = appContext.getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)

            return try {
                val job = buildJobInfo(appContext, mediaUris, safUris)
                val result = scheduler.schedule(job)
                val ok = result == JobScheduler.RESULT_SUCCESS
                statusPrefs.edit()
                    .putInt(KEY_JOB_URI_COUNT, mediaUris.size + safUris.size)
                    .putBoolean(KEY_JOB_SAF_FALLBACK, false)
                    .apply()
                Log.d(
                    TAG,
                    "Content trigger registered jobId=$JOB_ID success=$ok media=${mediaUris.size} saf=${safUris.size}"
                )
                ok
            } catch (e: Exception) {
                Log.w(TAG, "SAF JobScheduler trigger rejected; falling back to MediaStore-only", e)
                try {
                    val fallbackJob = buildJobInfo(appContext, mediaUris, emptyList())
                    val result = scheduler.schedule(fallbackJob)
                    val ok = result == JobScheduler.RESULT_SUCCESS
                    statusPrefs.edit()
                        .putInt(KEY_JOB_URI_COUNT, mediaUris.size)
                        .putBoolean(KEY_JOB_SAF_FALLBACK, true)
                        .apply()
                    Log.d(
                        TAG,
                        "Content trigger registered (MediaStore fallback) jobId=$JOB_ID success=$ok media=${mediaUris.size}"
                    )
                    ok
                } catch (fallbackErr: Exception) {
                    Log.e(TAG, "Failed registering MediaStore JobScheduler trigger", fallbackErr)
                    BackgroundBackupScheduler.saveDetectionError(
                        appContext,
                        "JobScheduler trigger failed: ${fallbackErr.message ?: fallbackErr::class.java.simpleName}"
                    )
                    false
                }
            }
        }

        fun cancel(context: Context) {
            val appContext = context.applicationContext
            val scheduler = appContext.getSystemService(JobScheduler::class.java)
            runCatching { scheduler?.cancel(JOB_ID) }
            appContext.getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_JOB_URI_COUNT, 0)
                .apply()
            Log.d(TAG, "Cancelled JobScheduler trigger jobId=$JOB_ID")
        }

        fun isScheduled(context: Context): Boolean {
            val scheduler = context.applicationContext.getSystemService(JobScheduler::class.java) ?: return false
            return scheduler.getPendingJob(JOB_ID) != null
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        val appContext = applicationContext
        jobTerminatedByReplacement.set(false)
        val triggeredUris = params.triggeredContentUris?.map { it.toString() }.orEmpty()
        Log.d(TAG, "JobScheduler job started jobId=${params.jobId} count=${triggeredUris.size}")
        for (uri in triggeredUris.take(10)) {
            Log.d(TAG, "Triggered content URI: $uri")
        }

        activeExecutor.execute {
            val statusPrefs = appContext.getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)
            statusPrefs.edit()
                .putLong(KEY_LAST_JOB_TRIGGER_AT, System.currentTimeMillis())
                .putString(KEY_LAST_JOB_TRIGGER_URIS, triggeredUris.take(5).joinToString(", "))
                .apply()

            val enabled = AutomaticBackupManager.isEnabled(appContext)
            executeTriggerHandoff(
                enabled = enabled,
                persistAndEnqueue = {
                    // Persists reconcile_rerun_needed synchronously AND awaits WorkManager enqueue
                    // before the replacement job terminates this JobService.
                    BackgroundBackupScheduler.requestReconciliation(
                        context = appContext,
                        reason = "jobscheduler",
                        waitForEnqueue = true
                    )
                },
                scheduleReplacement = {
                    jobTerminatedByReplacement.set(true)
                    val ok = schedule(appContext)
                    if (!ok) {
                        jobTerminatedByReplacement.set(false)
                    }
                    ok
                },
                finishJob = {
                    runCatching { jobFinished(params, /* wantsReschedule = */ false) }
                },
                onError = { error ->
                    val message = "JobScheduler handoff error: ${error.message ?: error::class.java.simpleName}"
                    Log.e(TAG, message, error)
                    BackgroundBackupScheduler.saveDetectionError(appContext, message)
                }
            )
        }
        // Return true because the durable enqueue + replacement scheduling runs on activeExecutor.
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val replaced = jobTerminatedByReplacement.get()
        Log.d(TAG, "JobScheduler job stopped jobId=${params.jobId} replacedByNextJob=$replaced")
        // Do not ask JobScheduler to blindly reschedule a stopped trigger job:
        // - If replaced == true, the new trigger job with JOB_ID is already scheduled.
        // - If stopped externally, WorkManager reconciliation/periodic fallback self-heals it.
        return false
    }

    override fun onDestroy() {
        activeExecutor.shutdown()
        super.onDestroy()
    }
}

/**
 * Re-registers [MediaStoreTriggerJobService] and WorkManager background monitoring after
 * device reboot or app update, since Android forbids `setPersisted(true)` on TriggerContentUri jobs.
 * Never starts a foreground service from the boot receiver.
 */
class MediaStoreTriggerBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val appContext = context.applicationContext
        if (!AutomaticBackupManager.isEnabled(appContext)) {
            Log.d(MediaStoreTriggerJobService.TAG, "Boot/update receiver skipped: automatic backup disabled")
            return
        }
        Log.d(MediaStoreTriggerJobService.TAG, "Monitoring re-registered after boot/update action=$action")
        BackgroundBackupScheduler.scheduleAll(appContext, replaceContentTrigger = true)
    }
}
