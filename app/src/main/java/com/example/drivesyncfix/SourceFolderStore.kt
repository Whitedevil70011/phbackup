package com.example.drivesyncfix

import android.content.Context
import android.util.Log
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class SourceFolder(
    val id: String,
    val name: String,
    val path: String?,
    val uri: String?
) {
    fun displayPath(): String = path?.takeIf { it.isNotBlank() } ?: uri ?: ""
}

class SourceFolderStore(context: Context) {
    private val prefs = context.getSharedPreferences("photobackup_source_folders", Context.MODE_PRIVATE)

    fun load(): MutableList<SourceFolder> {
        val folders = mutableListOf<SourceFolder>()
        val loaded = runCatching {
            val array = JSONArray(prefs.getString("folders", "[]") ?: "[]")
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                folders.add(
                    SourceFolder(
                        id = item.getString("id"),
                        name = item.getString("name"),
                        path = item.optString("path").takeIf { it.isNotBlank() },
                        uri = item.optString("uri").takeIf { it.isNotBlank() }
                    )
                )
            }
        }.onFailure {
            Log.e("SourceFolderStore", "Failed to load saved source folders", it)
        }.isSuccess
        Log.d("SourceFolderStore", "Load completed successfully=$loaded count=${folders.size}")
        return folders
    }

    fun save(folders: List<SourceFolder>): Boolean {
        val array = JSONArray()
        folders.forEach { folder ->
            array.put(JSONObject().apply {
                put("id", folder.id)
                put("name", folder.name)
                put("path", folder.path.orEmpty())
                put("uri", folder.uri.orEmpty())
            })
        }
        val committed = prefs.edit().putString("folders", array.toString()).commit()
        val persistedCount = runCatching {
            JSONArray(prefs.getString("folders", "[]") ?: "[]").length()
        }.getOrDefault(-1)
        Log.d(
            "SourceFolderStore",
            "Save committed=$committed requestedCount=${folders.size} persistedCount=$persistedCount"
        )
        return committed && persistedCount == folders.size
    }

    fun normalizedPath(folder: SourceFolder): String? =
        folder.path?.let { runCatching { File(it).canonicalFile.path }.getOrNull() }

    fun isDuplicateOrChild(selected: SourceFolder, candidate: SourceFolder): Pair<Boolean, String?> {
        val selectedPath = normalizedPath(selected)
        val candidatePath = normalizedPath(candidate)
        if (selectedPath != null && candidatePath != null) {
            val selectedFile = File(selectedPath)
            val candidateFile = File(candidatePath)
            if (selectedPath == candidatePath) return true to "The same folder is already selected."
            if (candidateFile.canonicalPath.startsWith(selectedFile.canonicalPath + File.separator)) {
                return true to "${candidate.name} is already included inside ${selected.name}. You do not need to select it separately."
            }
        }
        if (selected.id == candidate.id) return true to "The same folder is already selected."
        if (selected.uri != null && candidate.uri != null) {
            when (FolderRelationship.externalDocumentRelation(selected.uri, candidate.uri)) {
                FolderRelationship.Relation.SAME -> return true to "The same folder is already selected."
                FolderRelationship.Relation.LEFT_CONTAINS_RIGHT -> return true to "${candidate.name} is already included inside ${selected.name}. You do not need to select it separately."
                else -> {}
            }
        }
        return false to null
    }

    fun candidateContainsSelected(candidate: SourceFolder, selected: SourceFolder): Boolean {
        val candidatePath = normalizedPath(candidate)
        val selectedPath = normalizedPath(selected)
        if (candidatePath != null && selectedPath != null) {
            val candidateFile = File(candidatePath)
            val selectedFile = File(selectedPath)
            if (selectedFile.canonicalPath.startsWith(candidateFile.canonicalPath + File.separator)) return true
        }
        if (candidate.uri != null && selected.uri != null) {
            when (FolderRelationship.externalDocumentRelation(candidate.uri, selected.uri)) {
                FolderRelationship.Relation.RIGHT_CONTAINS_LEFT -> return true
                else -> {}
            }
        }
        return false
    }
}
