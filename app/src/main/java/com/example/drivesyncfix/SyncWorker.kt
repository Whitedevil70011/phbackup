package com.example.drivesyncfix

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        const val WORK_NAME_MANUAL_SYNC = SyncScheduler.UPLOAD
        const val PARALLEL_UPLOADS = 4
        const val KEY_STATUS = "status"
        const val KEY_CURRENT_FILE = "current_file"
        const val KEY_CURRENT_PAIR = "current_pair"
        const val KEY_FILES_DONE = "files_done"
        const val KEY_FILES_TOTAL = "files_total"
        const val KEY_FILES_UPLOADED = "files_uploaded"
        const val KEY_FILES_SKIPPED = "files_skipped"
        const val KEY_FILES_FAILED = "files_failed"
        const val KEY_FORCE_SYNC = "force_sync"
        const val KEY_RETRY_FAILED_ONLY = "retry_failed_only"
        const val KEY_ACTIVE_COUNT = "active_count"
        const val KEY_SLOT_0 = "slot_0"
        const val KEY_SLOT_1 = "slot_1"
        const val KEY_SLOT_2 = "slot_2"
        const val KEY_SLOT_3 = "slot_3"
        const val STATUS_SCANNING = "scanning"
        const val STATUS_SYNCING = "syncing"
        const val STATUS_COMPLETE = "complete"
        const val STATUS_FAILED = "failed"
        private val uploadMutex = Mutex() // Also serializes a legacy worker during the upgrade migration.
    }
    data class ActiveTransfer(val fileName: String, @Volatile var bytesUploaded: Long, val totalBytes: Long)
    private data class Task(val scanned: FileScanner.ScannedFile, val pair: SyncPair, val folder: String, val existingId: String?)
    private val uploaded = AtomicInteger()
    private val skipped = AtomicInteger()
    private val failed = AtomicInteger()
    private val retryableFailure = AtomicBoolean(false)
    private val activeSlots = ConcurrentHashMap<Int, ActiveTransfer>()
    private val lastProgress = AtomicLong()
    private var total = 0
    @Volatile private var cancellation = SyncCancellation()
    private val store by lazy { SyncRunStore(applicationContext) }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        cancellation = SyncCancellation { job.ensureActive(); if (isStopped) throw CancellationException("Sync stopped") }
        val stopWatcher = CoroutineScope(job).launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { cancellation.cancel() }
        }
        try {
            uploadMutex.withLock {
                cancellation.check()
                store.start(id.toString(), inputData.getString(SyncScheduler.ORIGIN) ?: "manual")
                try {
                    setForeground(foreground("Starting sync…")) // Failure is visible/retried, never silently downgraded.
                    val result = sync()
                    val errorCount = failed.get()
                    val message = if (errorCount == 0) "${uploaded.get()} uploaded, ${skipped.get()} unchanged" else "${failed.get()} files failed; ${uploaded.get()} uploaded, ${skipped.get()} unchanged"
                    val retry = errorCount > 0 && retryableFailure.get() && runAttemptCount < SyncPolicy.MAX_RETRIES
                    store.finish(id.toString(), if (retry) "retry" else if (errorCount > 0) "failed" else "success", message,
                        uploaded.get(), skipped.get(), failed.get())
                    if (!retry) notifyFinished(message)
                    if (retry) Result.retry() else result
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    cancellation.check()
                    val retry = SyncPolicy.retry(e, runAttemptCount)
                    val message = SyncPolicy.message(e)
                    store.finish(id.toString(), if (retry) "retry" else "failed", message, uploaded.get(), skipped.get(), failed.get())
                    if (!retry) notifyFinished("Sync needs attention: $message")
                    if (retry) Result.retry() else Result.failure(output(STATUS_FAILED, message))
                }
            }
        } catch (e: CancellationException) {
            store.finish(id.toString(), if (store.wasCancelled(id.toString())) "cancelled" else "interrupted",
                if (store.wasCancelled(id.toString())) {
                    if (SyncScheduler(applicationContext).enabled) "Current sync cancelled; future scheduled runs stay enabled." else "Sync cancelled; periodic schedule is off."
                } else "Stopped by Android; pending work may be rescheduled.",
                uploaded.get(), skipped.get(), failed.get())
            throw e
        } finally {
            stopWatcher.cancel()
            cancellation.cancel()
            store.clearCancel(id.toString())
        }
    }

    private suspend fun sync(): Result {
        val db = SyncDatabase.getInstance(applicationContext)
        val pairs = db.syncPairDao().getAll()
        require(pairs.isNotEmpty()) { "Add a sync folder before syncing" }
        check(AuthManager.getLastSignedInAccount(applicationContext) != null) { "No signed-in Google account" }
        val drive = SyncDriveApi.create(applicationContext, cancellation)
        val upload = DriveUploadManager(drive, cancellation)
        val resolvers = pairs.associate { it.id to DriveFolderResolver(it.driveFolderId, drive, cancellation) }
        val recorded = db.syncedFileDao().getAll().associateBy { it.localPath }
        val candidates = mutableListOf<Pair<FileScanner.ScannedFile, SyncPair>>()
        publish(STATUS_SCANNING, "Scanning phone folders…", force = true)
        if (inputData.getBoolean(KEY_RETRY_FAILED_ONLY, false)) {
            for (log in db.syncLogDao().getFailedFiles()) {
                cancellation.check()
                val file = File(log.filePath)
                if (!file.isFile) continue
                val pair = pairs.filter { file.toPath().startsWith(File(it.localPath).toPath()) }.maxByOrNull { it.localPath.length } ?: continue
                candidates.add(FileScanner.ScannedFile(file, file.relativeTo(File(pair.localPath)).path) to pair)
            }
        } else for (pair in pairs) {
            cancellation.check()
            val root = File(pair.localPath)
            if (!root.isDirectory || !root.canRead()) throw FileNotFoundException("Source folder is missing or unreadable: ${pair.localPath}")
            for (file in FileScanner().scan(root) { cancellation.check() }) candidates.add(file to pair)
        }
        // Overlapping configured roots targeting the same Drive folder/path must not upload the same destination twice.
        val tasks = mutableListOf<Task>()
        val destinations = mutableMapOf<String, String>()
        val force = inputData.getBoolean(KEY_FORCE_SYNC, false)
        total = candidates.size
        for ((group, items) in candidates.groupBy { it.second.id to File(it.first.relativePath).parent.orEmpty() }) {
            cancellation.check()
            val pair = items.first().second
            val resolver = resolvers.getValue(pair.id)
            val folder = resolver.resolvePath(group.second)
            val remote = resolver.getFolderContents(folder)
            val verified = mutableListOf<SyncedFile>()
            for ((scanned, _) in items) {
                cancellation.check()
                val file = scanned.file
                val previous = destinations.putIfAbsent("$folder\u0000${file.name}", file.canonicalPath)
                if (previous != null) {
                    require(previous == file.canonicalPath) { "Two different phone files map to the same Drive path: ${file.name}. Choose separate Drive destinations." }
                    total--; continue
                }
                val known = recorded[file.path]
                val existing = remote["${file.name}|${file.length()}"]
                if (SyncPolicy.skip(existing, file.length(), file.lastModified(), known?.size, known?.lastModified, force)) {
                    skipped.incrementAndGet()
                    verified.add(SyncedFile(file.path, existing!!, folder, file.length(), file.lastModified(), System.currentTimeMillis()))
                } else tasks.add(Task(scanned, pair, folder, resolver.updateTarget(folder, file.name, known?.driveFileId)))
            }
            if (verified.isNotEmpty()) db.syncedFileDao().upsertAll(verified)
            publish(STATUS_SCANNING, "Checked ${skipped.get()}/${total} files; ${tasks.size} need uploading")
        }
        coroutineScope {
            val queue = Channel<Task>(PARALLEL_UPLOADS * 2)
            launch { try { for (task in tasks) { cancellation.check(); queue.send(task) } } finally { queue.close() } }
            List(PARALLEL_UPLOADS) { slot -> launch {
                for (task in queue) {
                    cancellation.check()
                    val file = task.scanned.file
                    val initialSize = file.length()
                    val modified = file.lastModified()
                    val transfer = ActiveTransfer(file.name, 0, initialSize)
                    activeSlots[slot] = transfer
                    try {
                        publish(STATUS_SYNCING, "Uploading ${file.name.take(150)}", force = true)
                        val fileId = runInterruptible(Dispatchers.IO) {
                            upload.uploadFile(file, task.folder, task.existingId) { bytes, _ ->
                                cancellation.check(); transfer.bytesUploaded = bytes
                                runBlocking { publish(STATUS_SYNCING, "Uploading ${file.name.take(150)}") }
                            }
                        }
                        cancellation.check()
                        if (file.length() != initialSize || file.lastModified() != modified) throw IOException("File changed during upload: ${file.name}; it will be checked again")
                        db.syncedFileDao().upsert(SyncedFile(file.path, fileId, task.folder, initialSize, modified, System.currentTimeMillis()))
                        resolvers.getValue(task.pair.id).addToCache(task.folder, file.name, initialSize, fileId)
                        uploaded.incrementAndGet()
                        db.syncLogDao().removeFailed(file.path)
                        db.syncLogDao().insert(SyncLog(fileName = file.name, filePath = file.path, action = "uploaded", fileSize = initialSize, syncPairName = task.pair.localDisplayName))
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        cancellation.check()
                        failed.incrementAndGet()
                        if (SyncPolicy.transient(e)) retryableFailure.set(true)
                        db.syncLogDao().insert(SyncLog(fileName = file.name, filePath = file.path, action = "failed", fileSize = initialSize,
                            errorMessage = SyncPolicy.message(e), syncPairName = task.pair.localDisplayName))
                    } finally { activeSlots.remove(slot) }
                    publish(STATUS_SYNCING, "${uploaded.get()} uploaded, ${skipped.get()} unchanged, ${failed.get()} failed", force = true)
                }
            } }.joinAll()
        }
        cancellation.check()
        db.syncLogDao().deleteOlderThan(System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000)
        publish(if (failed.get() > 0) STATUS_FAILED else STATUS_COMPLETE, "${uploaded.get()} uploaded; ${failed.get()} failed", force = true)
        return if (failed.get() > 0) Result.failure(output(STATUS_FAILED, "${failed.get()} files failed")) else Result.success(output(STATUS_COMPLETE))
    }
    private fun output(status: String, error: String? = null): Data = Data.Builder().putString(KEY_STATUS, status).putString("error", error)
        .putInt(KEY_FILES_TOTAL, total).putInt(KEY_FILES_DONE, uploaded.get() + skipped.get() + failed.get())
        .putInt(KEY_FILES_UPLOADED, uploaded.get()).putInt(KEY_FILES_SKIPPED, skipped.get()).putInt(KEY_FILES_FAILED, failed.get()).build()

    private suspend fun publish(status: String, text: String, force: Boolean = false) {
        cancellation.check()
        val now = System.currentTimeMillis()
        val previous = lastProgress.get()
        if (!force && (now - previous < 1000 || !lastProgress.compareAndSet(previous, now))) return
        if (force) lastProgress.set(now)
        val data = Data.Builder().putAll(output(status)).putString(KEY_CURRENT_FILE, text).putString(KEY_CURRENT_PAIR, "")
            .putInt(KEY_ACTIVE_COUNT, activeSlots.size)
        for (slot in 0 until PARALLEL_UPLOADS) activeSlots[slot]?.let { data.putString("slot_$slot", "${it.fileName}|${it.bytesUploaded}|${it.totalBytes}") }
        setProgress(data.build())
        setForeground(foreground(text))
    }
    private fun notifyFinished(message: String) {
        runCatching {
            val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(NotificationChannel("sync_results", "Sync results", NotificationManager.IMPORTANCE_DEFAULT))
            val open = android.app.PendingIntent.getActivity(applicationContext, 1002,
                android.content.Intent(applicationContext, MainActivity::class.java), android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
            manager.notify(1004, NotificationCompat.Builder(applicationContext, "sync_results").setContentTitle("SyncDrive")
                .setContentText(message).setStyle(NotificationCompat.BigTextStyle().bigText(message)).setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentIntent(open).setAutoCancel(true).build())
        }
    }
    private fun foreground(message: String): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        manager.createNotificationChannel(NotificationChannel("sync_channel", "SyncDrive Sync", NotificationManager.IMPORTANCE_LOW))
        val cancel = android.app.PendingIntent.getBroadcast(applicationContext, 1001,
            android.content.Intent(applicationContext, CancelSyncReceiver::class.java),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(applicationContext, "sync_channel").setContentTitle("SyncDrive")
            .setContentText(message).setSmallIcon(android.R.drawable.stat_sys_upload).setOngoing(true).addAction(0, "Cancel sync", cancel).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(1001, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(1001, notification)
    }
}
