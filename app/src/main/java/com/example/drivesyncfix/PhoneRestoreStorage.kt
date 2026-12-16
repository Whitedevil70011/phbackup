package com.example.drivesyncfix

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException
import java.util.UUID

/** Uses a persisted Android folder grant; deliberately accepts only on-device storage, not cloud providers. */
class PhoneRestoreStorage(context: Context, private val tree: Uri) : RestoreStorage {
    private val resolver = context.contentResolver
    private val rootId: String
    private val root: Uri
    private val knownFolders = mutableMapOf<String, Uri>()
    private val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE)

    init {
        require(tree.authority == "com.android.externalstorage.documents" && DocumentsContract.isTreeUri(tree)) {
            "Choose a folder on the phone or SD card using Android's folder picker"
        }
        rootId = DocumentsContract.getTreeDocumentId(tree)
        root = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
        check(read(root)?.directory == true) { "Destination folder is no longer accessible" }
        knownFolders[""] = root
    }

    private fun uri(entry: RestoreStorage.Entry) = Uri.parse(entry.id)
    private fun read(uri: Uri): RestoreStorage.Entry? = try {
        resolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) null else RestoreStorage.Entry(uri.toString(), cursor.getString(1),
                cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR, if (cursor.isNull(3)) null else cursor.getLong(3))
        }
    } catch (_: java.io.FileNotFoundException) { null }

    // ExternalStorageProvider IDs represent a volume-relative path. Limit this to that on-device provider.
    // Query a single document instead of relisting a 95,000-file folder before every save.
    private fun at(path: String): Uri {
        if (path.isEmpty()) return root
        RestoreEngine.segments(path)
        val id = rootId + (if (rootId.endsWith(":")) "" else "/") + path
        return DocumentsContract.buildDocumentUriUsingTree(tree, id)
    }
    private fun directory(path: String, create: Boolean): Uri? {
        knownFolders[path]?.let { return it }
        if (path.isEmpty()) return root
        var relative = ""
        var parent = root
        for (segment in RestoreEngine.segments(path)) {
            relative = if (relative.isEmpty()) segment else "$relative/$segment"
            val existing = read(at(relative))
            if (existing != null) {
                if (!existing.directory || existing.name != segment) throw RestoreConflict("A file or differently cased folder blocks $relative")
                parent = uri(existing)
            } else {
                if (!create) return null
                val created = DocumentsContract.createDocument(resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, segment)
                    ?: throw IOException("Cannot create destination folder")
                val entry = read(created) ?: throw IOException("Created destination folder is inaccessible")
                if (entry.name != segment) throw RestoreConflict("Phone could not create the exact folder name; choose an empty destination")
                parent = created
            }
            knownFolders[relative] = parent
        }
        return parent
    }
    override fun find(path: String, refresh: Boolean): RestoreStorage.Entry? {
        val name = RestoreEngine.segments(path).last()
        directory(RestoreEngine.folder(path), false) ?: return null
        val existing = read(at(path)) ?: return null
        if (existing.name != name) throw RestoreConflict("A destination name differs only by letter case; kept unchanged")
        return existing
    }
    override fun ensureFolder(path: String) { directory(path, true) ?: throw IOException("Cannot access destination") }
    override fun createTemporary(parent: String): RestoreStorage.Entry {
        val dir = directory(parent, true) ?: throw IOException("Cannot access destination")
        val created = DocumentsContract.createDocument(resolver, dir, "application/octet-stream", ".syncdrive-restore-${UUID.randomUUID()}.part")
            ?: throw IOException("Cannot create a temporary download; check storage space and folder access")
        return read(created) ?: throw IOException("Cannot read temporary download")
    }
    override fun trackedTemporary(parent: String, id: String): RestoreStorage.Entry? {
        directory(parent, false) ?: return null
        val candidate = read(Uri.parse(id)) ?: return null
        if (candidate.directory || !isTemporaryName(candidate.name)) return null
        val expected = at(if (parent.isEmpty()) candidate.name else "$parent/${candidate.name}")
        return candidate.takeIf { DocumentsContract.getDocumentId(Uri.parse(id)) == DocumentsContract.getDocumentId(expected) }
    }
    private fun isTemporaryName(name: String) = name.matches(Regex("\\.syncdrive-restore-[a-f0-9-]+\\.part"))
    override fun input(entry: RestoreStorage.Entry) = resolver.openInputStream(uri(entry)) ?: throw IOException("Cannot read destination file")
    override fun output(entry: RestoreStorage.Entry, append: Boolean): java.io.OutputStream {
        val actual = read(uri(entry)) ?: throw IOException("Temporary download disappeared")
        if (!isTemporaryName(actual.name)) throw IOException("Refusing to write an untracked destination file")
        return resolver.openOutputStream(uri(entry), if (append) "wa" else "wt") ?: throw IOException("Cannot write temporary download")
    }
    override fun size(entry: RestoreStorage.Entry): Long = read(uri(entry))?.size ?: throw IOException("Cannot determine destination file size")
    override fun availableBytes(): Long? {
        val volume = rootId.substringBefore(':')
        val path = if (volume.equals("primary", true)) Environment.getExternalStorageDirectory() else File("/storage/$volume")
        return if (path.exists()) path.usableSpace else null
    }
    override fun commit(entry: RestoreStorage.Entry, path: String) {
        val name = RestoreEngine.segments(path).last()
        directory(RestoreEngine.folder(path), false) ?: throw IOException("Destination disappeared")
        if (find(path, true) != null) throw RestoreConflict("Destination appeared during final save; kept unchanged")
        val source = read(uri(entry)) ?: throw IOException("Temporary download disappeared")
        if (!isTemporaryName(source.name)) throw IOException("Temporary download is no longer owned by this operation")
        val renamed = DocumentsContract.renameDocument(resolver, uri(entry), name) ?: throw IOException("Could not finish saving the downloaded file")
        val actual = read(renamed) ?: throw IOException("Saved file could not be inspected")
        if (actual.name != name) {
            // This URI is the document just renamed by us, never the pre-existing destination.
            DocumentsContract.deleteDocument(resolver, renamed)
            throw RestoreConflict("Destination name became occupied; duplicate download removed")
        }
    }
    override fun discard(entry: RestoreStorage.Entry) {
        val actual = read(uri(entry)) ?: return
        if (!isTemporaryName(actual.name)) return // A completed file is never removed, even after a process restart.
        if (!DocumentsContract.deleteDocument(resolver, uri(entry))) throw IOException("Could not clean up temporary download")
    }
}
