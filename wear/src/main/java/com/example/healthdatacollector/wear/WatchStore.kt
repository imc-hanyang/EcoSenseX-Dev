package com.example.healthdatacollector.wear

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.util.UUID

data class WatchBinding(val peer:String,val token:String,val label:String)
class WatchStore(c:Context):SQLiteOpenHelper(c,File(c.noBackupFilesDir,"live-watch.sqlite").absolutePath,null,2) {
    override fun onCreate(d:SQLiteDatabase){
        d.execSQL("CREATE TABLE meta(k TEXT PRIMARY KEY,v TEXT NOT NULL)")
        d.execSQL("CREATE TABLE samples(id TEXT PRIMARY KEY,token TEXT NOT NULL,sid TEXT NOT NULL,body TEXT NOT NULL,batch TEXT)")
        d.execSQL("CREATE TABLE outbox(id TEXT PRIMARY KEY,token TEXT NOT NULL,body TEXT NOT NULL)")
        d.execSQL("CREATE TABLE IF NOT EXISTS passive_seen(id TEXT PRIMARY KEY,saved INTEGER NOT NULL)")
    }
    override fun onUpgrade(d:SQLiteDatabase,o:Int,n:Int){if(o<2)d.execSQL("CREATE TABLE IF NOT EXISTS passive_seen(id TEXT PRIMARY KEY,saved INTEGER NOT NULL)")}
    fun get(k:String):String?=readableDatabase.rawQuery("SELECT v FROM meta WHERE k=?",arrayOf(k)).use{if(it.moveToFirst())it.getString(0)else null}
    fun put(k:String,v:String){writableDatabase.insertWithOnConflict("meta",null,ContentValues().apply{put("k",k);put("v",v)},SQLiteDatabase.CONFLICT_REPLACE)}
    fun binding():WatchBinding? { return try{val j=JSONObject(get("binding")?:return null);WatchBinding(j.getString("peer"),j.getString("token"),j.getString("label"))}catch(_:Exception){null} }
    fun offer(peer:String,j:JSONObject){put("offer",j.put("peer",peer).toString())}
    fun accept(){
        val j=JSONObject(get("offer")?:error("Request link from phone first"))
        val old=binding()
        check(count()==0L || (old!=null&&old.token==j.getString("token")&&old.peer==j.getString("peer"))){"Unsent data belongs to the previous link. Resume it or explicitly discard locally first."}
        put("binding",j.put("consentVersion","watch-live-measure-v1").put("acceptedAt",System.currentTimeMillis()).toString())
        put("status","Link accepted. Start a short live session.")
    }
    fun forget(){
        val d=writableDatabase;d.beginTransaction()
        try{d.delete("samples",null,null);d.delete("outbox",null,null);d.delete("meta",null,null);d.setTransactionSuccessful()}finally{d.endTransaction()}
    }
    fun count():Long=readableDatabase.rawQuery("SELECT count(*) FROM samples",null).use{it.moveToFirst();it.getLong(0)}
    fun save(b:WatchBinding,sid:String,sample:JSONObject){
        check(binding()==b){"Watch link changed"};check(count()<50_000){"Watch queue full; reconnect phone before recording"}
        writableDatabase.insertOrThrow("samples",null,ContentValues().apply{
            put("id",sample.getString("id"));put("token",b.token);put("sid",sid);put("body",sample.toString())
        })
    }
    fun configurePassive(b:WatchBinding,boot:Int,startNanos:Long) {
        val d=writableDatabase;d.beginTransaction()
        try {
            check(binding()==b)
            if(get("passive.install")==null)put("passive.install",UUID.randomUUID().toString())
            put("passive.token",b.token)
            put("passive.startBoot",boot.toString())
            put("passive.startNanos",startNanos.toString())
            put("passive.sid",UUID.randomUUID().toString())
            put("passive.generation",UUID.randomUUID().toString())
            put("passive.desired","yes")
            put("passive.registered","no")
            put("passive.consentVersion","watch-passive-heart-v2")
            put("passive.acceptedAt",System.currentTimeMillis().toString())
            put("passive.status","Background consent saved; registration queued")
            d.setTransactionSuccessful()
        }finally{d.endTransaction()}
    }
    fun savePassive(b:WatchBinding,sid:String,generation:String,sample:JSONObject):Boolean {
        val d=writableDatabase;d.beginTransaction()
        try {
            if(get("passive.desired")!="yes"||get("passive.generation")!=generation||get("passive.token")!=b.token||binding()!=b)return false
            val id=sample.getString("id")
            val seen=d.rawQuery("SELECT 1 FROM passive_seen WHERE id=? UNION SELECT 1 FROM samples WHERE id=? LIMIT 1",arrayOf(id,id)).use{it.moveToFirst()}
            if(seen){d.setTransactionSuccessful();return false}
            save(b,sid,sample)
            d.insertOrThrow("passive_seen",null,ContentValues().apply{put("id",id);put("saved",System.currentTimeMillis())})
            // Metadata-only deduplication for recent redeliveries. Do not change pending source rows.
            d.execSQL("DELETE FROM passive_seen WHERE saved < ?",arrayOf(System.currentTimeMillis()-7L*24*60*60*1000))
            d.setTransactionSuccessful();return true
        }finally{d.endTransaction()}
    }
    fun batches(b:WatchBinding):List<Pair<String,String>>{
        val d=writableDatabase;d.beginTransaction()
        try{
            repeat(3){
                val group=d.rawQuery("SELECT sid FROM samples WHERE token=? AND batch IS NULL LIMIT 1",arrayOf(b.token)).use{if(it.moveToFirst())it.getString(0)else null}
                if(group!=null){
                    val rows=d.rawQuery("SELECT id,body FROM samples WHERE token=? AND sid=? AND batch IS NULL ORDER BY rowid LIMIT 20",arrayOf(b.token,group)).use{q->buildList{while(q.moveToNext())add(q.getString(0)to q.getString(1))}}
                    val id=UUID.randomUUID().toString()
                    val body=JSONObject().put("v",1).put("token",b.token).put("id",id).put("sid",group)
                        .put("samples",JSONArray(rows.map{JSONObject(it.second)})).toString()
                    d.insertOrThrow("outbox",null,ContentValues().apply{put("id",id);put("token",b.token);put("body",body)})
                    rows.forEach{d.execSQL("UPDATE samples SET batch=? WHERE id=?",arrayOf(id,it.first))}
                }
            }
            d.setTransactionSuccessful()
        }finally{d.endTransaction()}
        return d.rawQuery("SELECT id,body FROM outbox WHERE token=? ORDER BY rowid LIMIT 3",arrayOf(b.token)).use{q->buildList{while(q.moveToNext())add(q.getString(0)to q.getString(1))}}
    }
    fun ack(peer:String,j:JSONObject){
        val b=binding()?:return
        if(b.peer!=peer||b.token!=j.optString("token"))return
        val d=writableDatabase;d.beginTransaction()
        try{
            val id=j.getString("id")
            d.delete("samples","token=? AND batch=?",arrayOf(b.token,id))
            d.delete("outbox","token=? AND id=?",arrayOf(b.token,id));put("transfer","Phone acknowledged saved batch");d.setTransactionSuccessful()
        }finally{d.endTransaction()}
    }
}
