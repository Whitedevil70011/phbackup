package com.example.drivesyncfix

import android.content.Context
import com.google.api.client.http.HttpHeaders
import com.google.api.services.drive.Drive
import java.io.IOException

class DriveRestoreDownload internal constructor(private val drive: Drive) : RestoreDownload {
    constructor(context: Context) : this(DriveBackupReader.service(context))
    override fun open(file: BackupVerifier.RemoteFile, offset: Long): RestoreDownload.Stream {
        val request = drive.files().get(file.id)
        request.requestHeaders = HttpHeaders().setRange("bytes=$offset-")
        val response = request.executeMedia()
        try {
            val (start, total) = when (response.statusCode) {
                200 -> 0L to (file.size ?: throw IOException("Drive file size is unavailable"))
                206 -> {
                    val range = Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(response.headers.contentRange.orEmpty())
                        ?: throw IOException("Drive returned an invalid Content-Range")
                    val start = range.groupValues[1].toLong()
                    val end = range.groupValues[2].toLong()
                    val total = range.groupValues[3].toLong()
                    if (start != offset || end < start || end >= total) throw IOException("Drive returned an unexpected byte range")
                    start to total
                }
                else -> throw IOException("Unexpected Drive download response ${response.statusCode}")
            }
            return RestoreDownload.Stream(response.content, start, total) { response.disconnect() }
        } catch (e: Exception) { response.disconnect(); throw e }
    }
}
