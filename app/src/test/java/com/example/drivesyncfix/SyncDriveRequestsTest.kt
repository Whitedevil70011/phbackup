package com.example.drivesyncfix

import com.google.api.client.json.gson.GsonFactory
import com.google.api.client.testing.http.MockHttpTransport
import com.google.api.client.testing.http.MockLowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpResponse
import com.google.api.services.drive.Drive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.CancellationException

class SyncDriveRequestsTest {
    @get:Rule val temp = TemporaryFolder()
    data class Reply(val status: Int, val body: String)
    class Fixture(vararg replies: Reply) {
        val replies = ArrayDeque(replies.toList())
        val requests = mutableListOf<Pair<String, MockLowLevelHttpRequest>>()
        var onRequest: ((Int) -> Unit)? = null
        val drive = Drive.Builder(object : MockHttpTransport() {
            override fun buildRequest(method: String, url: String): MockLowLevelHttpRequest {
                val reply=this@Fixture.replies.removeFirst()
                onRequest?.invoke(reply.status)
                return MockLowLevelHttpRequest(url).setResponse(MockLowLevelHttpResponse().setStatusCode(reply.status)
                    .setContentType("application/json; charset=UTF-8").setContent(reply.body)).also { requests.add(method to it) }
            }
        },GsonFactory.getDefaultInstance(),null).setApplicationName("test").build()
    }
    private val ids = Reply(200,"""{"ids":["reserved"]}""")
    private val denied = Reply(403,"""{"error":{"code":403,"message":"Denied","errors":[{"reason":"insufficientFilePermissions"}]}}""")
    private val server = Reply(503,"""{"error":{"code":503,"message":"Unavailable"}}""")
    private fun file()=temp.newFile("hello.txt").apply { writeText("hello") }

    @Test fun existingFileUsesUpdateAndDoesNotCreateAnotherCopy() {
        val fixture=Fixture(Reply(200,"""{"id":"existing"}"""))
        assertEquals("existing",DriveUploadManager(fixture.drive).uploadFile(file(),"folder","existing") { _,_-> })
        assertEquals(listOf("PATCH"),fixture.requests.map { it.first })
        assertTrue(fixture.requests.single().second.url.contains("/files/existing"))
    }
    @Test fun transientCreateRetryUsesSameReservedDriveId() {
        val fixture=Fixture(ids,server,Reply(200,"""{"id":"reserved"}"""))
        assertEquals("reserved",DriveUploadManager(fixture.drive).uploadFile(file(),"folder") { _,_-> })
        val posts=fixture.requests.filter { it.first=="POST" }
        assertEquals(2,posts.size)
        assertTrue(posts.all { it.second.contentAsString.contains("reserved") })
        assertEquals(1,fixture.requests.count { it.second.url.contains("generateIds") })
    }
    @Test fun committedCreateWithLostAcknowledgementIsConfirmedWithoutDuplicating() {
        val fixture=Fixture(ids,Reply(409,"""{"error":{"code":409,"message":"Already exists"}}"""),
            Reply(200,"""{"id":"reserved","name":"hello.txt","parents":["folder"],"size":"5","md5Checksum":"5d41402abc4b2a76b9719d911017c592"}"""))
        assertEquals("reserved",DriveUploadManager(fixture.drive).uploadFile(file(),"folder") { _,_-> })
        assertEquals(1,fixture.requests.count { it.first=="POST" })
    }
    @Test fun permissionDeniedDoesNotLoopThroughUploadRetries() {
        val fixture=Fixture(ids,denied)
        try { DriveUploadManager(fixture.drive).uploadFile(file(),"folder") { _,_-> }; fail() } catch (_: IOException) { }
        assertEquals(1,fixture.requests.count { it.first=="POST" })
    }
    @Test fun cancelledUploadCannotRetryOrCreateAnyFile() {
        val token=SyncCancellation(); token.cancel(); val fixture=Fixture()
        try { DriveUploadManager(fixture.drive,token).uploadFile(file(),"folder") { _,_-> }; fail() } catch (_: CancellationException) { }
        assertTrue(fixture.requests.isEmpty())
    }
    @Test fun cancellationDuringServerFailurePreventsAnotherRequest() {
        val token=SyncCancellation(); val fixture=Fixture(ids,server)
        fixture.onRequest={ if(it==503) token.cancel() }
        try { DriveUploadManager(fixture.drive,token).uploadFile(file(),"folder") { _,_-> }; fail() } catch (_: CancellationException) { }
        assertEquals(2,fixture.requests.size)
    }
    @Test fun failedSecondListingPageIsNotCachedAsAnEmptyOrPartialFolder() {
        val first=Reply(200,"""{"nextPageToken":"next","files":[{"id":"a","name":"a.txt","size":"5"}]}""")
        val last=Reply(200,"""{"files":[{"id":"b","name":"b.txt","size":"6"}]}""")
        val fixture=Fixture(first,denied,first,last)
        val resolver=DriveFolderResolver("root",fixture.drive)
        try { resolver.getFolderContents("root"); fail() } catch (_: IOException) { }
        assertEquals(mapOf("a.txt|5" to "a", "b.txt|6" to "b"),resolver.getFolderContents("root"))
        assertEquals(4,fixture.requests.size)
        assertTrue(fixture.requests.all { it.first=="GET" })
    }
    @Test fun incompleteSearchMustFailBeforeUploadsArePlanned() {
        val fixture=Fixture(Reply(200,"""{"incompleteSearch":true,"files":[]}"""))
        try { DriveFolderResolver("root",fixture.drive).getFolderContents("root"); fail() } catch (_: IOException) { }
    }
    @Test fun changedSizeReusesUniqueNameAndReplacesOldCacheKey() {
        val fixture=Fixture(Reply(200,"""{"files":[{"id":"existing","name":"a.txt","size":"5"}]}"""))
        val resolver=DriveFolderResolver("root",fixture.drive)
        assertEquals("existing",resolver.updateTarget("root","a.txt",null))
        resolver.addToCache("root","a.txt",10,"existing")
        assertNull(resolver.getFolderContents("root")["a.txt|5"])
        assertEquals("existing",resolver.getFolderContents("root")["a.txt|10"])
        assertEquals(1,fixture.requests.size)
    }
    @Test fun duplicateNamesUseKnownRecordedIdOrFailInsteadOfGuessing() {
        val fixture=Fixture(Reply(200,"""{"files":[{"id":"a","name":"same.txt","size":"5"},{"id":"b","name":"same.txt","size":"6"}]}"""))
        val resolver=DriveFolderResolver("root",fixture.drive)
        assertEquals("a",resolver.updateTarget("root","same.txt","a"))
        try { resolver.updateTarget("root","same.txt",null); fail() } catch (_: IOException) { }
    }
    @Test fun duplicateFoldersDoNotCreateOrSelectAnArbitraryFolder() {
        val fixture=Fixture(Reply(200,"""{"files":[{"id":"a"},{"id":"b"}]}"""))
        try { DriveFolderResolver("root",fixture.drive).resolvePath("Camera"); fail() } catch (_: IOException) { }
        assertEquals(listOf("GET"),fixture.requests.map { it.first })
    }
    @Test fun cancelledListingDoesNotContinueToNextPage() {
        val token=SyncCancellation(); val fixture=Fixture(Reply(200,"""{"nextPageToken":"next","files":[]}"""))
        fixture.onRequest={ token.cancel() }
        try { DriveFolderResolver("root",fixture.drive,token).getFolderContents("root"); fail() } catch (_: CancellationException) { }
        assertEquals(1,fixture.requests.size)
    }
}
