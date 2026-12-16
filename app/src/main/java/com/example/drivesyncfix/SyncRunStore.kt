package com.example.drivesyncfix

import android.content.Context

/** Durable status for completed periodic runs; WorkManager's periodic output is not a run history. */
class SyncRunStore(context: Context) {
    companion object {
        const val PREFS = "sync_run_status"
        private val lock = Any()
    }
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun start(id: String, origin: String) = synchronized(lock) {
        prefs.edit().putString("id", id).putString("origin", origin).putLong("started", System.currentTimeMillis())
            .putLong("finished", 0).putString("state", "running").putString("message", "Scanning and syncing files")
            .putInt("uploaded", 0).putInt("skipped", 0).putInt("failed", 0).commit()
    }
    fun finish(id: String, state: String, message: String, uploaded: Int = 0, skipped: Int = 0, failed: Int = 0) = synchronized(lock) {
        if (prefs.getString("id", null) == id) {
            val edit = prefs.edit().putString("state", state).putString("message", message.take(1000))
                .putLong("finished", System.currentTimeMillis()).putInt("uploaded", uploaded).putInt("skipped", skipped).putInt("failed", failed)
            if (state == "success") edit.putLong("last_success", System.currentTimeMillis())
            edit.commit()
        }
    }
    fun userCancel(id: String) { prefs.edit().putBoolean("cancel_$id", true).commit() }
    fun wasCancelled(id: String) = prefs.getBoolean("cancel_$id", false)
    fun clearCancel(id: String) { prefs.edit().remove("cancel_$id").apply() }
}
