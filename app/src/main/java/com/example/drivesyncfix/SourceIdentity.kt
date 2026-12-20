package com.example.drivesyncfix

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * Centralized source-file identity and content-revision system.
 *
 * Ensures that the same physical file discovered through FileObserver, MediaStore,
 * SAF, reconciliation, or manual selection maps to the same logical identity key
 * whenever identity can actually be established, while never merging unrelated
 * files by filename+size alone and never mis-converting arbitrary SAF URIs to paths.
 */
object SourceIdentity {
    private val TEMP_PREFIXES = listOf(".pending-", ".trashed-")
    private val TEMP_SUFFIXES = listOf(".tmp", ".part", ".partial", ".crdownload", ".download", ".uploading")

    /**
     * Normalizes a discovered source into a stable canonical logical source key.
     *
     * Rules:
     * - Physical filesystem path -> "path:<canonicalPath>"
     * - SAF URI on com.android.externalstorage.documents primary volume -> "path:<canonicalPath>"
     * - Any other SAF URI -> "saf:<authority>/<documentId>" (or "uri:<rawUri>" if no documentId)
     *   (never fabricates a filesystem path for arbitrary providers!)
     */
    fun canonicalSource(
        uri: String?,
        path: String?,
        externalStorageRoot: File? = null
    ): String {
        path?.trim()?.takeIf { it.isNotEmpty() }?.let { rawPath ->
            return canonicalSourceFromPath(rawPath)
        }
        uri?.trim()?.takeIf { it.isNotEmpty() }?.let { rawUri ->
            return canonicalSourceFromUri(rawUri, externalStorageRoot)
        }
        return ""
    }

    fun canonicalSourceFromPath(path: String): String {
        val canonical = try {
            File(path).canonicalPath
        } catch (_: Exception) {
            File(path).absolutePath
        }
        return "path:$canonical"
    }

    fun canonicalSourceFromUri(uri: String, externalStorageRoot: File? = null): String {
        runCatching {
            val parsed = Uri.parse(uri)
            val scheme = parsed.scheme?.lowercase()
            if (scheme == "file") {
                parsed.path?.takeIf { it.isNotBlank() }?.let { return canonicalSourceFromPath(it) }
            }
            val authority = parsed.authority.orEmpty()
            val documentId = extractDocumentId(parsed)

            if (authority.equals("com.android.externalstorage.documents", ignoreCase = true) &&
                !documentId.isNullOrBlank()
            ) {
                val colon = documentId.indexOf(':')
                if (colon > 0) {
                    val volume = documentId.substring(0, colon)
                    val relative = documentId.substring(colon + 1).trimStart('/')
                    if (volume.equals("primary", ignoreCase = true)) {
                        val root = externalStorageRoot ?: runCatching {
                            Environment.getExternalStorageDirectory()
                        }.getOrNull()
                        if (root != null) {
                            val resolved = if (relative.isEmpty()) root else File(root, relative)
                            return canonicalSourceFromPath(resolved.path)
                        }
                    } else {
                        // Non-primary volume: keep stable volume+relative key without guessing mount points
                        return "saf:$authority/$volume:$relative"
                    }
                }
            }

            if (authority.isNotBlank() && !documentId.isNullOrBlank()) {
                return "saf:$authority/$documentId"
            }
        }
        return "uri:$uri"
    }

    private fun extractDocumentId(parsed: Uri): String? {
        runCatching {
            if (DocumentsContract.isDocumentUri(null, parsed)) {
                return DocumentsContract.getDocumentId(parsed)
            }
        }
        val path = parsed.encodedPath ?: return null
        if (path.contains("/document/")) {
            return Uri.decode(path.substringAfter("/document/"))
        }
        if (path.contains("/tree/")) {
            return Uri.decode(path.substringAfter("/tree/"))
        }
        return null
    }

    /**
     * SHA-256 hex of the device-scoped logical source identity.
     * Stable across observers (FileObserver / MediaStore / SAF / Manual) for the same file on this device.
     */
    fun backupIdentityHash(deviceUuid: String, canonicalSource: String): String =
        sha256Hex("v1|dev:$deviceUuid|src:$canonicalSource")

    /**
     * SHA-256 hex identifying a specific content revision of a logical file.
     * When contentSha256 is available, uses it directly so timestamp jitter (e.g. MediaStore
     * second-truncation vs File.lastModified milliseconds) does NOT create a new revision!
     */
    fun contentRevisionHash(
        deviceUuid: String,
        canonicalSource: String,
        size: Long,
        contentSha256: String?,
        lastModifiedMs: Long
    ): String {
        val revisionToken = if (!contentSha256.isNullOrBlank()) {
            "sha256:$contentSha256"
        } else {
            // Normalize to whole seconds to avoid MediaStore (s) vs File/SAF (ms) mismatch
            val modifiedSec = if (lastModifiedMs > 0) lastModifiedMs / 1000L else 0L
            "meta:$size:$modifiedSec"
        }
        return sha256Hex("v1|dev:$deviceUuid|src:$canonicalSource|$revisionToken")
    }

    /**
     * Deterministic Room queue primary key for a logical source + revision.
     */
    fun queueIdentityKey(
        canonicalSource: String,
        size: Long,
        contentSha256: String?,
        lastModifiedMs: Long
    ): String {
        val token = if (!contentSha256.isNullOrBlank()) {
            "sha256:$contentSha256"
        } else {
            val modifiedSec = if (lastModifiedMs > 0) lastModifiedMs / 1000L else 0L
            "size:$size|sec:$modifiedSec"
        }
        return sha256Hex("$canonicalSource|$token")
    }

    /**
     * Computes SHA-256 and MD5 of a stream in a single streaming pass (no full-file buffering).
     */
    data class ContentDigests(val sha256: String, val md5: String, val bytesRead: Long)

    fun computeDigests(openStream: () -> InputStream): ContentDigests {
        val sha256 = MessageDigest.getInstance("SHA-256")
        val md5 = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        openStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                sha256.update(buffer, 0, read)
                md5.update(buffer, 0, read)
                total += read
            }
        }
        return ContentDigests(
            sha256 = sha256.digest().toHex(),
            md5 = md5.digest().toHex(),
            bytesRead = total
        )
    }

    fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .toHex()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    /**
     * Rejects empty/in-progress/system temp filenames so incomplete files are never queued.
     */
    fun isLikelyIncompleteOrTemp(fileName: String, size: Long): Boolean {
        if (fileName.isBlank() || size <= 0L) return true
        val lower = fileName.lowercase()
        if (TEMP_PREFIXES.any { lower.startsWith(it) }) return true
        if (TEMP_SUFFIXES.any { lower.endsWith(it) }) return true
        return false
    }

    /**
     * Normalizes a filesystem path safely without crashing on bad strings.
     */
    fun normalizePath(path: String): String =
        try { File(path).canonicalPath } catch (_: Exception) { File(path).absolutePath }

    /**
     * Checks whether a queue entry belongs to the given [SourceFolder] using canonical paths
     * and SAF tree/document IDs — NEVER matching merely by display folder name.
     */
    fun belongsToSourceFolder(
        entrySourceUri: String?,
        entrySourcePath: String?,
        folder: SourceFolder,
        externalStorageRoot: File? = null
    ): Boolean {
        val folderCanonicalPath = folder.path?.takeIf { it.isNotBlank() }?.let { normalizePath(it) }
        val entryCanonical = canonicalSource(entrySourceUri, entrySourcePath, externalStorageRoot)

        // 1. Canonical path containment (handles both FileObserver/MediaStore paths and primary-volume SAF URIs)
        if (folderCanonicalPath != null && entryCanonical.startsWith("path:")) {
            val entryPath = entryCanonical.removePrefix("path:")
            val relation = FolderRelationship.canonicalPathRelation(folderCanonicalPath, entryPath)
            if (relation == FolderRelationship.Relation.SAME ||
                relation == FolderRelationship.Relation.LEFT_CONTAINS_RIGHT
            ) {
                return true
            }
        }

        // 2. Direct filesystem path check when entry has explicit sourcePath
        if (folderCanonicalPath != null && !entrySourcePath.isNullOrBlank()) {
            val entryPath = normalizePath(entrySourcePath)
            val relation = FolderRelationship.canonicalPathRelation(folderCanonicalPath, entryPath)
            if (relation == FolderRelationship.Relation.SAME ||
                relation == FolderRelationship.Relation.LEFT_CONTAINS_RIGHT
            ) {
                return true
            }
        }

        // 3. SAF tree URI / document ID boundary check
        val folderUri = folder.uri?.takeIf { it.isNotBlank() }
        if (folderUri != null && !entrySourceUri.isNullOrBlank()) {
            if (entrySourceUri == folderUri) return true

            val folderParsed = runCatching { Uri.parse(folderUri) }.getOrNull()
            val entryParsed = runCatching { Uri.parse(entrySourceUri) }.getOrNull()
            if (folderParsed != null && entryParsed != null) {
                val folderAuth = folderParsed.authority.orEmpty()
                val entryAuth = entryParsed.authority.orEmpty()
                if (folderAuth.isNotBlank() && folderAuth.equals(entryAuth, ignoreCase = true)) {
                    val folderDocId = extractDocumentId(folderParsed)
                    val entryDocId = extractDocumentId(entryParsed)
                    if (!folderDocId.isNullOrBlank() && !entryDocId.isNullOrBlank()) {
                        if (folderDocId == entryDocId) return true
                        if (folderAuth.equals("com.android.externalstorage.documents", ignoreCase = true)) {
                            val rel = FolderRelationship.externalDocumentRelation(folderDocId, entryDocId)
                            if (rel == FolderRelationship.Relation.SAME ||
                                rel == FolderRelationship.Relation.LEFT_CONTAINS_RIGHT
                            ) {
                                return true
                            }
                        }
                    }
                    // Strict tree prefix fallback when both use the same tree URI segment
                    val folderTreePrefix = folderUri.trimEnd('/')
                    if (entrySourceUri.startsWith("$folderTreePrefix/document/")) {
                        val decodedEntryDoc = Uri.decode(entrySourceUri.substringAfter("/document/"))
                        val decodedFolderTree = runCatching {
                            Uri.decode(folderUri.substringAfter("/tree/").substringBefore("/document/"))
                        }.getOrNull()
                        if (folderAuth.equals("com.android.externalstorage.documents", ignoreCase = true) &&
                            !decodedFolderTree.isNullOrBlank()
                        ) {
                            val rel = FolderRelationship.externalDocumentRelation(decodedFolderTree, decodedEntryDoc)
                            if (rel == FolderRelationship.Relation.SAME ||
                                rel == FolderRelationship.Relation.LEFT_CONTAINS_RIGHT
                            ) {
                                return true
                            }
                            return false
                        }
                        return true
                    }
                }
            }
        }

        return false
    }

    fun belongsToAnySelectedFolder(
        entrySourceUri: String?,
        entrySourcePath: String?,
        selectedFolders: List<SourceFolder>,
        externalStorageRoot: File? = null
    ): Boolean = selectedFolders.any { folder ->
        belongsToSourceFolder(entrySourceUri, entrySourcePath, folder, externalStorageRoot)
    }

    /**
     * Convenience check for matching a [File] directly against selected folders.
     */
    fun findMatchingSourceFolder(
        file: File,
        selectedFolders: List<SourceFolder>,
        externalStorageRoot: File? = null
    ): SourceFolder? = selectedFolders.firstOrNull { folder ->
        belongsToSourceFolder(null, file.path, folder, externalStorageRoot)
    }

    /**
     * Safely resolves the canonical source URI/path for a legacy [AutomaticUploadQueueEntry]
     * that may have been created before `logicalSourceKey` existed.
     */
    fun canonicalSourceForEntry(
        entry: AutomaticUploadQueueEntry,
        externalStorageRoot: File? = null
    ): String {
        if (entry.logicalSourceKey.isNotBlank()) return entry.logicalSourceKey
        return canonicalSource(entry.sourceUri, entry.sourcePath, externalStorageRoot)
    }

    /**
     * Builds the canonical Drive `appProperties` map written during the ORIGINAL file creation request.
     * Each key + value stays well within Google Drive's 124-byte UTF-8 per-entry limit.
     */
    fun buildDriveAppProperties(
        deviceUuid: String,
        backupIdentityHash: String,
        contentRevisionHash: String
    ): Map<String, String> = mapOf(
        PROP_APP to APP_VALUE,
        PROP_DEVICE to deviceUuid,
        PROP_IDENTITY to backupIdentityHash,
        PROP_REVISION to contentRevisionHash
    )

    const val PROP_APP = "pb_app"
    const val PROP_DEVICE = "pb_dev"
    const val PROP_IDENTITY = "pb_id"
    const val PROP_REVISION = "pb_rev"
    const val APP_VALUE = "photobackup"
}

/**
 * Identity metadata attached to a Drive upload so manual and automatic uploads
 * share the exact same idempotency and duplicate-recovery mechanism.
 */
data class UploadIdempotency(
    val deviceUuid: String,
    val logicalSourceKey: String,
    val backupIdentityHash: String,
    val contentRevisionHash: String,
    val contentSha256: String? = null,
    val contentMd5: String? = null,
    val existingSessionUri: String? = null,
    val onSessionUriCreated: ((String) -> Unit)? = null
) {
    fun toAppProperties(): Map<String, String> =
        SourceIdentity.buildDriveAppProperties(deviceUuid, backupIdentityHash, contentRevisionHash)
}

/**
 * Thrown when Drive contains multiple matching files for the same backup identity/revision
 * or legacy MD5+size match. The uploader refuses to create another duplicate copy.
 */
class DuplicateRemoteFilesException(
    val matchingFileIds: List<String>,
    message: String = "Multiple matching Google Drive files already exist: ${matchingFileIds.joinToString(", ")}"
) : java.io.IOException(message)
