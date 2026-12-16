package com.example.drivesyncfix

import com.google.api.client.http.javanet.ConnectionFactory
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Disconnect active network requests when WorkManager stops a sync, including blocked HTTP reads. */
class SyncCancellation(private val checkpoint: () -> Unit = {}) {
    private val cancelled = AtomicBoolean(false)
    private val connections = Collections.synchronizedMap(WeakHashMap<HttpURLConnection, Boolean>())
    fun check() { if (cancelled.get()) throw CancellationException("Sync cancelled"); checkpoint() }
    internal fun track(connection: HttpURLConnection): HttpURLConnection {
        check()
        connections[connection] = true
        if (cancelled.get()) { connection.disconnect(); check() }
        return connection
    }
    val factory = ConnectionFactory { url: URL -> check(); track(url.openConnection() as HttpURLConnection) }
    fun cancel() {
        cancelled.set(true)
        val active = synchronized(connections) { connections.keys.toList() }
        active.forEach { runCatching { it.disconnect() } }
    }
    fun pause(milliseconds: Long) {
        var remaining = milliseconds
        while (remaining > 0) {
            check()
            val step = minOf(remaining, 50L)
            try { Thread.sleep(step) } catch (_: InterruptedException) { throw CancellationException("Sync interrupted") }
            remaining -= step
        }
        check()
    }
}
