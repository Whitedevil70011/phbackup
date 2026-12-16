package com.example.drivesyncfix

import android.content.Context
import org.json.JSONArray
import java.security.MessageDigest

/** Remember automatic destinations per account, exact Drive parent and folder name. */
class DriveFolderChoices(context: Context, private val account: String = AuthManager.getLastSignedInAccount(context)?.email.orEmpty()) {
    private val prefs = context.getSharedPreferences("drive_folder_choices", Context.MODE_PRIVATE)
    private fun key(parent: String, name: String) = MessageDigest.getInstance("SHA-256")
        .digest(JSONArray(listOf(account,parent,name)).toString().toByteArray()).joinToString("") { "%02x".format(it) }
    fun select(parent: String, name: String, ids: List<String>, history: Map<String,Int>): String? {
        if (ids.isEmpty()) return null
        val key=key(parent,name)
        val saved=prefs.getString(key,null)
        val selected=saved?.takeIf { it in ids } ?: ids.sortedWith(compareByDescending<String> { history[it] ?: 0 }.thenBy { it }).first()
        if (saved != selected && (ids.size > 1 || saved != null)) prefs.edit().putString(key,selected).commit()
        return selected
    }
}
