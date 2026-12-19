package com.example.drivesyncfix

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import android.util.Log
import java.io.File
import java.io.IOException
import android.net.Uri
import android.os.Environment
import java.util.concurrent.TimeUnit

class AutomaticUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        const val UNIQUE_WORK = "automatic_upload_queue"
        const val TAG = "AutomaticUpload"
        private const val CHANNEL = "automatic_upload"

        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<AutomaticUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_WORK,
                androidx.work.ExistingWorkPolicy.KEEP,
                request
            )
        }
    }

    override suspend fun doWork(): Result {
        val dao = SyncDatabase.getInstance(applicationContext).automaticUploadQueueDao()
        dao.resetInterruptedUploads()
        Log.d(TAG, "WorkManager execution started")
        val account = AuthManager.getLastSignedInAccount(applicationContext)?.email
        if (account.isNullOrBlank()) return Result.failure()
        val manager = DeviceDriveFolderManager(applicationContext)
        val cached = manager.getCached(account)
        if (cached == null || !manager.isVerified(account)) return Result.failure()

        val selectedFolders = SourceFolderStore(applicationContext).load()
        val eligible = dao.getPending().filter { entry ->
            selectedFolders.any { folder ->
                val uriActive = folder.uri != null &&
                    (entry.sourceUri == folder.uri ||
                        entry.sourceUri?.startsWith("${folder.uri}/") == true ||
                        entry.sourceFolder == folder.name)
                val pathActive = folder.path != null && entry.sourcePath != null &&
                    runCatching {
                        val active = File(folder.path).canonicalPath
                        val source = File(entry.sourcePath).canonicalPath
                        source == active || source.startsWith("$active${File.separator}")
                    }.getOrDefault(false)
                uriActive || pathActive
            }
        }.distinctBy { canonicalSource(it.sourceUri, it.sourcePath) }
        val pending = eligible
        if (pending.isEmpty()) {
            Log.d(TAG, "WorkManager queue empty")
            return Result.success()
        }
        Log.d(TAG, "WorkManager queue pending=${pending.size}")
        createNotificationChannel()
        try {
            setForeground(createForegroundInfo(pending.first().fileName))
        } catch (_: Exception) {
            // Foreground is best-effort on Android versions/permissions that restrict it.
        }

        var failed = false
        val uploadManager = DriveUploadManager(applicationContext) {
            AuthManager.getFreshAccessToken(applicationContext)
        }
        for (entry in pending) {
            if (entry.targetFolderId != cached.id) {
                dao.update(entry.copy(status = "failed", errorDetails = "Target folder changed; upload cancelled", completedAt = System.currentTimeMillis()))
                failed = true
                continue
            }
            dao.update(entry.copy(status = "uploading", errorDetails = null))
            try {
                Log.d(TAG, "Google Drive upload starting name=${entry.fileName}")
                setForeground(createForegroundInfo(entry.fileName))
                val fileId = if (entry.sourceUri != null) {
                    uploadManager.uploadStream(
                        entry.fileName,
                        entry.size,
                        entry.mimeType,
                        cached.id,
                        {
                            applicationContext.contentResolver.openInputStream(android.net.Uri.parse(entry.sourceUri))
                                ?: throw IOException("Source URI is no longer accessible")
                        },
                        false
                    ) { _, _ -> }
                } else {
                    val file = entry.sourcePath?.let(::File) ?: throw IOException("Source path missing")
                    uploadManager.uploadFile(file, cached.id) { _, _ -> }
                }
                dao.update(entry.copy(status = "completed", errorDetails = null, completedAt = System.currentTimeMillis(), retryCount = entry.retryCount))
                LogProgress(applicationContext).lastSuccess(entry.fileName)
                Log.d(TAG, "Google Drive upload result success name=${entry.fileName}")
            } catch (e: Exception) {
                val retry = entry.retryCount + 1
                dao.update(entry.copy(
                    status = if (retry < 5) "retry" else "failed",
                    retryCount = retry,
                    errorDetails = e.message ?: e::class.java.simpleName,
                    completedAt = if (retry >= 5) System.currentTimeMillis() else null
                ))
                failed = true
                Log.w(TAG, "Google Drive upload result failure name=${entry.fileName} retry=$retry")
            }
        }
        return if (failed) Result.retry() else Result.success()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = applicationContext.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL) == null) {
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "Automatic uploads", NotificationManager.IMPORTANCE_LOW))
            }
        }
    }

    private fun canonicalSource(uri: String?, path: String?): String {
        path?.let {
            return runCatching { "path:${File(it).canonicalPath}" }.getOrDefault("path:$it")
        }
        if (uri != null) {
            runCatching {
                val raw = Uri.parse(uri).toString()
                val encoded = raw.substringAfter("document/")
                val documentId = Uri.decode(encoded)
                if (documentId.startsWith("primary:")) {
                    return "path:${File(Environment.getExternalStorageDirectory(), documentId.substringAfter(':')).canonicalPath}"
                }
            }
            return "uri:$uri"
        }
        return ""
    }

    private fun createForegroundInfo(fileName: String): androidx.work.ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setContentTitle("PhotoBackup automatic upload")
            .setContentText(fileName)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()
        return androidx.work.ForegroundInfo(1001, notification)
    }
}

internal class LogProgress(context: Context) {
    private val prefs = context.getSharedPreferences("automatic_backup_status", Context.MODE_PRIVATE)
    fun lastSuccess(fileName: String) {
        prefs.edit().putString("last_success", fileName).putLong("last_success_at", System.currentTimeMillis()).apply()
    }
}
