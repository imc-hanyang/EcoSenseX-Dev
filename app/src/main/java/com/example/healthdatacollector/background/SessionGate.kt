package com.example.healthdatacollector.background

import android.content.Context
import android.util.AtomicFile
import com.example.healthdatacollector.settings.ConsentPreferences
import com.google.firebase.auth.FirebaseAuth
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class BoundSession(val uid: String, val pid: String, val epoch: String)

object SessionGate {
    @Volatile var exportSuspended = false
    private fun file(c: Context) = AtomicFile(File(c.noBackupFilesDir, "background-active-session.json"))
    @Synchronized fun read(c: Context): BoundSession? = try {
        file(c).openRead().bufferedReader().use {
            val j = JSONObject(it.readText())
            if (j.optString("project") != com.google.firebase.FirebaseApp.getInstance().options.projectId.orEmpty()) null
            else BoundSession(j.getString("uid"), j.getString("pid"), j.getString("epoch"))
        }
    } catch (_: Exception) { null }
    @Synchronized fun activate(c: Context, uid: String, pid: String): BoundSession {
        check(FirebaseAuth.getInstance().currentUser?.uid == uid)
        val prior = read(c)
        if (prior?.uid == uid && prior.pid == pid) return prior
        val s = BoundSession(uid, pid, UUID.randomUUID().toString())
        val j = JSONObject().put("uid", uid).put("pid", pid).put("epoch", s.epoch)
            .put("project", com.google.firebase.FirebaseApp.getInstance().options.projectId.orEmpty())
        val f = file(c); val stream = f.startWrite()
        try { stream.write(j.toString().toByteArray()); f.finishWrite(stream) }
        catch (e: Exception) { f.failWrite(stream); throw e }
        return s
    }
    @Synchronized fun clear(c: Context) { file(c).delete() }
    fun valid(c: Context, s: BoundSession): Boolean = read(c) == s &&
        FirebaseAuth.getInstance().currentUser?.uid == s.uid
    fun canExport(c: Context, s: BoundSession): Boolean = !exportSuspended && valid(c, s) && ConsentPreferences(c).exportAllowed(s.uid)
}
