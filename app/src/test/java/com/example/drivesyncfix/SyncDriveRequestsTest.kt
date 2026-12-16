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

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk=[28], application=android.app.Application::class)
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

    @org.junit.Before fun clearChoices() { context.getSharedPreferences("drive_folder_choices",0).edit().clear().commit() }
    private val context get() = org.robolectric.RuntimeEnvironment.getApplication()
    private fun file()=temp.newFile("hello.txt").apply { writeText("hello") }
    @Test fun v14UploadsUseCreateWithoutReservedIds() {
        val fixture=Fixture(Reply(200,"""{"id":"uploaded"}"""))
        val uploader=DriveUploadManager(context, driveOverride=fixture.drive) { "unused" }
        assertEquals("uploaded",uploader.uploadFile(file(),"folder"))
        assertEquals(listOf("POST"),fixture.requests.map { it.first })
        assertFalse(fixture.requests.single().second.url.contains("generateIds"))
    }
    @Test fun duplicateFoldersAutomaticallyPreferHistoryAndMatchFilesInBoth() {
        val reply=Reply(200,"""{"files":[{"id":"first"},{"id":"second"}]}""")
        val fixture=Fixture(reply,Reply(200,"""{"files":[{"id":"file-a","name":"a.jpg","size":"10"}]}"""),Reply(200,"""{"files":[{"id":"file-b","name":"b.jpg","size":"20"}]}"""))
        val resolver=DriveFolderResolver(context,"root",driveOverride=fixture.drive,history=mapOf("name" to mapOf("second" to 10)))
        val folder=resolver.resolvePath("name")
        assertEquals("second",folder)
        assertEquals("file-a",resolver.findExistingFile(folder,"a.jpg",10))
        assertEquals("file-b",resolver.findExistingFile(folder,"b.jpg",20))
        assertEquals(3,fixture.requests.size)
        assertTrue(fixture.requests.all { it.first == "GET" })
    }
    @Test fun automaticSelectionIsStableAndScopedAndRecoversFromRemovedFolder() {
        val a=DriveFolderChoices(context,"account-a")
        assertEquals("b",a.select("parent","name",listOf("a","b"),mapOf("b" to 9)))
        assertEquals("b",a.select("parent","name",listOf("b","a"),mapOf("a" to 20)))
        assertEquals("a",a.select("other-parent","name",listOf("b","a"),emptyMap()))
        assertEquals("a",DriveFolderChoices(context,"account-b").select("parent","name",listOf("b","a"),emptyMap()))
        assertEquals("a",a.select("parent","name",listOf("a"),emptyMap()))
        assertNull(a.select("parent","empty",emptyList(),emptyMap()))
    }
    @Test fun nestedDuplicatesSearchEveryMatchingParent() {
        val fixture=Fixture(Reply(200,"""{"files":[{"id":"p1"},{"id":"p2"}]}"""),Reply(200,"""{"files":[{"id":"child1"}]}"""),Reply(200,"""{"files":[{"id":"child2"}]}"""))
        val resolver=DriveFolderResolver(context,"root",driveOverride=fixture.drive)
        assertEquals("child1",resolver.resolvePath("name/nested"))
        assertEquals(3,fixture.requests.size)
        assertTrue(fixture.requests.all { it.first=="GET" })
    }
    @Test fun paginatedDuplicatesAreResolvedAutomatically() {
        val fixture=Fixture(Reply(200,"""{"nextPageToken":"next","files":[{"id":"z"}]}"""),Reply(200,"""{"files":[{"id":"a"}]}"""))
        assertEquals("a",DriveFolderResolver(context,"root",driveOverride=fixture.drive).resolvePath("name"))
    }
    @Test fun incompleteDuplicateListingDoesNotReturnPartialMatches() {
        val fixture=Fixture(Reply(200,"""{"files":[{"id":"a"},{"id":"b"}]}"""),Reply(200,"""{"files":[{"id":"file","name":"a.jpg","size":"10"}]}"""),Reply(503,"""{"error":{"code":503,"message":"offline"}}"""))
        val resolver=DriveFolderResolver(context,"root",driveOverride=fixture.drive)
        val folder=resolver.resolvePath("name")
        try { resolver.getFolderContents(folder); fail() } catch (_: IOException) { }
        assertEquals(3,fixture.requests.size)
    }
    @Test fun v14NameAndSizeLookupIsCached() {
        val fixture=Fixture(Reply(200,"""{"files":[{"id":"existing","name":"hello.txt","size":"5"}]}"""))
        val resolver=DriveFolderResolver(context,"root",driveOverride=fixture.drive)
        assertEquals("existing",resolver.findExistingFile("root","hello.txt",5))
        assertNull(resolver.findExistingFile("root","hello.txt",6))
        assertEquals(1,fixture.requests.size)
    }
    @Test fun cancellationStillPreventsAnUploadRequest() {
        val fixture=Fixture()
        val stop=SyncCancellation().apply { cancel() }
        try { DriveUploadManager(context,stop,fixture.drive) { "unused" }.uploadFile(file(),"folder"); fail() }
        catch (_: CancellationException) { }
        assertTrue(fixture.requests.isEmpty())
    }
}
