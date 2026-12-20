package com.example.drivesyncfix

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.google.api.client.json.gson.GsonFactory
import com.google.api.client.testing.http.MockHttpTransport
import com.google.api.client.testing.http.MockLowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpResponse
import com.google.api.services.drive.Drive
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class Phase6RepairTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: SyncDatabase
    private lateinit var manager: AutomaticBackupManager
    private lateinit var fakeStorageRoot: File
    private lateinit var cameraDir: File
    private lateinit var camera1Dir: File
    private lateinit var cameraFolder: SourceFolder
    private lateinit var camera1Folder: SourceFolder

    private val deviceUuid = "11111111-2222-3333-4444-555555555555"
    private val targetFolderId = "drive-device-folder-123"

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, SyncDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        manager = AutomaticBackupManager(context)
        fakeStorageRoot = temp.newFolder("storage")
        cameraDir = File(fakeStorageRoot, "DCIM/Camera").apply { mkdirs() }
        camera1Dir = File(fakeStorageRoot, "DCIM/Camera1").apply { mkdirs() }
        cameraFolder = SourceFolder(
            id = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera",
            name = "Camera",
            path = cameraDir.canonicalPath,
            uri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera"
        )
        camera1Folder = SourceFolder(
            id = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera1",
            name = "Camera1",
            path = camera1Dir.canonicalPath,
            uri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera1"
        )
        context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("photobackup_source_folders", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private data class Reply(val status: Int, val body: String)

    private class DriveFixture(vararg replies: Reply) {
        val queue = ArrayDeque(replies.toList())
        val requests = mutableListOf<Pair<String, String>>()
        val requestBodies = mutableListOf<String>()
        val drive: Drive = Drive.Builder(object : MockHttpTransport() {
            override fun buildRequest(method: String, url: String): MockLowLevelHttpRequest {
                val reply = queue.removeFirst()
                return object : MockLowLevelHttpRequest(url) {
                    override fun execute(): com.google.api.client.http.LowLevelHttpResponse {
                        val out = java.io.ByteArrayOutputStream()
                        streamingContent?.writeTo(out)
                        val rawBytes = out.toByteArray()
                        val text = if (contentEncoding?.contains("gzip", ignoreCase = true) == true && rawBytes.isNotEmpty()) {
                            java.util.zip.GZIPInputStream(rawBytes.inputStream()).bufferedReader(Charsets.UTF_8).use { it.readText() }
                        } else {
                            rawBytes.toString(Charsets.UTF_8)
                        }
                        synchronized(requests) {
                            requests.add(method to url)
                            requestBodies.add(text)
                        }
                        return MockLowLevelHttpResponse()
                            .setStatusCode(reply.status)
                            .setContentType("application/json; charset=UTF-8")
                            .setContent(reply.body)
                    }
                }
            }
        }, GsonFactory.getDefaultInstance(), null).setApplicationName("test").build()
    }

    private fun writePhoto(dir: File, name: String, content: String = "jpeg-data-12345"): File =
        File(dir, name).apply { writeText(content) }

    // 1. Same photo detected through three sources creates one active queue item
    @Test
    fun samePhotoFromThreeSourcesCreatesOneActiveQueueItem() {
        val photo = writePhoto(camera1Dir, "IMG_001.jpg")
        val exactMs = 1_700_000_000_789L
        val mediaStoreTruncatedMs = 1_700_000_000_000L
        val safUri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera1/document/primary%3ADCIM%2FCamera1%2FIMG_001.jpg"
        val selected = listOf(camera1Folder)

        val first = manager.enqueueDiscoveredFile(
            db = db,
            sourceFolderName = "Camera1",
            sourceUri = null,
            sourcePath = photo.canonicalPath,
            fileName = photo.name,
            mimeType = "image/jpeg",
            size = photo.length(),
            lastModifiedMs = exactMs,
            targetFolderId = targetFolderId,
            deviceUuidOverride = deviceUuid,
            selectedFoldersOverride = selected,
            externalStorageRoot = fakeStorageRoot
        )
        val second = manager.enqueueDiscoveredFile(
            db = db,
            sourceFolderName = "Camera1",
            sourceUri = null,
            sourcePath = photo.canonicalPath,
            fileName = photo.name,
            mimeType = "image/jpeg",
            size = photo.length(),
            lastModifiedMs = mediaStoreTruncatedMs,
            targetFolderId = targetFolderId,
            deviceUuidOverride = deviceUuid,
            selectedFoldersOverride = selected,
            externalStorageRoot = fakeStorageRoot
        )
        val third = manager.enqueueDiscoveredFile(
            db = db,
            sourceFolderName = "Camera1",
            sourceUri = safUri,
            sourcePath = null,
            fileName = photo.name,
            mimeType = "image/jpeg",
            size = photo.length(),
            lastModifiedMs = exactMs,
            targetFolderId = targetFolderId,
            deviceUuidOverride = deviceUuid,
            selectedFoldersOverride = selected,
            externalStorageRoot = fakeStorageRoot
        )

        assertTrue(first)
        assertFalse(second)
        assertFalse(third)
        val all = db.automaticUploadQueueDao().getAll()
        assertEquals(1, all.size)
        assertEquals(QueueStatus.PENDING, all.single().status)
    }

    // 2. Repeated observer events do not create duplicate queue rows
    @Test
    fun repeatedObserverEventsDoNotCreateDuplicates() {
        val photo = writePhoto(camera1Dir, "IMG_002.jpg")
        val selected = listOf(camera1Folder)
        var insertedCount = 0
        repeat(10) {
            if (manager.enqueueDiscoveredFile(
                    db = db,
                    sourceFolderName = "Camera1",
                    sourceUri = null,
                    sourcePath = photo.canonicalPath,
                    fileName = photo.name,
                    mimeType = "image/jpeg",
                    size = photo.length(),
                    lastModifiedMs = photo.lastModified(),
                    targetFolderId = targetFolderId,
                    deviceUuidOverride = deviceUuid,
                    selectedFoldersOverride = selected,
                    externalStorageRoot = fakeStorageRoot
                )
            ) insertedCount++
        }
        assertEquals(1, insertedCount)
        assertEquals(1, db.automaticUploadQueueDao().pendingCount())
    }

    // 3. Physical path and SAF representations resolve correctly (never guessing arbitrary providers)
    @Test
    fun physicalPathAndSafRepresentationsResolveProperly() {
        val photo = writePhoto(camera1Dir, "IMG_003.jpg")
        val primarySaf = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera1/document/primary%3ADCIM%2FCamera1%2FIMG_003.jpg"
        val customSaf = "content://com.example.cloudprovider.documents/document/doc-98765"

        val fromPath = SourceIdentity.canonicalSource(null, photo.path, fakeStorageRoot)
        val fromPrimarySaf = SourceIdentity.canonicalSource(primarySaf, null, fakeStorageRoot)
        val fromCustomSaf = SourceIdentity.canonicalSource(customSaf, null, fakeStorageRoot)

        assertEquals(fromPath, fromPrimarySaf)
        assertTrue(fromCustomSaf.startsWith("saf:com.example.cloudprovider.documents/"))
        assertFalse(fromCustomSaf.startsWith("path:"))
    }

    // 4. Two concurrent workers cannot claim the same file
    @Test
    fun twoConcurrentWorkersCannotClaimSameFile() {
        val photo = writePhoto(camera1Dir, "IMG_004.jpg")
        val selected = listOf(camera1Folder)
        assertTrue(
            manager.enqueueDiscoveredFile(
                db = db,
                sourceFolderName = "Camera1",
                sourceUri = null,
                sourcePath = photo.canonicalPath,
                fileName = photo.name,
                mimeType = "image/jpeg",
                size = photo.length(),
                lastModifiedMs = photo.lastModified(),
                targetFolderId = targetFolderId,
                deviceUuidOverride = deviceUuid,
                selectedFoldersOverride = selected,
                externalStorageRoot = fakeStorageRoot
            )
        )

        val startLatch = CountDownLatch(1)
        val winners = AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val f1 = executor.submit {
                startLatch.await()
                val claimed = AutomaticUploadWorker.claimNextEligibleEntry(
                    db = db,
                    selectedFolders = selected,
                    claimToken = "worker-1",
                    now = System.currentTimeMillis(),
                    externalStorageRoot = fakeStorageRoot
                )
                if (claimed != null) winners.incrementAndGet()
            }
            val f2 = executor.submit {
                startLatch.await()
                val claimed = AutomaticUploadWorker.claimNextEligibleEntry(
                    db = db,
                    selectedFolders = selected,
                    claimToken = "worker-2",
                    now = System.currentTimeMillis(),
                    externalStorageRoot = fakeStorageRoot
                )
                if (claimed != null) winners.incrementAndGet()
            }
            startLatch.countDown()
            f1.get(5, TimeUnit.SECONDS)
            f2.get(5, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }

        assertEquals(1, winners.get())
    }

    // 5. Manual upload followed by automatic detection creates no second Drive copy
    @Test
    fun manualUploadPreventsSubsequentAutomaticQueueDuplicate() = runBlocking {
        val photo = writePhoto(camera1Dir, "MANUAL.jpg", "manual-content")
        val digests = SourceIdentity.computeDigests { photo.inputStream() }
        val canonical = SourceIdentity.canonicalSourceFromPath(photo.canonicalPath)
        val modMs = photo.lastModified()
        val idHash = SourceIdentity.backupIdentityHash(deviceUuid, canonical)
        val revHash = SourceIdentity.contentRevisionHash(deviceUuid, canonical, digests.bytesRead, digests.sha256, modMs)

        // Manual upload completes and records into DB
        val now = System.currentTimeMillis()
        val key = SourceIdentity.queueIdentityKey(canonical, digests.bytesRead, null, modMs)
        db.automaticUploadQueueDao().insert(
            AutomaticUploadQueueEntry(
                identityKey = key,
                sourceFolder = "Camera1",
                sourceUri = null,
                sourcePath = photo.canonicalPath,
                fileName = photo.name,
                mimeType = "image/jpeg",
                size = digests.bytesRead,
                lastModified = modMs,
                targetFolderId = targetFolderId,
                status = QueueStatus.COMPLETED,
                createdAt = now,
                completedAt = now,
                logicalSourceKey = canonical,
                contentHash = digests.sha256,
                driveFileId = "drive-manual-id-1",
                backupIdentityHash = idHash,
                revisionKey = revHash
            )
        )

        // Subsequent automatic detection sees the same file
        val inserted = manager.enqueueDiscoveredFile(
            db = db,
            sourceFolderName = "Camera1",
            sourceUri = null,
            sourcePath = photo.canonicalPath,
            fileName = photo.name,
            mimeType = "image/jpeg",
            size = photo.length(),
            lastModifiedMs = modMs,
            targetFolderId = targetFolderId,
            deviceUuidOverride = deviceUuid,
            selectedFoldersOverride = listOf(camera1Folder),
            externalStorageRoot = fakeStorageRoot
        )
        assertFalse(inserted)
        assertEquals(0, db.automaticUploadQueueDao().pendingCount())
        assertEquals(1, db.automaticUploadQueueDao().completedCount())
    }

    // 6. Drive upload succeeds but Room update fails; retry recovers existing Drive ID via appProperties
    @Test
    fun uncertainUploadRetryRecoversExistingDriveIdWithoutSecondCreate() {
        val photo = writePhoto(camera1Dir, "RECOVER.jpg", "recover-me-bytes")
        val digests = SourceIdentity.computeDigests { photo.inputStream() }
        val canonical = SourceIdentity.canonicalSourceFromPath(photo.canonicalPath)
        val idempotency = UploadIdempotency(
            deviceUuid = deviceUuid,
            logicalSourceKey = canonical,
            backupIdentityHash = SourceIdentity.backupIdentityHash(deviceUuid, canonical),
            contentRevisionHash = SourceIdentity.contentRevisionHash(
                deviceUuid, canonical, digests.bytesRead, digests.sha256, photo.lastModified()
            ),
            contentSha256 = digests.sha256,
            contentMd5 = digests.md5
        )

        // Simulate: initial appProperties lookup -> none; legacy md5 lookup -> none;
        // attempt 1 create -> network error (Drive actually accepted it behind the scenes);
        // retry pre-check appProperties lookup -> finds the created file!
        val fixture = DriveFixture(
            Reply(200, """{"files":[]}"""),
            Reply(200, """{"files":[]}"""),
            Reply(500, """{"error":{"code":500,"message":"dropped after accept"}}"""),
            Reply(
                200,
                """{"files":[{"id":"drive-recovered-99","name":"RECOVER.jpg","parents":["$targetFolderId"],"trashed":false,"appProperties":{"pb_app":"photobackup","pb_dev":"$deviceUuid","pb_id":"${idempotency.backupIdentityHash}","pb_rev":"${idempotency.contentRevisionHash}"}}]}"""
            )
        )
        val uploader = DriveUploadManager(context, driveOverride = fixture.drive) { "token" }
        val recoveredId = uploader.uploadFile(photo, targetFolderId, idempotency)

        assertEquals("drive-recovered-99", recoveredId)
        val postCount = fixture.requests.count { it.first == "POST" }
        assertEquals("Must NOT issue a second POST create after recovering via appProperties", 1, postCount)
        assertTrue(
            "Original create metadata must include appProperties; got bodies=${fixture.requestBodies}",
            fixture.requestBodies.any { it.contains("pb_id") && it.contains(idempotency.backupIdentityHash) }
        )
    }

    // Legacy match by MD5 + size + parent (and never name+size alone!)
    @Test
    fun legacyMatchUsesMd5AndSizeAndRejectsDifferentContent() {
        val photo = writePhoto(camera1Dir, "LEGACY.jpg", "hello-world")
        val digests = SourceIdentity.computeDigests { photo.inputStream() }
        val canonical = SourceIdentity.canonicalSourceFromPath(photo.canonicalPath)
        val idempotency = UploadIdempotency(
            deviceUuid = deviceUuid,
            logicalSourceKey = canonical,
            backupIdentityHash = SourceIdentity.backupIdentityHash(deviceUuid, canonical),
            contentRevisionHash = SourceIdentity.contentRevisionHash(
                deviceUuid, canonical, digests.bytesRead, digests.sha256, photo.lastModified()
            ),
            contentSha256 = digests.sha256,
            contentMd5 = digests.md5
        )

        // Exact parent + size + matching MD5 reuses existing ID without POST
        val matchFixture = DriveFixture(
            Reply(200, """{"files":[]}"""),
            Reply(
                200,
                """{"files":[{"id":"legacy-file-1","name":"RENAMED.jpg","size":"${digests.bytesRead}","md5Checksum":"${digests.md5}","parents":["$targetFolderId"],"trashed":false}]}"""
            )
        )
        val uploaderMatch = DriveUploadManager(context, driveOverride = matchFixture.drive) { "token" }
        assertEquals("legacy-file-1", uploaderMatch.uploadFile(photo, targetFolderId, idempotency))
        assertEquals(0, matchFixture.requests.count { it.first == "POST" })

        // Same filename & size, DIFFERENT MD5 must NOT match
        val mismatchFixture = DriveFixture(
            Reply(200, """{"files":[]}"""),
            Reply(
                200,
                """{"files":[{"id":"wrong-file","name":"LEGACY.jpg","size":"${digests.bytesRead}","md5Checksum":"00000000000000000000000000000000","parents":["$targetFolderId"],"trashed":false}]}"""
            )
        )
        val uploaderMismatch = DriveUploadManager(context, driveOverride = mismatchFixture.drive) { "token" }
        assertTrue(
            uploaderMismatch.findMatchingRemoteFile(targetFolderId, digests.bytesRead, idempotency)
                is DriveUploadManager.RemoteMatchResult.None
        )
    }

    // Multiple remote matches stop upload and report all conflicting IDs
    @Test
    fun multipleRemoteMatchesAbortWithoutCreatingAnotherCopy() {
        val photo = writePhoto(camera1Dir, "DUP.jpg", "dup-bytes")
        val digests = SourceIdentity.computeDigests { photo.inputStream() }
        val canonical = SourceIdentity.canonicalSourceFromPath(photo.canonicalPath)
        val idempotency = UploadIdempotency(
            deviceUuid = deviceUuid,
            logicalSourceKey = canonical,
            backupIdentityHash = SourceIdentity.backupIdentityHash(deviceUuid, canonical),
            contentRevisionHash = SourceIdentity.contentRevisionHash(
                deviceUuid, canonical, digests.bytesRead, digests.sha256, photo.lastModified()
            ),
            contentSha256 = digests.sha256,
            contentMd5 = digests.md5
        )
        val fixture = DriveFixture(
            Reply(
                200,
                """{"files":[
                    {"id":"dup-id-1","name":"DUP.jpg","parents":["$targetFolderId"],"trashed":false,"appProperties":{"pb_app":"photobackup","pb_dev":"$deviceUuid","pb_id":"${idempotency.backupIdentityHash}","pb_rev":"${idempotency.contentRevisionHash}"}},
                    {"id":"dup-id-2","name":"DUP.jpg","parents":["$targetFolderId"],"trashed":false,"appProperties":{"pb_app":"photobackup","pb_dev":"$deviceUuid","pb_id":"${idempotency.backupIdentityHash}","pb_rev":"${idempotency.contentRevisionHash}"}}
                ]}"""
            )
        )
        val uploader = DriveUploadManager(context, driveOverride = fixture.drive) { "token" }
        try {
            uploader.uploadFile(photo, targetFolderId, idempotency)
            fail("Expected DuplicateRemoteFilesException")
        } catch (e: DuplicateRemoteFilesException) {
            assertEquals(listOf("dup-id-1", "dup-id-2"), e.matchingFileIds)
        }
        assertEquals(0, fixture.requests.count { it.first == "POST" })
    }

    // 7. A changed file is eligible for a new revision upload
    @Test
    fun changedFileBecomesEligibleForNewRevisionUpload() {
        val photo = writePhoto(camera1Dir, "EDIT.jpg", "version-1")
        val v1Canonical = SourceIdentity.canonicalSourceFromPath(photo.canonicalPath)
        val v1Mod = 1_700_000_000_000L
        val v1Size = photo.length()
        val v1Key = SourceIdentity.queueIdentityKey(v1Canonical, v1Size, null, v1Mod)
        db.automaticUploadQueueDao().insert(
            AutomaticUploadQueueEntry(
                identityKey = v1Key,
                sourceFolder = "Camera1",
                sourceUri = null,
                sourcePath = photo.canonicalPath,
                fileName = photo.name,
                mimeType = "image/jpeg",
                size = v1Size,
                lastModified = v1Mod,
                targetFolderId = targetFolderId,
                status = QueueStatus.COMPLETED,
                createdAt = v1Mod,
                completedAt = v1Mod,
                logicalSourceKey = v1Canonical,
                driveFileId = "drive-v1"
            )
        )

        photo.writeText("version-2-longer-content")
        val inserted = manager.enqueueDiscoveredFile(
            db = db,
            sourceFolderName = "Camera1",
            sourceUri = null,
            sourcePath = photo.canonicalPath,
            fileName = photo.name,
            mimeType = "image/jpeg",
            size = photo.length(),
            lastModifiedMs = v1Mod + 10_000L,
            targetFolderId = targetFolderId,
            deviceUuidOverride = deviceUuid,
            selectedFoldersOverride = listOf(camera1Folder),
            externalStorageRoot = fakeStorageRoot
        )
        assertTrue(inserted)
        assertEquals(1, db.automaticUploadQueueDao().pendingCount())
        assertEquals(1, db.automaticUploadQueueDao().completedCount())
    }

    // 8 & 9. Removed Camera entries remain paused; Camera1 entries remain eligible
    @Test
    fun removedCameraEntriesRemainPausedWhileCamera1StaysEligible() {
        val oldPhoto = writePhoto(cameraDir, "OLD_CAM.jpg")
        val newPhoto = writePhoto(camera1Dir, "NEW_CAM1.jpg")

        val oldCanonical = SourceIdentity.canonicalSourceFromPath(oldPhoto.canonicalPath)
        val oldKey = SourceIdentity.queueIdentityKey(oldCanonical, oldPhoto.length(), null, oldPhoto.lastModified())
        db.automaticUploadQueueDao().insert(
            AutomaticUploadQueueEntry(
                identityKey = oldKey,
                sourceFolder = "Camera",
                sourceUri = null,
                sourcePath = oldPhoto.canonicalPath,
                fileName = oldPhoto.name,
                mimeType = "image/jpeg",
                size = oldPhoto.length(),
                lastModified = oldPhoto.lastModified(),
                targetFolderId = targetFolderId,
                status = QueueStatus.PAUSED_SOURCE_REMOVED,
                errorDetails = "Paused: source folder 'Camera' was removed",
                createdAt = 100L,
                logicalSourceKey = oldCanonical
            )
        )

        // Reconciliation sees both files, with only Camera1 selected
        val selectedOnlyCamera1 = listOf(camera1Folder)
        assertFalse(
            manager.enqueueDiscoveredFile(
                db = db,
                sourceFolderName = "Camera",
                sourceUri = null,
                sourcePath = oldPhoto.canonicalPath,
                fileName = oldPhoto.name,
                mimeType = "image/jpeg",
                size = oldPhoto.length(),
                lastModifiedMs = oldPhoto.lastModified(),
                targetFolderId = targetFolderId,
                deviceUuidOverride = deviceUuid,
                selectedFoldersOverride = selectedOnlyCamera1,
                externalStorageRoot = fakeStorageRoot
            )
        )
        assertTrue(
            manager.enqueueDiscoveredFile(
                db = db,
                sourceFolderName = "Camera1",
                sourceUri = null,
                sourcePath = newPhoto.canonicalPath,
                fileName = newPhoto.name,
                mimeType = "image/jpeg",
                size = newPhoto.length(),
                lastModifiedMs = newPhoto.lastModified(),
                targetFolderId = targetFolderId,
                deviceUuidOverride = deviceUuid,
                selectedFoldersOverride = selectedOnlyCamera1,
                externalStorageRoot = fakeStorageRoot
            )
        )

        // Even if Camera folder is listed again, reconciliation must NOT reactivate paused rows
        assertFalse(
            manager.enqueueDiscoveredFile(
                db = db,
                sourceFolderName = "Camera",
                sourceUri = null,
                sourcePath = oldPhoto.canonicalPath,
                fileName = oldPhoto.name,
                mimeType = "image/jpeg",
                size = oldPhoto.length(),
                lastModifiedMs = oldPhoto.lastModified(),
                targetFolderId = targetFolderId,
                deviceUuidOverride = deviceUuid,
                selectedFoldersOverride = listOf(cameraFolder, camera1Folder),
                externalStorageRoot = fakeStorageRoot
            )
        )

        assertEquals(QueueStatus.PAUSED_SOURCE_REMOVED, db.automaticUploadQueueDao().findByIdentity(oldKey)?.status)
        assertEquals(1, db.automaticUploadQueueDao().pausedRemovedCount())
        assertEquals(1, db.automaticUploadQueueDao().pendingCount())
        assertFalse(
            "Camera1 must never match removed Camera folder",
            SourceIdentity.belongsToSourceFolder(null, newPhoto.canonicalPath, cameraFolder, fakeStorageRoot)
        )
    }

    // 10. Application startup does not access Room on main thread
    @Test
    fun automaticBackupStartDoesNotCrashOnMainThreadWithoutAllowMainThreadQueries() {
        val strictDb = Room.databaseBuilder(context, SyncDatabase::class.java, "strict-main-thread-test.db").build()
        try {
            // Enable backup so SyncDriveApp.onCreate takes the startup path
            context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(AutomaticBackupManager.ENABLED, true).commit()
            // Must return cleanly on main thread without throwing IllegalStateException
            val appManager = AutomaticBackupManager(context)
            appManager.start()
            // Pause logic succeeds off main thread
            val t = Thread {
                appManager.pauseEntriesOutsideSelectedFolders(strictDb)
                appManager.consolidateQueue(strictDb)
            }
            t.start()
            t.join(5000)
            assertFalse(t.isAlive)
        } finally {
            strictDb.close()
            context.deleteDatabase("strict-main-thread-test.db")
        }
    }

    // 11. Consolidation handles duplicates non-destructively without deleting rows or touching completed
    @Test
    fun consolidationSuppressesDuplicatesWithoutDeletingHistory() {
        val photo = writePhoto(camera1Dir, "CONSOL.jpg")
        val canonical = SourceIdentity.canonicalSourceFromPath(photo.canonicalPath)
        val now = System.currentTimeMillis()
        val dao = db.automaticUploadQueueDao()

        dao.insert(
            AutomaticUploadQueueEntry(
                identityKey = "k-path",
                sourceFolder = "Camera1",
                sourceUri = null,
                sourcePath = photo.canonicalPath,
                fileName = photo.name,
                mimeType = "image/jpeg",
                size = photo.length(),
                lastModified = 1_700_000_000_123L,
                targetFolderId = targetFolderId,
                status = QueueStatus.PENDING,
                createdAt = now,
                logicalSourceKey = ""
            )
        )
        dao.insert(
            AutomaticUploadQueueEntry(
                identityKey = "k-saf",
                sourceFolder = "Camera1",
                sourceUri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera1/document/primary%3ADCIM%2FCamera1%2FCONSOL.jpg",
                sourcePath = null,
                fileName = photo.name,
                mimeType = "image/jpeg",
                size = photo.length(),
                lastModified = 1_700_000_000_000L,
                targetFolderId = targetFolderId,
                status = QueueStatus.PENDING,
                createdAt = now + 50,
                logicalSourceKey = ""
            )
        )

        val suppressed = manager.consolidateQueue(db)
        assertEquals(0, suppressed) // Robolectric Environment root differs from temp folder path
        // Now test with explicit matching logicalSourceKey
        dao.update(dao.findByIdentity("k-path")!!.copy(logicalSourceKey = canonical))
        dao.update(dao.findByIdentity("k-saf")!!.copy(logicalSourceKey = canonical))
        val suppressedMatched = manager.consolidateQueue(db)
        assertEquals(1, suppressedMatched)
        assertEquals("No rows may ever be deleted", 2, dao.getAll().size)
        assertEquals(1, dao.pendingCount())
        assertEquals(1, dao.suppressedDuplicateCount())
        assertEquals(0, dao.failedCount())
    }

    // 12. Original phone files remain untouched
    @Test
    fun originalPhoneFilesRemainUntouched() {
        val photo = writePhoto(camera1Dir, "ORIGINAL.jpg", "immutable-bytes-abcdef")
        val beforeDigests = SourceIdentity.computeDigests { photo.inputStream() }
        val beforeModified = photo.lastModified()

        manager.enqueueDiscoveredFile(
            db = db,
            sourceFolderName = "Camera1",
            sourceUri = null,
            sourcePath = photo.canonicalPath,
            fileName = photo.name,
            mimeType = "image/jpeg",
            size = photo.length(),
            lastModifiedMs = beforeModified,
            targetFolderId = targetFolderId,
            deviceUuidOverride = deviceUuid,
            selectedFoldersOverride = listOf(camera1Folder),
            externalStorageRoot = fakeStorageRoot
        )
        manager.consolidateQueue(db)

        assertTrue(photo.exists())
        val afterDigests = SourceIdentity.computeDigests { photo.inputStream() }
        assertEquals(beforeDigests.sha256, afterDigests.sha256)
        assertEquals(beforeDigests.bytesRead, afterDigests.bytesRead)
    }

    // Migration 5 -> 6 preserves existing v5 rows non-destructively
    @Test
    fun migration5To6PreservesExistingRows() {
        val dbFile = temp.newFile("migration-test.db")
        dbFile.delete()
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        raw.execSQL(
            "CREATE TABLE IF NOT EXISTS `automatic_upload_queue` (" +
                "`identityKey` TEXT NOT NULL, `sourceFolder` TEXT NOT NULL, `sourceUri` TEXT, `sourcePath` TEXT, " +
                "`fileName` TEXT NOT NULL, `mimeType` TEXT NOT NULL, `size` INTEGER NOT NULL, `lastModified` INTEGER NOT NULL, " +
                "`targetFolderId` TEXT NOT NULL, `status` TEXT NOT NULL, `retryCount` INTEGER NOT NULL, `errorDetails` TEXT, " +
                "`createdAt` INTEGER NOT NULL, `completedAt` INTEGER, PRIMARY KEY(`identityKey`))"
        )
        raw.execSQL(
            "INSERT INTO `automatic_upload_queue` VALUES ('id-1','Camera',NULL,'/sdcard/DCIM/Camera/a.jpg','a.jpg','image/jpeg',1234,1000,'folder','paused_source_removed',0,'Paused',100,NULL)"
        )
        raw.execSQL(
            "INSERT INTO `automatic_upload_queue` VALUES ('id-2','Camera1',NULL,'/sdcard/DCIM/Camera1/b.jpg','b.jpg','image/jpeg',5678,2000,'folder','completed',0,NULL,200,300)"
        )
        raw.version = 5
        raw.close()

        val supportDb = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(6) {
                    override fun onCreate(db: SupportSQLiteDatabase) {}
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                        SyncDatabase.MIGRATION_5_6.migrate(db)
                    }
                })
                .build()
        ).writableDatabase

        supportDb.query("SELECT identityKey, status, logicalSourceKey, driveFileId FROM automatic_upload_queue ORDER BY identityKey").use { c ->
            assertEquals(2, c.count)
            assertTrue(c.moveToFirst())
            assertEquals("id-1", c.getString(0))
            assertEquals("paused_source_removed", c.getString(1))
            assertEquals("", c.getString(2))
            assertTrue(c.isNull(3))
            assertTrue(c.moveToNext())
            assertEquals("id-2", c.getString(0))
            assertEquals("completed", c.getString(1))
        }
        supportDb.close()
    }
}
