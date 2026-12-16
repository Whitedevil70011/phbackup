package com.example.drivesyncfix

import com.google.api.client.json.gson.GsonFactory
import com.google.api.client.testing.http.MockHttpTransport
import com.google.api.client.testing.http.MockLowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpResponse
import com.google.api.services.drive.Drive
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class DriveRestoreDownloadTest {
    private val file = BackupVerifier.RemoteFile(5, "checksum", "file-id", "text/plain")
    private fun reader(status: Int, range: String?, body: String): Pair<DriveRestoreDownload, MutableList<MockLowLevelHttpRequest>> {
        val requests = mutableListOf<MockLowLevelHttpRequest>()
        val transport = object : MockHttpTransport() {
            override fun buildRequest(method: String, url: String): MockLowLevelHttpRequest {
                assertEquals("GET", method)
                val response = MockLowLevelHttpResponse().setStatusCode(status).setContentType("application/octet-stream").setContent(body)
                if (range != null) response.addHeader("Content-Range", range)
                return MockLowLevelHttpRequest(url).setResponse(response).also { requests.add(it) }
            }
        }
        return DriveRestoreDownload(Drive.Builder(transport,GsonFactory.getDefaultInstance(),null).setApplicationName("test").build()) to requests
    }
    @Test fun requestsCorrectResumeRangeAndStreamsOnlyRemainingBytes() {
        val (download, requests) = reader(206,"bytes 2-4/5","llo")
        download.open(file,2).use { assertEquals(2L,it.start); assertEquals(5L,it.total); assertEquals("llo",it.input.reader().readText()) }
        assertEquals("bytes=2-", requests.single().getFirstHeaderValue("Range"))
        assertTrue(requests.single().url.contains("alt=media"))
    }
    @Test fun fullResponseAfterResumeIsSignalledAsRestart() {
        val (download,_) = reader(200,null,"hello")
        download.open(file,2).use { assertEquals(0L,it.start) }
    }
    @Test(expected=IOException::class) fun wrongRangeIsRejected() {
        reader(206,"bytes 0-4/5","hello").first.open(file,2)
    }
    @Test(expected=IOException::class) fun missingRangeIsRejected() {
        reader(206,null,"llo").first.open(file,2)
    }
}
