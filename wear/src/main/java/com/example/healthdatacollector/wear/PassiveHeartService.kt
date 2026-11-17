package com.example.healthdatacollector.wear

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.health.services.client.PassiveListenerService
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import org.json.JSONObject
import java.util.UUID

class PassiveHeartService:PassiveListenerService() {
    override fun onNewDataPointsReceived(dataPoints:DataPointContainer) {
        try {
            WatchStore(this).use{store->
                val b=store.binding()?:return
                if(!PassiveControl.valid(this,store,b))return
                val session=store.get("passive.sid")?:error("Background session missing")
                val install=store.get("passive.install")?:error("Background installation identity missing")
                val clockId="$install:${bootCount(this)}"
                val generation=store.get("passive.generation")?:error("Background consent generation missing")
                val bootUtc=System.currentTimeMillis()-SystemClock.elapsedRealtime()
                var saved=0
                val points=dataPoints.getData(DataType.HEART_RATE_BPM)
                for(point in points) {
                    if(!PassiveControl.valid(this,store,b)||store.get("passive.generation")!=generation)break
                    val bpm=point.value
                    if(!bpm.isFinite()||bpm<=0.0||bpm>400.0)continue
                    val nanos=point.timeDurationFromBoot.toNanos()
                    if(store.get("passive.startBoot")?.toIntOrNull()==bootCount(this) &&
                        nanos<(store.get("passive.startNanos")?.toLongOrNull()?:0L))continue
                    val utc=bootUtc+nanos/1_000_000L
                    val id=UUID.nameUUIDFromBytes("$clockId:$nanos:$bpm:passive".toByteArray()).toString()
                    val sample=JSONObject().put("id",id).put("t",utc).put("bootNanos",nanos).put("bpm",bpm)
                        .put("clockId",clockId).put("model",Build.MODEL).put("mode","passive")
                    if(store.savePassive(b,session,generation,sample))saved++
                    val previous=store.get("passive.lastMeasurement")?.toLongOrNull()?:Long.MIN_VALUE
                    if(utc>previous)store.put("passive.lastMeasurement",utc.toString())
                }
                store.put("passive.lastDelivery",System.currentTimeMillis().toString())
                if(PassiveControl.valid(this,store,b))store.put("passive.status","Passive delivery: ${points.size} points; $saved new sample(s) saved. Waiting for next batch.")
            }
            WatchTransport.schedule(this)
        } catch(e:Exception) {
            android.util.Log.e("PassiveHeart","Could not durably save passive delivery; collection interrupted",e)
            try{PassiveControl.disable(this,"Storage/processing failure: ${e.javaClass.simpleName}. Delivery may be incomplete; inspect queue.")}
            catch(_:Exception){}
        }
    }
    override fun onPermissionLost() {
        WatchStore(this).use{
            it.put("passive.registered","no")
            it.put("passive.status","Permission lost. Background collection stopped by Health Services; re-grant on watch.")
        }
        WatchTransport.schedule(this)
    }
    companion object {
        fun bootCount(c:Context):Int {
            val count=Settings.Global.getInt(c.contentResolver,Settings.Global.BOOT_COUNT,-1)
            check(count>=0){"Cannot read boot context for passive deduplication"}
            return count
        }
    }
}
