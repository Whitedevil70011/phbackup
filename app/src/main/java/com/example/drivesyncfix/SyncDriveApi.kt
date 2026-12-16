package com.example.drivesyncfix

import android.content.Context
import com.google.api.client.http.*
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.client.util.ExponentialBackOff
import com.google.api.services.drive.Drive

object SyncDriveApi {
    fun create(context: Context, cancellation: SyncCancellation): Drive {
        val transport = NetHttpTransport.Builder().setConnectionFactory(cancellation.factory).build()
        return Drive.Builder(transport, GsonFactory.getDefaultInstance()) { request ->
            request.connectTimeout = 30_000
            request.readTimeout = 30_000
            request.numberOfRetries = 3
            request.headers.authorization = "Bearer ${AuthManager.getFreshAccessToken(context)}"
            request.interceptor = HttpExecuteInterceptor { cancellation.check() }
            val backoff = HttpBackOffUnsuccessfulResponseHandler(ExponentialBackOff.Builder()
                .setInitialIntervalMillis(1000).setMaxIntervalMillis(15_000).setMaxElapsedTimeMillis(60_000).build()).apply {
                setBackOffRequired { response -> response.statusCode == 429 || response.statusCode in 500..599 }
            }
            request.unsuccessfulResponseHandler = HttpUnsuccessfulResponseHandler { req, response, retry ->
                cancellation.check()
                if (response.statusCode == 401 && retry) {
                    req.headers.authorization = "Bearer ${AuthManager.refreshAccessToken(context)}"; true
                } else backoff.handleResponse(req, response, retry)
            }
            request.ioExceptionHandler = HttpIOExceptionHandler { _, retry -> cancellation.check(); retry }
        }.setApplicationName("SyncDrive").build()
    }
}
