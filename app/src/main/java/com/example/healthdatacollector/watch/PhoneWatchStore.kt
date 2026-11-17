package com.example.healthdatacollector.watch

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.healthdatacollector.background.*
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.security.MessageDigest
import java.util.UUID

data class WatchCloudBatch(val id:String,val body:String)
class PhoneWatchStore(c:Context):SQLiteOpenHelper(c,File(c.noBackupFilesDir,"direct-watch.sqlite").absolutePath,null,1){
    override fun onCreate(d:SQLiteDatabase){
        d.execSQL("CREATE TABLE meta(k TEXT PRIMARY KEY,v TEXT NOT NULL)")
        d.execSQL("CREATE TABLE links(uid TEXT NOT NULL,node TEXT NOT NULL,token TEXT NOT NULL UNIQUE,epoch TEXT NOT NULL,accepted INTEGER NOT NULL,PRIMARY KEY(uid,node))")
        d.execSQL("CREATE TABLE batches(uid TEXT NOT NULL,id TEXT NOT NULL,rawHash TEXT NOT NULL,body TEXT NOT NULL,pending INTEGER NOT NULL,PRIMARY KEY(uid,id))")
    }
    override fun onUpgrade(d:SQLiteDatabase,o:Int,n:Int){error("Migration required")}
    fun get(uid:String,key:String):String?=readableDatabase.rawQuery("SELECT v FROM meta WHERE k=?",arrayOf("$uid:$key")).use{if(it.moveToFirst())it.getString(0)else null}
    fun put(uid:String,key:String,value:String){writableDatabase.insertWithOnConflict("meta",null,ContentValues().apply{put("k","$uid:$key");put("v",value)},SQLiteDatabase.CONFLICT_REPLACE)}
    fun receiving(uid:String)=get(uid,"receive-v1")=="yes"
    fun exporting(uid:String)=get(uid,"export-v1")=="yes"
    fun passiveReceiving(uid:String)=get(uid,"receive-passive-v2")=="yes"
    fun linkTargets(uid:String):List<Pair<String,String>> = readableDatabase.rawQuery("SELECT node,token FROM links WHERE uid=?",arrayOf(uid)).use{q->
        buildList{while(q.moveToNext())add(q.getString(0) to q.getString(1))}
    }
    fun offer(s:BoundSession,node:String):String{
        val previous=readableDatabase.rawQuery("SELECT token FROM links WHERE uid=? AND node=?",arrayOf(s.uid,node)).use{if(it.moveToFirst())it.getString(0)else null}
        val token=previous?:UUID.randomUUID().toString()+UUID.randomUUID().toString()
        writableDatabase.insertWithOnConflict("links",null,ContentValues().apply{put("uid",s.uid);put("node",node);put("token",token);put("epoch",s.epoch);put("accepted",0)},SQLiteDatabase.CONFLICT_REPLACE)
        return token
    }
    fun accepted(s:BoundSession,node:String,token:String){
        writableDatabase.execSQL("UPDATE links SET accepted=1 WHERE uid=? AND node=? AND token=? AND epoch=?",arrayOf(s.uid,node,token,s.epoch))
    }
    fun valid(s:BoundSession,node:String,token:String):Boolean=readableDatabase.rawQuery("SELECT accepted FROM links WHERE uid=? AND node=? AND token=? AND epoch=?",arrayOf(s.uid,node,token,s.epoch)).use{it.moveToFirst()&&it.getInt(0)==1}
    fun pending(uid:String):List<WatchCloudBatch> = readableDatabase.rawQuery("SELECT id,body FROM batches WHERE uid=? AND pending=1 ORDER BY rowid LIMIT 10",arrayOf(uid)).use{q->buildList{while(q.moveToNext())add(WatchCloudBatch(q.getString(0),q.getString(1)))}}
    fun count(uid:String):Long=readableDatabase.rawQuery("SELECT count(*) FROM batches WHERE uid=? AND pending=1",arrayOf(uid)).use{it.moveToFirst();it.getLong(0)}
    fun acknowledge(uid:String,id:String){writableDatabase.execSQL("UPDATE batches SET pending=0,body='' WHERE uid=? AND id=?",arrayOf(uid,id))}
    fun receive(s:BoundSession,node:String,raw:String):String{
        val j=JSONObject(raw);val token=j.getString("token")
        check(valid(s,node,token)&&receiving(s.uid)){"No accepted active consented watch link"}
        check(j.getInt("v")==1)
        val id=UUID.fromString(j.getString("id")).toString()
        val sid=UUID.fromString(j.getString("sid")).toString()
        val cloudId="watch_$id"
        val hash=digest(raw)
        val samples=j.getJSONArray("samples");check(samples.length() in 1..20)
        val d=writableDatabase;d.beginTransaction()
        try{
            val old=d.rawQuery("SELECT rawHash FROM batches WHERE uid=? AND id=?",arrayOf(s.uid,cloudId)).use{if(it.moveToFirst())it.getString(0)else null}
            if(old!=null){check(old==hash){"Batch ID reused with different payload"};d.setTransactionSuccessful();return id}
            val received=System.currentTimeMillis()
            val converted=JSONArray();var latest:JSONObject?=null
            for(i in 0 until samples.length()){
                val sample=samples.getJSONObject(i);val bpm=sample.getDouble("bpm")
                val mode=sample.optString("mode","measure")
                check(mode=="measure"||mode=="passive")
                if(mode=="passive")check(passiveReceiving(s.uid)){"Enable accepting background watch data on the phone first"}
                check(bpm.isFinite()&&bpm>0&&bpm<=400)
                UUID.fromString(sample.getString("id"))
                check(sample.getString("model").length<=200&&sample.getString("clockId").length<=100)
                val item=JSONObject().put("s","watch_heart_rate").put("t",sample.getLong("t"))
                    .put("d",JSONObject().put("bpm",bpm)).put("units","bpm").put("observationId",sample.getString("id"))
                    .put("source",if(mode=="passive")"wear_health_services_passive" else "wear_health_services_measure").put("acquisitionMode",mode).put("watchModel",sample.getString("model"))
                    .put("watchElapsedNanos",sample.getLong("bootNanos")).put("watchClockId",sample.getString("clockId"))
                    .put("phoneReceivedUtcMillis",received).put("consentVersion",if(mode=="passive")"watch-passive-heart-v2" else "watch-live-measure-v1")
                converted.put(item)
                if(latest==null||item.getLong("t")>latest!!.getLong("t"))latest=item
            }
            val body=JSONObject().put("schemaVersion",2).put("payloadFormat","watch-hr-v1").put("uid",s.uid)
                .put("pid",s.pid).put("sessionId",sid).put("n",converted.length()).put("samples",converted).toString()
            d.insertOrThrow("batches",null,ContentValues().apply{put("uid",s.uid);put("id",cloudId);put("rawHash",hash);put("body",body);put("pending",1)})
            val bytes=d.rawQuery("SELECT coalesce(sum(length(CAST(body AS BLOB))),0) FROM batches WHERE pending=1",null).use{it.moveToFirst();it.getLong(0)}
            check(bytes<=20L*1024*1024){"Phone watch queue full; watch retains unacknowledged data"}
            val previous=try{JSONObject(get(s.uid,"latest")?:"{}").optLong("t",Long.MIN_VALUE)}catch(_:Exception){Long.MIN_VALUE}
            if(latest!=null&&latest!!.getLong("t")>=previous)put(s.uid,"latest",latest.toString())
            put(s.uid,"status","Direct watch samples saved on phone. Firebase acknowledgement is separate.")
            d.setTransactionSuccessful()
        }finally{d.endTransaction()}
        return id
    }
    companion object{private fun digest(text:String)=MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString(""){"%02x".format(it.toInt()and 255)}}
}
