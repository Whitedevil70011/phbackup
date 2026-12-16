package com.example.drivesyncfix

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Periodic work is a short trigger; every actual upload shares one cancellable unique queue. */
class SyncScheduler(context: Context, private val manager: WorkManager = WorkManager.getInstance(context)) {
    companion object {
        const val PERIODIC = "scheduled_sync_v2"
        const val LEGACY_PERIODIC = "daily_sync"
        const val UPLOAD = "manual_sync" // Preserve the old name so queued/manual jobs migrate safely.
        const val AUTO_TAG = "automatic_upload"
        const val REQUEST_TAG = "sync_requested_"
        const val ORIGIN = "sync_origin"
        const val PREFS = "syncdrive_periodic_prefs"
        const val ENABLED = "periodic_enabled"
        const val INTERVAL = "periodic_interval_hours"
        const val WIFI = "periodic_wifi_only"
        private val changes = Mutex()
        val validHours = setOf(1, 3, 6, 12, 24)
        fun interval(value: Int) = value.takeIf { it in validHours } ?: 24
    }
    private val app = context.applicationContext
    val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val enabled get() = prefs.getBoolean(ENABLED, false)
    val hours get() = interval(prefs.getInt(INTERVAL, 24))
    val unmetered get() = prefs.getBoolean(WIFI, false)

    internal fun periodicRequest() = PeriodicWorkRequestBuilder<PeriodicSyncWorker>(hours.toLong(), TimeUnit.HOURS)
        .setConstraints(Constraints.Builder().setRequiredNetworkType(if (unmetered) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build()

    suspend fun reconcile() = withContext(Dispatchers.IO) { changes.withLock {
        // The old periodic job ran SyncWorker directly. Remove it once before installing the trigger.
        if (!prefs.getBoolean("trigger_migrated", false)) {
            manager.cancelUniqueWork(LEGACY_PERIODIC).result.get()
            prefs.edit().putBoolean("trigger_migrated", true).commit()
        }
        if (enabled) manager.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, periodicRequest()).result.get()
        else manager.cancelUniqueWork(PERIODIC).result.get()
        prefs.edit().remove("schedule_error").apply()
    } }
    suspend fun configure(value: Int, onlyUnmetered: Boolean) = withContext(Dispatchers.IO) { changes.withLock {
        manager.cancelUniqueWork(LEGACY_PERIODIC).result.get()
        val networkChanged = unmetered != onlyUnmetered
        prefs.edit().putBoolean(ENABLED, true).putInt(INTERVAL, interval(value)).putBoolean(WIFI, onlyUnmetered)
            .putBoolean("trigger_migrated", true).commit()
        try {
            manager.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, periodicRequest()).result.get()
            prefs.edit().remove("schedule_error").apply()
            if (networkChanged) {
                val automatic = manager.getWorkInfosForUniqueWork(UPLOAD).get().filter { !it.state.isFinished && AUTO_TAG in it.tags }
                for (work in automatic) {
                    SyncRunStore(app).userCancel(work.id.toString())
                    manager.cancelWorkById(work.id).result.get()
                }
                if (automatic.isNotEmpty()) enqueueLocked("periodic", false)
            }
        } catch (e: Exception) {
            prefs.edit().putString("schedule_error", e.cause?.message ?: e.message).commit(); throw e
        }
    } }
    suspend fun disable() = withContext(Dispatchers.IO) { changes.withLock {
        prefs.edit().putBoolean(ENABLED, false).commit()
        manager.cancelUniqueWork(PERIODIC).result.get()
        manager.cancelUniqueWork(LEGACY_PERIODIC).result.get()
        val running = manager.getWorkInfosForUniqueWork(UPLOAD).get().filter { !it.state.isFinished && AUTO_TAG in it.tags }
        for (work in running) {
            SyncRunStore(app).userCancel(work.id.toString())
            manager.cancelWorkById(work.id).result.get()
        }
    } }
    suspend fun enqueue(origin: String = "manual", retryFailed: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        changes.withLock { enqueueLocked(origin, retryFailed) }
    }
    private fun enqueueLocked(origin: String, retryFailed: Boolean): Boolean {
        if (origin == "periodic" && !enabled) return false
        val current = manager.getWorkInfosForUniqueWork(UPLOAD).get()
        if (current.any { !it.state.isFinished }) return false
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInputData(workDataOf(ORIGIN to origin, SyncWorker.KEY_RETRY_FAILED_ONLY to retryFailed))
            .addTag(REQUEST_TAG + System.currentTimeMillis())
            .setConstraints(Constraints.Builder().setRequiredNetworkType(if (origin == "periodic" && unmetered) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .apply { if (origin == "periodic") addTag(AUTO_TAG) }.build()
        manager.enqueueUniqueWork(UPLOAD, ExistingWorkPolicy.KEEP, request).result.get()
        return true
    }
    suspend fun cancelActive() = withContext(Dispatchers.IO) { changes.withLock {
        for (work in manager.getWorkInfosForUniqueWork(UPLOAD).get().filter { !it.state.isFinished }) {
            SyncRunStore(app).userCancel(work.id.toString())
            manager.cancelWorkById(work.id).result.get()
        }
        // A new app version may be opened before its one-time migration has completed.
        manager.cancelUniqueWork(LEGACY_PERIODIC).result.get()
    } }
}

class PeriodicSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        SyncScheduler(applicationContext).enqueue("periodic")
        Result.success()
    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (e: Exception) {
        applicationContext.getSharedPreferences(SyncScheduler.PREFS, Context.MODE_PRIVATE).edit()
            .putString("schedule_error", SyncPolicy.message(e)).commit()
        if (runAttemptCount < 3) Result.retry() else Result.failure()
    }
}
