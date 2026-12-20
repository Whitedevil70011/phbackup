package com.example.drivesyncfix

import android.content.Context
import android.util.Log
import com.google.api.client.http.*
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.client.util.ExponentialBackOff
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File as DriveFile
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * Robust upload manager using the official Google Drive Java client library.
 *
 * Resilience & Idempotency features:
 *   - Automatic exponential backoff retry on 403 (Rate Limits) & 429 (Too Many Requests)
 *   - Automatic retry on 5xx (Google backend errors)
 *   - Automatic token refresh & retry on 401 (Expired Token)
 *   - Automatic retry on IOExceptions (SocketTimeout, network dropouts)
 *   - Direct upload for small files (<5MB), chunked resumable upload for large files (no size limit)
 *   - Per-file serialization lock + Drive v3 `appProperties` written in the ORIGINAL create request
 *   - Pre-upload and pre-retry `appProperties` reconciliation to recover from interrupted uploads
 *   - Legacy fallback matching using exact parent + MD5 checksum + size (never name+size alone)
 *
 * Note on Drive API v3 limitations:
 *   Google Drive API v3 does not provide server-side idempotency keys or unique constraints
 *   on `appProperties` during `files.create`. Combining atomic Room queue claiming, per-file
 *   upload serialization, `appProperties` metadata at creation time, and pre-upload/pre-retry
 *   reconciliation strongly prevents duplicate uploads, though mathematical exactly-once creation
 *   across independent processes or devices cannot be guaranteed by the Drive API alone.
 */
class DriveUploadManager(
    private val context: Context,
    private val cancellation: SyncCancellation = SyncCancellation(),
    private val driveOverride: Drive? = null,
    private val accessTokenProvider: () -> String
) {
    companion object {
        private const val TAG = "DriveUploadManager"
        private const val DIRECT_UPLOAD_LIMIT = 5L * 1024 * 1024  // 5 MB
        private const val CHUNK_SIZE = 8 * 1024 * 1024  // 8 MB chunks
        private const val MAX_RETRIES = 5
        private const val SEARCH_PAGE_SIZE = 100

        // Process-wide per-file upload serialization locks so manual and automatic
        // uploads for the same (folder, backupIdentityHash, contentRevisionHash)
        // never race past the Drive lookup into simultaneous files.create calls.
        private val fileLocks = ConcurrentHashMap<String, ReentrantLock>()

        private fun lockFor(key: String): ReentrantLock =
            fileLocks.computeIfAbsent(key) { ReentrantLock() }
    }

    private val driveService: Drive by lazy {
        driveOverride?.let { return@lazy it }
        val transport = NetHttpTransport.Builder().setConnectionFactory(cancellation.factory).build()
        val jsonFactory = GsonFactory.getDefaultInstance()

        Drive.Builder(transport, jsonFactory) { request ->
            request.headers.authorization = "Bearer ${accessTokenProvider()}"
            request.numberOfRetries = MAX_RETRIES

            // Exponential backoff: 1s, 2s, 4s, 8s, 16s... up to 60s
            val backOff = ExponentialBackOff.Builder()
                .setInitialIntervalMillis(1000)
                .setMultiplier(2.0)
                .setMaxIntervalMillis(15000)
                .setMaxElapsedTimeMillis(60000)
                .build()

            val backOffHandler = HttpBackOffUnsuccessfulResponseHandler(backOff).apply {
                setBackOffRequired { response ->
                    val code = response.statusCode
                    code == 403 || code == 429 || code in 500..599
                }
            }

            request.unsuccessfulResponseHandler = HttpUnsuccessfulResponseHandler { req, res, supportsRetry ->
                if (res.statusCode == 401) {
                    Log.w(TAG, "Access token expired (401). Refreshing token…")
                    val freshToken = AuthManager.refreshAccessToken(context)
                    req.headers.authorization = "Bearer $freshToken"
                    true
                } else {
                    backOffHandler.handleResponse(req, res, supportsRetry)
                }
            }

            request.ioExceptionHandler = HttpBackOffIOExceptionHandler(backOff)
        }
            .setApplicationName("SyncDrive")
            .build()
    }

    /**
     * Outcome of a pre-upload / recovery lookup on Google Drive.
     */
    sealed class RemoteMatchResult {
        data object None : RemoteMatchResult()
        data class Unique(val fileId: String, val matchType: String) : RemoteMatchResult()
        data class Multiple(val fileIds: List<String>, val matchType: String) : RemoteMatchResult()
    }

    /**
     * Uploads a file to Drive. Handles files of any size with automatic retries.
     * When [idempotency] is provided, serializes per logical revision, attaches
     * `appProperties` in the original create request, checks Drive before uploading,
     * and reconciles Drive before retrying after an uncertain failure.
     */
    fun uploadFile(
        localFile: File,
        driveFolderId: String,
        progressListener: ((bytesUploaded: Long, totalBytes: Long) -> Unit)? = null
    ): String = uploadFile(localFile, driveFolderId, idempotency = null, progressListener = progressListener)

    fun uploadFile(
        localFile: File,
        driveFolderId: String,
        idempotency: UploadIdempotency?,
        progressListener: ((bytesUploaded: Long, totalBytes: Long) -> Unit)? = null
    ): String {
        if (!localFile.exists()) {
            throw FileNotFoundException("File no longer exists: ${localFile.absolutePath}")
        }
        if (!localFile.canRead()) {
            throw IOException("File cannot be read (permission or locked): ${localFile.name}")
        }

        val lockKey = idempotency?.let { "$driveFolderId|${it.backupIdentityHash}|${it.contentRevisionHash}" }
        val lock = lockKey?.let(::lockFor)
        lock?.lock()
        try {
            return uploadFileLocked(localFile, driveFolderId, idempotency, progressListener)
        } finally {
            lock?.unlock()
        }
    }

    private fun uploadFileLocked(
        localFile: File,
        driveFolderId: String,
        idempotency: UploadIdempotency?,
        progressListener: ((bytesUploaded: Long, totalBytes: Long) -> Unit)?
    ): String {
        if (idempotency != null) {
            resolveExistingRemoteMatch(driveFolderId, localFile.length(), idempotency)?.let { return it }
        }

        var attempt = 0
        var lastException: Exception? = null
        var uncertainOutcome = false

        while (attempt < 3) {
            try {
                cancellation.check()
                if (uncertainOutcome && idempotency != null) {
                    Log.d(TAG, "Reconciling Drive before retry after uncertain outcome name=${localFile.name}")
                    resolveExistingRemoteMatch(driveFolderId, localFile.length(), idempotency)?.let { recoveredId ->
                        Log.d(TAG, "Recovered existing Drive file after uncertain upload id=$recoveredId name=${localFile.name}")
                        return recoveredId
                    }
                }
                return executeUpload(localFile, driveFolderId, idempotency, progressListener)
            } catch (e: DuplicateRemoteFilesException) {
                throw e
            } catch (e: Exception) {
                cancellation.check()
                if (e is CancellationException) throw e
                lastException = e
                uncertainOutcome = true
                attempt++
                Log.w(TAG, "Upload attempt $attempt failed for ${localFile.name}: ${e.message}")

                if (attempt < 3) {
                    try {
                        cancellation.pause(1000L * attempt)
                    } catch (_: InterruptedException) {
                        throw CancellationException("Sync interrupted")
                    }
                }
            }
        }

        throw lastException ?: IOException("Upload failed after multiple attempts for ${localFile.name}")
    }

    private fun executeUpload(
        localFile: File,
        driveFolderId: String,
        idempotency: UploadIdempotency?,
        progressListener: ((bytesUploaded: Long, totalBytes: Long) -> Unit)?
    ): String {
        val mimeType = guessMimeType(localFile)

        val fileMetadata = DriveFile().apply {
            name = localFile.name
            parents = listOf(driveFolderId)
            if (idempotency != null) {
                appProperties = idempotency.toAppProperties()
            }
        }

        val mediaContent = FileContent(mimeType, localFile)

        val request = driveService.files().create(fileMetadata, mediaContent)
            .setFields("id,parents")

        val uploader = request.mediaHttpUploader
        if (localFile.length() < DIRECT_UPLOAD_LIMIT) {
            uploader.isDirectUploadEnabled = true
        } else {
            uploader.isDirectUploadEnabled = false
            uploader.chunkSize = CHUNK_SIZE
        }

        if (progressListener != null) {
            uploader.setProgressListener { progress ->
                cancellation.check()
                progressListener(progress.numBytesUploaded, localFile.length())
            }
        }

        val driveFile = request.execute()
        verifyParent(driveFile, driveFolderId, requireExplicitCheck = idempotency != null)
        return driveFile.id
    }

    /**
     * Streaming upload used for SAF/content-URI selections. The caller keeps the
     * source URI/stream open through this call; no file is copied into memory.
     */
    fun uploadStream(
        name: String,
        size: Long,
        mimeType: String,
        driveFolderId: String,
        openStream: () -> InputStream,
        skipExisting: Boolean = true,
        progressListener: ((bytesUploaded: Long, totalBytes: Long) -> Unit)? = null
    ): String = uploadStream(
        name = name,
        size = size,
        mimeType = mimeType,
        driveFolderId = driveFolderId,
        openStream = openStream,
        skipExisting = skipExisting,
        idempotency = null,
        progressListener = progressListener
    )

    fun uploadStream(
        name: String,
        size: Long,
        mimeType: String,
        driveFolderId: String,
        openStream: () -> InputStream,
        skipExisting: Boolean = true,
        idempotency: UploadIdempotency?,
        progressListener: ((bytesUploaded: Long, totalBytes: Long) -> Unit)? = null
    ): String {
        val lockKey = idempotency?.let { "$driveFolderId|${it.backupIdentityHash}|${it.contentRevisionHash}" }
        val lock = lockKey?.let(::lockFor)
        lock?.lock()
        try {
            return uploadStreamLocked(name, size, mimeType, driveFolderId, openStream, skipExisting, idempotency, progressListener)
        } finally {
            lock?.unlock()
        }
    }

    private fun uploadStreamLocked(
        name: String,
        size: Long,
        mimeType: String,
        driveFolderId: String,
        openStream: () -> InputStream,
        skipExisting: Boolean,
        idempotency: UploadIdempotency?,
        progressListener: ((bytesUploaded: Long, totalBytes: Long) -> Unit)?
    ): String {
        if (idempotency != null) {
            resolveExistingRemoteMatch(driveFolderId, size, idempotency)?.let { return it }
        } else if (skipExisting) {
            // Without idempotency metadata, never silently skip by name+size alone in PhotoBackup flows
            // (kept only for legacy SyncWorker compatibility when skipExisting is explicitly requested).
            findLegacyByNameAndSize(driveFolderId, name, size)?.let { return it }
        }

        var attempt = 0
        var lastException: Exception? = null
        var uncertainOutcome = false
        while (attempt < 3) {
            try {
                cancellation.check()
                if (uncertainOutcome && idempotency != null) {
                    Log.d(TAG, "Reconciling Drive before stream retry after uncertain outcome name=$name")
                    resolveExistingRemoteMatch(driveFolderId, size, idempotency)?.let { recoveredId ->
                        Log.d(TAG, "Recovered existing Drive file after uncertain stream upload id=$recoveredId name=$name")
                        return recoveredId
                    }
                }
                openStream().use { input ->
                    val mediaContent = InputStreamContent(mimeType, input).apply {
                        length = if (size >= 0) size else 0
                    }
                    val metadata = DriveFile().apply {
                        this.name = name
                        parents = listOf(driveFolderId)
                        if (idempotency != null) {
                            appProperties = idempotency.toAppProperties()
                        }
                    }
                    val request = driveService.files().create(metadata, mediaContent)
                        .setFields("id,parents")
                    val uploader = request.mediaHttpUploader
                    if (size < DIRECT_UPLOAD_LIMIT) {
                        uploader.isDirectUploadEnabled = true
                    } else {
                        uploader.isDirectUploadEnabled = false
                        uploader.chunkSize = CHUNK_SIZE
                    }
                    progressListener?.let { listener ->
                        uploader.setProgressListener { progress ->
                            cancellation.check()
                            listener(progress.numBytesUploaded, if (size >= 0) size else 0)
                        }
                    }
                    val driveFile = request.execute()
                    verifyParent(driveFile, driveFolderId, requireExplicitCheck = idempotency != null)
                    return driveFile.id
                }
            } catch (e: DuplicateRemoteFilesException) {
                throw e
            } catch (e: Exception) {
                cancellation.check()
                if (e is CancellationException) throw e
                lastException = e
                uncertainOutcome = true
                attempt++
                Log.w(TAG, "Streaming upload attempt $attempt failed for $name: ${e.message}")
                if (attempt < 3) {
                    try {
                        cancellation.pause(1000L * attempt)
                    } catch (_: InterruptedException) {
                        throw CancellationException("Sync interrupted")
                    }
                }
            }
        }
        throw lastException ?: IOException("Streaming upload failed after multiple attempts")
    }

    /**
     * Searches the exact destination [folderId] first by `appProperties` (device UUID +
     * backup identity hash + content revision hash), then by legacy content match
     * (exact parent + MD5 checksum + size). Never matches by filename+size alone.
     */
    fun findMatchingRemoteFile(
        folderId: String,
        fileSize: Long,
        idempotency: UploadIdempotency
    ): RemoteMatchResult {
        val byProps = findByAppProperties(folderId, idempotency)
        if (byProps !is RemoteMatchResult.None) return byProps

        val md5 = idempotency.contentMd5?.trim()?.lowercase()
        if (!md5.isNullOrBlank() && fileSize >= 0L) {
            return findLegacyByParentMd5AndSize(folderId, md5, fileSize)
        }
        return RemoteMatchResult.None
    }

    private fun resolveExistingRemoteMatch(
        folderId: String,
        fileSize: Long,
        idempotency: UploadIdempotency
    ): String? {
        return when (val match = findMatchingRemoteFile(folderId, fileSize, idempotency)) {
            is RemoteMatchResult.None -> null
            is RemoteMatchResult.Unique -> {
                Log.d(TAG, "Reusing existing Drive file id=${match.fileId} via ${match.matchType}")
                match.fileId
            }
            is RemoteMatchResult.Multiple -> {
                Log.w(TAG, "Multiple remote matches (${match.matchType}): ${match.fileIds.joinToString(",")}")
                throw DuplicateRemoteFilesException(
                    match.fileIds,
                    "Multiple matching Google Drive files found (${match.matchType}): ${match.fileIds.joinToString(", ")}. Upload skipped to prevent another duplicate."
                )
            }
        }
    }

    private fun findByAppProperties(folderId: String, idempotency: UploadIdempotency): RemoteMatchResult {
        val escapedFolder = escapeQuery(folderId)
        val escapedDevice = escapeQuery(idempotency.deviceUuid)
        val escapedId = escapeQuery(idempotency.backupIdentityHash)
        val escapedRev = escapeQuery(idempotency.contentRevisionHash)

        val query = "'$escapedFolder' in parents and trashed = false " +
            "and appProperties has { key='${SourceIdentity.PROP_DEVICE}' and value='$escapedDevice' } " +
            "and appProperties has { key='${SourceIdentity.PROP_IDENTITY}' and value='$escapedId' } " +
            "and appProperties has { key='${SourceIdentity.PROP_REVISION}' and value='$escapedRev' }"

        val matchedIds = linkedSetOf<String>()
        var pageToken: String? = null
        do {
            cancellation.check()
            val page = driveService.files().list()
                .setQ(query)
                .setFields("nextPageToken,incompleteSearch,files(id,name,parents,trashed,appProperties,size,md5Checksum)")
                .setPageSize(SEARCH_PAGE_SIZE)
                .setPageToken(pageToken)
                .execute()
            if (page.incompleteSearch == true) {
                throw IOException("Google Drive appProperties search was incomplete; refusing to upload blindly")
            }
            for (file in page.files.orEmpty()) {
                val id = file.id ?: continue
                val parents = file.parents.orEmpty()
                val props = file.appProperties.orEmpty()
                val parentOk = parents.contains(folderId)
                val notTrashed = file.trashed != true
                val propsOk = props[SourceIdentity.PROP_DEVICE] == idempotency.deviceUuid &&
                    props[SourceIdentity.PROP_IDENTITY] == idempotency.backupIdentityHash &&
                    props[SourceIdentity.PROP_REVISION] == idempotency.contentRevisionHash
                if (parentOk && notTrashed && propsOk) {
                    matchedIds.add(id)
                }
            }
            pageToken = page.nextPageToken
        } while (pageToken != null)

        return when (matchedIds.size) {
            0 -> RemoteMatchResult.None
            1 -> RemoteMatchResult.Unique(matchedIds.first(), "appProperties")
            else -> RemoteMatchResult.Multiple(matchedIds.toList(), "appProperties")
        }
    }

    /**
     * Identifies legacy uploads (which lack `appProperties`) using exact destination parent,
     * remote MD5 checksum, and exact file size. Filename + size alone is never used.
     */
    private fun findLegacyByParentMd5AndSize(
        folderId: String,
        expectedMd5: String,
        expectedSize: Long
    ): RemoteMatchResult {
        val escapedFolder = escapeQuery(folderId)
        val query = "'$escapedFolder' in parents and trashed = false and mimeType != 'application/vnd.google-apps.folder'"
        val matchedIds = linkedSetOf<String>()
        var pageToken: String? = null
        do {
            cancellation.check()
            val page = driveService.files().list()
                .setQ(query)
                .setFields("nextPageToken,incompleteSearch,files(id,name,parents,trashed,size,md5Checksum,appProperties)")
                .setPageSize(SEARCH_PAGE_SIZE)
                .setPageToken(pageToken)
                .execute()
            if (page.incompleteSearch == true) {
                throw IOException("Google Drive legacy checksum search was incomplete; refusing to upload blindly")
            }
            for (file in page.files.orEmpty()) {
                val id = file.id ?: continue
                val parentOk = file.parents.orEmpty().contains(folderId)
                val notTrashed = file.trashed != true
                val remoteSize = file.getSize()
                val remoteMd5 = file.md5Checksum?.trim()?.lowercase()
                if (parentOk && notTrashed && remoteSize == expectedSize && remoteMd5 == expectedMd5) {
                    matchedIds.add(id)
                }
            }
            pageToken = page.nextPageToken
        } while (pageToken != null)

        return when (matchedIds.size) {
            0 -> RemoteMatchResult.None
            1 -> RemoteMatchResult.Unique(matchedIds.first(), "legacy_md5_size")
            else -> RemoteMatchResult.Multiple(matchedIds.toList(), "legacy_md5_size")
        }
    }

    private fun findLegacyByNameAndSize(folderId: String, name: String, size: Long): String? {
        val escapedFolder = escapeQuery(folderId)
        val escapedName = escapeQuery(name)
        var pageToken: String? = null
        do {
            val page = driveService.files().list()
                .setQ("'$escapedFolder' in parents and name = '$escapedName' and trashed = false")
                .setFields("nextPageToken,files(id,name,size)")
                .setPageSize(SEARCH_PAGE_SIZE)
                .setPageToken(pageToken)
                .execute()
            for (file in page.files.orEmpty()) {
                if (file.getSize() == size) return file.id
            }
            pageToken = page.nextPageToken
        } while (pageToken != null)
        return null
    }

    private fun verifyParent(driveFile: DriveFile, folderId: String, requireExplicitCheck: Boolean) {
        val fileId = driveFile.id ?: throw IOException("Google Drive did not return a file ID")
        val returnedParents = driveFile.parents
        if (returnedParents != null) {
            if (returnedParents.none { it == folderId }) {
                throw IOException("Uploaded file parent does not match device folder")
            }
            return
        }
        if (!requireExplicitCheck) return
        val fetched = driveService.files().get(fileId).setFields("id,parents").execute()
        if (fetched.parents.orEmpty().none { it == folderId }) {
            throw IOException("Uploaded file parent does not match device folder")
        }
    }

    private fun escapeQuery(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")

    private fun guessMimeType(file: File): String {
        val ext = file.extension.lowercase()
        return android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}
