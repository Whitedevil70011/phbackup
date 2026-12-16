package com.example.drivesyncfix

import com.google.api.client.googleapis.json.GoogleJsonResponseException
import com.google.api.client.http.HttpHeaders
import com.google.api.client.http.HttpResponseException
import com.google.api.client.googleapis.json.GoogleJsonError
import org.junit.Assert.*
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CancellationException

class SyncPolicyTest {
    private fun error(status: Int, reason: String) = GoogleJsonResponseException(
        HttpResponseException.Builder(status,"error",HttpHeaders()), GoogleJsonError().apply { errors = listOf(GoogleJsonError.ErrorInfo().apply { this.reason = reason }) })
    @Test fun transientNetworkAndServerFailuresRetryButAreBounded() {
        for (e in listOf(IOException("connection lost"), error(503,"backendError"), error(429,"rateLimitExceeded"), error(403,"userRateLimitExceeded"))) {
            assertTrue(SyncPolicy.retry(e,0)); assertTrue(SyncPolicy.retry(e,2)); assertFalse(SyncPolicy.retry(e,3))
        }
    }
    @Test fun cancellationMissingFilesAndDeniedAccessDoNotRetry() {
        for (e in listOf(CancellationException(), FileNotFoundException(), SecurityException(),error(403,"insufficientFilePermissions"),error(401,"authError"))) {
            assertFalse(SyncPolicy.retry(e,0))
        }
    }
    @Test fun unchangedNameSizeAndTimestampKeepFastSkip() {
        assertTrue(SyncPolicy.skip("id",10,100,10,100,false))
        assertTrue(SyncPolicy.skip("id",10,100,null,null,false))
    }
    @Test fun knownModificationOrForceMustNotBeSkipped() {
        assertFalse(SyncPolicy.skip("id",10,101,10,100,false))
        assertFalse(SyncPolicy.skip("id",11,100,10,100,false))
        assertFalse(SyncPolicy.skip(null,10,100,10,100,false))
        assertFalse(SyncPolicy.skip("id",10,100,10,100,true))
    }
    @Test fun invalidIntervalsFallBackToSupportedValue() {
        assertEquals(24,SyncScheduler.interval(0)); assertEquals(24,SyncScheduler.interval(-1))
        for (hour in listOf(1,3,6,12,24)) assertEquals(hour,SyncScheduler.interval(hour))
    }
}
