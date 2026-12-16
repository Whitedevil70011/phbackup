package com.example.drivesyncfix

import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File as DriveFile
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** Complete paginated listings only. A failed page must never be mistaken for an empty Drive folder. */
class DriveFolderResolver internal constructor(
    private val rootFolderId: String, private val drive: Drive, private val cancellation: SyncCancellation = SyncCancellation()
) {
    private val folderCache = ConcurrentHashMap<String, String>().apply { put("", rootFolderId) }
    private val contents = ConcurrentHashMap<String, MutableMap<String, String>>()
    private val keysById = ConcurrentHashMap<String, MutableMap<String, String>>()
    private val names = ConcurrentHashMap<String, MutableMap<String, MutableSet<String>>>()
    private fun escaped(value: String) = value.replace("\\", "\\\\").replace("'", "\\'")
    fun resolveFolderFor(relativeFilePath: String) = resolvePath(File(relativeFilePath).parent.orEmpty())
    @Synchronized fun resolvePath(path: String): String {
        cancellation.check()
        folderCache[path]?.let { return it }
        val parent = resolvePath(File(path).parent.orEmpty())
        val name = File(path).name
        val matches = mutableListOf<String>()
        var page: String? = null
        do {
            cancellation.check()
            val found = drive.files().list().setQ("'${escaped(parent)}' in parents and name = '${escaped(name)}' and mimeType = 'application/vnd.google-apps.folder' and trashed = false")
                .setPageSize(2).setPageToken(page).setFields("nextPageToken,incompleteSearch,files(id)").execute()
            if (found.incompleteSearch == true) throw IOException("Drive returned an incomplete folder search")
            matches.addAll(found.files.orEmpty().map { it.id })
            if (matches.size > 1) throw IOException("Several Drive folders are named '$name'; resolve the duplicate folder before syncing")
            page = found.nextPageToken
        } while (page != null)
        val id = matches.singleOrNull() ?: run {
            cancellation.check()
            val generated = drive.files().generateIds().setCount(1).setSpace("drive").execute().ids.single()
            val metadata = DriveFile().setId(generated).setName(name).setMimeType("application/vnd.google-apps.folder").setParents(listOf(parent))
            try { drive.files().create(metadata).setFields("id").execute().id }
            catch (e: com.google.api.client.googleapis.json.GoogleJsonResponseException) {
                if (e.statusCode != 409) throw e
                val existing = drive.files().get(generated).setFields("id,name,mimeType,parents").execute()
                if (existing.name != name || existing.parents?.contains(parent) != true || existing.mimeType != "application/vnd.google-apps.folder") throw e
                existing.id
            }
        }
        folderCache[path] = id
        return id
    }
    @Synchronized fun getFolderContents(folderId: String): Map<String, String> {
        cancellation.check()
        contents[folderId]?.let { return it }
        val result = mutableMapOf<String, String>()
        val byName = mutableMapOf<String, MutableSet<String>>()
        var token: String? = null
        do {
            cancellation.check()
            val page = drive.files().list().setQ("'${escaped(folderId)}' in parents and trashed = false and mimeType != 'application/vnd.google-apps.folder'")
                .setFields("nextPageToken,incompleteSearch,files(id,name,size)").setPageSize(1000).setPageToken(token).execute()
            if (page.incompleteSearch == true) throw IOException("Drive returned an incomplete file listing")
            for (file in page.files.orEmpty()) {
                byName.getOrPut(file.name) { mutableSetOf() }.add(file.id)
                file.getSize()?.let { result["${file.name}|$it"] = file.id }
            }
            token = page.nextPageToken
        } while (token != null)
        cancellation.check()
        keysById[folderId] = result.entries.associate { it.value to it.key }.toMutableMap()
        names[folderId] = byName
        contents[folderId] = result
        return result
    }
    @Synchronized fun updateTarget(folderId: String, name: String, preferredId: String?): String? {
        getFolderContents(folderId)
        val ids = names[folderId]?.get(name).orEmpty()
        if (preferredId != null && preferredId in ids) return preferredId
        if (ids.size > 1) throw IOException("Several Drive files are named '$name'; refusing to select an arbitrary file or create another copy")
        return ids.singleOrNull()
    }
    @Synchronized fun addToCache(folderId: String, name: String, size: Long, id: String) {
        val map = contents.getOrPut(folderId) { mutableMapOf() }
        // Remove the previous size key for an updated file ID.
        keysById.getOrPut(folderId) { mutableMapOf() }.put(id, "$name|$size")?.let { map.remove(it) }
        map["$name|$size"] = id
        names.getOrPut(folderId) { mutableMapOf() }.getOrPut(name) { mutableSetOf() }.add(id)
    }
}
