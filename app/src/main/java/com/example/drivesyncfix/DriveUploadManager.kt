package com.example.drivesyncfix

import android.content.Context
import android.util.Log
import com.google.api.client.http.*
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.client.util.ExponentialBackOff
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File as DriveFile
import java.io.File
import kotlinx.coroutines.CancellationException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/**
 * Robust upload manager using the official Google Drive Java client library.
 *
 * Resilience features:
 *   - Automatic exponential backoff retry on 403 (Rate Limits) & 429 (Too Many Requests)
 *   - Automatic retry on 5xx (Google backend errors)
 *   - Automatic token refresh & retry on 401 (Expired Token)
 *   - Automatic retry on IOExceptions (SocketTimeout, network dropouts)
 *   - Direct upload for small files (<5MB), chunked resumable upload for large files (no size limit)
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
     * Uploads a file to Drive. Handles files of any size with automatic retries.
     * Throws an exception if all retries are exhausted or file is unreadable.
     */
    fun uploadFile(
        localFile: File,
        driveFolderId: String,
        progressListener: ((bytesUploaded: Long, totalBytes: Long) -> Unit)? = null
    ): String {
        if (!localFile.exists()) {
            throw FileNotFoundException("File no longer exists: ${localFile.absolutePath}")
        }
        if (!localFile.canRead()) {
            throw IOException("File cannot be read (permission or locked): ${localFile.name}")
        }

        var attempt = 0
        var lastException: Exception? = null

        while (attempt < 3) {
            try {
                cancellation.check()
                return executeUpload(localFile, driveFolderId, progressListener)
            } catch (e: Exception) {
                cancellation.check()
                if (e is CancellationException) throw e
                lastException = e
                attempt++
                Log.w(TAG, "Upload attempt $attempt failed for ${localFile.name}: ${e.message}")

                if (attempt < 3) {
                    try {
                        cancellation.pause(1000L * attempt)
                    } catch (_: InterruptedException) { throw CancellationException("Sync interrupted") }
                }
            }
        }

        throw lastException ?: IOException("Upload failed after multiple attempts for ${localFile.name}")
    }

    private fun executeUpload(
        localFile: File,
        driveFolderId: String,
        progressListener: ((bytesUploaded: Long, totalBytes: Long) -> Unit)?
    ): String {
        val mimeType = guessMimeType(localFile)

        val fileMetadata = DriveFile().apply {
            name = localFile.name
            parents = listOf(driveFolderId)
        }

        val mediaContent = FileContent(mimeType, localFile)

        val request = driveService.files().create(fileMetadata, mediaContent)
            .setFields("id")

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
        verifyParent(driveFile.id, driveFolderId)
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
    ): String {
        if (skipExisting) findExistingFile(driveFolderId, name, size)?.let { return it }

        var attempt = 0
        var lastException: Exception? = null
        while (attempt < 3) {
            try {
                cancellation.check()
                openStream().use { input ->
                    val mediaContent = InputStreamContent(mimeType, input).apply {
                        length = if (size >= 0) size else 0
                    }
                    val metadata = DriveFile().apply {
                        this.name = name
                        parents = listOf(driveFolderId)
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
                    verifyParent(driveFile.id, driveFolderId)
                    return driveFile.id
                }
            } catch (e: Exception) {
                cancellation.check()
                if (e is CancellationException) throw e
                lastException = e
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

    private fun findExistingFile(folderId: String, name: String, size: Long): String? {
        val escapedName = name.replace("\\", "\\\\").replace("'", "\\'")
        var pageToken: String? = null
        do {
            val page = driveService.files().list()
                .setQ("'$folderId' in parents and name = '$escapedName' and trashed = false")
                .setFields("nextPageToken,files(id,name,size)")
                .setPageSize(100)
                .setPageToken(pageToken)
                .execute()
            for (file in page.files.orEmpty()) {
                val driveSize = file.getSize()
                if (driveSize == size) return file.id
            }
            pageToken = page.nextPageToken
        } while (pageToken != null)
        return null
    }

    private fun verifyParent(fileId: String, folderId: String) {
        val file = driveService.files().get(fileId).setFields("id,parents").execute()
        if (file.parents.orEmpty().none { it == folderId }) {
            throw IOException("Uploaded file parent does not match device folder")
        }
    }

    private fun guessMimeType(file: File): String {
        val ext = file.extension.lowercase()
        return android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}
