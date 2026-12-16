package com.example.drivesyncfix

import com.google.api.client.googleapis.json.GoogleJsonResponseException
import com.google.api.client.http.FileContent
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File as DriveFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URLConnection
import java.util.ArrayDeque
import java.util.concurrent.CancellationException

/** Stable IDs make create retries idempotent; existing files are updated in place. */
class DriveUploadManager internal constructor(private val drive: Drive, private val cancellation: SyncCancellation = SyncCancellation()) {
    private val ids = ArrayDeque<String>()
    @Synchronized private fun nextId(): String {
        cancellation.check()
        if (ids.isEmpty()) ids.addAll(drive.files().generateIds().setCount(1000).setSpace("drive").execute().ids)
        return ids.pollFirst() ?: throw IOException("Drive did not return a file ID")
    }
    fun uploadFile(file: File, folderId: String, existingId: String? = null, progress: (Long, Long) -> Unit): String {
        cancellation.check()
        if (!file.isFile) throw FileNotFoundException("File disappeared: ${file.name}")
        if (!file.canRead()) throw FileNotFoundException("File is unreadable: ${file.name}")
        val stableId = existingId ?: nextId()
        var update = existingId != null
        var last: Exception? = null
        for (attempt in 0 until 3) {
            cancellation.check()
            try { return execute(file, folderId, stableId, update, progress) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                cancellation.check()
                if (e is GoogleJsonResponseException && e.statusCode == 409 && !update) {
                    val committed = drive.files().get(stableId).setFields("id,name,parents,size,md5Checksum").execute()
                    if (committed.name != file.name || committed.parents?.contains(folderId) != true) throw e
                    if (committed.getSize() == file.length() && committed.md5Checksum.equals(BackupVerifier.checksum(file) { cancellation.check() }, true)) return stableId
                    update = true // Our reserved ID exists with incomplete content; finish it without another copy.
                } else if (!SyncPolicy.transient(e)) throw e
                last = e
                if (attempt < 2) cancellation.pause(1000L * (attempt + 1))
            }
        }
        throw last ?: IOException("Upload could not finish: ${file.name}")
    }
    private fun execute(file: File, folderId: String, id: String, update: Boolean, progress: (Long, Long) -> Unit): String {
        cancellation.check()
        val media = FileContent(URLConnection.guessContentTypeFromName(file.name) ?: "application/octet-stream", file)
        val metadata = DriveFile().setId(id).setName(file.name).setParents(listOf(folderId))
        if (update) {
            val request = drive.files().update(id, null, media).setFields("id")
            request.mediaHttpUploader.apply {
                isDirectUploadEnabled = file.length() < 5L * 1024 * 1024
                chunkSize = 8 * 1024 * 1024
                setProgressListener { cancellation.check(); progress(it.numBytesUploaded, file.length()) }
            }
            return request.execute().id
        }
        val request = drive.files().create(metadata, media).setFields("id")
        request.mediaHttpUploader.apply {
            isDirectUploadEnabled = file.length() < 5L * 1024 * 1024
            chunkSize = 8 * 1024 * 1024
            setProgressListener { cancellation.check(); progress(it.numBytesUploaded, file.length()) }
        }
        return request.execute().id
    }
}
