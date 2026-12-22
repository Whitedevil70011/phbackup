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
import androidx.work.WorkManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class AutomaticBackupManager(private val context: Context) {
    companion object {
        const val PREFS = "automatic_backup"
        const val ENABLED = "enabled"
        const val NEW_FILES_ONLY = "new_files_only"
        const val STATUS_PREFS = "automatic_backup_status"
        const val KEY_LAST_INIT_ERROR = "last_init_error"
        private const val BASELINE_PREFIX = "baseline_initialized_"
        private const val TAG = "AutomaticBackup"
        private const val FILE_DEBOUNCE_MS = 1000L
        private const val CLOSE_WRITE_SETTLE_MS = 300L
        private const val SIZE_STABILITY_CHECK_MS = 250L
        private const val STALE_CLAIM_MS = 10L * 60L * 1000L

        fun isEnabled(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(ENABLED, false)

        fun isNewFilesOnly(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(NEW_FILES_ONLY, true)
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initMutex = Mutex()
    private val debounceHandler = Handler(Looper.getMainLooper())
    private val pendingFileRunnables = ConcurrentHashMap<String, Runnable>()
    private val fileObservers = ConcurrentHashMap<String, FileObserver>()
    private val registeredMediaUris = mutableSetOf<String>()
    private val safObservers = ConcurrentHashMap<String, ContentObserver>()

    private val mediaObserver = object : ContentObserver(debounceHandler) {
        override fun onChange(selfChange: Boolean) {
            scheduleMediaStoreScan()
        }

        override fun onChange(selfChange: Boolean, uri: Uri?) {
            scheduleMediaStoreScan()
        }
    }

    @Volatile
    private var mediaScanPending = false
    private val mediaScanRunnable = Runnable {
        mediaScanPending = false
        scanMediaStore()
    }

    @Volatile
    private var initialized = false

    fun enabled(): Boolean = isEnabled(appContext)

    fun newFilesOnly(): Boolean = isNewFilesOnly(appContext)

    fun setNewFilesOnly(enabled: Boolean) {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(NEW_FILES_ONLY, enabled)
            .apply()
    }

    fun setEnabled(enabled: Boolean) {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(ENABLED, enabled)
            .apply()
        if (enabled) {
            BackgroundBackupScheduler.scheduleAll(appContext, replaceContentTrigger = true)
            start()
        } else {
            BackgroundBackupScheduler.cancelAll(appContext)
            stop()
        }
    }

    /**
     * Non-blocking entry point safe to call from Application.onCreate() or MainActivity.onResume().
     * All Room and filesystem operations run strictly on Dispatchers.IO.
     */
    fun start() {
        if (!enabled() || !ready()) {
            Log.d(TAG, "Start skipped enabled=${enabled()} ready=${ready()}")
            return
        }
        scope.launch {
            startAsync()
        }
    }

    /**
     * Serialized asynchronous startup: consolidates duplicates, pauses orphaned entries,
     * registers observers once, and triggers reconciliation + worker drain if eligible work exists.
     */
    suspend fun startAsync() = withContext(Dispatchers.IO) {
        if (!enabled() || !ready()) {
            Log.d(TAG, "startAsync skipped enabled=${enabled()} ready=${ready()}")
            return@withContext
        }
        initMutex.withLock {
            if (!enabled() || !ready()) return@withLock
            try {
                clearInitError()
                val db = SyncDatabase.getInstance(appContext)
                db.automaticUploadQueueDao().recoverStaleClaims(
                    staleBeforeMs = System.currentTimeMillis() - STALE_CLAIM_MS
                )
                consolidateQueue(db)
                pauseEntriesOutsideSelectedFolders(db)
                // Always arm OS-level ContentUriTriggers + 15-min periodic fallback so
                // background detection continues after this process exits or is killed.
                BackgroundBackupScheduler.scheduleAll(appContext, replaceContentTrigger = false)
                registerMonitoring()
                initialized = true
                val queued = runBackgroundReconciliation(db)
                BackgroundBackupScheduler.saveScanResult(
                    appContext,
                    queued,
                    "[startup] reconciled selected folders, queued $queued new"
                )
                enqueueIfEligible(db)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Automatic backup startup/reconciliation failed", e)
                saveInitError(e.message ?: e::class.java.simpleName)
            }
        }
    }

    fun stop() {
        scope.launch {
            initMutex.withLock {
                stopObservers()
                initialized = false
            }
        }
    }

    private fun stopObservers() {
        runCatching { appContext.contentResolver.unregisterContentObserver(mediaObserver) }
        synchronized(registeredMediaUris) { registeredMediaUris.clear() }
        fileObservers.values.forEach { runCatching { it.stopWatching() } }
        fileObservers.clear()
        safObservers.values.forEach { runCatching { appContext.contentResolver.unregisterContentObserver(it) } }
        safObservers.clear()
        pendingFileRunnables.values.forEach { debounceHandler.removeCallbacks(it) }
        pendingFileRunnables.clear()
        debounceHandler.removeCallbacks(mediaScanRunnable)
        mediaScanPending = false
    }

    fun reconcileNow() {
        if (!enabled() || !ready()) return
        Log.d(TAG, "Reconciliation scan requested")
        scope.launch {
            try {
                val db = SyncDatabase.getInstance(appContext)
                if (!initialized) {
                    startAsync()
                    return@launch
                }
                initMutex.withLock {
                    pauseEntriesOutsideSelectedFolders(db)
                    BackgroundBackupScheduler.scheduleAll(appContext, replaceContentTrigger = false)
                    registerMonitoring()
                }
                val queued = runBackgroundReconciliation(db)
                BackgroundBackupScheduler.saveScanResult(
                    appContext,
                    queued,
                    "[resume] reconciled selected folders, queued $queued new"
                )
                enqueueIfEligible(db)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Reconciliation failed", e)
                saveInitError(e.message ?: e::class.java.simpleName)
            }
        }
    }

    /**
     * Explicit safe handler when the user adds or re-adds a source folder.
     * - When New Files Only is enabled, captures a baseline snapshot of currently present files
     *   (skipping any files already tracked in `automatic_upload_queue`) so pre-existing files
     *   are excluded and only NEW files added after selection upload automatically.
     * - Normal reconciliation never reactivates `paused_source_removed` entries.
     * - Re-arms OS-level ContentUriTriggers so the new SAF tree URI is registered.
     */
    fun onSourceFolderAdded(folder: SourceFolder) {
        if (!enabled() || !ready()) return
        scope.launch {
            try {
                val db = SyncDatabase.getInstance(appContext)
                if (newFilesOnly() && !isFolderBaselineInitialized(folder.id)) {
                    val baselined = captureFolderBaseline(db, folder, skipAlreadyQueued = true)
                    Log.d(TAG, "Captured New Files Only baseline for folder='${folder.name}' entries=$baselined")
                }
                BackgroundBackupScheduler.scheduleAll(appContext, replaceContentTrigger = true)
                registerMonitoring()
                reconcileFolder(folder, db)
                enqueueIfEligible(db)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed handling added folder ${folder.name}", e)
                BackgroundBackupScheduler.saveDetectionError(appContext, "Folder add failed: ${e.message ?: e::class.java.simpleName}")
            }
        }
    }

    /**
     * Pauses all active queue entries belonging to [folder] strictly off the main thread,
     * and only after committing the pause wakes WorkManager if other selected folders
     * still have pending entries.
     */
    fun pauseRemovedSourceFolder(folder: SourceFolder) {
        scope.launch {
            try {
                val db = SyncDatabase.getInstance(appContext)
                val dao = db.automaticUploadQueueDao()
                var pausedCount = 0
                db.runInTransaction {
                    val activeEntries = dao.getPending()
                    for (entry in activeEntries) {
                        if (SourceIdentity.belongsToSourceFolder(entry.sourceUri, entry.sourcePath, folder)) {
                            dao.pauseEntry(
                                entry.identityKey,
                                "Paused: source folder '${folder.name}' was removed"
                            )
                            pausedCount++
                        }
                    }
                }
                Log.d(TAG, "Paused $pausedCount entries for removed folder='${folder.name}'")
                stopObserversForRemovedFolder(folder)
                // Re-arm OS ContentUriTriggers so the removed folder's SAF URI is no longer watched.
                if (enabled()) {
                    BackgroundBackupScheduler.scheduleContentTrigger(appContext, replace = true)
                }
                // Re-evaluate remaining selected folders only AFTER the pause transaction commits.
                enqueueIfEligible(db)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to pause removed-source entries", e)
                saveInitError(e.message ?: e::class.java.simpleName)
            }
        }
    }

    private fun stopObserversForRemovedFolder(folder: SourceFolder) {
        folder.uri?.let { uriStr ->
            safObservers.remove(uriStr)?.let { observer ->
                runCatching { appContext.contentResolver.unregisterContentObserver(observer) }
            }
        }
        folder.path?.let { rawPath ->
            val removedCanonical = SourceIdentity.normalizePath(rawPath)
            val iterator = fileObservers.entries.iterator()
            while (iterator.hasNext()) {
                val (observedPath, observer) = iterator.next()
                val rel = FolderRelationship.canonicalPathRelation(removedCanonical, observedPath)
                if (rel == FolderRelationship.Relation.SAME ||
                    rel == FolderRelationship.Relation.LEFT_CONTAINS_RIGHT
                ) {
                    runCatching { observer.stopWatching() }
                    iterator.remove()
                }
            }
        }
    }

    /**
     * Non-destructive pause of active entries outside currently selected folders.
     * Preserves all completed, failed, suppressed, and already-paused history.
     */
    internal fun pauseEntriesOutsideSelectedFolders(db: SyncDatabase) {
        val dao = db.automaticUploadQueueDao()
        val selected = SourceFolderStore(appContext).load()
        var paused = 0
        db.runInTransaction {
            val activeEntries = dao.getPending()
            for (entry in activeEntries) {
                val isSelected = SourceIdentity.belongsToAnySelectedFolder(
                    entry.sourceUri,
                    entry.sourcePath,
                    selected
                )
                if (!isSelected) {
                    dao.pauseEntry(
                        entry.identityKey,
                        "Paused: source folder is no longer selected"
                    )
                    paused++
                }
            }
        }
        if (paused > 0) {
            Log.d(TAG, "Paused $paused active queue entries outside selected folders")
        }
    }

    /**
     * Non-destructive queue consolidation:
     * - Backfills `logicalSourceKey` and `backupIdentityHash` on legacy v5 rows.
     * - Suppresses duplicate active rows (`pending`/`retry`/`uploading`) under one surviving row.
     * - Suppresses active rows that duplicate an already `completed` row with matching size & second-resolution mtime.
     * - NEVER deletes rows.
     * - NEVER marks `completed` rows as failed or suppressed.
     * - NEVER reactivates `paused_source_removed` rows.
     */
    internal fun consolidateQueue(db: SyncDatabase): Int {
        val dao = db.automaticUploadQueueDao()
        val deviceUuid = DeviceIdentityManager(appContext).getOrCreateUuid()
        var suppressed = 0
        db.runInTransaction {
            // Query only active rows or legacy rows missing identity metadata so we do NOT
            // scan thousands of untouched `paused_source_removed` historical rows on every trigger.
            val candidateEntries = dao.getRowsNeedingConsolidation()
            if (candidateEntries.isEmpty()) return@runInTransaction

            // 1. Backfill logicalSourceKey / backupIdentityHash on legacy rows safely
            val normalized = candidateEntries.map { entry ->
                val canonical = SourceIdentity.canonicalSourceForEntry(entry)
                val idHash = entry.backupIdentityHash?.takeIf { it.isNotBlank() }
                    ?: if (canonical.isNotBlank()) SourceIdentity.backupIdentityHash(deviceUuid, canonical) else null
                val revKey = entry.revisionKey?.takeIf { it.isNotBlank() }
                    ?: if (canonical.isNotBlank()) {
                        SourceIdentity.contentRevisionHash(
                            deviceUuid, canonical, entry.size, entry.contentHash, entry.lastModified
                        )
                    } else null
                if (canonical != entry.logicalSourceKey || idHash != entry.backupIdentityHash || revKey != entry.revisionKey) {
                    entry.copy(
                        logicalSourceKey = canonical,
                        backupIdentityHash = idHash,
                        revisionKey = revKey
                    ).also { dao.update(it) }
                } else {
                    entry
                }
            }

            // 2. Group active rows by logicalSourceKey and consolidate duplicates non-destructively
            val activeByLogicalSource = normalized
                .filter { it.status in QueueStatus.ACTIVE_SET && it.logicalSourceKey.isNotBlank() }
                .groupBy { it.logicalSourceKey }

            for ((logicalSource, activeRows) in activeByLogicalSource) {
                val completedRows = dao.findCompletedByLogicalSource(logicalSource)

                // First suppress any active row that matches an already-completed row (same content revision)
                val remainingActive = mutableListOf<AutomaticUploadQueueEntry>()
                for (active in activeRows) {
                    val matchingCompleted = completedRows.firstOrNull { completed ->
                        sameRevision(active, completed)
                    }
                    if (matchingCompleted != null) {
                        dao.suppressDuplicate(
                            duplicateKey = active.identityKey,
                            keptKey = matchingCompleted.identityKey,
                            reason = "Suppressed duplicate: already completed as ${matchingCompleted.identityKey}"
                        )
                        suppressed++
                    } else {
                        remainingActive.add(active)
                    }
                }

                // Then if multiple active rows remain for the same logical source, keep the best one
                if (remainingActive.size > 1) {
                    val ordered = remainingActive.sortedWith(
                        compareBy<AutomaticUploadQueueEntry>(
                            { if (!it.driveFileId.isNullOrBlank()) 0 else 1 },
                            { if (!it.uploadSessionUri.isNullOrBlank()) 0 else 1 },
                            {
                                when (it.status) {
                                    QueueStatus.UPLOADING -> 0
                                    QueueStatus.RETRY -> 1
                                    else -> 2
                                }
                            },
                            { it.createdAt },
                            { it.identityKey }
                        )
                    )
                    val keeper = ordered.first()
                    for (dup in ordered.drop(1)) {
                        dao.suppressDuplicate(
                            duplicateKey = dup.identityKey,
                            keptKey = keeper.identityKey,
                            reason = "Suppressed duplicate: merged under ${keeper.identityKey}"
                        )
                        suppressed++
                    }
                }
            }
        }
        if (suppressed > 0) {
            Log.d(TAG, "Consolidated queue non-destructively: suppressed $suppressed duplicate rows")
        }
        return suppressed
    }

    private fun registerMonitoring() {
        synchronized(registeredMediaUris) {
            for (uri in MediaStoreUris) {
                val key = uri.toString()
                if (registeredMediaUris.add(key)) {
                    runCatching {
                        appContext.contentResolver.registerContentObserver(uri, true, mediaObserver)
                        Log.d(TAG, "MediaStore observer registered uri=$key")
                    }.onFailure {
                        registeredMediaUris.remove(key)
                        Log.w(TAG, "Failed registering MediaStore observer uri=$key", it)
                    }
                }
            }
        }

        val folders = SourceFolderStore(appContext).load()
        Log.d(TAG, "Registering observers for selected folders count=${folders.size}")
        for (folder in folders) {
            folder.path?.let {
                val file = File(it)
                if (file.exists() && file.isDirectory && file.canRead()) {
                    startPhysicalObserver(file)
                }
            }
            folder.uri?.let {
                registerSafObserverOnly(Uri.parse(it))
            }
        }
    }

    private fun registerSafObserverOnly(treeUri: Uri) {
        val key = treeUri.toString()
        if (safObservers.containsKey(key)) return
        val observer = object : ContentObserver(debounceHandler) {
            override fun onChange(selfChange: Boolean) {
                Log.d(TAG, "SAF provider notification received")
                scope.launch {
                    val folder = SourceFolderStore(appContext).load().firstOrNull { it.uri == key } ?: return@launch
                    val db = SyncDatabase.getInstance(appContext)
                    scanSafTree(treeUri, folder, db)
                    enqueueIfEligible(db)
                }
            }
        }
        runCatching {
            appContext.contentResolver.registerContentObserver(treeUri, true, observer)
            safObservers[key] = observer
            Log.d(TAG, "SAF observer registered (provider notification support may vary)")
        }.onFailure {
            Log.w(TAG, "SAF provider does not support ContentObserver; reconciliation will cover it", it)
        }
    }

    /**
     * Single shared reconciliation path used by both in-process triggers and
     * [SourceFolderReconciliationWorker]. Returns the count of newly queued entries.
     */
    internal fun runBackgroundReconciliation(db: SyncDatabase): Int {
        val folders = SourceFolderStore(appContext).load()
        var queued = 0
        for (folder in folders) {
            queued += reconcileFolder(folder, db)
        }
        queued += scanMediaStoreInternal(db, folders)
        return queued
    }

    private fun reconcileInternal(db: SyncDatabase) {
        runBackgroundReconciliation(db)
    }

    private fun reconcileFolder(folder: SourceFolder, db: SyncDatabase): Int {
        var queued = 0
        folder.path?.let { rootPath ->
            queued += reconcilePhysicalTree(File(rootPath), folder, db)
        }
        folder.uri?.let { uriStr ->
            queued += scanSafTree(Uri.parse(uriStr), folder, db)
        }
        return queued
    }

    private fun reconcilePhysicalTree(root: File, folder: SourceFolder, db: SyncDatabase): Int {
        if (!root.exists() || !root.isDirectory || !root.canRead()) {
            Log.w(TAG, "Physical reconciliation unavailable name=${root.name}")
            return 0
        }
        var count = 0
        root.walkTopDown().onEnter { it.canRead() }.forEach { file ->
            if (file.isFile && file.canRead()) {
                if (enqueuePhysicalFileInternal(file, folder, db)) count++
            }
        }
        Log.d(TAG, "Physical reconciliation queued=$count root=${root.name}")
        return count
    }

    private fun baselinePrefKey(folderId: String): String =
        BASELINE_PREFIX + SourceIdentity.sha256Hex(folderId).take(16)

    internal fun isFolderBaselineInitialized(folderId: String): Boolean =
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(baselinePrefKey(folderId), false)

    internal fun markFolderBaselineInitialized(folderId: String) {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(baselinePrefKey(folderId), true)
            .commit()
    }

    /**
     * Captures a non-destructive New Files Only baseline for [folder].
     * When [skipAlreadyQueued] is true, any file already present in `automatic_upload_queue`
     * keeps its existing queue status untouched and is not excluded by baseline.
     */
    internal fun captureFolderBaseline(
        db: SyncDatabase,
        folder: SourceFolder,
        skipAlreadyQueued: Boolean = true,
        externalStorageRoot: File? = null
    ): Int {
        val now = System.currentTimeMillis()
        val entries = mutableListOf<FolderBaselineEntry>()
        val queuedSources = if (skipAlreadyQueued) {
            db.automaticUploadQueueDao().getAll()
                .map { SourceIdentity.canonicalSourceForEntry(it, externalStorageRoot) }
                .filter { it.isNotBlank() }
                .toSet()
        } else {
            emptySet()
        }

        fun collect(uri: String?, path: String?, fileName: String, size: Long, lastModifiedMs: Long) {
            if (SourceIdentity.isLikelyIncompleteOrTemp(fileName, size)) return
            val canonical = SourceIdentity.canonicalSource(uri, path, externalStorageRoot)
            if (canonical.isBlank()) return
            if (canonical in queuedSources) return
            val key = SourceIdentity.sha256Hex("${folder.id}|$canonical")
            entries.add(
                FolderBaselineEntry(
                    entryKey = key,
                    folderId = folder.id,
                    logicalSourceKey = canonical,
                    size = size,
                    lastModified = lastModifiedMs,
                    baselinedAt = now
                )
            )
        }

        folder.path?.let { rootPath ->
            val root = File(rootPath)
            if (root.exists() && root.isDirectory && root.canRead()) {
                root.walkTopDown().onEnter { it.canRead() }.forEach { file ->
                    if (file.isFile && file.canRead()) {
                        collect(null, SourceIdentity.normalizePath(file.path), file.name, file.length(), file.lastModified())
                    }
                }
            }
        }
        folder.uri?.let { uriStr ->
            val root = runCatching { DocumentFile.fromTreeUri(appContext, Uri.parse(uriStr)) }.getOrNull()
            if (root != null) {
                fun walk(doc: DocumentFile) {
                    val children = runCatching { doc.listFiles() }.getOrElse { emptyArray() }
                    for (child in children) {
                        if (child.isDirectory) walk(child)
                        else if (child.isFile) {
                            val name = child.name ?: continue
                            collect(child.uri.toString(), null, name, child.length(), child.lastModified())
                        }
                    }
                }
                walk(root)
            }
        }

        if (entries.isNotEmpty()) {
            db.runInTransaction {
                db.folderBaselineDao().insertAll(entries)
            }
        }
        markFolderBaselineInitialized(folder.id)
        return entries.size
    }

    private fun ready(): Boolean {
        val account = AuthManager.getLastSignedInAccount(appContext)?.email ?: return false
        val folderManager = DeviceDriveFolderManager(appContext)
        val folder = folderManager.getCached(account) ?: return false
        return folderManager.isVerified(account) && folder.id.isNotBlank()
    }

    private fun startPhysicalObserver(root: File) {
        if (!root.exists() || !root.isDirectory) return
        registerPhysicalDirectory(root)
        root.walkTopDown().onEnter { it.canRead() }.forEach { dir ->
            if (dir.isDirectory) registerPhysicalDirectory(dir)
        }
    }

    private fun registerPhysicalDirectory(dir: File) {
        val path = SourceIdentity.normalizePath(dir.path)
        if (fileObservers.containsKey(path)) return
        val mask = FileObserver.CREATE or FileObserver.MODIFY or FileObserver.MOVED_TO or
            FileObserver.MOVED_FROM or FileObserver.DELETE or FileObserver.CLOSE_WRITE
        val observer = @Suppress("DEPRECATION") object : FileObserver(dir, mask) {
            override fun onEvent(event: Int, name: String?) {
                if (name.isNullOrBlank()) return
                val file = File(dir, name)
                val eventBits = event and FileObserver.ALL_EVENTS
                if ((eventBits and FileObserver.DELETE) != 0 || (eventBits and FileObserver.MOVED_FROM) != 0) {
                    return
                }
                val isInteresting = (eventBits and FileObserver.CREATE) != 0 ||
                    (eventBits and FileObserver.MODIFY) != 0 ||
                    (eventBits and FileObserver.CLOSE_WRITE) != 0 ||
                    (eventBits and FileObserver.MOVED_TO) != 0
                if (!isInteresting) return

                if (file.isDirectory) {
                    scope.launch { startPhysicalObserver(file) }
                    return
                }

                val isCloseOrMove = (eventBits and FileObserver.CLOSE_WRITE) != 0 ||
                    (eventBits and FileObserver.MOVED_TO) != 0
                val delayMs = if (isCloseOrMove) CLOSE_WRITE_SETTLE_MS else FILE_DEBOUNCE_MS

                // Per-file debounce so simultaneous files in the same directory never drop each other
                val fileKey = SourceIdentity.normalizePath(file.path)
                pendingFileRunnables.remove(fileKey)?.let { debounceHandler.removeCallbacks(it) }
                val runnable = Runnable {
                    pendingFileRunnables.remove(fileKey)
                    scope.launch {
                        try {
                            if (!file.isFile || !file.canRead()) return@launch
                            // Verify file size is non-zero and stable before queueing
                            val sizeBefore = file.length()
                            if (sizeBefore <= 0L) return@launch
                            kotlinx.coroutines.delay(SIZE_STABILITY_CHECK_MS)
                            if (!file.isFile || !file.canRead() || file.length() != sizeBefore) {
                                Log.d(TAG, "File still changing; waiting for completion name=$name")
                                return@launch
                            }
                            val selected = SourceFolderStore(appContext).load()
                            val folder = SourceIdentity.findMatchingSourceFolder(file, selected) ?: return@launch
                            Log.d(TAG, "Selected-folder match folder=${folder.name} name=${file.name}")
                            val db = SyncDatabase.getInstance(appContext)
                            if (enqueuePhysicalFileInternal(file, folder, db)) {
                                enqueueIfEligible(db)
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Log.w(TAG, "FileObserver event processing failed name=$name", e)
                        }
                    }
                }
                pendingFileRunnables[fileKey] = runnable
                debounceHandler.postDelayed(runnable, delayMs)
            }
        }
        runCatching {
            observer.startWatching()
            fileObservers[path] = observer
            Log.d(TAG, "Physical observer registered dir=${dir.name}")
        }.onFailure {
            Log.w(TAG, "Failed starting FileObserver dir=${dir.name}", it)
        }
    }

    private fun enqueuePhysicalFileInternal(file: File, folder: SourceFolder, db: SyncDatabase): Boolean {
        if (!file.isFile || !file.canRead()) return false
        val size = file.length()
        if (SourceIdentity.isLikelyIncompleteOrTemp(file.name, size)) return false
        val account = AuthManager.getLastSignedInAccount(appContext)?.email ?: return false
        val target = DeviceDriveFolderManager(appContext).getCached(account)?.id ?: return false
        val mime = android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"
        val canonicalPath = SourceIdentity.normalizePath(file.path)
        return enqueueDiscoveredFile(
            db = db,
            sourceFolderName = folder.name,
            sourceUri = null,
            sourcePath = canonicalPath,
            fileName = file.name,
            mimeType = mime,
            size = size,
            lastModifiedMs = file.lastModified(),
            targetFolderId = target
        )
    }

    private fun scanSafTree(treeUri: Uri, folder: SourceFolder, db: SyncDatabase): Int {
        val root = runCatching { DocumentFile.fromTreeUri(appContext, treeUri) }.getOrNull() ?: return 0
        val account = AuthManager.getLastSignedInAccount(appContext)?.email ?: return 0
        val target = DeviceDriveFolderManager(appContext).getCached(account)?.id ?: return 0
        var queued = 0
        fun walk(doc: DocumentFile) {
            val children = runCatching { doc.listFiles() }.getOrElse { emptyArray() }
            for (child in children) {
                if (child.isDirectory) {
                    walk(child)
                } else if (child.isFile) {
                    val name = child.name ?: continue
                    val size = child.length()
                    if (SourceIdentity.isLikelyIncompleteOrTemp(name, size)) continue
                    val modified = child.lastModified()
                    val mime = child.type ?: "application/octet-stream"
                    if (enqueueDiscoveredFile(
                            db = db,
                            sourceFolderName = folder.name,
                            sourceUri = child.uri.toString(),
                            sourcePath = null,
                            fileName = name,
                            mimeType = mime,
                            size = size,
                            lastModifiedMs = modified,
                            targetFolderId = target
                        )
                    ) {
                        queued++
                    }
                }
            }
        }
        walk(root)
        Log.d(TAG, "SAF reconciliation queued=$queued folder=${folder.name}")
        return queued
    }

    private fun scheduleMediaStoreScan() {
        if (mediaScanPending) return
        mediaScanPending = true
        debounceHandler.postDelayed(mediaScanRunnable, FILE_DEBOUNCE_MS)
    }

    private fun scanMediaStore() {
        scope.launch {
            try {
                val db = SyncDatabase.getInstance(appContext)
                val folders = SourceFolderStore(appContext).load()
                if (scanMediaStoreInternal(db, folders) > 0) {
                    enqueueIfEligible(db)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "MediaStore scan failed", e)
            }
        }
    }

    private fun scanMediaStoreInternal(db: SyncDatabase, folders: List<SourceFolder>): Int {
        if (folders.isEmpty()) return 0
        val account = AuthManager.getLastSignedInAccount(appContext)?.email ?: return 0
        val target = DeviceDriveFolderManager(appContext).getCached(account)?.id ?: return 0
        Log.d(TAG, "MediaStore scan started folders=${folders.size}")
        val collections = listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Files.getContentUri("external")
        )
        val hasPendingColumn = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
        val projection = if (hasPendingColumn) {
            arrayOf(
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.IS_PENDING
            )
        } else {
            arrayOf(
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.MIME_TYPE
            )
        }
        val (selection, selectionArgs) = buildMediaStoreSelection(folders, hasPendingColumn)
        var queued = 0
        for (collection in collections) {
            val queried = runCatching {
                appContext.contentResolver.query(
                    collection,
                    projection,
                    selection,
                    selectionArgs,
                    "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                )
            }.getOrElse { filterError ->
                // Some MediaProvider builds reject ESCAPE / LIKE clauses on DATA; fall back safely
                // to an unfiltered query filtered in Kotlin by SourceIdentity.findMatchingSourceFolder.
                Log.w(TAG, "Filtered MediaStore query rejected for $collection; retrying safe Kotlin filter", filterError)
                runCatching {
                    appContext.contentResolver.query(
                        collection,
                        projection,
                        if (hasPendingColumn) "${MediaStore.MediaColumns.IS_PENDING} = 0" else null,
                        null,
                        "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                    )
                }.onFailure { fallbackError ->
                    Log.w(TAG, "MediaStore fallback query failed for $collection", fallbackError)
                }.getOrNull()
            }
            queried?.use { cursor ->
                    val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                    val mimeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                    val pendingIdx = if (hasPendingColumn) cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING) else -1
                    while (cursor.moveToNext()) {
                        if (pendingIdx >= 0 && cursor.getInt(pendingIdx) != 0) {
                            continue // File is still being written by Camera/provider
                        }
                        if (dataIdx < 0) continue
                        val rawPath = cursor.getString(dataIdx) ?: continue
                        val file = File(rawPath)
                        val folder = SourceIdentity.findMatchingSourceFolder(file, folders) ?: continue
                        if (!file.isFile || !file.canRead()) continue
                        val fileName = if (nameIdx >= 0) cursor.getString(nameIdx) ?: file.name else file.name
                        val fileSize = if (sizeIdx >= 0) cursor.getLong(sizeIdx).takeIf { it > 0 } ?: file.length() else file.length()
                        if (SourceIdentity.isLikelyIncompleteOrTemp(fileName, fileSize)) continue
                        val modSec = if (modIdx >= 0) cursor.getLong(modIdx) else 0L
                        val modMs = if (modSec > 0) modSec * 1000L else file.lastModified()
                        val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) ?: "application/octet-stream" else "application/octet-stream"
                        if (enqueueDiscoveredFile(
                                db = db,
                                sourceFolderName = folder.name,
                                sourceUri = null,
                                sourcePath = SourceIdentity.normalizePath(file.path),
                                fileName = fileName,
                                mimeType = mime,
                                size = fileSize,
                                lastModifiedMs = modMs,
                                targetFolderId = target
                            )
                        ) {
                            queued++
                        }
                    }
                }
        }
        return queued
    }

    internal fun buildMediaStoreSelection(
        folders: List<SourceFolder>,
        includePendingFilter: Boolean
    ): Pair<String?, Array<String>?> {
        val paths = folders.mapNotNull { it.path?.takeIf { p -> p.isNotBlank() }?.let(SourceIdentity::normalizePath) }
            .distinct()
        if (paths.isEmpty()) return null to null

        val args = mutableListOf<String>()
        val pathClauses = paths.map { normalized ->
            val prefix = normalized.trimEnd(File.separatorChar) + File.separatorChar
            val hasWildcard = prefix.contains('%') || prefix.contains('_') || prefix.contains('\\')
            if (hasWildcard) {
                args.add("${escapeLike(prefix)}%")
                "${MediaStore.MediaColumns.DATA} LIKE ? ESCAPE '\\'"
            } else {
                args.add("$prefix%")
                "${MediaStore.MediaColumns.DATA} LIKE ?"
            }
        }
        val combinedPaths = "(${pathClauses.joinToString(" OR ")})"
        val selection = if (includePendingFilter) {
            "($combinedPaths AND ${MediaStore.MediaColumns.IS_PENDING} = 0)"
        } else {
            combinedPaths
        }
        return selection to args.toTypedArray()
    }

    private fun escapeLike(value: String): String =
        value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    /**
     * Single atomic queue insertion path for ALL discovery sources (FileObserver, MediaStore,
     * SAF, startup reconciliation, resume reconciliation).
     *
     * Returns `true` if a new active queue entry was inserted.
     */
    internal fun enqueueDiscoveredFile(
        db: SyncDatabase,
        sourceFolderName: String,
        sourceUri: String?,
        sourcePath: String?,
        fileName: String,
        mimeType: String,
        size: Long,
        lastModifiedMs: Long,
        targetFolderId: String,
        deviceUuidOverride: String? = null,
        selectedFoldersOverride: List<SourceFolder>? = null,
        externalStorageRoot: File? = null,
        newFilesOnlyOverride: Boolean? = null
    ): Boolean {
        if (SourceIdentity.isLikelyIncompleteOrTemp(fileName, size)) return false

        val selected = selectedFoldersOverride ?: SourceFolderStore(appContext).load()
        val matchingFolder = selected.firstOrNull { folder ->
            SourceIdentity.belongsToSourceFolder(sourceUri, sourcePath, folder, externalStorageRoot)
        } ?: return false

        val canonical = SourceIdentity.canonicalSource(sourceUri, sourcePath, externalStorageRoot)
        if (canonical.isBlank()) return false

        val enforceBaseline = newFilesOnlyOverride ?: newFilesOnly()
        val deviceUuid = deviceUuidOverride ?: DeviceIdentityManager(appContext).getOrCreateUuid()
        val backupIdHash = SourceIdentity.backupIdentityHash(deviceUuid, canonical)
        val revisionHash = SourceIdentity.contentRevisionHash(deviceUuid, canonical, size, null, lastModifiedMs)
        val identityKey = SourceIdentity.queueIdentityKey(canonical, size, null, lastModifiedMs)

        var inserted = false
        db.runInTransaction {
            val dao = db.automaticUploadQueueDao()

            // 0. New Files Only baseline: exclude pre-existing files unchanged since baseline capture.
            //    Files NOT in baseline (new photos/videos/documents or files moved in after baseline)
            //    and files modified after baseline (changed size or second-resolution mtime) proceed normally.
            if (enforceBaseline) {
                val baseline = db.folderBaselineDao().findByFolderAndSource(matchingFolder.id, canonical)
                if (baseline != null &&
                    baseline.size == size &&
                    toSecond(baseline.lastModified) == toSecond(lastModifiedMs)
                ) {
                    Log.d(TAG, "Baseline exclusion folder=${matchingFolder.name} name=$fileName")
                    return@runInTransaction
                }
            }

            val existingForSource = dao.findByLogicalSource(canonical)

            // 1. Check active rows (pending / retry / uploading) for this logical source
            val activeSameSource = existingForSource.firstOrNull { it.status in QueueStatus.ACTIVE_SET }
            if (activeSameSource != null) {
                val activeMatchesMeta = activeSameSource.size == size &&
                    toSecond(activeSameSource.lastModified) == toSecond(lastModifiedMs)
                if (activeMatchesMeta) {
                    Log.d(TAG, "Duplicate suppression (active match) name=$fileName status=${activeSameSource.status}")
                    return@runInTransaction
                }
                if (activeSameSource.status == QueueStatus.PENDING) {
                    // Coalesce updated metadata into the pending row rather than creating a second active row
                    dao.update(
                        activeSameSource.copy(
                            fileName = fileName,
                            mimeType = mimeType,
                            size = size,
                            lastModified = lastModifiedMs,
                            revisionKey = revisionHash
                        )
                    )
                    Log.d(TAG, "Duplicate suppression (coalesced pending metadata) name=$fileName")
                    return@runInTransaction
                }
                // If actively uploading an older snapshot while file changed, allow new revision row below.
            }

            // 2. Check completed rows for this logical source
            val matchingCompleted = existingForSource.firstOrNull { candidate ->
                candidate.status == QueueStatus.COMPLETED &&
                    candidate.size == size &&
                    toSecond(candidate.lastModified) == toSecond(lastModifiedMs)
            }
            if (matchingCompleted != null) {
                Log.d(TAG, "Duplicate suppression (completed match) name=$fileName")
                return@runInTransaction
            }

            // 3. Do NOT reactivate paused_source_removed rows during discovery/reconciliation
            val matchingPaused = existingForSource.firstOrNull { candidate ->
                candidate.status == QueueStatus.PAUSED_SOURCE_REMOVED &&
                    candidate.size == size &&
                    toSecond(candidate.lastModified) == toSecond(lastModifiedMs)
            }
            if (matchingPaused != null) {
                return@runInTransaction
            }

            // 4. Do NOT endlessly re-queue an identical failed row on every observer tick
            val matchingFailed = existingForSource.firstOrNull { candidate ->
                candidate.status == QueueStatus.FAILED &&
                    candidate.size == size &&
                    toSecond(candidate.lastModified) == toSecond(lastModifiedMs)
            }
            if (matchingFailed != null) {
                return@runInTransaction
            }

            // 5. Avoid duplicating identical primary key
            if (dao.findByIdentity(identityKey) != null) {
                return@runInTransaction
            }

            val row = AutomaticUploadQueueEntry(
                identityKey = identityKey,
                sourceFolder = sourceFolderName,
                sourceUri = sourceUri,
                sourcePath = sourcePath,
                fileName = fileName,
                mimeType = mimeType,
                size = size,
                lastModified = lastModifiedMs,
                targetFolderId = targetFolderId,
                status = QueueStatus.PENDING,
                retryCount = 0,
                errorDetails = null,
                createdAt = System.currentTimeMillis(),
                completedAt = null,
                logicalSourceKey = canonical,
                backupIdentityHash = backupIdHash,
                revisionKey = revisionHash
            )
            inserted = dao.insert(row) != -1L
            if (inserted) {
                Log.d(TAG, "New file identified & Room queue insertion folder=${matchingFolder.name} name=$fileName size=$size")
            }
        }
        return inserted
    }

    /**
     * Records a successful manual upload into the automatic upload queue database so that
     * subsequent automatic backup discovery recognizes the file as already uploaded.
     */
    suspend fun recordManualUploadCompleted(
        sourceFolderName: String,
        sourceUri: String?,
        sourcePath: String?,
        fileName: String,
        mimeType: String,
        size: Long,
        lastModifiedMs: Long,
        targetFolderId: String,
        driveFileId: String,
        deviceUuid: String,
        contentSha256: String?
    ) = withContext(Dispatchers.IO) {
        val db = SyncDatabase.getInstance(appContext)
        val canonical = SourceIdentity.canonicalSource(sourceUri, sourcePath)
        if (canonical.isBlank()) return@withContext
        val backupIdHash = SourceIdentity.backupIdentityHash(deviceUuid, canonical)
        val revisionHash = SourceIdentity.contentRevisionHash(deviceUuid, canonical, size, contentSha256, lastModifiedMs)
        val identityKey = SourceIdentity.queueIdentityKey(canonical, size, null, lastModifiedMs)
        val now = System.currentTimeMillis()
        db.runInTransaction {
            val dao = db.automaticUploadQueueDao()
            val existing = dao.findByIdentity(identityKey)
            if (existing != null) {
                dao.markCompleted(identityKey, driveFileId, contentSha256, now)
            } else {
                dao.insert(
                    AutomaticUploadQueueEntry(
                        identityKey = identityKey,
                        sourceFolder = sourceFolderName,
                        sourceUri = sourceUri,
                        sourcePath = sourcePath,
                        fileName = fileName,
                        mimeType = mimeType,
                        size = size,
                        lastModified = lastModifiedMs,
                        targetFolderId = targetFolderId,
                        status = QueueStatus.COMPLETED,
                        retryCount = 0,
                        errorDetails = null,
                        createdAt = now,
                        completedAt = now,
                        logicalSourceKey = canonical,
                        contentHash = contentSha256,
                        driveFileId = driveFileId,
                        backupIdentityHash = backupIdHash,
                        revisionKey = revisionHash
                    )
                )
            }
            // Suppress any duplicate active entries for this exact same logical revision
            for (active in dao.findActiveByLogicalSource(canonical)) {
                if (active.identityKey != identityKey && active.size == size &&
                    toSecond(active.lastModified) == toSecond(lastModifiedMs)
                ) {
                    dao.suppressDuplicate(
                        duplicateKey = active.identityKey,
                        keptKey = identityKey,
                        reason = "Suppressed duplicate: completed via manual upload ($driveFileId)"
                    )
                }
            }
        }
    }

    private fun enqueueIfEligible(db: SyncDatabase) {
        if (!enabled() || !ready()) return
        val selected = SourceFolderStore(appContext).load()
        val hasEligible = db.automaticUploadQueueDao().getPending().any { entry ->
            SourceIdentity.belongsToAnySelectedFolder(entry.sourceUri, entry.sourcePath, selected)
        }
        if (hasEligible) {
            AutomaticUploadWorker.enqueue(appContext)
        }
    }

    private fun sameRevision(a: AutomaticUploadQueueEntry, b: AutomaticUploadQueueEntry): Boolean {
        if (!a.contentHash.isNullOrBlank() && !b.contentHash.isNullOrBlank()) {
            return a.contentHash == b.contentHash
        }
        return a.size == b.size && toSecond(a.lastModified) == toSecond(b.lastModified)
    }

    private fun toSecond(ms: Long): Long = if (ms > 0L) ms / 1000L else 0L

    private fun saveInitError(message: String) {
        appContext.getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_INIT_ERROR, message)
            .apply()
    }

    private fun clearInitError() {
        appContext.getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_LAST_INIT_ERROR)
            .apply()
    }

    private val MediaStoreUris = listOf(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        MediaStore.Files.getContentUri("external")
    )
}
