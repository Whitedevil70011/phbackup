package com.example.drivesyncfix

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.*

class CancelSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try { SyncScheduler(context).cancelActive() }
            catch (e: Exception) {
                if (e is CancellationException) throw e
                context.getSharedPreferences(SyncScheduler.PREFS, Context.MODE_PRIVATE).edit().putString("schedule_error", "Could not cancel: ${SyncPolicy.message(e)}").commit()
            }
            finally { pending.finish() }
        }
    }
}
