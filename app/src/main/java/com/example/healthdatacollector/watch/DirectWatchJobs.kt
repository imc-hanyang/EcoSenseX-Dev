package com.example.healthdatacollector.watch

import android.content.Context
import androidx.work.*
import com.example.healthdatacollector.background.*
import com.google.android.gms.tasks.Tasks
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object DirectWatchJobs{
    private fun data(s: BoundSession) = workDataOf(
        "uid" to s.uid,
        "pid" to s.pid,
        "epoch" to s.epoch
    )
    private fun network()=Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    fun install(c:Context){
        val s=SessionGate.read(c)?:return
        if(!SessionGate.valid(c,s))return
        val ready=PhoneWatchStore(c).use{it.receiving(s.uid)&&it.exporting(s.uid)}
        if(!ready)return
        WorkManager.getInstance(c).enqueueUniquePeriodicWork("direct-watch-recovery",ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<DirectWatchWorker>(15,TimeUnit.MINUTES).setInputData(data(s)).setConstraints(network()).addTag("direct-watch-jobs").build())
        request(c)
    }
    fun request(c:Context){
        val s=SessionGate.read(c)?:return
        if(!SessionGate.canExport(c,s))return
        val ready=PhoneWatchStore(c).use{it.receiving(s.uid)&&it.exporting(s.uid)}
        if(!ready)return
        WorkManager.getInstance(c).enqueueUniqueWork("direct-watch-send-${s.epoch}",ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<DirectWatchWorker>().setInputData(data(s)).setConstraints(network())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).addTag("direct-watch-jobs").build())
    }
    fun cancel(c:Context){WorkManager.getInstance(c).cancelAllWorkByTag("direct-watch-jobs")}
}
class DirectWatchWorker(c:Context,p:WorkerParameters):Worker(c,p){
    override fun doWork():Result=synchronized(lock){
        val uid=inputData.getString("uid")?:return@synchronized Result.failure()
        val pid=inputData.getString("pid")?:return@synchronized Result.failure()
        val epoch=inputData.getString("epoch")?:return@synchronized Result.failure()
        val s=BoundSession(uid,pid,epoch)
        PhoneWatchStore(applicationContext).use{store->
            try{
                if(!SessionGate.canExport(applicationContext,s)||!store.receiving(uid)||!store.exporting(uid))return@synchronized Result.success()
                var sent=0
                for(batch in store.pending(uid)){
                    if(isStopped||!SessionGate.canExport(applicationContext,s)||!store.receiving(uid)||!store.exporting(uid))break
                    Tasks.await(FirebaseFirestore.getInstance().collection("participants").document(pid).collection("batches")
                        .document(batch.id).set(map(JSONObject(batch.body))),20,TimeUnit.SECONDS)
                    store.acknowledge(uid,batch.id);sent++
                }
                store.put(uid,"cloud-status","Watch Firebase sync: $sent batch(es) acknowledged; ${store.count(uid)} pending")
                if(sent==10&&store.count(uid)>0)Result.retry()else Result.success()
            }catch(e:Exception){
                val fe=generateSequence<Throwable>(e){it.cause}.filterIsInstance<FirebaseFirestoreException>().firstOrNull()
                store.put(uid,"cloud-status","Watch cloud export paused: ${fe?.code?:e.javaClass.simpleName}. Queue retained.")
                if(fe?.code==FirebaseFirestoreException.Code.PERMISSION_DENIED)Result.failure()else Result.retry()
            }
        }
    }
    private fun map(j:JSONObject):Map<String,Any?> = j.keys().asSequence().associateWith{value(j.get(it))}
    private fun value(v:Any?):Any?=when(v){null,JSONObject.NULL->null;is JSONObject->map(v);is JSONArray->(0 until v.length()).map{value(v.get(it))};else->v}
    companion object{private val lock=Any()}
}
