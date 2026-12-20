package com.example.drivesyncfix

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SyncDriveApp : Application() {
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    lateinit var automaticBackupManager: AutomaticBackupManager
        private set

    override fun onCreate() {
        super.onCreate()
        ThemeManager.applyTheme(this)
        automaticBackupManager = AutomaticBackupManager(this)
        syncScope.launch {
            try {
                SyncScheduler(this@SyncDriveApp).reconcile()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                getSharedPreferences(SyncScheduler.PREFS, MODE_PRIVATE)
                    .edit()
                    .putString("schedule_error", SyncPolicy.message(e))
                    .commit()
            }
        }
        // Start automatic backup strictly off the main thread so Application.onCreate()
        // never triggers Room main-thread database access or blocks MainActivity launch.
        if (automaticBackupManager.enabled()) {
            syncScope.launch {
                try {
                    automaticBackupManager.startAsync()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.e("SyncDriveApp", "Automatic backup startup failed safely", e)
                }
            }
        }
    }
}
