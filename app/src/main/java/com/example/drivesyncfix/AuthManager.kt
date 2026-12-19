package com.example.drivesyncfix

import android.accounts.Account
import android.content.Context
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks

object AuthManager {
    const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.file"
    data class SignedInAccount(val email: String)
    class AuthorizationRequiredException(message: String = "Google Drive authorization is required") : IllegalStateException(message)

    private const val PREFS = "photobackup_auth"
    private const val KEY_EMAIL = "signed_in_email"
    @Volatile private var cachedAccessToken: String? = null

    fun getLastSignedInAccount(context: Context): SignedInAccount? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_EMAIL, null)
            ?.takeIf { it.isNotBlank() }?.let(::SignedInAccount)

    @Synchronized
    fun setSignedInAccount(context: Context, email: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = prefs.getString(KEY_EMAIL, null)
        if (previous != null && previous != email) {
            cachedAccessToken = null
            prefs.edit().remove("drive_authorized").apply()
        }
        prefs.edit().putString(KEY_EMAIL, email).apply()
    }

    fun markDriveAuthorized(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("drive_authorized", true).apply()
    }

    fun isDriveAuthorized(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("drive_authorized", false)

    fun clearCachedAccessToken() { cachedAccessToken = null }
    fun cacheAccessToken(token: String) { cachedAccessToken = token }

    fun getFreshAccessToken(context: Context): String {
        cachedAccessToken?.let { return it }
        val account = getLastSignedInAccount(context)?.email ?: throw IllegalStateException("No signed-in Google account")
        val result = Tasks.await(Identity.getAuthorizationClient(context).authorize(authorizationRequest(context)))
        if (result.hasResolution()) throw AuthorizationRequiredException()
        val token = result.accessToken ?: throw AuthorizationRequiredException("Google did not return a Drive access token")
        cachedAccessToken = token
        markDriveAuthorized(context)
        return token
    }

    fun refreshAccessToken(context: Context): String {
        clearCachedAccessToken()
        return getFreshAccessToken(context)
    }

    fun authorizationRequest(context: Context): AuthorizationRequest {
        val account = getLastSignedInAccount(context)?.email ?: throw IllegalStateException("No signed-in Google account")
        return AuthorizationRequest.builder()
            .setAccount(Account(account, "com.google"))
            .setRequestedScopes(listOf(Scope(DRIVE_SCOPE)))
            .build()
    }

    fun handleAuthorizationResult(context: Context, result: AuthorizationResult) {
        val token = result.accessToken ?: throw AuthorizationRequiredException("Google did not return a Drive access token")
        cacheAccessToken(token)
        markDriveAuthorized(context)
    }
}
