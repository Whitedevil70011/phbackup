package com.example.drivesyncfix

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.room.Room
import androidx.work.Configuration
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class Phase61FastTriggerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var workManager: WorkManager
    private lateinit var db: SyncDatabase
    private lateinit var manager: AutomaticBackupManager
    private lateinit var fakeStorageRoot: File
    private lateinit var camera1Dir: File
    private lateinit var camera1Folder: SourceFolder

    class HoldingWorker(context: Context, params: WorkerParameters) : ListenableWorker(context, params) {
        val future: SettableFuture<Result> = SettableFuture.create()
        override fun startWork(): ListenableFuture<Result> = future
        override fun getForegroundInfoAsync(): ListenableFuture<ForegroundInfo> =
            SettableFuture.create<ForegroundInfo>().apply {
                set(
                    ForegroundInfo(
                        9998,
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
        camera1Folder = SourceFolder(
            id = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera1",
            name = "Camera1",
            path = camera1Dir.canonicalPath,
            uri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera1"
        )
        context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("photobackup_source_folders", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSystemService(JobScheduler::class.java)?.cancelAll()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun jobInfoUsesTriggerContentUriWithoutPersistedOrPeriodic() {
        val safUri = Uri.parse(camera1Folder.uri!!)
        val job = MediaStoreTriggerJobService.buildJobInfo(
            context,
            MediaStoreTriggerJobService.mediaStoreUris(),
            listOf(safUri)
        )

        assertEquals(MediaStoreTriggerJobService.JOB_ID, job.id)
        assertFalse("TriggerContentUri job cannot be persisted", job.isPersisted)
        assertFalse("TriggerContentUri job cannot be periodic", job.isPeriodic)
        assertEquals(JobInfo.NETWORK_TYPE_NONE, job.networkType)
        assertEquals(1_000L, job.triggerContentUpdateDelay)
        assertEquals(5_000L, job.triggerContentMaxDelay)

        val triggers = job.triggerContentUris.orEmpty()
        val uris = triggers.map { it.uri }
        assertTrue(MediaStore.Images.Media.EXTERNAL_CONTENT_URI in uris)
        assertTrue(MediaStore.Video.Media.EXTERNAL_CONTENT_URI in uris)
        assertTrue(MediaStore.Files.getContentUri("external") in uris)
        assertTrue(safUri in uris)
        assertTrue(
            triggers.all { (it.flags and JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS) != 0 }
        )
    }

    @Test
    fun jobSchedulerScheduleAndCancelFollowEnabledState() {
        context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(AutomaticBackupManager.ENABLED, false).commit()
        assertFalse(MediaStoreTriggerJobService.schedule(context))
        assertFalse(MediaStoreTriggerJobService.isScheduled(context))

        context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(AutomaticBackupManager.ENABLED, true).commit()
        assertTrue(MediaStoreTriggerJobService.schedule(context))
        assertTrue(MediaStoreTriggerJobService.isScheduled(context))

        MediaStoreTriggerJobService.cancel(context)
        assertFalse(MediaStoreTriggerJobService.isScheduled(context))
    }

    @Test
    fun bootReceiverReregistersMonitoringOnlyWhenEnabled() {
        val receiver = MediaStoreTriggerBootReceiver()

        // Disabled -> stays unscheduled
        context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(AutomaticBackupManager.ENABLED, false).commit()
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(MediaStoreTriggerJobService.isScheduled(context))

        // Enabled -> re-registers JobScheduler + WorkManager triggers on BOOT_COMPLETED
        context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(AutomaticBackupManager.ENABLED, true).commit()
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertTrue(MediaStoreTriggerJobService.isScheduled(context))
        assertTrue(
            workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.CONTENT_TRIGGER_WORK).get()
                .any { !it.state.isFinished }
        )
        assertTrue(
            workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.PERIODIC_RECONCILE_WORK).get()
                .any { !it.state.isFinished }
        )

        // Package replaced also re-registers cleanly
        MediaStoreTriggerJobService.cancel(context)
        receiver.onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertTrue(MediaStoreTriggerJobService.isScheduled(context))
    }

    @Test
    fun reconcileAndUploadRequestsUseExpeditedFallbackWithZeroInitialDelay() {
        val reconcileSpec = BackgroundBackupScheduler.buildReconcileRequest("jobscheduler").workSpec
        assertTrue(reconcileSpec.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, reconcileSpec.outOfQuotaPolicy)
        assertEquals(0L, reconcileSpec.initialDelay)
        assertEquals(NetworkType.NOT_REQUIRED, reconcileSpec.constraints.requiredNetworkType)

        val uploadSpec = AutomaticUploadWorker.buildRequest().workSpec
        assertTrue(uploadSpec.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, uploadSpec.outOfQuotaPolicy)
        assertEquals(0L, uploadSpec.initialDelay)
        assertEquals(NetworkType.CONNECTED, uploadSpec.constraints.requiredNetworkType)
    }

    @Test
    fun scheduleAllAndCancelAllManageJobSchedulerAndWorkManagerTogether() {
        context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(AutomaticBackupManager.ENABLED, true).commit()
        BackgroundBackupScheduler.scheduleAll(context, replaceContentTrigger = true, workManager = workManager)
        assertTrue(MediaStoreTriggerJobService.isScheduled(context))
        assertTrue(workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.CONTENT_TRIGGER_WORK).get().any { !it.state.isFinished })
        assertTrue(workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.PERIODIC_RECONCILE_WORK).get().any { !it.state.isFinished })

        BackgroundBackupScheduler.cancelAll(context, workManager = workManager)
        assertFalse(MediaStoreTriggerJobService.isScheduled(context))
        assertTrue(workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.CONTENT_TRIGGER_WORK).get().all { it.state.isFinished })
        assertTrue(workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.PERIODIC_RECONCILE_WORK).get().all { it.state.isFinished })
    }

    @Test
    fun fourDiscoveryPathsForSamePhotoProduceSingleQueueEntry() {
        val photo = File(camera1Dir, "FAST_001.jpg").apply { writeText("photo-bytes-61") }
        val exactMs = 1_700_000_050_654L
        val truncatedMs = 1_700_000_050_000L
        val safUri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera1/document/primary%3ADCIM%2FCamera1%2FFAST_001.jpg"
        val deviceUuid = "22222222-3333-4444-5555-666666666666"
        val targetId = "drive-folder-1"
        val selected = listOf(camera1Folder)

        val r1 = manager.enqueueDiscoveredFile(
            db, "Camera1", null, photo.canonicalPath, photo.name, "image/jpeg",
            photo.length(), exactMs, targetId, deviceUuid, selected, fakeStorageRoot, false
        ) // FileObserver
        val r2 = manager.enqueueDiscoveredFile(
            db, "Camera1", null, photo.canonicalPath, photo.name, "image/jpeg",
            photo.length(), truncatedMs, targetId, deviceUuid, selected, fakeStorageRoot, false
        ) // MediaStore
        val r3 = manager.enqueueDiscoveredFile(
            db, "Camera1", safUri, null, photo.name, "image/jpeg",
            photo.length(), exactMs, targetId, deviceUuid, selected, fakeStorageRoot, false
        ) // SAF
        val r4 = manager.enqueueDiscoveredFile(
            db, "Camera1", null, photo.canonicalPath, photo.name, "image/jpeg",
            photo.length(), truncatedMs, targetId, deviceUuid, selected, fakeStorageRoot, false
        ) // JobScheduler reconciliation

        assertTrue(r1)
        assertFalse(r2)
        assertFalse(r3)
        assertFalse(r4)
        assertEquals(1, db.automaticUploadQueueDao().getAll().size)
    }

    @Test
    fun triggerHandoffReplacesJobInPlaceOfJobFinishedWithExactOrder() {
        val events = mutableListOf<String>()
        val replaced = MediaStoreTriggerJobService.executeTriggerHandoff(
            enabled = true,
            persistAndEnqueue = { events.add("persistAndEnqueue") },
            scheduleReplacement = {
                events.add("scheduleReplacement")
                true
            },
            finishJob = { events.add("finishJob") },
            onError = { events.add("error:${it.message}") }
        )

        assertTrue(replaced)
        assertEquals(
            "Replacement must happen strictly after durable enqueue and without calling jobFinished()",
            listOf("persistAndEnqueue", "scheduleReplacement"),
            events
        )
    }

    @Test
    fun triggerHandoffCallsJobFinishedOnlyWhenDisabledOrReplacementFails() {
        // 1. Disabled
        val disabledEvents = mutableListOf<String>()
        assertFalse(
            MediaStoreTriggerJobService.executeTriggerHandoff(
                enabled = false,
                persistAndEnqueue = { disabledEvents.add("persistAndEnqueue") },
                scheduleReplacement = {
                    disabledEvents.add("scheduleReplacement")
                    true
                },
                finishJob = { disabledEvents.add("finishJob") },
                onError = { disabledEvents.add("error") }
            )
        )
        assertEquals(listOf("finishJob"), disabledEvents)

        // 2. Replacement schedule returns false
        val failedReturnEvents = mutableListOf<String>()
        assertFalse(
            MediaStoreTriggerJobService.executeTriggerHandoff(
                enabled = true,
                persistAndEnqueue = { failedReturnEvents.add("persistAndEnqueue") },
                scheduleReplacement = {
                    failedReturnEvents.add("scheduleReplacement")
                    false
                },
                finishJob = { failedReturnEvents.add("finishJob") },
                onError = { failedReturnEvents.add("error") }
            )
        )
        assertEquals(listOf("persistAndEnqueue", "scheduleReplacement", "finishJob"), failedReturnEvents)

        // 3. Replacement schedule throws
        val failedThrowEvents = mutableListOf<String>()
        assertFalse(
            MediaStoreTriggerJobService.executeTriggerHandoff(
                enabled = true,
                persistAndEnqueue = { failedThrowEvents.add("persistAndEnqueue") },
                scheduleReplacement = {
                    failedThrowEvents.add("scheduleReplacement")
                    throw IllegalStateException("scheduler unavailable")
                },
                finishJob = { failedThrowEvents.add("finishJob") },
                onError = { failedThrowEvents.add("error") }
            )
        )
        assertEquals(listOf("persistAndEnqueue", "scheduleReplacement", "error", "finishJob"), failedThrowEvents)
    }

    @Test
    fun triggerHandoffStillRearmsReplacementIfEnqueueThrows() {
        val events = mutableListOf<String>()
        val replaced = MediaStoreTriggerJobService.executeTriggerHandoff(
            enabled = true,
            persistAndEnqueue = {
                events.add("persistAndEnqueue")
                throw IllegalStateException("transient enqueue error")
            },
            scheduleReplacement = {
                events.add("scheduleReplacement")
                true
            },
            finishJob = { events.add("finishJob") },
            onError = { events.add("error") }
        )

        assertTrue(replaced)
        assertEquals(listOf("persistAndEnqueue", "error", "scheduleReplacement"), events)
    }

    @Test
    fun requestReconciliationWithWaitDurablyPersistsFlagAndWorkSpec() {
        BackgroundBackupScheduler.requestReconciliation(
            context = context,
            reason = "jobscheduler",
            workManager = workManager,
            waitForEnqueue = true
        )
        val statusPrefs = context.getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)
        assertTrue(statusPrefs.getBoolean(BackgroundBackupScheduler.KEY_RERUN_NEEDED, false))
        assertTrue(
            workManager.getWorkInfosForUniqueWork(BackgroundBackupScheduler.RECONCILE_WORK).get()
                .any { !it.state.isFinished }
        )
    }

    @Test
    fun reschedulingUsesSameJobIdWithoutCreatingDuplicates() {
        context.getSharedPreferences(AutomaticBackupManager.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(AutomaticBackupManager.ENABLED, true).commit()

        assertTrue(MediaStoreTriggerJobService.schedule(context))
        assertTrue(MediaStoreTriggerJobService.schedule(context))
        assertTrue(MediaStoreTriggerJobService.schedule(context))

        val scheduler = context.getSystemService(JobScheduler::class.java)!!
        val ourJobs = scheduler.allPendingJobs.filter { it.id == MediaStoreTriggerJobService.JOB_ID }
        assertEquals(1, ourJobs.size)
    }

    @Test
    fun chooseReconcilePolicyReplacesStaleOrHighAttemptRunningWorkAndKeepsFresh() {
        val now = 1_700_000_000_000L
        fun info(state: androidx.work.WorkInfo.State, attempt: Int) = androidx.work.WorkInfo(
            id = java.util.UUID.randomUUID(),
            state = state,
            tags = emptySet(),
            outputData = androidx.work.Data.EMPTY,
            progress = androidx.work.Data.EMPTY,
            runAttemptCount = attempt,
            generation = 0
        )

        // Fresh healthy RUNNING -> KEEP (relies on reconcile_rerun_needed loop)
        assertEquals(
            androidx.work.ExistingWorkPolicy.KEEP,
            BackgroundBackupScheduler.chooseReconcilePolicy(
                existingInfos = listOf(info(androidx.work.WorkInfo.State.RUNNING, attempt = 0)),
                lastHeartbeatAtMs = now - 5_000L,
                nowMs = now
            )
        )
        // Stale RUNNING (e.g. process killed without completing) -> REPLACE!
        assertEquals(
            androidx.work.ExistingWorkPolicy.REPLACE,
            BackgroundBackupScheduler.chooseReconcilePolicy(
                existingInfos = listOf(info(androidx.work.WorkInfo.State.RUNNING, attempt = 0)),
                lastHeartbeatAtMs = now - (3L * 60L * 1000L),
                nowMs = now
            )
        )
        // High-attempt zombie RUNNING (like att=5 observed on vivo V2149) -> REPLACE!
        assertEquals(
            androidx.work.ExistingWorkPolicy.REPLACE,
            BackgroundBackupScheduler.chooseReconcilePolicy(
                existingInfos = listOf(info(androidx.work.WorkInfo.State.RUNNING, attempt = 5)),
                lastHeartbeatAtMs = now - 1_000L,
                nowMs = now
            )
        )
        // No active running work -> REPLACE
        assertEquals(
            androidx.work.ExistingWorkPolicy.REPLACE,
            BackgroundBackupScheduler.chooseReconcilePolicy(
                existingInfos = emptyList(),
                lastHeartbeatAtMs = now,
                nowMs = now
            )
        )
    }

    @Test
    fun buildMediaStoreSelectionEscapesLikeWildcardsAndFiltersPending() {
        val specialDir = File(fakeStorageRoot, "DCIM/100%_test").apply { mkdirs() }
        val folder = SourceFolder(
            id = "id-special",
            name = "100%_test",
            path = specialDir.canonicalPath,
            uri = null
        )
        val (selection, args) = manager.buildMediaStoreSelection(listOf(folder), includePendingFilter = true)
        assertNotNull(selection)
        assertNotNull(args)
        assertTrue(selection!!.contains("LIKE ? ESCAPE '\\'"))
        assertTrue(selection.contains("${MediaStore.MediaColumns.IS_PENDING} = 0"))
        assertEquals(1, args!!.size)
        assertTrue(args[0].contains("100\\%\\_test"))
        assertTrue(args[0].endsWith("%"))
    }

    @Test
    fun consolidateQueueSkipsPausedHistoryWhileSuppressingActiveDuplicates() {
        val dao = db.automaticUploadQueueDao()
        val pausedCanonical = "path:/sdcard/DCIM/Camera/old_paused.jpg"
        // Insert paused removed-folder row that already has identity metadata
        dao.insert(
            AutomaticUploadQueueEntry(
                identityKey = "paused-1",
                sourceFolder = "Camera",
                sourceUri = null,
                sourcePath = "/sdcard/DCIM/Camera/old_paused.jpg",
                fileName = "old_paused.jpg",
                mimeType = "image/jpeg",
                size = 500,
                lastModified = 1000L,
                targetFolderId = "folder",
                status = QueueStatus.PAUSED_SOURCE_REMOVED,
                createdAt = 1L,
                logicalSourceKey = pausedCanonical,
                backupIdentityHash = "hash-p",
                revisionKey = "rev-p"
            )
        )
        // Must NOT be included in getRowsNeedingConsolidation()
        assertTrue(dao.getRowsNeedingConsolidation().isEmpty())

        // Insert two active duplicates for Camera1
        val activeCanonical = "path:/sdcard/Camera1/new.jpg"
        dao.insert(
            AutomaticUploadQueueEntry(
                identityKey = "act-1",
                sourceFolder = "Camera1",
                sourceUri = null,
                sourcePath = "/sdcard/Camera1/new.jpg",
                fileName = "new.jpg",
                mimeType = "image/jpeg",
                size = 1000,
                lastModified = 2000L,
                targetFolderId = "folder",
                status = QueueStatus.PENDING,
                createdAt = 10L,
                logicalSourceKey = activeCanonical,
                backupIdentityHash = "hash-a",
                revisionKey = "rev-a"
            )
        )
        dao.insert(
            AutomaticUploadQueueEntry(
                identityKey = "act-2",
                sourceFolder = "Camera1",
                sourceUri = null,
                sourcePath = "/sdcard/Camera1/new.jpg",
                fileName = "new.jpg",
                mimeType = "image/jpeg",
                size = 1000,
                lastModified = 2000L,
                targetFolderId = "folder",
                status = QueueStatus.PENDING,
                createdAt = 20L,
                logicalSourceKey = activeCanonical,
                backupIdentityHash = "hash-a",
                revisionKey = "rev-a"
            )
        )

        val suppressed = manager.consolidateQueue(db)
        assertEquals(1, suppressed)
        assertEquals(QueueStatus.PAUSED_SOURCE_REMOVED, dao.findByIdentity("paused-1")?.status)
        assertEquals(1, dao.pendingCount())
        assertEquals(1, dao.suppressedDuplicateCount())
    }
}
