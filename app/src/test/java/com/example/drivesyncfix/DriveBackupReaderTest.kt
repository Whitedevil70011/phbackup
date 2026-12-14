package com.example.drivesyncfix

import com.google.api.client.json.gson.GsonFactory
import com.google.api.client.testing.http.MockHttpTransport
import com.google.api.client.testing.http.MockLowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpResponse
import com.google.api.services.drive.Drive
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.ArrayDeque

class DriveBackupReaderTest {
    private val root = """{"mimeType":"application/vnd.google-apps.folder","trashed":false}"""
    private fun reader(vararg responses: Pair<Int, String>): Pair<DriveBackupReader, MutableList<String>> {
        val queue = ArrayDeque(responses.toList())
        val urls = mutableListOf<String>()
        val transport = object : MockHttpTransport() {
            override fun buildRequest(method: String, url: String): MockLowLevelHttpRequest {
                assertEquals("GET", method)
                urls.add(url)
                val (status, body) = queue.removeFirst()
                return MockLowLevelHttpRequest(url).setResponse(MockLowLevelHttpResponse()
                    .setStatusCode(status).setContentType("application/json; charset=UTF-8").setContent(body))
            }
        }
        val service = Drive.Builder(transport, GsonFactory.getDefaultInstance(), null).setApplicationName("test").build()
        return DriveBackupReader(service) to urls
    }

    @Test fun listsEveryPageAndNestedFolderUsingOnlyGetRequests() = runBlocking {
        val (reader, urls) = reader(200 to root,
            200 to """{"nextPageToken":"second-page","files":[{"id":"folder","name":"Camera","mimeType":"application/vnd.google-apps.folder"}]}""",
            200 to """{"files":[{"id":"root-file","name":"notes.txt","size":"5","md5Checksum":"abc"}]}""",
            200 to """{"files":[{"id":"photo","name":"photo.jpg","size":"100","md5Checksum":"def"}]}""")
        val result = reader.snapshot("root", {}, {})
        assertEquals(setOf("notes.txt", "Camera/photo.jpg"), result.files.keys)
        assertEquals(100L, result.folders["Camera"]?.bytes)
        assertEquals("photo", result.files["Camera/photo.jpg"]?.single()?.id)
        assertEquals(1, result.folders[""]?.files)
        assertTrue(urls.any { it.contains("pageToken=second-page") })
        assertEquals(4, urls.size)
    }

    @Test fun preservesDuplicateFileCandidatesAndFlagsDuplicateFolderPaths() = runBlocking {
        val (reader, _) = reader(200 to root,
            200 to """{"files":[{"id":"a","name":"Camera","mimeType":"application/vnd.google-apps.folder"},{"id":"b","name":"Camera","mimeType":"application/vnd.google-apps.folder"}]}""",
            200 to """{"files":[{"id":"p1","name":"photo.jpg","size":"5","md5Checksum":"abc"}]}""",
            200 to """{"files":[{"id":"p2","name":"photo.jpg","size":"5","md5Checksum":"abc"}]}""")
        val snapshot = reader.snapshot("root", {}, {})
        assertEquals(2, snapshot.files["Camera/photo.jpg"]?.size)
        assertEquals(setOf("Camera"), snapshot.ambiguousFolders)
    }

    @Test(expected = IOException::class)
    fun incompleteSearchMustNotBecomeAMissingFileReport() = runBlocking {
        val (reader, _) = reader(200 to root, 200 to """{"incompleteSearch":true,"files":[]}""")
        reader.snapshot("root", {}, {})
        Unit
    }

    @Test(expected = IOException::class)
    fun failedPageAbortsInsteadOfTrustingPartialListing() = runBlocking {
        val (reader, _) = reader(200 to root,
            200 to """{"nextPageToken":"second-page","files":[]}""",
            403 to """{"error":{"code":403,"message":"Denied"}}""")
        reader.snapshot("root", {}, {})
        Unit
    }

    @Test(expected = IOException::class)
    fun trashedRootCannotPassAsEmptyBackup() = runBlocking {
        val (reader, _) = reader(200 to """{"mimeType":"application/vnd.google-apps.folder","trashed":true}""")
        reader.snapshot("root", {}, {})
        Unit
    }
    @Test fun preservesDownloadRestrictionsForRestorePlanning() = runBlocking {
        val (reader, _) = reader(200 to root, 200 to """{"files":[{"id":"locked","name":"locked.pdf","mimeType":"application/pdf","size":"5","md5Checksum":"abc","capabilities":{"canDownload":false}}]}""")
        val file = reader.snapshot("root", {}, {}).files["locked.pdf"]!!.single()
        assertEquals("locked", file.id)
        assertEquals("application/pdf", file.mimeType)
        assertFalse(file.canDownload)
    }

}
