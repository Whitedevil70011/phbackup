package com.example.drivesyncfix

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.*
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.testing.SynchronousExecutor
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28,34], application=Application::class, shadows=[SyncSchedulerTest.PhoneEnvironment::class])
class SyncSchedulerTest {
    // Robolectric 4.13 does not shadow this API; its Android 14 implementation has no mounted phone volume.
    @org.robolectric.annotation.Implements(android.os.Environment::class)
    class PhoneEnvironment : org.robolectric.shadows.ShadowEnvironment() {
        companion object {
            @JvmStatic @org.robolectric.annotation.Implementation(minSdk=30)
            fun isExternalStorageManager() = false
        }
    }
    private lateinit var context: Context
    private lateinit var manager: WorkManager
    private lateinit var scheduler: SyncScheduler
    private val uploads = ConcurrentHashMap<UUID, ControlledUpload>()
    class ControlledUpload(context: Context, params: WorkerParameters) : ListenableWorker(context,params) {
        val result = SettableFuture.create<Result>()
        override fun startWork(): ListenableFuture<Result> = result
    }
    @Before fun setUp() {
        context=ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(SyncScheduler.PREFS,Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(SyncRunStore.PREFS,Context.MODE_PRIVATE).edit().clear().commit()
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? {
                return if (workerClassName == SyncWorker::class.java.name) ControlledUpload(appContext,workerParameters).also { uploads[it.id]=it } else null
            }
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(context,Configuration.Builder().setWorkerFactory(factory).setExecutor(SynchronousExecutor()).build())
        manager=WorkManager.getInstance(context); scheduler=SyncScheduler(context,manager)
    }
    @After fun cleanUp() { manager.cancelAllWork().result.get(); WorkManagerTestInitHelper.closeWorkDatabase() }
    private fun active(name: String) = manager.getWorkInfosForUniqueWork(name).get().filter { !it.state.isFinished }
    private fun beginUpload() : WorkInfo {
        val info=active(SyncScheduler.UPLOAD).single()
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(info.id)
        return manager.getWorkInfoById(info.id).get()
    }
    @Test fun cancelRunningAutomaticSyncPreservesFutureSchedule() = runBlocking {
        scheduler.configure(1,false)
        assertTrue(scheduler.enqueue("periodic"))
        val work=beginUpload(); assertEquals(WorkInfo.State.RUNNING,work.state)
        scheduler.cancelActive()
        assertEquals(WorkInfo.State.CANCELLED,manager.getWorkInfoById(work.id).get().state)
        assertTrue(scheduler.enabled); assertEquals(1,active(SyncScheduler.PERIODIC).size)
        assertTrue(uploads.getValue(work.id).isStopped)
    }
    @Test fun nextPeriodicTickCanQueueANewUploadAfterCancellation() = runBlocking {
        scheduler.configure(1,false); scheduler.enqueue("periodic")
        val first=beginUpload(); scheduler.cancelActive()
        assertTrue(scheduler.enqueue("periodic"))
        assertNotEquals(first.id,active(SyncScheduler.UPLOAD).single().id)
    }
    @Test fun simultaneousManualAndPeriodicRequestsCreateOnlyOneUpload() = runBlocking {
        scheduler.configure(1,false)
        val result=(0 until 10).map { index -> async(Dispatchers.Default) { scheduler.enqueue(if(index%2==0) "manual" else "periodic") } }.awaitAll()
        assertEquals(1,result.count { it }); assertEquals(1,active(SyncScheduler.UPLOAD).size)
    }
    @Test fun disablingScheduleCancelsAutomaticUploadAndTrigger() = runBlocking {
        scheduler.configure(1,false); scheduler.enqueue("periodic"); val work=beginUpload()
        scheduler.disable()
        assertFalse(scheduler.enabled); assertTrue(active(SyncScheduler.PERIODIC).isEmpty())
        assertEquals(WorkInfo.State.CANCELLED,manager.getWorkInfoById(work.id).get().state)
    }
    @Test fun disablingScheduleDoesNotCancelManualUpload() = runBlocking {
        scheduler.configure(1,false); scheduler.enqueue("manual"); val work=beginUpload()
        scheduler.disable()
        assertEquals(WorkInfo.State.RUNNING,manager.getWorkInfoById(work.id).get().state)
    }
    @Test fun queuedRetryCanBeCancelledWithoutTurningOffSchedule() = runBlocking {
        scheduler.configure(1,false); scheduler.enqueue("periodic"); val work=beginUpload()
        uploads.getValue(work.id).result.set(ListenableWorker.Result.retry())
        assertEquals(WorkInfo.State.ENQUEUED,manager.getWorkInfoById(work.id).get().state)
        scheduler.cancelActive()
        assertEquals(WorkInfo.State.CANCELLED,manager.getWorkInfoById(work.id).get().state)
        assertTrue(scheduler.enabled)
    }
    @Test fun changingIntervalUpdatesExistingTriggerRatherThanAddingAnother() = runBlocking {
        scheduler.configure(1,false); val first=active(SyncScheduler.PERIODIC).single()
        scheduler.configure(6,true)
        assertEquals(first.id,active(SyncScheduler.PERIODIC).single().id)
        assertEquals(6,scheduler.hours); assertTrue(scheduler.unmetered)
        assertEquals(NetworkType.UNMETERED,active(SyncScheduler.PERIODIC).single().constraints.requiredNetworkType)
    }
    @Test fun upgradingMigratesLegacyPeriodicJobAndKeepsSavedSettings() = runBlocking {
        val legacy=PeriodicWorkRequestBuilder<SyncWorker>(3,TimeUnit.HOURS).setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        manager.enqueueUniquePeriodicWork(SyncScheduler.LEGACY_PERIODIC,ExistingPeriodicWorkPolicy.KEEP,legacy).result.get()
        scheduler.prefs.edit().putBoolean(SyncScheduler.ENABLED,true).putInt(SyncScheduler.INTERVAL,3).commit()
        scheduler.reconcile()
        assertEquals(WorkInfo.State.CANCELLED,manager.getWorkInfoById(legacy.id).get().state)
        assertEquals(1,active(SyncScheduler.PERIODIC).size); assertEquals(3,scheduler.hours)
        val id=active(SyncScheduler.PERIODIC).single().id
        scheduler.reconcile(); assertEquals(id,active(SyncScheduler.PERIODIC).single().id)
    }
    @Test fun enabledPreferencesRepairMissingScheduleOnStartup() = runBlocking {
        scheduler.prefs.edit().putBoolean(SyncScheduler.ENABLED,true).putInt(SyncScheduler.INTERVAL,0).commit()
        scheduler.reconcile()
        assertEquals(24,scheduler.hours); assertEquals(1,active(SyncScheduler.PERIODIC).size)
    }
    @Test fun disabledScheduleCannotEnqueueAutomaticUpload() = runBlocking {
        assertFalse(scheduler.enqueue("periodic")); assertTrue(active(SyncScheduler.UPLOAD).isEmpty())
    }
    @Test fun lastSuccessfulRunSurvivesFailureAndOldRunCannotOverwriteNewRun() {
        val store=SyncRunStore(context)
        store.start("first","manual"); store.finish("first","success","done",1)
        val success=store.prefs.getLong("last_success",0); assertTrue(success>0)
        store.start("second","periodic"); store.finish("first","cancelled","old cancelled")
        assertEquals("running",store.prefs.getString("state",null))
        store.finish("second","failed","Network failed")
        assertEquals(success,store.prefs.getLong("last_success",0))
        assertEquals("Network failed",store.prefs.getString("message",null))
    }
    @Test fun appCancelButtonStopsActualScheduledUploadEvenWhenAccountNeedsAttention() = runBlocking {
        scheduler.configure(1,false); scheduler.enqueue("periodic"); val upload=beginUpload()
        val activity=org.robolectric.Robolectric.buildActivity(MainActivity::class.java).create().start()
        try {
            val button=activity.get().findViewById<android.widget.Button>(R.id.btnSyncNow)
            repeat(100) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                if (button.text.toString() != "Cancel Sync") Thread.sleep(10)
            }
            assertEquals("Cancel Sync",button.text.toString()); assertTrue(button.isEnabled)
            button.performClick()
            repeat(100) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                if (manager.getWorkInfoById(upload.id).get().state != WorkInfo.State.CANCELLED) Thread.sleep(10)
            }
            assertEquals(WorkInfo.State.CANCELLED,manager.getWorkInfoById(upload.id).get().state)
            assertTrue(scheduler.enabled); assertEquals(1,active(SyncScheduler.PERIODIC).size)
        } finally { activity.stop().destroy() }
    }

    @Test fun changingNetworkPolicyRequeuesAutomaticUploadWithNewConstraint() = runBlocking {
        scheduler.configure(1,false); scheduler.enqueue("periodic"); val original=beginUpload()
        scheduler.configure(1,true)
        val old = manager.getWorkInfoById(original.id).get()
        assertTrue(old == null || old.state == WorkInfo.State.CANCELLED) // KEEP may prune the completed chain.
        assertTrue(uploads.getValue(original.id).isStopped)
        val next=active(SyncScheduler.UPLOAD).single()
        assertNotEquals(original.id,next.id)
        assertEquals(NetworkType.UNMETERED,next.constraints.requiredNetworkType)
    }
    @Test fun changingScheduleNetworkDoesNotInterruptExplicitManualUpload() = runBlocking {
        scheduler.configure(1,false); scheduler.enqueue("manual"); val original=beginUpload()
        scheduler.configure(1,true)
        assertEquals(WorkInfo.State.RUNNING,manager.getWorkInfoById(original.id).get().state)
    }

}
