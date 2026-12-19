package com.example.drivesyncfix

import android.content.Context
import android.os.Build
import java.io.File
import java.util.UUID

class DeviceIdentityManager(context: Context) {
    private val identityFile = File(context.noBackupFilesDir, "photobackup_device_identity.txt")

    fun getOrCreateUuid(): String {
        identityFile.parentFile?.mkdirs()
        val existing = runCatching { identityFile.readText().trim() }.getOrNull()
        if (existing != null) {
            runCatching { UUID.fromString(existing) }
                .getOrNull()
                ?.let { return existing }
        }
        val created = UUID.randomUUID().toString()
        identityFile.writeText(created)
        return created
    }

    fun deviceLabel(): String {
        val manufacturer = sanitize(Build.MANUFACTURER)
        val model = sanitize(Build.MODEL)
        return if (manufacturer.isBlank()) model.ifBlank { "Phone" } else "$manufacturer $model".trim()
    }

    fun folderName(uuid: String): String {
        val label = sanitize(deviceLabel()).replace(Regex("\\s+"), "_")
        return "PhotoBackup_${label}_${uuid.take(8)}"
    }

    fun shortUuid(uuid: String): String = uuid.take(8)

    private fun sanitize(value: String): String =
        value.trim()
            .replace(Regex("[^A-Za-z0-9_-]+"), "_")
            .trim('_')
            .take(40)
}
