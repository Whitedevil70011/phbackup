package com.example.drivesyncfix

import android.app.Application
import kotlinx.coroutines.*

class SyncDriveApp : Application() {
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    lateinit var automaticBackupManager: AutomaticBackupManager
        private set
    override fun onCreate() {
        super.onCreate()
        ThemeManager.applyTheme(this)
        automaticBackupManager = AutomaticBackupManager(this)
        syncScope.launch {
            try { SyncScheduler(this@SyncDriveApp).reconcile() }
            catch (e: Exception) {
                if (e is CancellationException) throw e
                getSharedPreferences(SyncScheduler.PREFS, MODE_PRIVATE).edit().putString("schedule_error", SyncPolicy.message(e)).commit()
            }
        }
        if (automaticBackupManager.enabled()) automaticBackupManager.start()
    }
}
