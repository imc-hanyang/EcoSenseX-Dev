package com.example.healthdatacollector.wear

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.BroadcastReceiver
import android.content.Intent
import android.os.Build
import androidx.health.services.client.HealthServices
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.PassiveListenerConfig
import androidx.work.*
import java.util.UUID
import java.util.concurrent.TimeUnit

object PassiveControl {
    private const val TAG="passive-heart-control"
    private val operations=Any()
    fun foregroundPermission():String=if(Build.VERSION.SDK_INT>=36)"android.permission.health.READ_HEART_RATE" else Manifest.permission.BODY_SENSORS
    fun backgroundPermission():String?=when {
        Build.VERSION.SDK_INT>=36 -> "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
        Build.VERSION.SDK_INT>=33 -> "android.permission.BODY_SENSORS_BACKGROUND"
        else -> null
    }
    fun permitted(c:Context):Boolean=c.checkSelfPermission(foregroundPermission())==PackageManager.PERMISSION_GRANTED &&
        (backgroundPermission()?.let{c.checkSelfPermission(it)==PackageManager.PERMISSION_GRANTED} ?: true)
    fun desired(c:Context):Boolean=WatchStore(c).use{it.get("passive.desired")=="yes"}
    fun valid(c:Context,store:WatchStore,b:WatchBinding):Boolean = permitted(c) &&
        store.get("passive.desired")=="yes" && store.get("passive.token")==b.token && store.binding()==b
    fun enable(c:Context) {
        check(permitted(c)){"Grant heart-rate access first, then separate background access in watch settings."}
        WatchStore(c).use{store->
            val b=store.binding()?:error("Accept the phone link first")
            store.configurePassive(b,PassiveHeartService.bootCount(c),android.os.SystemClock.elapsedRealtimeNanos())
        }
        recover(c)
    }
    fun disable(c:Context,message:String="Background monitoring disabled by user") {
        WatchStore(c).use{store->
            store.put("passive.desired","no")
            store.put("passive.status","$message; unregistering Health Services listener")
        }
        WorkManager.getInstance(c).cancelUniqueWork("passive-heart-recovery")
        enqueue(c)
    }
    fun recover(c:Context) {
        val wanted=desired(c)
        if(wanted)WorkManager.getInstance(c).enqueueUniquePeriodicWork("passive-heart-recovery",ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<PassiveRegisterWorker>(15,TimeUnit.MINUTES).addTag(TAG).build())
        enqueue(c)
    }
    private fun enqueue(c:Context) {
        WorkManager.getInstance(c).enqueueUniqueWork("passive-heart-control",ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<PassiveRegisterWorker>().setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).addTag(TAG).build())
    }
    fun reconcile(c:Context):Boolean=synchronized(operations) {
        val client=HealthServices.getClient(c).passiveMonitoringClient
        WatchStore(c).use{store->
            val b=store.binding()
            val wanted=store.get("passive.desired")=="yes"
            val ownerMatches=b!=null && store.get("passive.token")==b.token
            if(!wanted||!ownerMatches||!permitted(c)) {
                client.clearPassiveListenerServiceAsync().get(30,TimeUnit.SECONDS)
                store.put("passive.registered","no")
                store.put("passive.status",when {
                    !wanted->"Background monitoring off"
                    !ownerMatches->"Paused: watch link changed. Re-enable for the accepted phone link."
                    else->"Paused: watch heart-rate/background permission missing. Grant in Settings."
                })
                WatchTransport.schedule(c)
                return@synchronized true
            }
            val capabilities=client.getCapabilitiesAsync().get(30,TimeUnit.SECONDS)
            if(DataType.HEART_RATE_BPM !in capabilities.supportedDataTypesPassiveMonitoring) {
                store.put("passive.registered","no")
                store.put("passive.status","This device does not expose passive heart-rate monitoring")
                return@synchronized true
            }
            val generation=store.get("passive.generation")
            // Recovery need not replace a healthy registration on every sweep. BOOT/UPDATE clears this flag.
            if(store.get("passive.registered")=="yes" && store.get("passive.registeredBoot")==PassiveHeartService.bootCount(c).toString())return@synchronized true
            val config=PassiveListenerConfig.builder().setDataTypes(setOf(DataType.HEART_RATE_BPM)).build()
            client.setPassiveListenerServiceAsync(PassiveHeartService::class.java,config).get(30,TimeUnit.SECONDS)
            if(store.get("passive.desired")!="yes"||store.get("passive.generation")!=generation||store.binding()!=b||!permitted(c)) {
                client.clearPassiveListenerServiceAsync().get(30,TimeUnit.SECONDS)
                store.put("passive.registered","no")
                return@synchronized true
            }
            store.put("passive.registeredBoot",PassiveHeartService.bootCount(c).toString())
            store.put("passive.registered","yes")
            store.put("passive.status","Registered for passive HR. Waiting for Health Services batched updates.")
            WatchTransport.schedule(c)
            true
        }
    }
}
class PassiveRegisterWorker(c:Context,p:WorkerParameters):Worker(c,p) {
    override fun doWork():Result=try{if(PassiveControl.reconcile(applicationContext))Result.success()else Result.retry()}
    catch(e:Exception){
        WatchStore(applicationContext).use{
            it.put("passive.registered","no")
            it.put("passive.status","Monitoring registration pending/error: ${e.cause?.javaClass?.simpleName?:e.javaClass.simpleName}")
        }
        Result.retry()
    }
}
class PassiveStartupReceiver:BroadcastReceiver() {
    override fun onReceive(c:Context,intent:Intent) {
        if(intent.action!=Intent.ACTION_BOOT_COMPLETED&&intent.action!=Intent.ACTION_MY_PACKAGE_REPLACED)return
        WatchStore(c).use{it.put("passive.registered","no")}
        if(PassiveControl.desired(c))PassiveControl.recover(c)
    }
}
