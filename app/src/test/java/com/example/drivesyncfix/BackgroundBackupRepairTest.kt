package com.example.drivesyncfix

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.MediaStore
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.core.app.NotificationCompat
import androidx.work.Configuration
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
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
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class BackgroundBackupRepairTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var workManager: WorkManager
    private lateinit var db: SyncDatabase
    private lateinit var manager: AutomaticBackupManager
    private lateinit var fakeStorageRoot: File
    private lateinit var camera1Dir: File
    private lateinit var removedCameraDir: File
    private lateinit var camera1Folder: SourceFolder
    private lateinit var removedCameraFolder: SourceFolder

    private val deviceUuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
    private val targetFolderId = "drive-folder-verified-1"

    class HoldingWorker(context: Context, params: WorkerParameters) : ListenableWorker(context, params) {
        val future: SettableFuture<Result> = SettableFuture.create()
        override fun startWork(): ListenableFuture<Result> = future
        override fun getForegroundInfoAsync(): ListenableFuture<ForegroundInfo> =
            SettableFuture.create<ForegroundInfo>().apply {
                set(
                    ForegroundInfo(
                        9999,
                        NotificationCompat.Builder(applicationContext, "test")
                            .setSmallIcon(android.R.drawable.stat_sys_upload)
                            .setContentTitle("Test")
                            .build()
                    )
                )
            }
    }

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        // Use a HoldingWorker factory for WorkManager scheduling assertions so Robolectric's
        // single-thread SQLite wrapper never races with CoroutineWorkers switching to Dispatchers.IO.
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder()
                .setExecutor(SynchronousExecutor())
                .setWorkerFactory(object : WorkerFactory() {
                    override fun createWorker(
                        appContext: Context,
                        workerClassName: String,
                        workerParameters: WorkerParameters
                    ): ListenableWorker = HoldingWorker(appContext, workerParameters)
                })
                .build()
        )
        workManager = WorkManager.getInstance(context)
        db = Room.inMemoryDatabaseBuilder(context, SyncDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        manager = AutomaticBackupManager(context)
        fakeStorageRoot = temp.newFolder("storage")
        camera1Dir = File(fakeStorageRoot, "DCIM/Camera1").apply { mkdirs() }
        removedCameraDir = File(fakeStorageRoot, "DCIM/Camera").apply { mkdirs() }
        camera1Folder = SourceFolder(
            id = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera1",
            name = "Camera1",
            path = camera1Dir.canonicalPath,
            uri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera1"
        )
        removedCameraFolder = SourceFolder(
            id = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera",
            name = "Camera",
            path = removedCameraDir.canonicalPath,
            uri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera"
        )
        context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("photobackup_source_folders", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun contentTriggerRequestConfiguresMediaStoreAndSafTriggersWithoutNetwork() {
        val safUri = Uri.parse(camera1Folder.uri!!)
        val mediaUris = BackgroundBackupScheduler.mediaStoreTriggerUris()
        val request = BackgroundBackupScheduler.buildContentTriggerRequest(mediaUris, listOf(safUri))
        val constraints = request.workSpec.constraints

        assertEquals(NetworkType.NOT_REQUIRED, constraints.requiredNetworkType)
        assertTrue(constraints.hasContentUriTriggers())
        val triggeredUris = constraints.contentUriTriggers.map { it.uri }
        assertTrue(MediaStore.Images.Media.EXTERNAL_CONTENT_URI in triggeredUris)
        assertTrue(MediaStore.Video.Media.EXTERNAL_CONTENT_URI in triggeredUris)
        assertTrue(MediaStore.Files.getContentUri("external") in triggeredUris)
        assertTrue(safUri in triggeredUris)
        assertTrue(constraints.contentUriTriggers.all { it.isTriggeredForDescendants })
        assertEquals(TimeUnit.SECONDS.toMillis(1), constraints.contentTriggerUpdateDelayMillis)
        assertEquals(TimeUnit.SECONDS.toMillis(5), constraints.contentTriggerMaxDelayMillis)
    }

    @Test
    fun eligibleSafTriggerUrisFiltersOnlyPersistedReadPermissions() {
        val selected = listOf(camera1Folder, removedCameraFolder)
        val grantedOnlyCamera1 = BackgroundBackupScheduler.eligibleSafTriggerUris(
            context,
            selected,
            persistedReadUrisOverride = setOf(camera1Folder.uri!!)
        )
        assertEquals(listOf(Uri.parse(camera1Folder.uri!!)), grantedOnlyCamera1)

        val grantedNone = BackgroundBackupScheduler.eligibleSafTriggerUris(
            context,
            selected,
            persistedReadUrisOverride = emptySet()
        )
        assertTrue(grantedNone.isEmpty())
    }

    @Test
    fun scheduleAllArmsPeriodicFallbackAndContentTriggerWithoutNetwork() {
        context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(AutomaticBackupManager.ENABLED, true).commit()

        BackgroundBackupScheduler.scheduleAll(context, replaceContentTrigger = true, workManager = workManager)

        val periodicInfos = workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.PERIODIC_RECONCILE_WORK).get()
        assertEquals(1, periodicInfos.size)
        assertFalse(periodicInfos.single().state.isFinished)

        val periodicReq = BackgroundBackupScheduler.buildPeriodicReconcileRequest()
        assertEquals(TimeUnit.MINUTES.toMillis(15), periodicReq.workSpec.intervalDuration)
        assertEquals(NetworkType.NOT_REQUIRED, periodicReq.workSpec.constraints.requiredNetworkType)

        val triggerInfos = workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.CONTENT_TRIGGER_WORK).get()
        assertEquals(1, triggerInfos.size)
        assertFalse(triggerInfos.single().state.isFinished)
    }

    @Test
    fun contentTriggerWorkerRequestsReconciliationAndSetsRerunFlag() = runBlocking {
        context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(AutomaticBackupManager.ENABLED, true).commit()

        val worker = TestListenableWorkerBuilder<ContentTriggerWorker>(context).build()
        val result = worker.doWork()
        assertEquals(androidx.work.ListenableWorker.Result.success(), result)

        val statusPrefs = context.getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)
        assertTrue(statusPrefs.getBoolean(BackgroundBackupScheduler.KEY_RERUN_NEEDED, false))

        val reconcileResult = workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.RECONCILE_WORK).get()
        assertTrue(reconcileResult.any { !it.state.isFinished })
    }

    @Test
    fun periodicReconciliationWorkerSelfHealsContentTriggerAndRequestsScan() = runBlocking {
        context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(AutomaticBackupManager.ENABLED, true).commit()

        val worker = TestListenableWorkerBuilder<PeriodicReconciliationWorker>(context).build()
        val result = worker.doWork()
        assertEquals(androidx.work.ListenableWorker.Result.success(), result)

        val triggerInfos = workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.CONTENT_TRIGGER_WORK).get()
        assertTrue(triggerInfos.any { !it.state.isFinished })
        val reconcileResult = workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.RECONCILE_WORK).get()
        assertTrue(reconcileResult.any { !it.state.isFinished })
    }

    @Test
    fun reconciliationWorkerRearmsContentTriggerWithoutCancellingItself() = runBlocking {
        context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(AutomaticBackupManager.ENABLED, true).commit()
        BackgroundBackupScheduler.scheduleContentTrigger(context, replace = true, workManager = workManager)
        val firstId = workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.CONTENT_TRIGGER_WORK).get().single().id

        // When previous trigger is still active, worker keeps it armed without churning
        val worker = TestListenableWorkerBuilder<SourceFolderReconciliationWorker>(context).build()
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        val activeInfos = workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.CONTENT_TRIGGER_WORK).get()
        assertTrue(activeInfos.any { !it.state.isFinished })

        // When previous trigger is finished/cancelled, worker self-heals by arming a brand-new trigger
        workManager.cancelUniqueWork(BackgroundBackupScheduler.CONTENT_TRIGGER_WORK).result.get()
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        val healedInfos = workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.CONTENT_TRIGGER_WORK).get()
        assertTrue(healedInfos.any { !it.state.isFinished && it.id != firstId })
    }

    @Test
    fun disablingAutomaticBackupCancelsBackgroundDetectionWork() {
        context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(AutomaticBackupManager.ENABLED, true).commit()
        BackgroundBackupScheduler.scheduleAll(context, replaceContentTrigger = true, workManager = workManager)
        BackgroundBackupScheduler.requestReconciliation(context, "test", workManager = workManager)

        BackgroundBackupScheduler.cancelAll(context, workManager = workManager)

        assertTrue(workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.CONTENT_TRIGGER_WORK).get().all { it.state == WorkInfo.State.CANCELLED })
        assertTrue(workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.RECONCILE_WORK).get().all { it.state == WorkInfo.State.CANCELLED })
        assertTrue(workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.PERIODIC_RECONCILE_WORK).get().all { it.state == WorkInfo.State.CANCELLED })
    }

    @Test
    fun newFilesOnlyBaselineExcludesOldFilesAndDetectsNewMovedAndModifiedFiles() {
        val oldPhoto = File(camera1Dir, "OLD.jpg").apply { writeText("old-photo-bytes") }
        val existingQueued = File(camera1Dir, "ALREADY_QUEUED.jpg").apply { writeText("queued-bytes") }

        // Put existingQueued into Room BEFORE capturing baseline
        val queuedCanonical = SourceIdentity.canonicalSourceFromPath(existingQueued.canonicalPath)
        val queuedKey = SourceIdentity.queueIdentityKey(queuedCanonical, existingQueued.length(), null, existingQueued.lastModified())
        db.automaticUploadQueueDao().insert(
            AutomaticUploadQueueEntry(
                identityKey = queuedKey,
                sourceFolder = "Camera1",
                sourceUri = null,
                sourcePath = existingQueued.canonicalPath,
                fileName = existingQueued.name,
                mimeType = "image/jpeg",
                size = existingQueued.length(),
                lastModified = existingQueued.lastModified(),
                targetFolderId = targetFolderId,
                status = QueueStatus.PENDING,
                createdAt = 1000L,
                logicalSourceKey = queuedCanonical
            )
        )

        val baselined = manager.captureFolderBaseline(
            db = db,
            folder = camera1Folder,
            skipAlreadyQueued = true,
            externalStorageRoot = fakeStorageRoot
        )
        assertEquals(1, baselined) // Only OLD.jpg baselined; ALREADY_QUEUED.jpg preserved

        // Old photo stays excluded under New Files Only
        assertFalse(
            manager.enqueueDiscoveredFile(
                db = db, sourceFolderName = "Camera1", sourceUri = null, sourcePath = oldPhoto.canonicalPath,
                fileName = oldPhoto.name, mimeType = "image/jpeg", size = oldPhoto.length(),
                lastModifiedMs = oldPhoto.lastModified(), targetFolderId = targetFolderId,
                deviceUuidOverride = deviceUuid, selectedFoldersOverride = listOf(camera1Folder),
                externalStorageRoot = fakeStorageRoot, newFilesOnlyOverride = true
            )
        )

        // New photo, video, document, and moved-in file after baseline are all queued
        val newPhoto = File(camera1Dir, "NEW.jpg").apply { writeText("new-photo-bytes") }
        val newVideo = File(camera1Dir, "NEW.mp4").apply { writeText("new-video-bytes") }
        val newDoc = File(camera1Dir, "NEW.pdf").apply { writeText("new-pdf-bytes") }
        val movedIn = File(camera1Dir, "MOVED.jpg").apply { writeText("moved-in-bytes") }

        listOf(newPhoto to "image/jpeg", newVideo to "video/mp4", newDoc to "application/pdf", movedIn to "image/jpeg")
            .forEach { (file, mime) ->
                assertTrue(
                    "Expected ${file.name} to be queued after baseline",
                    manager.enqueueDiscoveredFile(
                        db = db, sourceFolderName = "Camera1", sourceUri = null, sourcePath = file.canonicalPath,
                        fileName = file.name, mimeType = mime, size = file.length(),
                        lastModifiedMs = file.lastModified(), targetFolderId = targetFolderId,
                        deviceUuidOverride = deviceUuid, selectedFoldersOverride = listOf(camera1Folder),
                        externalStorageRoot = fakeStorageRoot, newFilesOnlyOverride = true
                    )
                )
            }

        // Unselected/removed folder file is ignored
        val removedPhoto = File(removedCameraDir, "REMOVED.jpg").apply { writeText("ignored-bytes") }
        assertFalse(
            manager.enqueueDiscoveredFile(
                db = db, sourceFolderName = "Camera", sourceUri = null, sourcePath = removedPhoto.canonicalPath,
                fileName = removedPhoto.name, mimeType = "image/jpeg", size = removedPhoto.length(),
                lastModifiedMs = removedPhoto.lastModified(), targetFolderId = targetFolderId,
                deviceUuidOverride = deviceUuid, selectedFoldersOverride = listOf(camera1Folder),
                externalStorageRoot = fakeStorageRoot, newFilesOnlyOverride = true
            )
        )

        // Modifying OLD.jpg after baseline makes it eligible as a new revision
        oldPhoto.writeText("old-photo-edited-longer-content")
        assertTrue(
            manager.enqueueDiscoveredFile(
                db = db, sourceFolderName = "Camera1", sourceUri = null, sourcePath = oldPhoto.canonicalPath,
                fileName = oldPhoto.name, mimeType = "image/jpeg", size = oldPhoto.length(),
                lastModifiedMs = oldPhoto.lastModified() + 5000L, targetFolderId = targetFolderId,
                deviceUuidOverride = deviceUuid, selectedFoldersOverride = listOf(camera1Folder),
                externalStorageRoot = fakeStorageRoot, newFilesOnlyOverride = true
            )
        )

        // Repeated reconciliation inserts zero duplicates
        assertFalse(
            manager.enqueueDiscoveredFile(
                db = db, sourceFolderName = "Camera1", sourceUri = null, sourcePath = newPhoto.canonicalPath,
                fileName = newPhoto.name, mimeType = "image/jpeg", size = newPhoto.length(),
                lastModifiedMs = newPhoto.lastModified(), targetFolderId = targetFolderId,
                deviceUuidOverride = deviceUuid, selectedFoldersOverride = listOf(camera1Folder),
                externalStorageRoot = fakeStorageRoot, newFilesOnlyOverride = true
            )
        )

        // Total active = ALREADY_QUEUED + NEW.jpg + NEW.mp4 + NEW.pdf + MOVED.jpg + edited OLD.jpg = 6
        assertEquals(6, db.automaticUploadQueueDao().pendingCount())
    }

    @Test
    fun detectionAndUploadHaveDecoupledNetworkConstraints() {
        val reconcileReq = BackgroundBackupScheduler.buildReconcileRequest("test")
        assertEquals(NetworkType.NOT_REQUIRED, reconcileReq.workSpec.constraints.requiredNetworkType)

        val periodicReq = BackgroundBackupScheduler.buildPeriodicReconcileRequest()
        assertEquals(NetworkType.NOT_REQUIRED, periodicReq.workSpec.constraints.requiredNetworkType)

        val triggerReq = BackgroundBackupScheduler.buildContentTriggerRequest(
            BackgroundBackupScheduler.mediaStoreTriggerUris(), emptyList()
        )
        assertEquals(NetworkType.NOT_REQUIRED, triggerReq.workSpec.constraints.requiredNetworkType)

        // Upload worker requires connectivity so offline files stay queued until network returns
        AutomaticUploadWorker.enqueue(context)
        val uploadInfos = workManager.getWorkInfosForUniqueWork(AutomaticUploadWorker.UNIQUE_WORK).get()
        assertTrue(uploadInfos.any { !it.state.isFinished })
    }

    @Test
    fun migration6To7CreatesBaselineTableWithoutTouchingQueueHistory() {
        val dbFile = temp.newFile("mig6to7.db")
        dbFile.delete()
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        raw.execSQL(
            "CREATE TABLE IF NOT EXISTS `automatic_upload_queue` (" +
                "`identityKey` TEXT NOT NULL, `sourceFolder` TEXT NOT NULL, `sourceUri` TEXT, `sourcePath` TEXT, " +
                "`fileName` TEXT NOT NULL, `mimeType` TEXT NOT NULL, `size` INTEGER NOT NULL, `lastModified` INTEGER NOT NULL, " +
                "`targetFolderId` TEXT NOT NULL, `status` TEXT NOT NULL, `retryCount` INTEGER NOT NULL, `errorDetails` TEXT, " +
                "`createdAt` INTEGER NOT NULL, `completedAt` INTEGER, " +
                "`logicalSourceKey` TEXT NOT NULL DEFAULT '', `contentHash` TEXT, `driveFileId` TEXT, " +
                "`backupIdentityHash` TEXT, `revisionKey` TEXT, `uploadSessionUri` TEXT, `claimToken` TEXT, " +
                "`claimedAt` INTEGER, `lastAttemptAt` INTEGER, `suppressedIntoKey` TEXT, PRIMARY KEY(`identityKey`))"
        )
        raw.execSQL(
            "INSERT INTO `automatic_upload_queue` (`identityKey`,`sourceFolder`,`fileName`,`mimeType`,`size`,`lastModified`,`targetFolderId`,`status`,`retryCount`,`createdAt`) " +
                "VALUES ('keep-1','Camera','old.jpg','image/jpeg',100,1000,'folder','paused_source_removed',0,10)"
        )
        raw.version = 6
        raw.close()

        val supportDb = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(7) {
                    override fun onCreate(db: SupportSQLiteDatabase) {}
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                        SyncDatabase.MIGRATION_6_7.migrate(db)
                    }
                })
                .build()
        ).writableDatabase

        supportDb.query("SELECT identityKey, status FROM automatic_upload_queue").use { c ->
            assertEquals(1, c.count)
            assertTrue(c.moveToFirst())
            assertEquals("keep-1", c.getString(0))
            assertEquals("paused_source_removed", c.getString(1))
        }
        supportDb.query("SELECT COUNT(*) FROM folder_baseline_entries").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
        }
        supportDb.close()
    }
}
