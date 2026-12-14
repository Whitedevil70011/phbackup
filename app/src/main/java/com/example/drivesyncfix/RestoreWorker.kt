package com.example.drivesyncfix

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.util.UUID

class RestoreWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        const val WORK_NAME = "drive_to_phone"
        const val TAG_PREFIX = "restore_started_"
        const val PREFS = "drive_restore"
        const val SOURCE = "source"
        const val DESTINATION = "destination"
        const val RESULT = "last_result"
    }
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        var message = "Restore interrupted. Start again to resume and skip matching files."
        var complete = false
        var total = 0
        var done = 0
        val counts = mutableMapOf<String, Int>()
        val mediaPaths = mutableListOf<String>()
        fun scanCompletedMedia() {
            if (mediaPaths.isNotEmpty()) {
                android.media.MediaScannerConnection.scanFile(applicationContext, mediaPaths.toTypedArray(), null, null)
                mediaPaths.clear()
            }
        }
        val report = File(File(applicationContext.filesDir, "restore_reports").apply { mkdirs() }, "restore-${UUID.randomUUID()}.csv")
        val writer = report.bufferedWriter()
        val coroutine = currentCoroutineContext()
        val checkpoint = { coroutine.ensureActive(); if (isStopped) throw CancellationException("Restore stopped") }
        var lastUpdate = 0L
        fun data() = workDataOf("run_id" to id.toString(), "message" to message, "complete" to complete,
            "total" to total, "done" to done, "report" to report.name)
        suspend fun progress(text: String, force: Boolean = false) {
            message = text
            if (force || System.currentTimeMillis() - lastUpdate >= 1000) {
                checkpoint(); setProgress(data()); lastUpdate = System.currentTimeMillis()
            }
        }
        try {
            setForeground(foreground())
            BackupVerifier.csv(writer, "status", "relative_path", "bytes", "detail")
            val source = inputData.getString(SOURCE).orEmpty()
            val destination = inputData.getString(DESTINATION).orEmpty()
            require(source.matches(Regex("[a-zA-Z0-9_-]+"))) { "Choose a valid Drive source folder" }
            require(destination.isNotEmpty()) { "Choose a phone destination folder" }
            val account = AuthManager.getLastSignedInAccount(applicationContext) ?: error("Sign in to Google first")
            val destinationUri = Uri.parse(destination)
            val storage: RestoreStorage = if (destinationUri.scheme == "file") {
                check(android.os.Build.VERSION.SDK_INT >= 30 && android.os.Environment.isExternalStorageManager()) { "Grant all-files access or choose a destination using the Android folder picker" }
                FileRestoreStorage(File(requireNotNull(destinationUri.path)))
            } else PhoneRestoreStorage(applicationContext, destinationUri)
            val prefs = applicationContext.getSharedPreferences("restore_partials", Context.MODE_PRIVATE)
            val pending = object : RestorePending {
                override fun get(key: String) = prefs.getString(key, null)
                override fun put(key: String, id: String) {
                    if (!prefs.edit().putString(key, id).commit()) throw java.io.IOException("Could not track the partial download safely")
                }
                override fun clear(key: String) { prefs.edit().remove(key).commit() }
            }
            val engine = RestoreEngine(storage, DriveRestoreDownload(applicationContext), pending)
            val identity = "${account.id ?: account.email}|$source|$destination"
            progress("Reading the Drive folder and all subfolders…", true)
            val snapshot = DriveBackupReader(applicationContext).snapshot(source, checkpoint) {
                progress("Reading Drive: $it folders listed…")
            }
            total = snapshot.files.size
            fun ambiguous(path: String): Boolean = generateSequence(File(path)) { it.parentFile }.any { it.path in snapshot.ambiguousFolders }
            // Include empty directories. Do not traverse duplicate folder names or select an arbitrary branch.
            for (folder in snapshot.folders.keys.sortedBy { it.count { c -> c == '/' } }) {
                checkpoint()
                if (folder.isEmpty()) continue
                try {
                    if (ambiguous(folder)) throw RestoreConflict("Duplicate Drive folder path")
                    storage.ensureFolder(folder)
                } catch (e: RestoreConflict) {
                    counts["folder_conflict"] = (counts["folder_conflict"] ?: 0) + 1
                    BackupVerifier.csv(writer, "folder_conflict", folder, "", e.message)
                }
            }
            for ((path, candidates) in snapshot.files) {
                checkpoint()
                progress("Checking $done/$total: ${path.take(150)}", done == 0)
                val result = engine.restore(identity, path, candidates, ambiguous(RestoreEngine.folder(path)), checkpoint) { bytes, size ->
                    if (System.currentTimeMillis() - lastUpdate >= 1000) runBlocking {
                        progress("Downloading $done/$total: ${path.take(140)}\n${android.text.format.Formatter.formatFileSize(applicationContext, bytes)} / ${android.text.format.Formatter.formatFileSize(applicationContext, size)}")
                    }
                }
                counts[result.status] = (counts[result.status] ?: 0) + 1
                BackupVerifier.csv(writer, result.status, path, candidates.firstOrNull()?.size, result.detail)
                if (result.status == "restored" && destinationUri.scheme == "file") {
                    mediaPaths.add(File(requireNotNull(destinationUri.path), path).path)
                    if (mediaPaths.size >= 100) scanCompletedMedia()
                }
                done++
                if (done % 100 == 0) writer.flush()
            }
            message = "Restore finished: ${counts["restored"] ?: 0} downloaded, ${counts["already_present"] ?: 0} already present."
            message += "\nConflicts: ${(counts["conflict"] ?: 0) + (counts["folder_conflict"] ?: 0)}; ambiguous: ${counts["ambiguous"] ?: 0}; unsupported: ${counts["unsupported"] ?: 0}; failed: ${counts["failed"] ?: 0}."
            message += "\nExisting phone files were kept. Review the report for anything not restored."
            if (total == 0) message += "\nNo downloadable file entries were found in this Drive folder."
            complete = true
        } catch (e: CancellationException) {
            message = "Restore cancelled or interrupted. Completed files stay. Start again with the same folders to resume tracked partials and skip matching files."
            throw e
        } catch (e: Exception) {
            message = "Restore incomplete: ${(e.message ?: "Could not finish").take(700)}. Completed files stay; start again to retry."
        } finally {
            runCatching { scanCompletedMedia() }
            try { BackupVerifier.csv(writer, if (complete) "finished" else "incomplete", "", "", message) } finally { writer.close() }
            applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(RESULT, JSONObject(data().keyValueMap).toString()).commit()
            report.parentFile?.listFiles()?.filter { it != report }?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { it.delete() }
        }
        if (complete) Result.success(data()) else Result.failure(data())
    }
    private fun foreground(): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel("restore", "Drive to phone", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, "restore")
            .setSmallIcon(R.drawable.ic_restore).setContentTitle("Restoring Drive files to phone")
            .setContentText("Existing matching files are skipped; conflicts are kept unchanged")
            .setOngoing(true).addAction(0, "Cancel", WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)).build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ForegroundInfo(1003, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(1003, notification)
    }
}
