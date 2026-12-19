package com.example.drivesyncfix

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.work.WorkManager
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

class AutomaticBackupManager(private val context: Context) {
    companion object {
        const val PREFS = "automatic_backup"
        const val ENABLED = "enabled"
    }

    private val scope = CoroutineScope(Dispatchers.IO)
    private val handlers = mutableMapOf<String, android.os.Handler>()
    private val fileObservers = mutableMapOf<String, FileObserver>()
    private val registeredMediaUris = mutableSetOf<String>()
    private val mediaObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            scanMediaStore()
        }
    }
    private val safObservers = mutableMapOf<String, ContentObserver>()

    fun enabled(): Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false)

    fun setEnabled(enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply()
        if (enabled) start() else stop()
    }

    fun start() {
        if (!enabled() || !ready()) {
            Log.d("AutomaticBackup", "Start skipped enabled=${enabled()} ready=${ready()}")
            return
        }
        Log.d("AutomaticBackup", "Start requested")
        scope.launch {
            try {
                pauseEntriesOutsideSelectedFolders()
                withContext(Dispatchers.Main) {
                    if (!enabled() || !ready()) return@withContext
                    registerMonitoring()
                    reconcileNow()
                }
            } catch (e: Exception) {
                Log.e("AutomaticBackup", "Automatic backup startup/reconciliation failed", e)
            }
        }
    }

    private fun registerMonitoring() {
        for (uri in MediaStoreUris) {
            val key = uri.toString()
            if (registeredMediaUris.add(key)) {
                context.contentResolver.registerContentObserver(uri, true, mediaObserver)
                Log.d("AutomaticBackup", "MediaStore observer registered uri=$key")
            }
        }
        val folders = SourceFolderStore(context).load()
        Log.d("AutomaticBackup", "Folder access granted count=${folders.size}")
        for (folder in folders) {
            folder.path?.let {
                val file = File(it)
                Log.d("AutomaticBackup", "Folder access path usable=${file.exists() && file.canRead()} name=${folder.name}")
                startPhysicalObserver(file)
            }
            folder.uri?.let {
                Log.d("AutomaticBackup", "SAF folder access uri registered name=${folder.name}")
                startSafObserver(Uri.parse(it))
            }
        }
    }

    fun stop() {
        runCatching { context.contentResolver.unregisterContentObserver(mediaObserver) }
        registeredMediaUris.clear()
        fileObservers.values.forEach { it.stopWatching() }
        fileObservers.clear()
        for ((_, observer) in safObservers) runCatching { context.contentResolver.unregisterContentObserver(observer) }
        safObservers.clear()
        handlers.clear()
    }

    fun reconcileNow() {
        if (!enabled() || !ready()) return
        Log.d("AutomaticBackup", "Reconciliation scan started")
        scope.launch {
            try {
                pauseEntriesOutsideSelectedFolders()
                val folders = SourceFolderStore(context).load()
                for (folder in folders) {
                    folder.path?.let { root -> reconcilePhysicalTree(File(root)) }
                }
                withContext(Dispatchers.Main) {
                    val selected = SourceFolderStore(context).load()
                    for (folder in selected) {
                        folder.uri?.let { startSafObserver(Uri.parse(it)) }
                    }
                }
                scanMediaStore()
            } catch (e: Exception) {
                Log.e("AutomaticBackup", "Reconciliation failed", e)
            }
        }
    }

    private suspend fun pauseEntriesOutsideSelectedFolders() {
        withContext(Dispatchers.IO) {
            val dao = SyncDatabase.getInstance(context).automaticUploadQueueDao()
            val selected = SourceFolderStore(context).load()
            val now = System.currentTimeMillis()
            for (entry in dao.getAll()) {
                if (entry.status !in setOf("pending", "retry", "uploading")) continue
                val active = selected.any { folder ->
                    val sourceUri = entry.sourceUri
                    val uriActive = folder.uri != null && sourceUri != null &&
                        (sourceUri == folder.uri ||
                            sourceUri.startsWith("${folder.uri}/document") ||
                            sourceUri.startsWith("${folder.uri}/"))
                    val nameActive = entry.sourceFolder == folder.name
                    val pathActive = folder.path != null && entry.sourcePath != null &&
                        runCatching {
                            val activePath = File(folder.path).canonicalPath
                            val sourcePath = File(entry.sourcePath).canonicalPath
                            sourcePath == activePath || sourcePath.startsWith("$activePath${File.separator}")
                        }.getOrDefault(false)
                    uriActive || nameActive || pathActive
                }
                if (!active) {
                    dao.update(entry.copy(
                        status = "paused_source_removed",
                        errorDetails = "Paused: source folder is no longer selected",
                        completedAt = now
                    ))
                    Log.d("AutomaticBackup", "Paused orphaned queue entry name=${entry.fileName}")
                }
            }
        }
    }

    fun pauseRemovedSourceFolder(folder: SourceFolder) {
        scope.launch {
            try {
                val dao = SyncDatabase.getInstance(context).automaticUploadQueueDao()
                val now = System.currentTimeMillis()
                val removedUri = folder.uri
                val removedPath = folder.path?.let { runCatching { File(it).canonicalPath }.getOrNull() }
                for (entry in dao.getAll()) {
                    if (entry.status !in setOf("pending", "retry", "uploading")) continue
                    val belongsToRemovedFolder =
                        (removedUri != null && (
                            entry.sourceUri == removedUri ||
                            entry.sourceUri?.startsWith("$removedUri/document") == true ||
                            entry.sourceUri?.startsWith("$removedUri/") == true ||
                            entry.sourceFolder == folder.name
                        )) ||
                        (removedPath != null && entry.sourcePath != null &&
                            runCatching {
                                val path = File(entry.sourcePath).canonicalPath
                                path == removedPath || path.startsWith("$removedPath${File.separator}")
                            }.getOrDefault(false)) ||
                        (entry.sourceFolder == folder.name && entry.sourceUri == null && entry.sourcePath == null)
                    if (belongsToRemovedFolder) {
                        dao.update(entry.copy(
                            status = "paused_source_removed",
                            errorDetails = "Paused: source folder '${folder.name}' was removed",
                            completedAt = now
                        ))
                        Log.d("AutomaticBackup", "Paused removed-source queue entries name=${entry.fileName}")
                    }
                }
            } catch (e: Exception) {
                Log.e("AutomaticBackup", "Failed to pause removed-source entries", e)
            }
        }
        WorkManager.getInstance(context).cancelUniqueWork(AutomaticUploadWorker.UNIQUE_WORK)
        AutomaticUploadWorker.enqueue(context)
    }

    private fun reconcilePhysicalTree(root: File) {
        if (!root.exists() || !root.isDirectory) {
            Log.w("AutomaticBackup", "Physical reconciliation unavailable name=${root.name}")
            return
        }
        var count = 0
        root.walkTopDown().onEnter { it.canRead() }.forEach { file ->
            if (file.isFile && file.canRead()) {
                queuePhysicalFile(file)
                count++
            }
        }
        Log.d("AutomaticBackup", "Physical reconciliation found=$count root=${root.name}")
    }

    private fun ready(): Boolean {
        val account = AuthManager.getLastSignedInAccount(context)?.email ?: return false
        val folder = DeviceDriveFolderManager(context).getCached(account) ?: return false
        return DeviceDriveFolderManager(context).isVerified(account) && folder.id.isNotBlank()
    }

    private fun startPhysicalObserver(root: File) {
        if (!root.exists() || !root.isDirectory) return
        registerPhysicalDirectory(root)
        root.walkTopDown().onEnter { it.canRead() }.forEach { dir ->
            if (dir.isDirectory) registerPhysicalDirectory(dir)
        }
    }

    private fun registerPhysicalDirectory(dir: File) {
        val path = dir.absolutePath
        if (fileObservers.containsKey(path)) return
        val mask = FileObserver.CREATE or FileObserver.MODIFY or FileObserver.MOVED_TO or
            FileObserver.MOVED_FROM or FileObserver.DELETE or FileObserver.CLOSE_WRITE
        val observer = @Suppress("DEPRECATION") object : FileObserver(dir, mask) {
            override fun onEvent(event: Int, name: String?) {
                if (name.isNullOrBlank()) return
                val file = File(dir, name)
                val eventName = when {
                    (event and FileObserver.MOVED_TO) != 0 -> "MOVED_TO"
                    (event and FileObserver.MOVED_FROM) != 0 -> "MOVED_FROM"
                    (event and FileObserver.DELETE) != 0 -> "DELETE"
                    (event and FileObserver.CREATE) != 0 -> "CREATE"
                    (event and FileObserver.MODIFY) != 0 -> "MODIFY"
                    (event and FileObserver.CLOSE_WRITE) != 0 -> "CLOSE_WRITE"
                    else -> "OTHER"
                }
                Log.d("AutomaticBackup", "FileObserver event=$eventName dir=${dir.name} name=$name")
                if (file.isDirectory) {
                    Log.d("AutomaticBackup", "Directory observer requested=${file.absolutePath}")
                    scope.launch { startPhysicalObserver(file) }
                    return
                }
                val handler = handlers.getOrPut(path) { Handler(Looper.getMainLooper()) }
                handler.removeCallbacksAndMessages(null)
                handler.postDelayed({
                    if (file.isFile && file.canRead()) {
                        Log.d("AutomaticBackup", "File event eligible name=${file.name}")
                        queuePhysicalFile(file)
                    }
                }, 1200)
            }
        }
        observer.startWatching()
        fileObservers[path] = observer
        Log.d("AutomaticBackup", "Physical observer registered dir=${dir.name}")
    }

    private fun queuePhysicalFile(file: File) {
        scope.launch {
            if (!file.isFile || !file.canRead()) return@launch
            val folder = SourceFolderStore(context).load().firstOrNull {
                it.path != null && (file.absolutePath == File(it.path).absolutePath ||
                    file.absolutePath.startsWith(File(it.path).canonicalPath + File.separator))
            } ?: return@launch
            val account = AuthManager.getLastSignedInAccount(context)?.email ?: return@launch
            val target = DeviceDriveFolderManager(context).getCached(account)?.id ?: return@launch
            val mime = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"
            val identity = identity("path:${file.canonicalPath}", file.length(), file.lastModified())
            insertQueue(identity, folder.name, null, file.canonicalPath, file.name, mime, file.length(), file.lastModified(), target)
        }
    }

    private fun startSafObserver(treeUri: Uri) {
        if (!safObservers.containsKey(treeUri.toString())) {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    Log.d("AutomaticBackup", "SAF provider notification received")
                    scanSafTree(treeUri)
                }
            }
            context.contentResolver.registerContentObserver(treeUri, true, observer)
            safObservers[treeUri.toString()] = observer
            Log.d("AutomaticBackup", "SAF observer registered; provider support may vary")
        }
        scanSafTree(treeUri)
    }

    private fun scanSafTree(treeUri: Uri) {
        scope.launch {
            val root = DocumentFile.fromTreeUri(context, treeUri) ?: return@launch
            val folderName = root.name ?: treeUri.toString()
            val account = AuthManager.getLastSignedInAccount(context)?.email ?: return@launch
            val target = DeviceDriveFolderManager(context).getCached(account)?.id ?: return@launch
            fun walk(doc: DocumentFile) {
                for (child in doc.listFiles()) {
                    if (child.isDirectory) walk(child)
                    else if (child.isFile) {
                        val uri = child.uri.toString()
                        val size = child.length()
                        val modified = child.lastModified()
                        val identity = identity("uri:$uri", size, modified)
                        Log.d("AutomaticBackup", "SAF reconciliation file found name=${child.name ?: "unnamed"}")
                        insertQueue(identity, folderName, uri, null, child.name ?: "file", child.type ?: "application/octet-stream", size, modified, target)
                    }
                }
            }
            walk(root)
            Log.d("AutomaticBackup", "SAF reconciliation scan complete")
        }
    }

    private fun scanMediaStore() {
        scope.launch {
            val roots = SourceFolderStore(context).load().mapNotNull {
                it.path?.let { path -> runCatching { File(path).canonicalPath }.getOrNull() }
            }
            if (roots.isEmpty()) return@launch
            val collections = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            for (collection in collections) {
                context.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
                        MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.MIME_TYPE),
                    null, null, "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    val data = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                    val name = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    val size = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                    val modified = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                    val mime = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                    while (cursor.moveToNext()) {
                        val path = cursor.getString(data)
                        if (roots.none { path == it || path.startsWith(it + File.separator) }) continue
                        val file = File(path)
                        if (!file.isFile) continue
                        val account = AuthManager.getLastSignedInAccount(context)?.email ?: continue
                        val target = DeviceDriveFolderManager(context).getCached(account)?.id ?: continue
                        val identity = identity("path:${file.canonicalPath}", cursor.getLong(size), cursor.getLong(modified) * 1000)
                        insertQueue(identity, file.parentFile?.name ?: "Media", null, file.canonicalPath,
                            cursor.getString(name), cursor.getString(mime), cursor.getLong(size), cursor.getLong(modified) * 1000, target)
                    }
                }
            }
        }
    }

    private fun insertQueue(identity: String, sourceFolder: String, uri: String?, path: String?, name: String,
                             mime: String, size: Long, modified: Long, target: String) {
        val dao = SyncDatabase.getInstance(context).automaticUploadQueueDao()
        val canonical = canonicalSource(uri, path)
        val existing = dao.getAll().firstOrNull { candidate ->
            val sameCanonical = canonical.isNotBlank() && canonicalSource(candidate.sourceUri, candidate.sourcePath) == canonical
            sameCanonical && candidate.status in setOf("pending", "retry", "uploading")
        }
        if (existing != null) {
            Log.d("AutomaticBackup", "Duplicate decision active canonical match status=${existing.status} name=$name")
            return
        }
        val completed = dao.getAll().firstOrNull { candidate ->
            candidate.status == "completed" &&
                canonical.isNotBlank() &&
                canonicalSource(candidate.sourceUri, candidate.sourcePath) == canonical &&
                candidate.lastModified == modified
        }
        if (completed != null) {
            Log.d("AutomaticBackup", "Duplicate decision completed canonical match name=$name")
            return
        }
        Log.d("AutomaticBackup", "Room queue insertion name=$name")
        dao.insert(AutomaticUploadQueueEntry(identity, sourceFolder, uri, path, name, mime, size, modified,
            target, "pending", 0, null, System.currentTimeMillis(), null))
        Log.d("AutomaticBackup", "WorkManager execution requested name=$name")
        AutomaticUploadWorker.enqueue(context)
    }

    private fun identity(prefix: String, size: Long, modified: Long): String =
        MessageDigest.getInstance("SHA-256")
            .digest("$prefix|$size|$modified".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun canonicalSource(uri: String?, path: String?): String {
        path?.let {
            return runCatching { "path:${File(it).canonicalPath}" }.getOrDefault("path:$it")
        }
        if (uri != null) {
            runCatching {
                val raw = Uri.parse(uri).toString()
                val marker = "document/"
                val encoded = raw.substringAfter(marker)
                val documentId = Uri.decode(encoded)
                if (documentId.startsWith("primary:")) {
                    return "path:${File(android.os.Environment.getExternalStorageDirectory(), documentId.substringAfter(':')).canonicalPath}"
                }
            }
            return "uri:$uri"
        }
        return ""
    }

    private val MediaStoreUris = listOf(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        MediaStore.Files.getContentUri("external")
    )
}
