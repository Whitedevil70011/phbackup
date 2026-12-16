package com.example.drivesyncfix

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID

class BackupVerificationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        const val RUN_ID = "run_id"
        const val START_TAG = "verification_started_"
        const val WORK_NAME = "verify_backup"
        const val PREFS = "backup_verification"
        const val LAST_RESULT = "last_result"
        const val MESSAGE = "message"
        const val CHECKED = "checked"
        const val TOTAL = "total"
        const val VERIFIED = "verified"
        const val PROBLEMS = "problems"
        const val REPORT = "report"
        const val COMPLETE = "complete"
        const val MATCHED = "matched"
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val reportDir = File(applicationContext.filesDir, "verification").apply { mkdirs() }
        val report = File(reportDir, "backup-${UUID.randomUUID()}.csv")
        val counts = mutableMapOf<String, Int>()
        var total = 0
        var checked = 0
        var verifiedBytes = 0L
        var complete = false
        var message = "Verification interrupted. Run it again before relying on these results."
        var lastProgress = 0L
        val context = currentCoroutineContext()
        val checkpoint = { context.ensureActive(); if (isStopped) throw CancellationException("Verification stopped") }
        fun problems() = counts.filterKeys { !it.startsWith("excluded_") && it != "verified" && it != "drive_only" }.values.sum()
        fun data() = Data.Builder()
            .putString(RUN_ID, id.toString()).putString(MESSAGE, message).putInt(CHECKED, checked).putInt(TOTAL, total)
            .putInt(VERIFIED, counts["verified"] ?: 0).putInt(PROBLEMS, problems())
            .putString(REPORT, report.name).putBoolean(COMPLETE, complete)
            .putBoolean(MATCHED, complete && total > 0 && problems() == 0 && counts["verified"] == total)
            .build()
        suspend fun progress(text: String, force: Boolean = false) {
            message = text
            val now = System.currentTimeMillis()
            if (force || now - lastProgress >= 1000) {
                checkpoint()
                setProgress(data())
                lastProgress = now
            }
        }
        val writer = report.bufferedWriter()
        try {
            setForeground(foregroundInfo())
            BackupVerifier.csv(writer, "type", "status", "pair", "local_root", "relative_path", "local_bytes", "drive_bytes", "local_md5", "drive_md5", "detail")
            BackupVerifier.csv(writer, "run", "started", "", "", "", "", "", "", "",
                "Started ${java.time.Instant.now()}. Read-only snapshot; excluded directories are not traversed. App-private data and unselected folders are outside coverage.")
            val pairs = SyncDatabase.getInstance(applicationContext).syncPairDao().getAll()
            require(pairs.isNotEmpty()) { "Add a sync folder before verifying" }
            check(AuthManager.getLastSignedInAccount(applicationContext) != null) { "Sign in to Google before verifying" }
            val reader = DriveBackupReader(applicationContext)
            for ((pairIndex, pair) in pairs.withIndex()) {
                progress("Scanning source folder ${pairIndex + 1}/${pairs.size}: ${pair.localDisplayName}", true)
                BackupVerifier.csv(writer, "pair", "informational", pair.localDisplayName, pair.localPath, "", "", "", "", "",
                    "Drive destination folder ID: ${pair.driveFolderId}")
                val inventory = BackupVerifier.inventory(File(pair.localPath), checkpoint)
                total += inventory.files.size
                for (issue in inventory.issues) {
                    counts[issue.status] = (counts[issue.status] ?: 0) + 1
                    BackupVerifier.csv(writer, "file_or_directory", issue.status, pair.localDisplayName, pair.localPath,
                        issue.path, issue.bytes, "", "", "", issue.detail)
                }
                writer.flush()
                var listedFolders = 0
                val snapshot = reader.snapshot(pair.driveFolderId, checkpoint) {
                    listedFolders = it
                    progress("Reading Drive folder ${pairIndex + 1}/${pairs.size}: $it subfolders listed")
                }
                progress("Checking ${inventory.files.size} files in ${pair.localDisplayName} ($listedFolders Drive folders listed)", true)
                val localFolders = mutableMapOf<String, DriveBackupReader.FolderTotal>()
                val localPaths = inventory.files.mapTo(mutableSetOf()) { it.path }
                for (local in inventory.files) {
                    checkpoint()
                    progress("Checking $checked/$total: ${local.path.take(180)}")
                    val matches = snapshot.files[local.path].orEmpty()
                    val ambiguous = generateSequence(File(local.path).parentFile) { it.parentFile }
                        .any { it.path in snapshot.ambiguousFolders }
                    val verdict = BackupVerifier.verify(local.file, matches, ambiguous, checkpoint)
                    counts[verdict.status] = (counts[verdict.status] ?: 0) + 1
                    val bytes = local.file.length()
                    if (verdict.status == "verified") verifiedBytes += bytes
                    val parent = File(local.path).parent.orEmpty()
                    localFolders.getOrPut(parent) { DriveBackupReader.FolderTotal() }.apply { files++; this.bytes += bytes }
                    BackupVerifier.csv(writer, "file", verdict.status, pair.localDisplayName, pair.localPath,
                        local.path, bytes, matches.singleOrNull()?.size, verdict.localMd5, matches.singleOrNull()?.md5, verdict.detail)
                    checked++
                    if (checked % 1000 == 0) writer.flush()
                }
                for ((path, matches) in snapshot.files) {
                    if (path !in localPaths) {
                        counts["drive_only"] = (counts["drive_only"] ?: 0) + matches.size
                        BackupVerifier.csv(writer, "file", "drive_only", pair.localDisplayName, pair.localPath,
                            path, "", matches.singleOrNull()?.size, "", matches.singleOrNull()?.md5,
                            "Present on Drive, not among currently included local files; may be old or excluded content")
                    }
                }
                for (folder in (localFolders.keys + snapshot.folders.keys).sorted()) {
                    val local = localFolders[folder] ?: DriveBackupReader.FolderTotal()
                    val remote = snapshot.folders[folder] ?: DriveBackupReader.FolderTotal()
                    BackupVerifier.csv(writer, "folder_summary", "informational", pair.localDisplayName, pair.localPath,
                        folder, local.bytes, remote.bytes, "", "",
                        "Direct children only: included phone files=${local.files}; all Drive files=${remote.files}. Drive-only/excluded content can make totals differ.")
                }
                writer.flush()
            }
            val matched = total > 0 && problems() == 0 && counts["verified"] == total
            message = if (matched) "All $total included files match Drive by path, size and MD5."
                else "Verification finished: ${counts["verified"] ?: 0}/$total included files match; ${problems()} problems."
            message += "\nMissing: ${counts["missing"] ?: 0}; different: ${counts["different"] ?: 0}; unreadable: ${counts["unreadable"] ?: 0}."
            message += "\nAmbiguous: ${counts["ambiguous"] ?: 0}; changed: ${counts["changed"] ?: 0}; unverifiable: ${counts["unverifiable"] ?: 0}."
            message += "\nVerified content: ${android.text.format.Formatter.formatFileSize(applicationContext, verifiedBytes)}."
            message += "\nExcluded: ${counts["excluded_file"] ?: 0} files, ${counts["excluded_directory"] ?: 0} directories (contents not counted)."
            message += "\nDrive-only/not included locally: ${counts["drive_only"] ?: 0} files."
            message += "\nThis covers selected folders only, not a full phone backup. Checked ${java.time.Instant.now()}; changed files need another check."
            complete = true
        } catch (e: CancellationException) {
            message = "Verification cancelled or interrupted. Partial results do not verify the whole backup."
            throw e
        } catch (e: Exception) {
            counts["error"] = (counts["error"] ?: 0) + 1
            message = "Verification incomplete: ${(e.message ?: "Could not finish checking files").take(700)}. Run it again."
        } finally {
            // Preserve an explicitly incomplete report even when WorkManager cancels this run.
            try {
                BackupVerifier.csv(writer, "run", if (complete) "finished" else "incomplete", "", "", "", "", "", "", "", message)
            } finally { writer.close() }
            val resultJson = JSONObject(data().keyValueMap).toString()
            applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(LAST_RESULT, resultJson).commit()
            // Keep the latest three reports; never remove a report from the active run.
            reportDir.listFiles()?.filter { it != report }?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { it.delete() }
        }
        if (complete) Result.success(data()) else Result.failure(data())
    }

    private fun foregroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel("verification", "Backup verification", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, "verification")
            .setSmallIcon(R.drawable.ic_verify_backup).setContentTitle("Verifying backup")
            .setContentText("Reading phone files and comparing Drive checksums")
            .setOngoing(true)
            .addAction(0, "Cancel", androidx.work.WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            ForegroundInfo(1002, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(1002, notification)
    }
}
