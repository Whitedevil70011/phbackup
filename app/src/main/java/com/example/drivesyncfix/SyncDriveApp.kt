package com.example.drivesyncfix

import android.app.Application
import kotlinx.coroutines.*

class SyncDriveApp : Application() {
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override fun onCreate() {
        super.onCreate()
        ThemeManager.applyTheme(this)
        syncScope.launch {
            try { SyncScheduler(this@SyncDriveApp).reconcile() }
            catch (e: Exception) {
                if (e is CancellationException) throw e
                getSharedPreferences(SyncScheduler.PREFS, MODE_PRIVATE).edit().putString("schedule_error", SyncPolicy.message(e)).commit()
            }
        }
    }
}
