package com.example.drivesyncfix

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.StringWriter
import java.nio.file.Files
import java.util.concurrent.CancellationException

class BackupVerifierTest {
    @get:Rule val temp = TemporaryFolder()
    private fun file(content: String = "hello") = temp.newFile().apply { writeText(content) }
    private fun remote(file: File, md5: String? = BackupVerifier.checksum(file)) =
        BackupVerifier.RemoteFile(file.length(), md5)

    @Test fun verifiesContentWithoutChangingSource() {
        val source = file()
        val modified = source.lastModified()
        assertEquals("5d41402abc4b2a76b9719d911017c592", BackupVerifier.checksum(source))
        assertEquals("verified", BackupVerifier.verify(source, listOf(remote(source))).status)
        assertEquals("hello", source.readText())
        assertEquals(modified, source.lastModified())
    }

    @Test fun detectsSameSizeDifferentContent() {
        val source = file()
        val result = BackupVerifier.verify(source, listOf(remote(source, "00000000000000000000000000000000")))
        assertEquals("different", result.status)
        assertTrue(result.detail.contains("checksum"))
    }

    @Test fun detectsSizeMismatch() {
        assertEquals("different", BackupVerifier.verify(file(), listOf(BackupVerifier.RemoteFile(8, "abc"))).status)
    }

    @Test fun reportsMissingFile() {
        assertEquals("missing", BackupVerifier.verify(file(), emptyList()).status)
    }

    @Test fun doesNotGuessBetweenDuplicateFiles() {
        val source = file()
        assertEquals("ambiguous", BackupVerifier.verify(source, listOf(remote(source), remote(source))).status)
    }

    @Test fun duplicateParentCannotPassEvenWithOneMatchingFile() {
        val source = file()
        assertEquals("ambiguous", BackupVerifier.verify(source, listOf(remote(source)), true).status)
    }

    @Test fun absentChecksumOrSizeIsNotVerified() {
        val source = file()
        assertEquals("unverifiable", BackupVerifier.verify(source, listOf(remote(source, null))).status)
        assertEquals("unverifiable", BackupVerifier.verify(source, listOf(BackupVerifier.RemoteFile(null, "abc"))).status)
    }

    @Test fun sourceDeletedAfterScanIsUnreadable() {
        val source = file()
        source.delete()
        assertEquals("unreadable", BackupVerifier.verify(source, emptyList()).status)
    }

    @Test fun detectsChangesDuringHashing() {
        val source = file()
        val expected = remote(source)
        var calls = 0
        val verdict = BackupVerifier.verify(source, listOf(expected)) {
            if (++calls == 3) source.appendText("changed")
        }
        assertEquals("changed", verdict.status)
    }

    @Test(expected = CancellationException::class)
    fun cancellationIsNotReportedAsSuccessOrUnreadable() {
        val source = file()
        BackupVerifier.verify(source, listOf(remote(source))) { throw CancellationException() }
    }

    @Test fun inventoryMatchesUploadRulesAndReportsExcludedSubtrees() {
        val root = temp.newFolder()
        File(root, "DCIM/Camera").mkdirs()
        File(root, "DCIM/Camera/photo.jpg").writeText("photo")
        File(root, "notes.txt").writeText("notes")
        File(root, "empty.txt").createNewFile()
        File(root, "archive.bak").writeText("backup")
        File(root, ".hidden").writeText("secret")
        File(root, "Android/data/app").mkdirs()
        File(root, "Android/data/app/private.txt").writeText("private")
        File(root, "cache").mkdirs()
        File(root, "cache/cached.txt").writeText("cache")
        val inventory = BackupVerifier.inventory(root)
        assertEquals(setOf("DCIM/Camera/photo.jpg", "notes.txt"), inventory.files.map { it.path }.toSet())
        assertEquals(FileScanner().scan(root).map { it.relativePath }.toSet(), inventory.files.map { it.path }.toSet())
        assertEquals(3, inventory.issues.count { it.status == "excluded_file" })
        assertEquals(2, inventory.issues.count { it.status == "excluded_directory" })
    }

    @Test fun missingRootIsExplicitlyUnreadable() {
        val inventory = BackupVerifier.inventory(File(temp.root, "missing"))
        assertTrue(inventory.files.isEmpty())
        assertEquals("unreadable", inventory.issues.single().status)
    }

    @Test fun symlinkedRootWorksButNestedLinksAreNotFollowed() {
        val root = temp.newFolder()
        File(root, "normal.txt").writeText("hello")
        val outside = temp.newFolder()
        File(outside, "external.txt").writeText("external")
        Files.createSymbolicLink(File(root, "external").toPath(), outside.toPath())
        val alias = File(temp.root, "root-alias")
        Files.createSymbolicLink(alias.toPath(), root.toPath())
        val inventory = BackupVerifier.inventory(alias)
        assertEquals(listOf("normal.txt"), inventory.files.map { it.path })
        assertEquals("unverifiable", inventory.issues.single().status)
    }

    @Test fun csvEscapesQuotesNewlinesAndSpreadsheetFormulas() {
        val writer = StringWriter()
        BackupVerifier.csv(writer, "=formula", "a,\"b\"\nc", 42)
        assertEquals("\"'=formula\",\"a,\"\"b\"\"\nc\",\"42\"\n", writer.toString())
    }
    @Test fun disappearanceDuringScanIsUnreadableRatherThanAnEmptyExcludedFile() {
        val root = temp.newFolder()
        val photo = File(root, "photo.jpg").apply { writeText("image bytes") }
        var checks=0
        val inventory=BackupVerifier.inventory(root) { if (++checks==2) photo.delete() }
        assertTrue(inventory.files.isEmpty())
        assertEquals("unreadable",inventory.issues.single().status)
        assertTrue(inventory.issues.single().detail.contains("disappeared"))
    }
    @Test fun excludedReportDistinguishesEmptyImagesFromExtensionFiltersAndRecordsSize() {
        val root=temp.newFolder()
        File(root,"photo.jpg").createNewFile()
        File(root,"notes.bak").writeText("backup")
        val issues=BackupVerifier.inventory(root).issues.associateBy { it.path }
        assertEquals(0L,issues.getValue("photo.jpg").bytes)
        assertTrue(issues.getValue("photo.jpg").detail.contains("0 bytes"))
        assertEquals(6L,issues.getValue("notes.bak").bytes)
        assertTrue(issues.getValue("notes.bak").detail.contains(".bak"))
    }

}
