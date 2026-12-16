package com.example.drivesyncfix

import java.io.File
import java.io.IOException
import java.io.Writer
import java.security.MessageDigest
import java.util.ArrayDeque

/** Shared-storage verification only. Never writes to a source file or Drive. */
object BackupVerifier {
    data class LocalFile(val file: File, val path: String)
    data class RemoteFile(
        val size: Long?, val md5: String?, val id: String = "",
        val mimeType: String = "", val canDownload: Boolean = true
    )
    data class Issue(val path: String, val status: String, val detail: String, val bytes: Long? = null)
    data class Inventory(val files: List<LocalFile>, val issues: List<Issue>)
    data class Verdict(val status: String, val detail: String = "", val localMd5: String = "")

    fun inventory(root: File, checkpoint: () -> Unit = {}): Inventory {
        val files = mutableListOf<LocalFile>()
        val issues = mutableListOf<Issue>()
        val scanner = FileScanner()
        val pending = ArrayDeque<File>()
        val seen = mutableSetOf<String>()
        if (!root.isDirectory) return Inventory(emptyList(), listOf(Issue("", "unreadable", "Source folder is missing or inaccessible")))
        val base = root.canonicalFile
        pending.add(base)
        while (pending.isNotEmpty()) {
            checkpoint()
            val dir = pending.removeFirst()
            val path = dir.relativeTo(base).path.let { if (it == ".") "" else it }
            // Do not follow aliases, loops or symlinks out of the selected source tree.
            if (dir.canonicalFile != dir.absoluteFile || !seen.add(dir.canonicalPath)) {
                issues.add(Issue(path, "unverifiable", "Linked or repeated directory was not traversed"))
                continue
            }
            val entries = dir.listFiles()
            if (entries == null) {
                issues.add(Issue(path, "unreadable", "Could not enumerate directory; contents were not verified"))
                continue
            }
            for (entry in entries) {
                checkpoint()
                val relative = entry.relativeTo(base).path
                val metadata = try {
                    java.nio.file.Files.readAttributes(entry.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                } catch (_: java.nio.file.NoSuchFileException) {
                    issues.add(Issue(relative, "unreadable", "File disappeared before its metadata could be read")); continue
                } catch (e: java.io.IOException) {
                    issues.add(Issue(relative, "unreadable", "Could not read file metadata: ${e.message}")); continue
                } catch (_: SecurityException) {
                    issues.add(Issue(relative, "unreadable", "Permission denied reading file metadata")); continue
                }
                when {
                    metadata.isSymbolicLink -> issues.add(Issue(relative, "unverifiable", "Linked entry was not followed"))
                    metadata.isDirectory && scanner.isDirExcluded(entry) ->
                        issues.add(Issue(relative, "excluded_directory", "Excluded directory; subtree was not inspected"))
                    metadata.isDirectory -> pending.add(entry)
                    metadata.isRegularFile && metadata.size() == 0L ->
                        issues.add(Issue(relative, "excluded_file", "Empty file: Android reported 0 bytes at scan time; upload rules skip empty files", 0))
                    metadata.isRegularFile && scanner.isFileExcluded(entry) ->
                        issues.add(Issue(relative, "excluded_file", scanner.exclusionReason(entry).orEmpty(), metadata.size()))
                    metadata.isRegularFile -> files.add(LocalFile(entry, relative))
                    else -> issues.add(Issue(relative, "unreadable", "Entry is not a readable regular file"))
                }
            }
        }
        return Inventory(files, issues)
    }

    fun verify(local: File, matches: List<RemoteFile>, ambiguousParent: Boolean = false,
               checkpoint: () -> Unit = {}): Verdict {
        checkpoint()
        if (!local.isFile || !local.canRead()) return Verdict("unreadable", "Source is missing or unreadable")
        if (ambiguousParent || matches.size > 1) return Verdict("ambiguous", "Duplicate Drive names; no unique folder/file match")
        val remote = matches.singleOrNull() ?: return Verdict("missing", "No file at this relative path on Drive")
        val size = local.length()
        val modified = local.lastModified()
        if (remote.size == null || remote.md5.isNullOrBlank()) return Verdict("unverifiable", "Drive size or content checksum is unavailable")
        if (remote.size != size) return Verdict("different", "Size differs: phone=$size bytes, Drive=${remote.size} bytes")
        val md5 = try {
            checksum(local, checkpoint)
        } catch (e: IOException) {
            return Verdict("unreadable", e.message ?: "Could not read source")
        } catch (e: SecurityException) {
            return Verdict("unreadable", "Permission denied reading source")
        }
        if (!local.isFile || size != local.length() || modified != local.lastModified()) {
            return Verdict("changed", "Source changed while being checked; run verification again", md5)
        }
        return if (md5.equals(remote.md5, ignoreCase = true)) Verdict("verified", localMd5 = md5)
        else Verdict("different", "Content checksum differs", md5)
    }

    fun checksum(file: File, checkpoint: () -> Unit = {}): String {
        val digest = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(1024 * 1024)
        file.inputStream().buffered().use { input ->
            while (true) {
                checkpoint()
                val length = input.read(buffer)
                if (length < 0) break
                digest.update(buffer, 0, length)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** Quote every cell, including spreadsheet formula prefixes in user-controlled filenames. */
    fun csv(writer: Writer, vararg values: Any?) {
        writer.append(values.joinToString(",") { value ->
            val s = value?.toString().orEmpty()
            val safe = if (s.trimStart().firstOrNull() in listOf('=', '+', '-', '@')) "'$s" else s
            "\"${safe.replace("\"", "\"\"")}\""
        }).append('\n')
    }
}
