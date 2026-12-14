package com.example.drivesyncfix

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*
import java.nio.file.Files
import java.util.concurrent.CancellationException

class RestoreEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val pending = object : RestorePending {
        val values = mutableMapOf<String, String>()
        override fun get(key: String) = values[key]
        override fun put(key: String, id: String) { values[key] = id }
        override fun clear(key: String) { values.remove(key) }
    }
    private fun remote(content: String = "hello", id: String = "drive-file") = BackupVerifier.RemoteFile(
        content.toByteArray().size.toLong(), RestoreEngine.md5(ByteArrayInputStream(content.toByteArray())) {}, id, "text/plain")
    private class Downloader(val content: String = "hello") : RestoreDownload {
        var calls = 0
        var failOnce = false
        var ignoreRange = false
        var onOpen: (() -> Unit)? = null
        val offsets = mutableListOf<Long>()
        override fun open(file: BackupVerifier.RemoteFile, offset: Long): RestoreDownload.Stream {
            calls++; offsets.add(offset); onOpen?.invoke()
            val start = if (ignoreRange) 0 else offset.toInt()
            val input: InputStream = if (failOnce) {
                failOnce = false
                object : InputStream() {
                    var read = 0
                    override fun read(): Int {
                        if (read >= 2) throw IOException("connection lost")
                        return content[start + read++].code
                    }
                    override fun read(buffer: ByteArray, off: Int, length: Int): Int {
                        if (read >= 2) throw IOException("connection lost")
                        buffer[off] = content[start + read++].code.toByte(); return 1
                    }
                }
            } else ByteArrayInputStream(content.toByteArray().drop(start).toByteArray())
            return RestoreDownload.Stream(input, start.toLong(), content.length.toLong())
        }
    }
    private fun restore(root: File, downloader: RestoreDownload, file: BackupVerifier.RemoteFile = remote(), path: String = "Camera/photo.txt",
                        candidates: List<BackupVerifier.RemoteFile> = listOf(file), ambiguous: Boolean = false,
                        checkpoint: () -> Unit = {}): RestoreEngine.Result =
        RestoreEngine(FileRestoreStorage(root), downloader, pending).restore("same-account-source-destination", path, candidates, ambiguous, checkpoint) { _, _ -> }
    private fun visibleFiles(root: File) = root.walkTopDown().filter { it.isFile && !it.name.startsWith(".syncdrive-") }.toList()

    @Test fun createsNestedStructureAndVerifiesBeforeSaving() {
        val root = temp.newFolder()
        assertEquals("restored", restore(root, Downloader()).status)
        assertEquals("hello", File(root, "Camera/photo.txt").readText())
        assertEquals(1, visibleFiles(root).size)
        assertTrue(pending.values.isEmpty())
        assertFalse(root.walk().any { it.name.endsWith(".part") })
    }
    @Test fun rerunDoesNotDownloadOrCreateAnotherCopy() {
        val root = temp.newFolder(); val downloader = Downloader()
        restore(root, downloader)
        val modified = File(root, "Camera/photo.txt").lastModified()
        assertEquals("already_present", restore(root, downloader).status)
        assertEquals(1, downloader.calls)
        assertEquals(1, visibleFiles(root).size)
        assertEquals(modified, File(root, "Camera/photo.txt").lastModified())
    }
    @Test fun sameSizeDifferentContentsNeverOverwriteOrCreateCopyOne() {
        val root = temp.newFolder(); File(root, "Camera").mkdir()
        File(root, "Camera/photo.txt").writeText("other")
        val downloader = Downloader()
        assertEquals("conflict", restore(root, downloader).status)
        assertEquals("other", File(root, "Camera/photo.txt").readText())
        assertEquals(0, downloader.calls); assertEquals(1, visibleFiles(root).size)
    }
    @Test fun wrongSizeAndDirectoryAtFilePathAreConflicts() {
        val root = temp.newFolder(); File(root, "Camera/photo.txt").mkdirs()
        val downloader = Downloader()
        assertEquals("conflict", restore(root, downloader).status)
        assertTrue(File(root, "Camera/photo.txt").isDirectory)
        assertEquals(0, downloader.calls)
    }
    @Test fun fileBlockingParentDirectoryIsKept() {
        val root = temp.newFolder(); File(root, "Camera").writeText("important")
        assertEquals("conflict", restore(root, Downloader()).status)
        assertEquals("important", File(root, "Camera").readText())
    }
    @Test fun identicalDuplicateDriveEntriesCreateOnlyOneFile() {
        val root = temp.newFolder(); val downloader = Downloader()
        assertEquals("restored", restore(root, downloader, candidates = listOf(remote(id="one"), remote(id="two"))).status)
        assertEquals(1, downloader.calls); assertEquals(1, visibleFiles(root).size)
    }
    @Test fun differentDriveDuplicatesAndDuplicateAncestorsAreAmbiguous() {
        val root = temp.newFolder(); val downloader = Downloader()
        assertEquals("ambiguous", restore(root, downloader, candidates = listOf(remote(), remote("other"))).status)
        assertEquals("ambiguous", restore(root, downloader, ambiguous = true).status)
        assertEquals(0, downloader.calls); assertTrue(visibleFiles(root).isEmpty())
    }
    @Test fun googleDocsAndBlockedDownloadsAreReportedBeforeWriting() {
        val root = temp.newFolder(); val downloader = Downloader()
        assertEquals("unsupported", restore(root, downloader, file = remote().copy(mimeType="application/vnd.google-apps.document")).status)
        assertEquals("unsupported", restore(root, downloader, file = remote().copy(canDownload=false)).status)
        assertEquals("unsupported", restore(root, downloader, file = remote().copy(md5=null)).status)
        assertEquals(0, downloader.calls); assertTrue(root.listFiles()!!.isEmpty())
    }
    @Test fun interruptedStreamRetriesFromActualPartialLength() {
        val root = temp.newFolder(); val downloader = Downloader().apply { failOnce = true }
        assertEquals("restored", restore(root, downloader).status)
        assertEquals(listOf(0L,2L), downloader.offsets)
        assertEquals("hello", File(root, "Camera/photo.txt").readText())
    }
    @Test fun serverIgnoringRangeDoesNotAppendDuplicateBytes() {
        val root = temp.newFolder(); val downloader = Downloader().apply { failOnce = true; ignoreRange = true }
        assertEquals("restored", restore(root, downloader).status)
        assertEquals("hello", File(root, "Camera/photo.txt").readText())
        assertEquals(5, File(root, "Camera/photo.txt").length().toInt())
    }
    @Test fun cancellationRetainsTrackedPartialAndNextRunResumes() {
        val root = temp.newFolder(); val downloader = Downloader().apply { failOnce = true }
        var cancel = false
        downloader.onOpen = { if (downloader.calls == 2) cancel = true }
        try { restore(root, downloader, checkpoint = { if (cancel) throw CancellationException() }); fail() }
        catch (_: CancellationException) { }
        assertTrue(visibleFiles(root).isEmpty()); assertEquals(2, pending.values.size)
        val retry = Downloader()
        assertEquals("restored", restore(root, retry).status)
        assertEquals(listOf(2L), retry.offsets)
        assertTrue(pending.values.isEmpty()); assertEquals(1, visibleFiles(root).size)
    }
    @Test fun checksumMismatchNeverProducesFinalFileAndRemovesCorruptPartial() {
        val root = temp.newFolder()
        assertEquals("failed", restore(root, Downloader("other")).status)
        assertTrue(visibleFiles(root).isEmpty()); assertTrue(pending.values.isEmpty())
        assertFalse(root.walk().any { it.name.endsWith(".part") })
    }
    @Test fun concurrentMatchingFileIsKeptAndTemporaryCopyRemoved() {
        val root = temp.newFolder(); val downloader = Downloader()
        downloader.onOpen = { File(root,"Camera/photo.txt").writeText("hello") }
        assertEquals("already_present", restore(root, downloader).status)
        assertEquals(1, visibleFiles(root).size); assertTrue(pending.values.isEmpty())
    }
    @Test fun concurrentDifferentFileIsNeverOverwritten() {
        val root = temp.newFolder(); val downloader = Downloader()
        downloader.onOpen = { File(root,"Camera/photo.txt").writeText("user content") }
        assertEquals("conflict", restore(root, downloader).status)
        assertEquals("user content", File(root,"Camera/photo.txt").readText())
        assertEquals(1, visibleFiles(root).size)
    }
    @Test fun emptyFilesAreCreatedWithoutDownloadAndThenSkipped() {
        val root = temp.newFolder(); val downloader = Downloader("")
        assertEquals("restored", restore(root, downloader, file=remote("")).status)
        assertEquals("already_present", restore(root, downloader, file=remote("")).status)
        assertEquals(0, downloader.calls)
    }
    @Test fun existingUnrelatedFilesRemainAndSameNameElsewhereIsAllowed() {
        val root = temp.newFolder(); File(root,"photo.txt").writeText("hello")
        assertEquals("restored", restore(root, Downloader()).status)
        assertEquals(2, visibleFiles(root).size) // Matching is by intended relative path, not across unrelated folders.
    }
    @Test fun linkedDestinationCannotEscapeSelectedRoot() {
        val root = temp.newFolder(); val outside = temp.newFolder()
        Files.createSymbolicLink(File(root,"Camera").toPath(), outside.toPath())
        assertEquals("conflict", restore(root, Downloader()).status)
        assertTrue(outside.listFiles()!!.isEmpty())
    }
    @Test fun rejectsTraversalAndInvalidPathsBeforeAnyDownload() {
        val root = temp.newFolder(); val downloader = Downloader()
        for (path in listOf("../escape", "/absolute", "a/../b", "a//b", "a/./b", "a\\b", "")) {
            try { restore(root, downloader, path=path); fail(path) } catch (_: IllegalArgumentException) { }
        }
        assertEquals(0, downloader.calls); assertTrue(root.listFiles()!!.isEmpty())
    }
    @Test fun lowSpaceStopsBeforeOpeningNetworkStream() {
        val root = temp.newFolder(); val actual = FileRestoreStorage(root)
        val noSpace = object : RestoreStorage by actual { override fun availableBytes() = 0L }
        val downloader = Downloader()
        try { RestoreEngine(noSpace, downloader, pending).restore("identity", "file.txt", listOf(remote()), false, {}) { _, _ -> }; fail() }
        catch (_: RestoreNoSpace) { }
        assertEquals(0, downloader.calls); assertTrue(visibleFiles(root).isEmpty())
    }
    @Test fun changedRemoteFileDiscardsOldOwnedPartialBeforeStartingNewContent() {
        val root = temp.newFolder(); val first = Downloader().apply { failOnce = true }
        var cancel = false
        first.onOpen = { if (first.calls == 2) cancel = true }
        try { restore(root, first, checkpoint = { if (cancel) throw CancellationException() }) } catch (_: CancellationException) { }
        val next = Downloader("world")
        assertEquals("restored", restore(root, next, file=remote("world")).status)
        assertEquals(listOf(0L), next.offsets)
        assertEquals("world", File(root,"Camera/photo.txt").readText())
        assertTrue(pending.values.isEmpty()); assertFalse(root.walk().any { it.name.endsWith(".part") })
    }
    @Test fun partialLongerThanRemoteIsTruncatedBeforeRetry() {
        val root = temp.newFolder(); val storage = FileRestoreStorage(root)
        storage.ensureFolder("Camera")
        val part = storage.createTemporary("Camera")
        storage.output(part,false).use { it.write("too much content".toByteArray()) }
        pending.put(RestoreEngine.key("same-account-source-destination", "Camera/photo.txt", remote()), part.id)
        val download = Downloader()
        assertEquals("restored", restore(root, download).status)
        assertEquals(listOf(0L), download.offsets)
        assertEquals("hello", File(root,"Camera/photo.txt").readText())
    }
    @Test fun badPartialWithExpectedLengthCannotBeMistakenForCompletedFile() {
        val root = temp.newFolder(); val storage = FileRestoreStorage(root)
        storage.ensureFolder("Camera")
        val part = storage.createTemporary("Camera")
        storage.output(part,false).use { it.write("other".toByteArray()) }
        pending.put(RestoreEngine.key("same-account-source-destination", "Camera/photo.txt", remote()), part.id)
        assertEquals("failed", restore(root, Downloader()).status)
        assertFalse(File(root,"Camera/photo.txt").exists())
        assertTrue(pending.values.isEmpty())
    }

    @Test fun noSpaceDuringWritingStopsRunWithoutCreatingFinalFile() {
        val root = temp.newFolder(); val actual = FileRestoreStorage(root)
        val diskFull = object : RestoreStorage by actual {
            override fun availableBytes(): Long? = null
            override fun output(entry: RestoreStorage.Entry, append: Boolean): OutputStream = object : OutputStream() {
                override fun write(value: Int) { throw IOException("ENOSPC: no space left on device") }
            }
        }
        try { RestoreEngine(diskFull, Downloader(), pending).restore("identity", "file.txt", listOf(remote()), false, {}) { _, _ -> }; fail() }
        catch (_: RestoreNoSpace) { }
        assertTrue(visibleFiles(root).isEmpty())
    }
    @Test fun lostAccessDuringWritingStopsRunWithoutCreatingFinalFile() {
        val root = temp.newFolder(); val actual = FileRestoreStorage(root)
        val denied = object : RestoreStorage by actual {
            override fun output(entry: RestoreStorage.Entry, append: Boolean): OutputStream { throw IOException("EACCES: permission denied") }
        }
        try { RestoreEngine(denied, Downloader(), pending).restore("identity", "file.txt", listOf(remote()), false, {}) { _, _ -> }; fail() }
        catch (_: RestoreAccessLost) { }
        assertTrue(visibleFiles(root).isEmpty())
    }

}
