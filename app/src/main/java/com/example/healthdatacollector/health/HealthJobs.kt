package com.example.healthdatacollector.health

import android.content.Context
import androidx.work.*
import com.example.healthdatacollector.background.*
import com.google.android.gms.tasks.Tasks
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.json.JSONArray
import java.util.concurrent.TimeUnit

object HealthJobs {
    private fun data(s:BoundSession)=workDataOf("uid" to s.uid,"pid" to s.pid,"epoch" to s.epoch)
    fun session(p:WorkerParameters)=BoundSession(p.inputData.getString("uid") ?: "",p.inputData.getString("pid") ?: "",p.inputData.getString("epoch") ?: "")
    fun install(c:Context) {
        val s=SessionGate.read(c) ?: return
        val enabled=HealthStore(c).use {it.enabled(s.uid)}
        if(!SessionGate.valid(c,s)||!enabled)return
        val wm=WorkManager.getInstance(c)
        wm.enqueueUniquePeriodicWork("health-import-recovery",ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<HealthImportWorker>(15,TimeUnit.MINUTES).setInputData(data(s)).addTag("health-connect-jobs").build())
        wm.enqueueUniquePeriodicWork("health-record-export-recovery",ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<HealthExportWorker>(15,TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(data(s)).addTag("health-connect-jobs").build())
        requestExport(c)
    }
    fun requestExport(c:Context) {
        val s=SessionGate.read(c) ?: return
        if(!SessionGate.canExport(c,s))return
        val ready=HealthStore(c).use { it.enabled(s.uid)&&it.export(s.uid) }
        if(!ready)return
        WorkManager.getInstance(c).enqueueUniqueWork("health-record-export-${s.epoch}",ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<HealthExportWorker>().setInputData(data(s))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).addTag("health-connect-jobs").build())
    }
    fun cancel(c:Context) {WorkManager.getInstance(c).cancelAllWorkByTag("health-connect-jobs")}
}
class HealthImportWorker(c:Context,private val params:WorkerParameters):CoroutineWorker(c,params) {
    override suspend fun doWork():Result {
        val s=HealthJobs.session(params)
        if(!SessionGate.valid(applicationContext,s))return Result.success()
        val client=HealthImporter.client(applicationContext) ?: return Result.success()
        val grants=client.permissionController.getGrantedPermissions()
        if(!HealthImporter.background(client)||HealthImporter.BACKGROUND !in grants)return Result.success()
        return try {
            HealthImporter.run(applicationContext,s){false}
            HealthJobs.requestExport(applicationContext)
            Result.success()
        }catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(e:SecurityException){Result.success()}
        catch(e:IllegalStateException){Result.failure()}
        catch(e:Exception){Result.retry()}
    }
}
class HealthExportWorker(c:Context,private val params:WorkerParameters):CoroutineWorker(c,params) {
    override suspend fun doWork():Result= exportLock.withLock {
        val s=HealthJobs.session(params)
        val store=HealthStore(applicationContext)
        try {
            if(!SessionGate.canExport(applicationContext,s)||!store.enabled(s.uid)||!store.export(s.uid))return@withLock Result.success()
            val client=HealthImporter.client(applicationContext) ?: return@withLock Result.success()
            var written=0
            val initialGrants=client.permissionController.getGrantedPermissions()
            val permitted=HealthImporter.types(client).filter { HealthImporter.permission(it) in initialGrants }.map { it.key }.toSet()
            for(item in store.pending(s.uid,permitted)) {
                if(isStopped||!SessionGate.canExport(applicationContext,s)||!store.enabled(s.uid)||!store.export(s.uid))break
                val type=HealthTypes.find(item.type) ?: continue
                val grants=client.permissionController.getGrantedPermissions()
                if(HealthImporter.permission(type) !in grants)continue
                val ref=FirebaseFirestore.getInstance().collection("participants").document(s.pid).collection("healthRecords").document(item.key)
                withContext(Dispatchers.IO) {
                    if(item.delete)Tasks.await(ref.delete(),20,TimeUnit.SECONDS)
                    else Tasks.await(ref.set(objectMap(JSONObject(item.body))),20,TimeUnit.SECONDS)
                    store.acknowledge(s.uid,item)
                }
                written++
            }
            store.status(s.uid,"Health export: $written document(s) acknowledged; ${store.pendingCount(s.uid)} pending")
            if(written==50 && store.pendingCount(s.uid)>0)Result.retry() else Result.success()
        }catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(e:Exception) {
            val firestore=generateSequence<Throwable>(e){it.cause}.filterIsInstance<FirebaseFirestoreException>().firstOrNull()
            store.status(s.uid,"Health export paused: ${firestore?.code ?: e.javaClass.simpleName}; local queue retained")
            if(firestore?.code in setOf(FirebaseFirestoreException.Code.PERMISSION_DENIED,FirebaseFirestoreException.Code.INVALID_ARGUMENT))Result.failure() else Result.retry()
        }finally{store.close()}
    }
    private fun objectMap(j:JSONObject):Map<String,Any?> = j.keys().asSequence().associateWith { value(j.get(it)) }
    private fun value(v:Any?):Any?=when(v){null,JSONObject.NULL->null;is JSONObject->objectMap(v);is JSONArray->(0 until v.length()).map{value(v.get(it))};else->v}
    companion object{private val exportLock=Mutex()}
}
