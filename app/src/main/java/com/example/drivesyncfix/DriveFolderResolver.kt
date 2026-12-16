package com.example.drivesyncfix

import android.content.Context
import android.util.Log
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File as DriveFile
import java.io.File
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves local folder paths to Drive folder IDs, creating folders as needed.
 * Uses the Google Drive client library for batch folder listing — one API call
 * per folder fetches up to 1000 files, cached in memory for instant lookups.
 *
 * Thread-safe for parallel operations.
 */
class DriveFolderResolver(
    private val context: Context,
    private val rootFolderId: String,
    private val cancellation: SyncCancellation = SyncCancellation(),
    private val driveOverride: Drive? = null,
    private val choices: DriveFolderChoices = DriveFolderChoices(context),
    private val history: Map<String,Map<String,Int>> = emptyMap()
) {
    companion object {
        private const val TAG = "DriveFolderResolver"
        private const val PAGE_SIZE = 1000
    }

    // Thread-safe caches
    private val folderCache = ConcurrentHashMap<String, String>().apply {
        put("", rootFolderId)
    }

    private val equivalentFolders = mutableMapOf<String,List<String>>()

    // folderId -> Map<"name|size" -> driveFileId>
    private val folderContentsCache = ConcurrentHashMap<String, Map<String, String>>()

    // Reuse a single Drive service instance with backoff and retry
    private val driveService: Drive by lazy {
        driveOverride?.let { return@lazy it }
        val transport = NetHttpTransport.Builder().setConnectionFactory(cancellation.factory).build()
        val jsonFactory = GsonFactory.getDefaultInstance()
        Drive.Builder(transport, jsonFactory) { request ->
            request.headers.authorization = "Bearer ${AuthManager.getFreshAccessToken(context)}"
            request.numberOfRetries = 5

            val backOff = com.google.api.client.util.ExponentialBackOff.Builder()
                .setInitialIntervalMillis(1000)
                .setMultiplier(2.0)
                .setMaxIntervalMillis(15000)
                .setMaxElapsedTimeMillis(60000)
                .build()

            val backOffHandler = com.google.api.client.http.HttpBackOffUnsuccessfulResponseHandler(backOff).apply {
                setBackOffRequired { response ->
                    val code = response.statusCode
                    code == 403 || code == 429 || code in 500..599
                }
            }

            request.unsuccessfulResponseHandler = com.google.api.client.http.HttpUnsuccessfulResponseHandler { req, res, supportsRetry ->
                if (res.statusCode == 401) {
                    val freshToken = AuthManager.refreshAccessToken(context)
                    req.headers.authorization = "Bearer $freshToken"
                    true
                } else {
                    backOffHandler.handleResponse(req, res, supportsRetry)
                }
            }

            request.ioExceptionHandler = com.google.api.client.http.HttpBackOffIOExceptionHandler(backOff)
        }
            .setApplicationName("SyncDrive")
            .build()
    }

    fun resolveFolderFor(relativeFilePath: String): String {
        val parentPath = File(relativeFilePath).parent ?: return rootFolderId
        return resolvePath(parentPath)
    }

    @Synchronized
    fun resolvePath(path: String): String {
        cancellation.check()
        folderCache[path]?.let { return it }

        val parentPath = File(path).parent ?: ""
        val parentId = if (parentPath.isEmpty()) rootFolderId else resolvePath(parentPath)
        val folderName = File(path).name

        val existingId = findChildFolder(parentId, folderName, path)
        val folderId = existingId ?: createFolder(parentId, folderName)

        folderCache[path] = folderId
        return folderId
    }

    /**
     * Checks if a file with this name and size exists on Drive.
     * On first call per folder, batch-fetches ALL files (paginated).
     * Subsequent lookups are instant HashMap lookups.
     */
    fun findExistingFile(folderId: String, fileName: String, fileSize: Long): String? {
        val contents = getFolderContents(folderId)
        return contents["$fileName|$fileSize"]
    }

    /**
     * Batch-fetch ALL files in a Drive folder using the client library.
     * Returns a map of "name|size" -> driveFileId.
     */
    @Synchronized
    fun getFolderContents(folderId: String): Map<String, String> {
        cancellation.check()
        folderContentsCache[folderId]?.let { return it }

        val drive = driveService
        val fileMap = mutableMapOf<String, String>()
        var pageToken: String? = null
        var totalFetched = 0

        val aliases = equivalentFolders[folderId] ?: listOf(folderId)
        try {
            for (matchingFolder in aliases) {
                pageToken = null
                do {
                    cancellation.check()
                    val result = drive.files().list()
                        .setQ("'$matchingFolder' in parents and trashed = false and mimeType != 'application/vnd.google-apps.folder'")
                        .setFields("nextPageToken,incompleteSearch,files(id,name,size)")
                        .setPageSize(PAGE_SIZE).setPageToken(pageToken).execute()
                    if (aliases.size > 1 && result.incompleteSearch == true) throw java.io.IOException("Incomplete duplicate-folder listing; try sync again")
                    for (file in result.files.orEmpty()) {
                        cancellation.check()
                        file.getSize()?.let { fileMap["${file.name}|$it"] = file.id }
                        totalFetched++
                    }
                    pageToken = result.nextPageToken
                } while (pageToken != null)
            }
        } catch (e: Exception) {
            cancellation.check()
            if (e is CancellationException || aliases.size > 1) throw e
            Log.e(TAG, "Failed to list folder $folderId: ${e.message}", e)
        }

        Log.d(TAG, "Cached $totalFetched files from Drive folder $folderId")
        folderContentsCache[folderId] = fileMap
        return fileMap
    }

    @Synchronized
    fun addToCache(folderId: String, fileName: String, fileSize: Long, fileId: String) {
        val contents = (folderContentsCache[folderId] ?: emptyMap()).toMutableMap()
        contents["$fileName|$fileSize"] = fileId
        folderContentsCache[folderId] = contents
    }

    private fun findChildFolder(parentId: String, name: String, path: String): String? {
        fun escape(value: String) = value.replace("\\", "\\\\").replace("'", "\\'")
        val found = mutableSetOf<String>()
        for (parent in equivalentFolders[parentId] ?: listOf(parentId)) {
            var token: String? = null
            do {
                cancellation.check()
                val page = driveService.files().list()
                    .setQ("'${escape(parent)}' in parents and name = '${escape(name)}' and mimeType = 'application/vnd.google-apps.folder' and trashed = false")
                    .setFields("nextPageToken,incompleteSearch,files(id)").setPageSize(100).setPageToken(token).execute()
                check(page.incompleteSearch != true) { "Drive folder search was incomplete; sync stopped before choosing a destination." }
                found.addAll(page.files.orEmpty().map { it.id })
                token = page.nextPageToken
            } while (token != null)
        }
        val selected=choices.select(parentId,name,found.toList(),history[path].orEmpty())
        if (selected != null) equivalentFolders[selected]=found.sorted()
        return selected
    }

    private fun createFolder(parentId: String, name: String): String {
        val drive = driveService
        val folderMetadata = DriveFile().apply {
            this.name = name
            this.mimeType = "application/vnd.google-apps.folder"
            this.parents = listOf(parentId)
        }
        val folder = drive.files().create(folderMetadata)
            .setFields("id")
            .execute()

        Log.d(TAG, "Created Drive folder '$name' -> ${folder.id}")
        return folder.id
    }
}
