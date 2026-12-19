package com.example.drivesyncfix

import android.content.Context
import android.util.Log
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.net.URL
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

class DeviceDriveFolderManager(private val context: Context) {
    data class FolderResult(val id: String, val name: String, val parents: List<String> = emptyList())

    private val prefs = context.getSharedPreferences("photobackup_device_drive", Context.MODE_PRIVATE)
    private val appIdentity = "photobackup"

    fun ensureFolder(account: String, uuid: String, folderName: String): FolderResult {
        val key = accountId(account)
        cachedFolder(key)?.let { cached ->
            val verified = try {
                verifyFolder(cached.id, uuid, folderName)
            } catch (e: IOException) {
                Log.w("DeviceDriveFolder", "Saved folder verification failed: ${e.message}")
                throw e
            }
            saveCachedKey(key, verified.id, verified.name)
            markVerified(account)
            if (verified.name != cached.name) saveCachedKey(key, verified.id, verified.name)
            Log.d("DeviceDriveFolder", "Saved folder verified successfully")
            return verified
        }

        val matches = searchFolders(uuid)
        if (matches.size > 1) {
            val canonical = matches.first()
            saveCachedKey(key, canonical.id, canonical.name)
            throw DuplicateFoldersException(matches)
        }
        matches.singleOrNull()?.let {
            val verified = verifyFolder(it.id, uuid, folderName)
            saveCachedKey(key, verified.id, verified.name)
            markVerified(account)
            Log.d("DeviceDriveFolder", "Search match verified successfully")
            return verified
        }

        val created = createFolder(folderName, uuid)
        try {
            val verified = verifyFolder(created.id, uuid, folderName)
            saveCachedKey(key, verified.id, verified.name)
            markVerified(account)
            Log.d("DeviceDriveFolder", "Created folder verified successfully")
            return verified
        } catch (e: IOException) {
            val retryMatches = searchFolders(uuid)
            retryMatches.firstOrNull()?.let {
                val verified = verifyFolder(it.id, uuid, folderName)
                saveCachedKey(key, verified.id, verified.name)
                markVerified(account)
                Log.d("DeviceDriveFolder", "Created folder found and verified via search")
                return verified
            }
            throw e
        }
    }

    fun getCached(account: String): FolderResult? = cachedFolder(accountId(account))

    fun isVerified(account: String): Boolean =
        prefs.getBoolean("verified_${accountId(account)}", false)

    fun saveCachedAccount(account: String, id: String, name: String) =
        saveCachedKey(accountId(account), id, name)

    private fun markVerified(account: String) {
        prefs.edit().putBoolean("verified_${accountId(account)}", true).apply()
    }

    private fun accountId(account: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(account.trim().lowercase().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(16)
            .also { key ->
                prefs.edit().putString("account_$key", account).apply()
            }

    private fun cachedFolder(key: String): FolderResult? {
        val id = prefs.getString("folder_id_$key", null)?.takeIf { it.isNotBlank() } ?: return null
        val name = prefs.getString("folder_name_$key", null)?.takeIf { it.isNotBlank() } ?: return null
        return FolderResult(id, name)
    }

    private fun saveCachedKey(key: String, id: String, name: String) {
        prefs.edit()
            .putString("folder_id_$key", id)
            .putString("folder_name_$key", name)
            .remove("verified_$key")
            .apply()
    }

    private fun searchFolders(uuid: String): List<FolderResult> {
        val escapedUuid = escapeQuery(uuid)
        val query = "mimeType = 'application/vnd.google-apps.folder' and trashed = false and appProperties has { key='photobackup_device_uuid' and value='$escapedUuid' } and appProperties has { key='photobackup_app' and value='$appIdentity' }"
        val token = AuthManager.getFreshAccessToken(context)
        val found = mutableListOf<FolderResult>()
        var pageToken: String? = null
        do {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val pageUrl = "https://www.googleapis.com/drive/v3/files?pageSize=100&q=$encodedQuery&fields=nextPageToken%2Cfiles(id%2Cname%2CmimeType%2CappProperties%2Cparents)" +
                (pageToken?.let { "&pageToken=${URLEncoder.encode(it, "UTF-8")}" } ?: "")
            val json = request("GET", pageUrl, token)
            val files = json.optJSONArray("files") ?: JSONArray()
            for (i in 0 until files.length()) {
                val file = files.getJSONObject(i)
                if (file.optString("mimeType") == "application/vnd.google-apps.folder" &&
                    file.optJSONObject("appProperties")?.optString("photobackup_device_uuid") == uuid
                ) {
                    found.add(FolderResult(
                        file.getString("id"),
                        file.optString("name"),
                        file.optJSONArray("parents")?.let { parents ->
                            (0 until parents.length()).map { parents.getString(it) }
                        }.orEmpty()
                    ))
                }
            }
            pageToken = json.optString("nextPageToken").takeIf { it.isNotBlank() }
        } while (pageToken != null)
        Log.d("DeviceDriveFolder", "Folder search returned ${found.size} match(es)")
        return found
    }

    fun verifyFolder(id: String, uuid: String, expectedName: String): FolderResult {
        val token = AuthManager.getFreshAccessToken(context)
        val url = "https://www.googleapis.com/drive/v3/files/${URLEncoder.encode(id, "UTF-8")}?fields=id,name,mimeType,parents,trashed,appProperties"
        val json = request("GET", url, token)
        val returnedId = json.optString("id")
        val parents = parseParents(json)
        Log.d("DeviceDriveFolder", "files.get status=success id=$returnedId parents=${parents.joinToString(",")}")
        if (returnedId != id) throw FolderVerificationException("Verified folder ID '$returnedId' does not match saved folder ID '$id'")
        if (json.optString("mimeType") != "application/vnd.google-apps.folder") {
            throw FolderVerificationException("Drive object is not a folder")
        }
        if (json.optString("name") != expectedName) {
            throw FolderVerificationException("Folder name mismatch: expected '$expectedName'")
        }
        if (json.optBoolean("trashed", false)) {
            throw FolderVerificationException("Saved folder is trashed")
        }
        val appProperties = json.optJSONObject("appProperties")
        if (appProperties == null ||
            appProperties.optString("photobackup_app") != appIdentity ||
            appProperties.optString("photobackup_device_uuid") != uuid
        ) {
            throw FolderVerificationException("Folder appProperties do not match this device")
        }

        val rootMatches = searchRootFolder(expectedName)
        val exactMatch = rootMatches.any { it.id == id }
        Log.d("DeviceDriveFolder", "My Drive root search id=$id matches=${rootMatches.map { it.id }} exactMatch=$exactMatch")
        if (!exactMatch) {
            throw FolderVerificationException(
                if (rootMatches.isEmpty()) "Saved folder was not found directly under My Drive root"
                else "Saved folder ID '$id' was not found in the My Drive root name matches"
            )
        }
        val matched = rootMatches.first { it.id == id }
        if (matched.name != expectedName ||
            matched.mimeType != "application/vnd.google-apps.folder" ||
            matched.appIdentity != appIdentity ||
            matched.appPropertiesUuid != uuid
        ) {
            throw FolderVerificationException("My Drive root search result metadata does not match this device")
        }
        Log.d("DeviceDriveFolder", "Folder verification passed id=$id")
        return FolderResult(matched.id, matched.name, matched.parents)
    }

    private data class RootFolderResult(
        val id: String,
        val name: String,
        val mimeType: String,
        val parents: List<String>,
        val appIdentity: String?,
        val appPropertiesUuid: String?
    )

    private fun searchRootFolder(name: String): List<RootFolderResult> {
        val escapedName = escapeQuery(name)
        val query = "name = '$escapedName' and mimeType = 'application/vnd.google-apps.folder' and trashed = false and 'root' in parents"
        val token = AuthManager.getFreshAccessToken(context)
        val found = mutableListOf<RootFolderResult>()
        var pageToken: String? = null
        do {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val pageUrl = "https://www.googleapis.com/drive/v3/files?pageSize=100&q=$encodedQuery&fields=nextPageToken%2Cfiles(id%2Cname%2CmimeType%2Cparents%2Ctrashed%2CappProperties)" +
                (pageToken?.let { "&pageToken=${URLEncoder.encode(it, "UTF-8")}" } ?: "")
            val json = request("GET", pageUrl, token)
            val files = json.optJSONArray("files") ?: JSONArray()
            for (i in 0 until files.length()) {
                val file = files.getJSONObject(i)
                found.add(RootFolderResult(
                    file.optString("id"),
                    file.optString("name"),
                    file.optString("mimeType"),
                    parseParents(file),
                    file.optJSONObject("appProperties")?.optString("photobackup_app"),
                    file.optJSONObject("appProperties")?.optString("photobackup_device_uuid")
                ))
            }
            pageToken = json.optString("nextPageToken").takeIf { it.isNotBlank() }
        } while (pageToken != null)
        Log.d("DeviceDriveFolder", "My Drive root-folder search returned ${found.size} match(es)")
        return found
    }

    private fun parseParents(json: JSONObject): List<String> {
        val parents = json.optJSONArray("parents") ?: return emptyList()
        val result = mutableListOf<String>()
        for (i in 0 until parents.length()) result.add(parents.optString(i))
        return result
    }

    private fun createFolder(name: String, uuid: String): FolderResult {
        val token = AuthManager.getFreshAccessToken(context)
        val metadata = JSONObject()
            .put("name", name)
            .put("mimeType", "application/vnd.google-apps.folder")
            .put("parents", JSONArray().put("root"))
            .put("appProperties", JSONObject()
                .put("photobackup_app", appIdentity)
                .put("photobackup_device_uuid", uuid)
            )
        val json = request("POST", "https://www.googleapis.com/drive/v3/files?fields=id,name,mimeType,appProperties,parents", token, metadata)
        val id = json.optString("id").takeIf { it.isNotBlank() } ?: throw IOException("Drive returned no folder ID")
        val parents = json.optJSONArray("parents")?.let { array ->
            (0 until array.length()).map { array.getString(it) }
        }.orEmpty()
        return FolderResult(id, json.optString("name").ifBlank { name }, parents)
    }

    private fun request(method: String, urlString: String, token: String, body: JSONObject? = null): JSONObject {
        val connection = URL(urlString).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Accept", "application/json")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                body.toString().byteInputStream(Charsets.UTF_8).use { input ->
                    connection.outputStream.use { output -> input.copyTo(output) }
                }
            }
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            val code = connection.responseCode
            Log.d("DeviceDriveFolder", "Drive API ${method} status=$code")
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val apiMessage = runCatching {
                    JSONObject(text).optJSONObject("error")?.optString("message")
                }.getOrNull()?.takeIf { it.isNotBlank() }
                throw IOException(buildString {
                    append("Drive API HTTP ")
                    append(code)
                    apiMessage?.let { append(": ").append(it) }
                })
            }
            return JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }

    private fun escapeQuery(value: String) = value.replace("\\", "\\\\").replace("'", "\\'")

    class FolderVerificationException(message: String) : IOException(message)
    class DuplicateFoldersException(val folders: List<FolderResult>) :
        IOException("Multiple matching device folders found")
}
