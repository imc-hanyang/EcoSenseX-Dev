package com.example.healthdatacollector.health

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.healthdatacollector.background.BoundSession
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class HealthPending(val key: String, val type: String, val version: Long, val delete: Boolean, val body: String)
class HealthStore(c: Context): SQLiteOpenHelper(c, File(c.noBackupFilesDir, "samsung-health-import.sqlite").absolutePath, null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE settings (k TEXT PRIMARY KEY, v TEXT NOT NULL)")
        db.execSQL("CREATE TABLE records (uid TEXT NOT NULL, k TEXT NOT NULL, type TEXT NOT NULL, rid TEXT NOT NULL, hash TEXT NOT NULL, version INTEGER NOT NULL, pending INTEGER NOT NULL, deleted INTEGER NOT NULL, body TEXT NOT NULL, PRIMARY KEY(uid,k))")
        createPreview(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) { if(old < 2) createPreview(db) }
    fun setting(uid: String, key: String): String? = readableDatabase.rawQuery("SELECT v FROM settings WHERE k=?", arrayOf("$uid:$key")).use { if(it.moveToFirst()) it.getString(0) else null }
    fun save(uid: String, key: String, value: String) {
        writableDatabase.insertWithOnConflict("settings", null, ContentValues().apply { put("k", "$uid:$key"); put("v", value) }, SQLiteDatabase.CONFLICT_REPLACE)
    }
    fun enabled(uid: String) = setting(uid, "import-consent-v1") == "yes"
    fun export(uid: String) = setting(uid, "health-export-consent-v1") == "yes"
    fun selected(uid: String): Set<String> = setting(uid, "selected")?.split(',')?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
    fun choose(uid: String, values: Set<String>) = save(uid, "selected", values.sorted().joinToString(","))
    fun token(uid: String, type: String) = setting(uid, "token:$type")
    fun token(uid: String, type: String, value: String) = save(uid, "token:$type", value)
    fun pending(uid: String, allowed: Set<String>): List<HealthPending> {
        if(allowed.isEmpty())return emptyList()
        val placeholders=allowed.joinToString(","){"?"}
        return readableDatabase.rawQuery("SELECT k,type,version,deleted,body FROM records WHERE uid=? AND pending=1 AND type IN ($placeholders) ORDER BY version,k LIMIT 10", (listOf(uid)+allowed.toList()).toTypedArray()).use { q ->
            buildList { while(q.moveToNext()) add(HealthPending(q.getString(0),q.getString(1),q.getLong(2),q.getInt(3)==1,q.getString(4))) }
        }
    }
    fun pendingCount(uid: String): Long = readableDatabase.rawQuery("SELECT count(*) FROM records WHERE uid=? AND pending=1",arrayOf(uid)).use { it.moveToFirst();it.getLong(0) }
    fun acknowledge(uid: String, item: HealthPending) {
        writableDatabase.execSQL("UPDATE records SET pending=0,body='' WHERE uid=? AND k=? AND version=?", arrayOf(uid,item.key,item.version))
    }
    fun status(uid: String, message: String) = save(uid,"status",message)
    fun status(uid: String) = setting(uid,"status") ?: "Health import not started"
    private fun createPreview(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS health_preview (uid TEXT NOT NULL,k TEXT NOT NULL,type TEXT NOT NULL,rid TEXT NOT NULL,at INTEGER NOT NULL,summary TEXT NOT NULL,PRIMARY KEY(uid,k))")
        db.execSQL("CREATE INDEX IF NOT EXISTS health_preview_latest ON health_preview(uid,type,at)")
    }
    private fun stagePreview(db: SQLiteDatabase, uid: String, key: String, type: String, rid: String, body: JSONObject) {
        val d=body.getJSONObject("data")
        var at=body.getLong("endUtcMillis")
        val summary: String = when(type) {
            "heart_rate" -> {
                val samples=d.optJSONArray("samples")
                var latest: JSONObject?=null
                if(samples!=null) for(i in 0 until samples.length()) {
                    val item=samples.getJSONObject(i)
                    if(latest==null || item.getLong("timeUtcMillis")>latest!!.getLong("timeUtcMillis")) latest=item
                }
                val sample=latest
                if(sample==null) {
                    db.delete("health_preview","uid=? AND k=?",arrayOf(uid,key));return
                }
                at=sample.getLong("timeUtcMillis")
                "${sample.getLong("bpm")} bpm"
            }
            "steps" -> "${d.getLong("count")} steps in source interval ${java.time.Instant.ofEpochMilli(body.getLong("startUtcMillis"))} – ${java.time.Instant.ofEpochMilli(at)} (not a daily total)"
            "sleep" -> "Sleep session ${java.time.Instant.ofEpochMilli(body.getLong("startUtcMillis"))} – ${java.time.Instant.ofEpochMilli(at)} (session interval, not calculated time asleep)"
            "exercise" -> "Exercise type ${d.getInt("exerciseType")}; session ended ${java.time.Instant.ofEpochMilli(at)}"
            else -> return
        }
        db.insertWithOnConflict("health_preview",null,ContentValues().apply {
            put("uid",uid);put("k",key);put("type",type);put("rid",rid);put("at",at);put("summary",summary)
        },SQLiteDatabase.CONFLICT_REPLACE)
    }
    fun previewLines(uid: String, allowed: Set<String>): List<String> = allowed.sorted().map { type ->
        readableDatabase.rawQuery("SELECT at,summary FROM health_preview WHERE uid=? AND type=? ORDER BY at DESC LIMIT 1",arrayOf(uid,type)).use { q ->
            if(q.moveToFirst()) "$type: ${q.getString(1)}\nMeasurement/session time: ${java.time.Instant.ofEpochMilli(q.getLong(0))}"
            else "$type: no imported record available yet"
        }
    }
    private fun stage(db: SQLiteDatabase, uid: String, key: String, type: String, rid: String, body: String, deleted: Boolean) {
        val hash = digest(if(deleted) "deleted" else body)
        val previous = db.rawQuery("SELECT hash,version FROM records WHERE uid=? AND k=?", arrayOf(uid,key)).use { if(it.moveToFirst()) it.getString(0) to it.getLong(1) else null }
        if(previous?.first == hash) return
        db.insertWithOnConflict("records",null,ContentValues().apply {
            put("uid",uid);put("k",key);put("type",type);put("rid",rid);put("hash",hash)
            put("version",(previous?.second ?: 0L)+1L);put("pending",1);put("deleted",if(deleted)1 else 0);put("body",body)
        },SQLiteDatabase.CONFLICT_REPLACE)
    }
    fun upsert(s: BoundSession, type: String, rid: String, parts: List<JSONObject>) {
        val db=writableDatabase;db.beginTransaction()
        try {
            val existing= db.rawQuery("SELECT k FROM records WHERE uid=? AND type=? AND rid=?",arrayOf(s.uid,type,rid)).use { q -> buildList { while(q.moveToNext())add(q.getString(0)) } }
            val current=mutableSetOf<String>()
            parts.forEachIndexed { index, body ->
                val key=digest("${s.uid}:$type:$rid:$index");current.add(key)
                val text=body.toString();check(text.toByteArray().size<300_000) { "Health record part too large" }
                stage(db,s.uid,key,type,rid,text,false)
                stagePreview(db,s.uid,key,type,rid,body)
            }
            (existing-current).forEach {
                stage(db,s.uid,it,type,rid,"",true)
                db.delete("health_preview","uid=? AND k=?",arrayOf(s.uid,it))
            }
            val used=db.rawQuery("SELECT coalesce(sum(length(body)),0) FROM records WHERE pending=1",null).use { it.moveToFirst();it.getLong(0) }
            check(used<=20L*1024*1024) { "Health pending queue full; import paused before advancing checkpoint" }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun deletion(uid: String,type: String,rid: String) {
        val db=writableDatabase;db.beginTransaction()
        try {
            val keys=db.rawQuery("SELECT k FROM records WHERE uid=? AND type=? AND rid=?",arrayOf(uid,type,rid)).use { q -> buildList { while(q.moveToNext())add(q.getString(0)) } }
            keys.forEach { stage(db,uid,it,type,rid,"",true) }
            db.delete("health_preview","uid=? AND type=? AND rid=?",arrayOf(uid,type,rid))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    companion object {
        fun digest(text: String)=MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString(""){"%02x".format(it.toInt() and 255)}
    }
}
