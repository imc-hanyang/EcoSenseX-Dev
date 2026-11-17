package com.example.healthdatacollector.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.time.TimeRangeFilter
import com.example.healthdatacollector.background.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray
import java.time.Instant
import java.time.Duration
import kotlin.reflect.KClass

object HealthImporter {
    const val SAMSUNG="com.sec.android.app.shealth"
    const val BACKGROUND="android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
    val types: Map<String,KClass<out Record>> = linkedMapOf("heart_rate" to HeartRateRecord::class,
        "steps" to StepsRecord::class,"sleep" to SleepSessionRecord::class,"exercise" to ExerciseSessionRecord::class)
    fun permission(type: String)=HealthPermission.getReadPermission(types.getValue(type))
    fun client(c: Context): HealthConnectClient? = if(HealthConnectClient.getSdkStatus(c)==HealthConnectClient.SDK_AVAILABLE) HealthConnectClient.getOrCreate(c) else null
    fun background(client: HealthConnectClient)=client.features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND)==HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
    private val lock=Mutex()
    suspend fun run(c: Context, s: BoundSession, inForeground: ()->Boolean) = withContext(Dispatchers.IO) {
        lock.withLock {
            val store=HealthStore(c)
            try {
                if(!store.enabled(s.uid) || !SessionGate.valid(c,s)) return@withLock
                val client=client(c) ?: error("Install/update Health Connect")
                fun allowed()=store.enabled(s.uid) && SessionGate.valid(c,s)
                suspend fun access(type: String) {
                    check(allowed() && type in store.selected(s.uid)) { "Account/health consent or selection changed" }
                    val granted=client.permissionController.getGrantedPermissions()
                    check(permission(type) in granted) { "Health permission revoked" }
                    check(inForeground() || (background(client) && BACKGROUND in granted)) { "Background health read not permitted" }
                }
                val granted=client.permissionController.getGrantedPermissions()
                for((name, klass) in types) {
                    if(name !in store.selected(s.uid) || permission(name) !in granted) continue
                    access(name)
                    var token=store.token(s.uid,name)
                    if(token==null) {
                        // Obtain token BEFORE snapshot so concurrent source changes are not lost.
                        val fresh=client.getChangesToken(ChangesTokenRequest(recordTypes=setOf(klass)))
                        val end=Instant.now();val start=end.minus(Duration.ofDays(7))
                        var page:String?=null
                        do {
                            access(name)
                            val response=client.readRecords(ReadRecordsRequest(recordType=klass,
                                timeRangeFilter=TimeRangeFilter.between(start,end),
                                dataOriginFilter=setOf(DataOrigin(SAMSUNG)),pageSize=100,pageToken=page))
                            response.records.forEach { record ->
                                check(allowed());store.upsert(s,name,record.metadata.id,encode(s,name,record))
                            }
                            page=response.pageToken
                        }while(!page.isNullOrEmpty())
                        store.token(s.uid,name,fresh);token=fresh
                    }
                    var pages=0
                    do {
                        access(name)
                        val response=client.getChanges(token!!)
                        check(!response.changesTokenExpired) { "Health changes token expired. Reconciliation required; no records silently reset." }
                        response.changes.forEach { change ->
                            check(allowed())
                            when(change) {
                                is UpsertionChange -> if(change.record.metadata.dataOrigin.packageName==SAMSUNG)
                                    store.upsert(s,name,change.record.metadata.id,encode(s,name,change.record))
                                is DeletionChange -> store.deletion(s.uid,name,change.recordId)
                            }
                        }
                        token=response.nextChangesToken
                        // All rows are durable BEFORE moving the checkpoint.
                        store.token(s.uid,name,token!!)
                        pages++
                    }while(response.hasMore && pages<20)
                }
                store.status(s.uid,"Last successful health import: ${Instant.now()}; pending documents: ${store.pendingCount(s.uid)}")
            } catch(e: Exception) {
                if(e is kotlinx.coroutines.CancellationException)throw e
                store.status(s.uid,"Health import paused: ${e.message ?: e.javaClass.simpleName}")
                throw e
            } finally {store.close()}
        }
    }
    private fun encode(s: BoundSession,type:String,r: Record):List<JSONObject> {
        val metadata=r.metadata
        val data: List<JSONObject>
        val start:Instant
        val end:Instant
        when(r) {
            is HeartRateRecord -> {
                start=r.startTime;end=r.endTime
                data=r.samples.chunked(100).map { samples -> JSONObject().put("samples",JSONArray(samples.map {
                    JSONObject().put("timeUtcMillis",it.time.toEpochMilli()).put("bpm",it.beatsPerMinute)
                })) }
            }
            is StepsRecord -> {start=r.startTime;end=r.endTime;data=listOf(JSONObject().put("count",r.count))}
            is SleepSessionRecord -> {
                start=r.startTime;end=r.endTime
                val stages=r.stages.chunked(100)
                data=if(stages.isEmpty())listOf(JSONObject().put("stages",JSONArray())) else stages.map { group ->
                    JSONObject().put("stages",JSONArray(group.map {
                        JSONObject().put("startUtcMillis",it.startTime.toEpochMilli()).put("endUtcMillis",it.endTime.toEpochMilli()).put("stage",it.stage)
                    }))
                }
            }
            is ExerciseSessionRecord -> {start=r.startTime;end=r.endTime;data=listOf(JSONObject().put("exerciseType",r.exerciseType))}
            else -> error("Unsupported health record")
        }
        return data.mapIndexed { i,d ->
            JSONObject().put("schemaVersion",1).put("uid",s.uid).put("pid",s.pid).put("type",type)
                .put("recordId",metadata.id).put("part",i).put("partCount",data.size)
                .put("origin",metadata.dataOrigin.packageName).put("modifiedUtcMillis",metadata.lastModifiedTime.toEpochMilli())
                .put("startUtcMillis",start.toEpochMilli()).put("endUtcMillis",end.toEpochMilli())
                .put("device",JSONObject().put("manufacturer",metadata.device?.manufacturer ?: JSONObject.NULL)
                    .put("model",metadata.device?.model ?: JSONObject.NULL).put("type",metadata.device?.type ?: JSONObject.NULL))
                .put("data",d)
        }
    }
}
