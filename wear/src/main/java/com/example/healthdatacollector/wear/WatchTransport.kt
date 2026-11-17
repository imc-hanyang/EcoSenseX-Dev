package com.example.healthdatacollector.wear

import android.content.Context
import androidx.work.*
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.*
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object WatchTransport {
    private val lock=Any()
    fun flush(c:Context):Boolean=synchronized(lock){
        WatchStore(c).use{store->
            val b=store.binding()?:return@synchronized true
            val client=Wearable.getMessageClient(c)
            Tasks.await(client.sendMessage(b.peer,"/hdc/watch/v1/accepted",JSONObject().put("token",b.token).toString().toByteArray()),5,TimeUnit.SECONDS)
            val state=org.json.JSONObject().put("token",b.token)
                .put("desired",store.get("passive.desired")=="yes")
                .put("registered",store.get("passive.registered")=="yes")
                .put("status",(store.get("passive.status")?:"off").take(300))
                .put("lastDelivery",store.get("passive.lastDelivery")?:"")
            Tasks.await(client.sendMessage(b.peer,"/hdc/watch/v1/passive-status",state.toString().toByteArray()),5,TimeUnit.SECONDS)
            for((_,body)in store.batches(b))Tasks.await(client.sendMessage(b.peer,"/hdc/watch/v1/samples",body.toByteArray()),5,TimeUnit.SECONDS)
            store.count()==0L
        }
    }
    fun schedule(c:Context){
        val wm=WorkManager.getInstance(c)
        wm.enqueueUniquePeriodicWork("watch-link-recovery",ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<WatchSendWorker>(15,TimeUnit.MINUTES).build())
        wm.enqueueUniqueWork("watch-link-send",ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<WatchSendWorker>().setBackoffCriteria(BackoffPolicy.EXPONENTIAL,10,TimeUnit.SECONDS).build())
    }
}
class WatchSendWorker(c:Context,p:WorkerParameters):Worker(c,p){
    override fun doWork():Result=try{if(WatchTransport.flush(applicationContext))Result.success()else Result.retry()}catch(_:Exception){Result.retry()}
}
class WatchLinkService:WearableListenerService(){
    override fun onMessageReceived(event:MessageEvent){
        if(event.data.size>60_000)return
        try{WatchStore(this).use{store->
            val j=JSONObject(String(event.data,Charsets.UTF_8))
            when(event.path){
                "/hdc/watch/v1/offer"->{check(j.getString("token").length in 20..100);store.offer(event.sourceNodeId,j);store.put("status","Phone link offer received. Open Collector Watch and accept.")}
                "/hdc/watch/v1/ack"->store.ack(event.sourceNodeId,j)
                "/hdc/watch/v1/stop-passive"->{
                    val b=store.binding()
                    if(b!=null&&b.peer==event.sourceNodeId&&b.token==j.optString("token"))
                        PassiveControl.disable(this,"Background stop requested by linked phone")
                }
            }
        }}catch(e:Exception){android.util.Log.e("WatchLink","Link event failed; queue retained",e)}
    }
}
