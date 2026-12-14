package com.example.drivesyncfix

import android.content.Context
import com.google.api.client.http.HttpBackOffIOExceptionHandler
import com.google.api.client.http.HttpBackOffUnsuccessfulResponseHandler
import com.google.api.client.http.HttpUnsuccessfulResponseHandler
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.client.util.ExponentialBackOff
import com.google.api.services.drive.Drive
import java.io.IOException
import java.util.ArrayDeque

/** Independent read-only listing: does not trust upload history or cached sync records. */
class DriveBackupReader internal constructor(private val drive: Drive) {
    constructor(context: Context) : this(service(context))
    data class FolderTotal(var files: Int = 0, var bytes: Long = 0)
    data class Snapshot(
        val files: Map<String, List<BackupVerifier.RemoteFile>>,
        val ambiguousFolders: Set<String>,
        val folders: Map<String, FolderTotal>
    )

    suspend fun snapshot(rootId: String, checkpoint: () -> Unit, onFolder: suspend (Int) -> Unit): Snapshot {
        checkpoint()
        val root = drive.files().get(rootId).setFields("mimeType,trashed").execute()
        if (root.mimeType != FOLDER || root.trashed == true) throw IOException("Drive destination is not an accessible folder")
        val files = mutableMapOf<String, MutableList<BackupVerifier.RemoteFile>>()
        val folders = mutableMapOf<String, FolderTotal>("" to FolderTotal())
        val folderPaths = mutableSetOf("")
        val ambiguous = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        val pending = ArrayDeque<Pair<String, String>>()
        pending.add(rootId to "")
        while (pending.isNotEmpty()) {
            checkpoint()
            val (id, path) = pending.removeFirst()
            if (!visited.add(id)) throw IOException("Repeated Drive folder; listing cannot be verified")
            var token: String? = null
            do {
                checkpoint()
                val result = drive.files().list()
                    .setQ("'${id.replace("'", "\\'")}' in parents and trashed = false")
                    .setPageSize(1000).setPageToken(token)
                    .setFields("nextPageToken,incompleteSearch,files(id,name,mimeType,size,md5Checksum,capabilities(canDownload))")
                    .execute()
                if (result.incompleteSearch == true) throw IOException("Drive returned an incomplete listing")
                for (file in result.files.orEmpty()) {
                    checkpoint()
                    // Slashes are valid in Drive names, but cannot represent one Android path segment.
                    if (file.name.contains('/')) throw IOException("Drive contains a name with '/'; cannot map its folder structure safely")
                    val relative = if (path.isEmpty()) file.name else "$path/${file.name}"
                    if (file.mimeType == FOLDER) {
                        if (!folderPaths.add(relative)) ambiguous.add(relative)
                        folders.getOrPut(relative) { FolderTotal() }
                        pending.add(file.id to relative)
                    } else {
                        files.getOrPut(relative) { mutableListOf() }.add(BackupVerifier.RemoteFile(file.getSize(), file.md5Checksum, file.id, file.mimeType.orEmpty(), file.capabilities?.canDownload != false))
                        folders.getOrPut(path) { FolderTotal() }.apply {
                            this.files++
                            bytes += file.getSize() ?: 0L
                        }
                    }
                }
                token = result.nextPageToken
            } while (token != null)
            onFolder(visited.size)
        }
        return Snapshot(files, ambiguous, folders)
    }

    companion object {
        private const val FOLDER = "application/vnd.google-apps.folder"
        internal fun service(context: Context): Drive = Drive.Builder(NetHttpTransport(), GsonFactory.getDefaultInstance()) { request ->
            request.headers.authorization = "Bearer ${AuthManager.getFreshAccessToken(context)}"
            request.connectTimeout = 30_000
            request.readTimeout = 30_000
            request.numberOfRetries = 5
            val backoff = HttpBackOffUnsuccessfulResponseHandler(ExponentialBackOff()).apply {
                setBackOffRequired { it.statusCode == 429 || it.statusCode == 403 || it.statusCode in 500..599 }
            }
            request.unsuccessfulResponseHandler = HttpUnsuccessfulResponseHandler { req, response, retry ->
                if (response.statusCode == 401 && retry) {
                    req.headers.authorization = "Bearer ${AuthManager.refreshAccessToken(context)}"
                    true
                } else backoff.handleResponse(req, response, retry)
            }
            request.ioExceptionHandler = HttpBackOffIOExceptionHandler(ExponentialBackOff())
        }.setApplicationName("SyncDrive").build()

    }
}
