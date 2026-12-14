package com.example.drivesyncfix

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

/** Direct storage for Android's all-files-access mode, including selecting internal-storage root. */
class FileRestoreStorage(folder: File) : RestoreStorage {
    private val root = folder.canonicalFile
    init { require(root.isDirectory && root.canRead() && root.canWrite()) { "Choose an accessible, writable destination folder" } }
    private fun resolve(path: String): File {
        var result = root
        if (path.isEmpty()) return result
        for (part in RestoreEngine.segments(path)) {
            result = File(result, part)
            if (Files.isSymbolicLink(result.toPath()) || result.canonicalFile != result.absoluteFile) throw RestoreConflict("A linked path blocks this destination")
        }
        return result
    }
    private fun entry(file: File) = RestoreStorage.Entry(file.path, file.name, file.isDirectory, if (file.isFile) file.length() else null)
    override fun find(path: String, refresh: Boolean): RestoreStorage.Entry? = resolve(path).takeIf { it.exists() }?.let { entry(it) }
    override fun ensureFolder(path: String) {
        var relative = ""
        for (part in if (path.isEmpty()) emptyList() else RestoreEngine.segments(path)) {
            relative = if (relative.isEmpty()) part else "$relative/$part"
            val dir = resolve(relative)
            if (dir.exists() && !dir.isDirectory) throw RestoreConflict("A file blocks destination folder $relative")
            if (!dir.exists() && !dir.mkdir() && !dir.isDirectory) throw IOException("Cannot create destination folder $relative")
        }
    }
    override fun createTemporary(parent: String): RestoreStorage.Entry {
        ensureFolder(parent)
        return entry(File.createTempFile(".syncdrive-restore-", ".part", resolve(parent)))
    }
    override fun trackedTemporary(parent: String, id: String): RestoreStorage.Entry? {
        val file = File(id)
        return if (file.parentFile?.canonicalFile == resolve(parent) && file.name.startsWith(".syncdrive-restore-") &&
            file.name.endsWith(".part") && !Files.isSymbolicLink(file.toPath()) && file.isFile) entry(file) else null
    }
    private fun owned(item: RestoreStorage.Entry): File {
        val file = File(item.id)
        if (!file.toPath().startsWith(root.toPath()) || file.canonicalFile != file.absoluteFile || Files.isSymbolicLink(file.toPath()) ||
            !file.name.startsWith(".syncdrive-restore-") || !file.name.endsWith(".part")) throw IOException("Refusing to change an untracked file")
        return file
    }
    override fun input(entry: RestoreStorage.Entry): java.io.InputStream {
        val file = File(entry.id)
        if (!file.toPath().startsWith(root.toPath()) || file.canonicalFile != file.absoluteFile) throw RestoreConflict("Destination became a linked path")
        return Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    }
    override fun output(entry: RestoreStorage.Entry, append: Boolean): java.io.OutputStream = Files.newOutputStream(owned(entry).toPath(),
        StandardOpenOption.WRITE, if (append) StandardOpenOption.APPEND else StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)
    override fun size(entry: RestoreStorage.Entry): Long = Files.size(File(entry.id).toPath())
    override fun availableBytes(): Long = root.usableSpace
    override fun commit(entry: RestoreStorage.Entry, path: String) {
        val target = resolve(path)
        if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) throw RestoreConflict("Destination appeared before save; kept unchanged")
        try { Files.move(owned(entry).toPath(), target.toPath()) }
        catch (_: java.nio.file.FileAlreadyExistsException) { throw RestoreConflict("Destination appeared before save; kept unchanged") }
    }
    override fun discard(entry: RestoreStorage.Entry) { Files.deleteIfExists(owned(entry).toPath()) }
}
