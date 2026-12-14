package com.example.drivesyncfix

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** All writes are to newly created, app-tracked temporary documents. Existing files are never opened for writing. */
interface RestoreStorage {
    data class Entry(val id: String, val name: String, val directory: Boolean, val size: Long?)
    fun find(path: String, refresh: Boolean = false): Entry?
    fun ensureFolder(path: String)
    fun createTemporary(parent: String): Entry
    fun trackedTemporary(parent: String, id: String): Entry?
    fun input(entry: Entry): InputStream
    fun output(entry: Entry, append: Boolean): OutputStream
    fun size(entry: Entry): Long
    fun availableBytes(): Long?
    fun commit(entry: Entry, path: String)
    fun discard(entry: Entry)
}

interface RestorePending {
    fun get(key: String): String?
    fun put(key: String, id: String)
    fun clear(key: String)
}

interface RestoreDownload {
    data class Stream(val input: InputStream, val start: Long, val total: Long, val release: () -> Unit = {}) : Closeable {
        override fun close() { try { input.close() } finally { release() } }
    }
    fun open(file: BackupVerifier.RemoteFile, offset: Long): Stream
}

class RestoreConflict(message: String) : IOException(message)
class RestoreAccessLost : IOException("Folder access was lost; select the destination again")
class RestoreNoSpace : IOException("Not enough free space for the remaining download plus 16 MB reserve")

class RestoreEngine(private val storage: RestoreStorage, private val download: RestoreDownload, private val pending: RestorePending) {
    data class Result(val status: String, val detail: String = "")

    companion object {
        fun segments(path: String): List<String> {
            require(path.isNotEmpty() && !path.startsWith('/')) { "Invalid empty or absolute path" }
            val parts = path.split('/')
            require(parts.all { it.isNotEmpty() && it != "." && it != ".." && !it.contains('\\') && !it.contains('\u0000') }) { "Unsafe Drive path" }
            return parts
        }
        fun folder(path: String): String = path.substringBeforeLast('/', "")
        fun key(identity: String, path: String, file: BackupVerifier.RemoteFile): String =
            MessageDigest.getInstance("SHA-256").digest("$identity\u0000$path\u0000${file.id}\u0000${file.size}\u0000${file.md5}".toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 255) }
        fun md5(input: InputStream, checkpoint: () -> Unit): String {
            val digest = MessageDigest.getInstance("MD5")
            val buffer = ByteArray(1024 * 1024)
            input.use {
                while (true) {
                    checkpoint()
                    val count = it.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }

    private fun rethrowUnavailable(error: IOException) {
        val messages = generateSequence(error as Throwable?) { it.cause }.map { it.message.orEmpty() }.joinToString(" ").lowercase()
        if ("enospc" in messages || "no space left" in messages) throw RestoreNoSpace()
        if ("eacces" in messages || "permission denied" in messages) throw RestoreAccessLost()
    }

    fun restore(identity: String, path: String, candidates: List<BackupVerifier.RemoteFile>, ambiguousParent: Boolean,
                checkpoint: () -> Unit, progress: (Long, Long) -> Unit): Result {
        checkpoint()
        segments(path)
        if (ambiguousParent) return Result("ambiguous", "Duplicate Drive folders have this path")
        // Identical duplicate names on Drive represent one destination file. Different contents cannot be guessed.
        val distinct = candidates.distinctBy { Triple(it.size, it.md5?.lowercase(), it.mimeType) }
        if (distinct.size != 1) return Result("ambiguous", "Several different Drive files have the same path")
        val file = candidates.firstOrNull { it.canDownload } ?: return Result("unsupported", "Drive does not allow this file to be downloaded")
        if (file.id.isBlank() || file.size == null || file.size < 0 || file.md5.isNullOrBlank() || file.mimeType.startsWith("application/vnd.google-apps.")) {
            return Result("unsupported", "A downloadable original file with size and MD5 is required; Google Docs and shortcuts are not exported")
        }
        val key = key(identity, path, file)
        val parent = folder(path)
        val slot = "slot-" + key(identity, path, file.copy(size = null, md5 = null))
        fun removePending(partialKey: String) {
            pending.get(partialKey)?.let { id -> storage.trackedTemporary(parent, id)?.let { storage.discard(it) } }
            pending.clear(partialKey)
        }
        fun cleanPending() {
            pending.get(slot)?.takeIf { it != key }?.let { removePending(it) }
            pending.clear(slot)
            pending.get(key)?.let { id -> storage.trackedTemporary(parent, id)?.let { storage.discard(it) } }
            pending.clear(key)
        }
        fun matches(entry: RestoreStorage.Entry): Boolean {
            if (entry.directory || entry.size != file.size) return false
            val digest = md5(storage.input(entry), checkpoint)
            return storage.size(entry) == file.size && digest.equals(file.md5, true)
        }
        try {
            val existing = storage.find(path)
            if (existing != null) {
                return if (matches(existing)) {
                    cleanPending()
                    Result("already_present", "Same path, size and MD5; no download")
                } else Result("conflict", "Destination already exists with different contents or type; kept unchanged")
            }
            storage.ensureFolder(parent)
            pending.get(slot)?.takeIf { it != key }?.let { removePending(it) }
            var temporary = pending.get(key)?.let { storage.trackedTemporary(parent, it) }
            if (temporary == null) {
                temporary = storage.createTemporary(parent)
                try { pending.put(key, temporary.id); pending.put(slot, key) } catch (e: Exception) { storage.discard(temporary); throw e }
            }
            val temp = temporary
            if (storage.size(temp) > file.size) {
                storage.output(temp, false).close()
            }
            var lastError: IOException? = null
            var downloaded = storage.size(temp) == file.size
            for (attempt in 0 until 3) {
                if (downloaded) break
                checkpoint()
                var offset = storage.size(temp)
                val free = storage.availableBytes()
                if (free != null && free - 16L * 1024 * 1024 < file.size - offset) throw RestoreNoSpace()
                try {
                    download.open(file, offset).use { stream ->
                        if (stream.total != file.size || stream.start != offset && stream.start != 0L) throw IOException("Invalid download range or changed remote size")
                        if (stream.start == 0L) offset = 0L // Server ignored Range: truncate our partial, never append a full response.
                        storage.output(temp, offset > 0).use { output ->
                            val buffer = ByteArray(1024 * 1024)
                            var bytes = offset
                            while (true) {
                                checkpoint()
                                val count = stream.input.read(buffer)
                                if (count < 0) break
                                if (count.toLong() > file.size - bytes) throw IOException("Drive returned more bytes than expected")
                                output.write(buffer, 0, count)
                                bytes += count
                                progress(bytes, file.size)
                            }
                        }
                    }
                    if (storage.size(temp) != file.size) throw IOException("Download ended before the expected file size")
                    downloaded = true
                } catch (e: IOException) {
                    rethrowUnavailable(e)
                    lastError = e
                }
            }
            if (!downloaded) throw lastError ?: IOException("Download could not finish")
            checkpoint()
            if (!md5(storage.input(temp), checkpoint).equals(file.md5, true)) {
                cleanPending()
                return Result("failed", "Downloaded checksum differs; temporary file removed, no destination file saved")
            }
            // Recheck after the download: another app may have created the destination in the meantime.
            val appeared = storage.find(path, true)
            if (appeared != null) {
                val same = matches(appeared)
                cleanPending()
                return if (same) Result("already_present", "Matching destination appeared during download; temporary copy removed")
                    else Result("conflict", "Destination appeared during download; kept unchanged")
            }
            storage.commit(temp, path)
            pending.clear(key)
            pending.clear(slot)
            return Result("restored", "Downloaded and verified by size and MD5")
        } catch (e: RestoreNoSpace) {
            throw e // Stop the run; retrying every remaining file cannot free storage.
        } catch (e: RestoreAccessLost) {
            throw e
        } catch (e: RestoreConflict) {
            cleanPending()
            return Result("conflict", e.message.orEmpty())
        } catch (e: IOException) {
            rethrowUnavailable(e)
            return Result("failed", "${e.message}. Any tracked partial is retained for a retry")
        } catch (e: SecurityException) {
            throw IOException("Phone folder permission was lost; select the destination again", e)
        }
    }
}
