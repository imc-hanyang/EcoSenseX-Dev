package com.example.healthdatacollector.settings

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

class ConsentPreferences(context: Context) {
    private val directory = File(context.noBackupFilesDir, "consent-settings").apply { mkdirs() }
    private fun file(uid: String): AtomicFile {
        require(uid.isNotBlank())
        val project = com.google.firebase.FirebaseApp.getInstance().options.projectId.orEmpty()
        val name = MessageDigest.getInstance("SHA-256").digest("$project:$uid".toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return AtomicFile(File(directory, "$name.json"))
    }
    private fun read(uid: String): JSONObject = try {
        file(uid).openRead().bufferedReader().use { JSONObject(it.readText()) }
    } catch (_: Exception) { JSONObject() }
    fun collectionAllowed(uid: String): Boolean = synchronized(lock) {
        val d = read(uid)
        d.optString("collectionVersion") == COLLECTION_VERSION && d.optBoolean("collection", false)
    }
    fun exportAllowed(uid: String): Boolean = synchronized(lock) {
        val d = read(uid)
        d.optString("exportVersion") == EXPORT_VERSION && d.optBoolean("export", false)
    }
    fun saveCollection(uid: String, value: Boolean) = save(uid, "collection", COLLECTION_VERSION, value)
    fun saveExport(uid: String, value: Boolean) = save(uid, "export", EXPORT_VERSION, value)
    private fun save(uid: String, key: String, version: String, value: Boolean) = synchronized(lock) {
        val d = read(uid).put(key, value).put("${key}Version", version)
            .put("${key}UpdatedAtMillis", System.currentTimeMillis())
        val f = file(uid); val stream = f.startWrite()
        try { stream.write(d.toString().toByteArray()); f.finishWrite(stream) }
        catch (e: Exception) { f.failWrite(stream); throw e }
    }
    companion object {
        const val COLLECTION_VERSION = "background-phone-collection-v2"
        const val EXPORT_VERSION = "automatic-firestore-export-v2"
        private val lock = Any()
    }
}
