package com.example.drivesyncfix

import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CancellationException

class SyncCancellationTest {
    @Test fun cancellationDisconnectsAlreadyOpenRequests() {
        var disconnected = false
        val connection = object : HttpURLConnection(URL("https://example.test")) {
            override fun connect() {}
            override fun disconnect() { disconnected = true }
            override fun usingProxy() = false
        }
        val token = SyncCancellation()
        token.track(connection); token.cancel()
        assertTrue(disconnected)
        try { token.check(); fail() } catch (_: CancellationException) { }
    }
    @Test fun cancelledTokenCannotStartAnotherConnectionOrRetrySleep() {
        val token = SyncCancellation(); token.cancel()
        try { token.factory.openConnection(URL("https://example.test")); fail() } catch (_: CancellationException) { }
        try { token.pause(10_000); fail() } catch (_: CancellationException) { }
    }
}
