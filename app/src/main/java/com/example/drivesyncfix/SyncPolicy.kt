package com.example.drivesyncfix

import com.google.api.client.googleapis.json.GoogleJsonResponseException
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CancellationException

object SyncPolicy {
    const val MAX_RETRIES = 3
    fun transient(error: Throwable): Boolean = when (error) {
        is CancellationException, is FileNotFoundException, is SecurityException -> false
        is GoogleJsonResponseException -> error.statusCode == 429 || error.statusCode in 500..599 ||
            error.statusCode == 403 && error.details?.errors.orEmpty().any { it.reason in setOf("rateLimitExceeded", "userRateLimitExceeded", "backendError") }
        is IOException -> true
        else -> error.javaClass.simpleName == "ForegroundServiceStartNotAllowedException"
    }
    fun retry(error: Throwable, attempts: Int) = attempts < MAX_RETRIES && transient(error)
    fun message(error: Throwable): String = when {
        error.javaClass.simpleName == "ForegroundServiceStartNotAllowedException" ->
            "Android blocked background execution. Allow background activity in App settings, or open the app and tap Sync Now."
        error.javaClass.simpleName.contains("UserRecoverableAuth") || error.message?.contains("No signed-in Google account") == true ->
            "Google sign-in needs attention. Open the app and reconnect your Google account."
        else -> (error.message ?: error.javaClass.simpleName).take(800)
    }
    /** Keep the existing name/size comparison; a known local modification must be uploaded again. */
    fun skip(existingId: String?, size: Long, modified: Long, recordedSize: Long?, recordedModified: Long?, force: Boolean): Boolean =
        !force && existingId != null && (recordedSize == null || recordedSize == size && recordedModified == modified)
}
