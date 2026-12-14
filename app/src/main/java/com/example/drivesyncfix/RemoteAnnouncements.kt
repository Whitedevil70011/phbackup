package com.example.drivesyncfix

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/** Public, optional notices. No Google tokens, device IDs or backup details are sent. */
object RemoteAnnouncements {
    private const val SOURCE = "https://raw.githubusercontent.com/adityakumar027/Sync-Drive/main/announcements.json"
    private const val MAX_BYTES = 64 * 1024
    data class Notice(val id: String, val title: String, val message: String, val updateUrl: String?)

    fun parse(json: JSONObject, version: Long): Notice? {
        if (!json.optBoolean("enabled", false)) return null
        if (version < json.optLong("minVersionCode", 1) || version > json.optLong("maxVersionCode", Long.MAX_VALUE)) return null
        val id = json.optString("id").trim().take(100)
        val title = json.optString("title").trim().take(120)
        val message = json.optString("message").trim().take(4000)
        if (id.isEmpty() || title.isEmpty() || message.isEmpty()) return null
        val url = json.optString("updateUrl").takeIf { isReleaseUrl(it) }
        return Notice(id, title, message, url)
    }

    fun isReleaseUrl(value: String): Boolean = runCatching {
        val uri = URI(value)
        uri.scheme == "https" && uri.host == "github.com" && uri.port == -1 && uri.userInfo == null &&
            (uri.path == "/adityakumar027/Sync-Drive/releases" || uri.path.startsWith("/adityakumar027/Sync-Drive/releases/"))
    }.getOrDefault(false)

    fun fetch(context: Context): Notice? {
        val connection = URL(SOURCE).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 6000
            connection.readTimeout = 6000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            if (connection.responseCode != 200) return null
            val bytes = connection.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (output.size() <= MAX_BYTES) {
                    val count = input.read(buffer, 0, minOf(buffer.size, MAX_BYTES + 1 - output.size()))
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            if (bytes.size > MAX_BYTES) return null
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val version = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
            parse(JSONObject(String(bytes, Charsets.UTF_8)), version)
        } finally { connection.disconnect() }
    }
}
