package com.example.drivesyncfix

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

class AutomaticUploadWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        const val UNIQUE_WORK = "automatic_upload_queue"
        const val TAG = "AutomaticUpload"
        private const val CHANNEL = "automatic_upload"
        private const val NOTIFICATION_ID = 1002
        private const val MAX_RETRIES = 5
        internal const val STALE_CLAIM_MS = 10L * 60L * 1000L

        /**
         * Builds a fast one-time upload request with zero initial delay and expedited
         * execution fallback when expedited quota is exhausted.
         */
        internal fun buildRequest(): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<AutomaticUploadWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .addTag(TAG)
                .build()

        /**
         * Uses ExistingWorkPolicy.KEEP so an in-flight upload is never cancelled mid-stream.
         * Newly inserted queue rows are picked up by the running worker's drain loop, or by
         * the next queued run if the current worker is already exiting.
         */
        fun enqueue(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_WORK,
                ExistingWorkPolicy.KEEP,
                buildRequest()
            )
            Log.d(TAG, "WorkManager scheduled unique=$UNIQUE_WORK policy=KEEP expeditedFallback=true")
        }

        /**
         * Atomically recovers stale `uploading` claims and claims the next eligible entry
         * inside currently selected source folders. Executed in a single SQLite write
         * transaction so two concurrent workers can NEVER claim the same item.
         */
        internal fun claimNextEligibleEntry(
            db: SyncDatabase,
            selectedFolders: List<SourceFolder>,
            claimToken: String,
            now: Long,
            staleAfterMs: Long = STALE_CLAIM_MS,
            externalStorageRoot: File? = null
        ): AutomaticUploadQueueEntry? {
            var claimed: AutomaticUploadQueueEntry? = null
            db.runInTransaction {
                val dao = db.automaticUploadQueueDao()
                dao.recoverStaleClaims(staleBeforeMs = now - staleAfterMs)

                val candidates = dao.getClaimable()
                for (entry in candidates) {
                    if (entry.status !in QueueStatus.CLAIMABLE_SET) continue
                    val inSelected = SourceIdentity.belongsToAnySelectedFolder(
                        entry.sourceUri,
                        entry.sourcePath,
                        selectedFolders,
                        externalStorageRoot
                    )
                    if (!inSelected) {
                        dao.pauseEntry(
                            entry.identityKey,
                            "Paused: source folder is no longer selected"
                        )
                        continue
                    }
                    // Respect simple per-entry backoff for retry entries within this drain loop
                    if (entry.status == QueueStatus.RETRY && entry.lastAttemptAt != null) {
                        val backoffMs = (entry.retryCount.coerceIn(1, 5) * 30_000L)
                        if (now - entry.lastAttemptAt < backoffMs) {
                            continue
                        }
                    }
                    val updated = dao.claimEntryAtomic(entry.identityKey, claimToken, now)
                    if (updated == 1) {
                        claimed = entry.copy(
                            status = QueueStatus.UPLOADING,
                            claimToken = claimToken,
                            claimedAt = now,
                            lastAttemptAt = now
                        )
                        break
                    }
                }
            }
            return claimed
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        createNotificationChannel()
        return createForegroundInfo("Uploading queued files")
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val db = SyncDatabase.getInstance(applicationContext)
        val dao = db.automaticUploadQueueDao()
        Log.d(TAG, "Worker started id=$id")

        val account = AuthManager.getLastSignedInAccount(applicationContext)?.email
        if (account.isNullOrBlank()) {
            Log.w(TAG, "No signed-in account; stopping automatic upload worker")
            return@withContext Result.failure()
        }
        val folderManager = DeviceDriveFolderManager(applicationContext)
        val cachedFolder = folderManager.getCached(account)
        if (cachedFolder == null || !folderManager.isVerified(account)) {
            Log.w(TAG, "Device Drive folder not verified; stopping automatic upload worker")
            return@withContext Result.failure()
        }

        val deviceUuid = DeviceIdentityManager(applicationContext).getOrCreateUuid()
        val uploadManager = DriveUploadManager(applicationContext) {
            AuthManager.getFreshAccessToken(applicationContext)
        }

        createNotificationChannel()
        var needsRetry = false

        while (!isStopped) {
            val selectedFolders = SourceFolderStore(applicationContext).load()
            if (selectedFolders.isEmpty()) {
                Log.d(TAG, "No source folders selected; pausing any pending entries")
                db.runInTransaction {
                    for (entry in dao.getClaimable()) {
                        dao.pauseEntry(entry.identityKey, "Paused: source folder is no longer selected")
                    }
                }
                break
            }

            val claimToken = UUID.randomUUID().toString()
            val entry = claimNextEligibleEntry(
                db = db,
                selectedFolders = selectedFolders,
                claimToken = claimToken,
                now = System.currentTimeMillis()
            ) ?: break

            safeSetForeground(entry.fileName)

            val outcome = processClaimedEntry(
                db = db,
                entry = entry,
                claimToken = claimToken,
                selectedFolders = selectedFolders,
                targetFolderId = cachedFolder.id,
                deviceUuid = deviceUuid,
                uploadManager = uploadManager
            )
            if (outcome == EntryOutcome.RETRY_LATER) {
                needsRetry = true
            }
        }

        // If any retry entries remain waiting on backoff, ask WorkManager to retry them.
        // Note: ExistingWorkPolicy.KEEP ignores enqueue() calls made while THIS worker is still
        // RUNNING, so all pending entries are drained inside the loop above rather than re-enqueued here.
        val remainingRetry = dao.retryCount()
        return@withContext if (needsRetry || remainingRetry > 0) {
            Result.retry()
        } else {
            Result.success()
        }
    }

    private enum class EntryOutcome {
        DONE,
        RETRY_LATER
    }

    private fun processClaimedEntry(
        db: SyncDatabase,
        entry: AutomaticUploadQueueEntry,
        claimToken: String,
        selectedFolders: List<SourceFolder>,
        targetFolderId: String,
        deviceUuid: String,
        uploadManager: DriveUploadManager
    ): EntryOutcome {
        val dao = db.automaticUploadQueueDao()

        // Re-verify ownership and source folder selection immediately before network I/O
        if (!SourceIdentity.belongsToAnySelectedFolder(entry.sourceUri, entry.sourcePath, selectedFolders)) {
            dao.pauseEntry(entry.identityKey, "Paused: source folder is no longer selected")
            return EntryOutcome.DONE
        }

        if (entry.targetFolderId != targetFolderId) {
            dao.update(
                entry.copy(
                    status = QueueStatus.FAILED,
                    errorDetails = "Target folder changed; upload cancelled",
                    completedAt = System.currentTimeMillis(),
                    claimToken = null,
                    claimedAt = null
                )
            )
            return EntryOutcome.DONE
        }

        try {
            val logicalSource = SourceIdentity.canonicalSourceForEntry(entry)
            val backupIdentityHash = entry.backupIdentityHash?.takeIf { it.isNotBlank() }
                ?: SourceIdentity.backupIdentityHash(deviceUuid, logicalSource)

            val openStream: () -> java.io.InputStream = if (entry.sourceUri != null) {
                {
                    applicationContext.contentResolver.openInputStream(Uri.parse(entry.sourceUri))
                        ?: throw FileNotFoundException("Source URI is no longer accessible: ${entry.fileName}")
                }
            } else {
                val file = entry.sourcePath?.let(::File)
                    ?: throw FileNotFoundException("Source path missing for ${entry.fileName}")
                if (!file.exists() || !file.canRead()) {
                    throw FileNotFoundException("Source file is no longer readable: ${entry.fileName}")
                }
                { file.inputStream() }
            }

            // Compute streaming SHA-256 + MD5 in a single pass (zero full-file buffering)
            // so content revision hash and legacy Drive MD5 matching are always exact.
            val digests = SourceIdentity.computeDigests(openStream)
            val contentRevisionHash = SourceIdentity.contentRevisionHash(
                deviceUuid = deviceUuid,
                canonicalSource = logicalSource,
                size = digests.bytesRead,
                contentSha256 = digests.sha256,
                lastModifiedMs = entry.lastModified
            )

            // Persist computed contentHash & revisionKey before hitting Drive
            dao.updateContentHash(entry.identityKey, digests.sha256, contentRevisionHash)

            // Short-circuit if this exact logical source + content SHA-256 is already completed locally
            val existingCompleted = dao.findCompletedByLogicalSource(logicalSource)
                .firstOrNull { it.contentHash == digests.sha256 && !it.driveFileId.isNullOrBlank() }
            if (existingCompleted != null) {
                Log.d(TAG, "Skipping upload; matching completed revision exists id=${existingCompleted.driveFileId} name=${entry.fileName}")
                dao.markCompleted(
                    identityKey = entry.identityKey,
                    driveFileId = existingCompleted.driveFileId,
                    contentHash = digests.sha256,
                    now = System.currentTimeMillis()
                )
                LogProgress(applicationContext).lastSuccess(entry.fileName)
                return EntryOutcome.DONE
            }

            val idempotency = UploadIdempotency(
                deviceUuid = deviceUuid,
                logicalSourceKey = logicalSource,
                backupIdentityHash = backupIdentityHash,
                contentRevisionHash = contentRevisionHash,
                contentSha256 = digests.sha256,
                contentMd5 = digests.md5,
                existingSessionUri = entry.uploadSessionUri,
                onSessionUriCreated = { uri -> dao.updateUploadSessionUri(entry.identityKey, uri) }
            )

            Log.d(TAG, "Google Drive upload starting name=${entry.fileName} size=${digests.bytesRead}")
            val driveFileId = if (entry.sourceUri != null) {
                uploadManager.uploadStream(
                    name = entry.fileName,
                    size = digests.bytesRead,
                    mimeType = entry.mimeType,
                    driveFolderId = targetFolderId,
                    openStream = openStream,
                    skipExisting = false,
                    idempotency = idempotency
                ) { _, _ -> }
            } else {
                val file = File(entry.sourcePath!!)
                uploadManager.uploadFile(
                    localFile = file,
                    driveFolderId = targetFolderId,
                    idempotency = idempotency
                ) { _, _ -> }
            }

            // Confirm our claim wasn't revoked (e.g. folder removed mid-upload) before overwriting status
            val current = dao.findByIdentity(entry.identityKey)
            if (current?.status == QueueStatus.PAUSED_SOURCE_REMOVED) {
                // Record the Drive file ID safely while preserving paused status audit trail
                dao.update(
                    current.copy(
                        driveFileId = driveFileId,
                        contentHash = digests.sha256,
                        completedAt = System.currentTimeMillis(),
                        errorDetails = "Completed upload after folder removal (Drive ID: $driveFileId)"
                    )
                )
                return EntryOutcome.DONE
            }

            dao.markCompleted(
                identityKey = entry.identityKey,
                driveFileId = driveFileId,
                contentHash = digests.sha256,
                now = System.currentTimeMillis()
            )
            LogProgress(applicationContext).lastSuccess(entry.fileName)
            Log.d(TAG, "Drive upload completed name=${entry.fileName} id=$driveFileId")
            return EntryOutcome.DONE
        } catch (e: CancellationException) {
            // Release claim cleanly back to 'retry' so next worker reconciles Drive before retrying
            releaseClaimToRetry(dao, entry, claimToken, "Upload interrupted; will verify Drive before retry")
            throw e
        } catch (e: AuthManager.AuthorizationRequiredException) {
            Log.w(TAG, "Background Google Drive authorization requires user attention for ${entry.fileName}")
            dao.update(
                entry.copy(
                    status = QueueStatus.RETRY,
                    errorDetails = "Google Drive authorization needs refresh; open PhotoBackup to re-authorize",
                    claimToken = null,
                    claimedAt = null,
                    lastAttemptAt = System.currentTimeMillis()
                )
            )
            return EntryOutcome.RETRY_LATER
        } catch (e: DuplicateRemoteFilesException) {
            Log.w(TAG, "Duplicate remote files detected for ${entry.fileName}: ${e.matchingFileIds}")
            dao.update(
                entry.copy(
                    status = QueueStatus.FAILED,
                    errorDetails = e.message,
                    completedAt = System.currentTimeMillis(),
                    claimToken = null,
                    claimedAt = null
                )
            )
            return EntryOutcome.DONE
        } catch (e: FileNotFoundException) {
            Log.w(TAG, "Source file unavailable for ${entry.fileName}: ${e.message}")
            dao.update(
                entry.copy(
                    status = QueueStatus.FAILED,
                    errorDetails = e.message ?: "Source file not found",
                    completedAt = System.currentTimeMillis(),
                    claimToken = null,
                    claimedAt = null
                )
            )
            return EntryOutcome.DONE
        } catch (e: Exception) {
            val retry = entry.retryCount + 1
            val message = e.message ?: e::class.java.simpleName
            val terminal = retry >= MAX_RETRIES || e is SecurityException
            dao.update(
                entry.copy(
                    status = if (terminal) QueueStatus.FAILED else QueueStatus.RETRY,
                    retryCount = retry,
                    errorDetails = message,
                    completedAt = if (terminal) System.currentTimeMillis() else null,
                    claimToken = null,
                    claimedAt = null,
                    lastAttemptAt = System.currentTimeMillis()
                )
            )
            Log.w(TAG, "Google Drive upload failure name=${entry.fileName} retry=$retry terminal=$terminal retryReason=$message")
            return if (terminal) EntryOutcome.DONE else EntryOutcome.RETRY_LATER
        }
    }

    private fun releaseClaimToRetry(
        dao: AutomaticUploadQueueDao,
        entry: AutomaticUploadQueueEntry,
        claimToken: String,
        message: String
    ) {
        runCatching {
            val current = dao.findByIdentity(entry.identityKey)
            if (current != null && current.claimToken == claimToken && current.status == QueueStatus.UPLOADING) {
                dao.update(
                    current.copy(
                        status = QueueStatus.RETRY,
                        claimToken = null,
                        claimedAt = null,
                        errorDetails = message,
                        lastAttemptAt = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    private suspend fun safeSetForeground(fileName: String) {
        try {
            setForeground(createForegroundInfo(fileName))
        } catch (e: Exception) {
            // Foreground service may throw ForegroundServiceStartNotAllowedException on Android 12+
            // when started from background; WorkManager still continues execution safely.
            Log.w(TAG, "Could not promote upload worker to foreground: ${e::class.java.simpleName}")
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = applicationContext.getSystemService(NotificationManager::class.java)
            if (manager != null && manager.getNotificationChannel(CHANNEL) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Automatic uploads", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }

    private fun createForegroundInfo(fileName: String): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setContentTitle("PhotoBackup automatic upload")
            .setContentText(fileName)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }
}

internal class LogProgress(context: Context) {
    private val prefs = context.getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)
    fun lastSuccess(fileName: String) {
        prefs.edit()
            .putString("last_success", fileName)
            .putLong("last_success_at", System.currentTimeMillis())
            .apply()
    }
}
