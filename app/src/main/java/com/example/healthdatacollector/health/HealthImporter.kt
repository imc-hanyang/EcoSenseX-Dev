package com.example.healthdatacollector.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.example.healthdatacollector.background.BoundSession
import com.example.healthdatacollector.background.SessionGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Duration
import java.time.Instant

/**
 * Imports every Health Connect record type the phone supports (HealthTypes.COLLECTED), from every
 * source app (Samsung Health, Google Fit, Fitbit, ...). Part of the study's required collection:
 * it runs under study consent, and exports under automatic-export consent.
 */
object HealthImporter {
    const val SAMSUNG = "com.sec.android.app.shealth"
    const val HEALTH_CONNECT_PACKAGE = "com.google.android.apps.healthdata"
    const val BACKGROUND = "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
    const val HISTORY = "android.permission.health.READ_HEALTH_DATA_HISTORY"

    /**
     * First import window per type. Health Connect itself returns at most 30 days before the first
     * grant unless history access (HISTORY) is allowed.
     */
    private val LOOKBACK: Duration = Duration.ofDays(365)

    fun permission(type: HealthType): String = HealthPermission.getReadPermission(type.klass)

    fun client(c: Context): HealthConnectClient? =
        if (HealthConnectClient.getSdkStatus(c) == HealthConnectClient.SDK_AVAILABLE) HealthConnectClient.getOrCreate(c) else null

    private fun feature(client: HealthConnectClient, feature: Int) =
        client.features.getFeatureStatus(feature) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE

    fun background(client: HealthConnectClient) = feature(client, HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND)

    /** Collected types this phone's Health Connect supports. */
    fun types(client: HealthConnectClient): List<HealthType> =
        HealthTypes.COLLECTED.filter { it.feature == null || feature(client, it.feature) }

    /** What the setup screen needs to know: which permissions to ask for and which are granted. */
    data class Access(
        val sdkStatus: Int,
        /** Every read permission plus background reads: all required to continue. */
        val required: Set<String>,
        /** [required] plus history access when supported (asked for, not required). */
        val requested: Set<String>,
        val granted: Set<String>,
        val typeCount: Int
    ) {
        val applicable: Boolean get() = sdkStatus != HealthConnectClient.SDK_UNAVAILABLE
        val updateRequired: Boolean get() = sdkStatus == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED
        val complete: Boolean get() = sdkStatus == HealthConnectClient.SDK_AVAILABLE && granted.containsAll(required)
    }

    suspend fun access(c: Context): Access {
        val status = HealthConnectClient.getSdkStatus(c)
        if (status != HealthConnectClient.SDK_AVAILABLE) return Access(status, emptySet(), emptySet(), emptySet(), 0)
        val client = HealthConnectClient.getOrCreate(c)
        val types = types(client)
        val reads = types.map { permission(it) }.toSet()
        val required = if (background(client)) reads + BACKGROUND else reads
        val requested = if (feature(client, HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY)) required + HISTORY else required
        val granted = try { client.permissionController.getGrantedPermissions() } catch (_: Exception) { emptySet() }
        return Access(status, required, requested, granted, types.size)
    }

    private val lock = Mutex()

    suspend fun run(c: Context, s: BoundSession, inForeground: () -> Boolean) = withContext(Dispatchers.IO) {
        lock.withLock {
            val store = HealthStore(c)
            try {
                if (!store.enabled(s.uid) || !SessionGate.valid(c, s)) return@withLock
                val client = client(c) ?: error("Install or update Health Connect")
                fun allowed() = store.enabled(s.uid) && SessionGate.valid(c, s)
                val granted = client.permissionController.getGrantedPermissions()
                check(inForeground() || (background(client) && BACKGROUND in granted)) { "Background health read not permitted" }
                val failed = mutableListOf<String>()
                var done = 0
                for (type in types(client)) {
                    if (permission(type) !in granted) continue
                    try { importType(client, store, s, type, ::allowed, inForeground); done++ }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) {
                        // Consent or account changes stop everything; anything else only skips this type.
                        if (!allowed()) throw e
                        failed += type.key
                        android.util.Log.w("HealthImporter", "Import of ${type.key} failed; will retry", e)
                    }
                }
                store.status(s.uid, "Last health import ${Instant.now()}: $done type(s) up to date" +
                    (if (failed.isEmpty()) "" else "; retrying ${failed.joinToString()}") +
                    "; ${store.pendingCount(s.uid)} document(s) waiting for export")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                store.status(s.uid, "Health import paused: ${e.message ?: e.javaClass.simpleName}")
                throw e
            } finally { store.close() }
        }
    }

    private suspend fun importType(
        client: HealthConnectClient, store: HealthStore, s: BoundSession, type: HealthType,
        allowed: () -> Boolean, inForeground: () -> Boolean
    ) {
        val name = type.key
        suspend fun access() {
            check(allowed()) { "Account or study consent changed" }
            val granted = client.permissionController.getGrantedPermissions()
            check(permission(type) in granted) { "Health permission revoked" }
            check(inForeground() || (background(client) && BACKGROUND in granted)) { "Background health read not permitted" }
        }
        access()
        var token = store.token(s.uid, name)
        if (token == null) {
            // Take the token BEFORE the snapshot so changes made during it are not lost.
            val fresh = client.getChangesToken(ChangesTokenRequest(recordTypes = setOf(type.klass)))
            val end = Instant.now()
            val start = end.minus(LOOKBACK)
            var page: String? = null
            do {
                access()
                val response = client.readRecords(ReadRecordsRequest(recordType = type.klass,
                    timeRangeFilter = TimeRangeFilter.between(start, end), pageSize = 500, pageToken = page))
                response.records.forEach { record ->
                    check(allowed()); store.upsert(s, name, record.metadata.id, encode(s, name, record))
                }
                page = response.pageToken
            } while (!page.isNullOrEmpty())
            store.token(s.uid, name, fresh); token = fresh
        }
        var pages = 0
        do {
            access()
            val response = client.getChanges(token!!)
            check(!response.changesTokenExpired) { "Health changes token expired for $name. Reconciliation required; no records silently reset." }
            response.changes.forEach { change ->
                check(allowed())
                when (change) {
                    is UpsertionChange -> store.upsert(s, name, change.record.metadata.id, encode(s, name, change.record))
                    is DeletionChange -> store.deletion(s.uid, name, change.recordId)
                }
            }
            token = response.nextChangesToken
            // Rows are durable BEFORE the checkpoint moves.
            store.token(s.uid, name, token!!)
            pages++
        } while (response.hasMore && pages < 20)
    }

    private fun encode(s: BoundSession, type: String, r: Record): List<JSONObject> {
        val m = r.metadata
        // Interval records carry startTime/endTime, instantaneous ones a single time (epoch ms after encoding).
        val full = HealthRecordEncoder.data(r)
        val start = full.optLong("startTime", full.optLong("time", -1L))
        val end = full.optLong("endTime", start)
        check(start >= 0) { "Record without a time: ${r.javaClass.simpleName}" }
        val parts = HealthRecordEncoder.parts(full)
        return parts.mapIndexed { i, data ->
            JSONObject().put("schemaVersion", HealthRecordEncoder.SCHEMA_VERSION)
                .put("uid", s.uid).put("pid", s.pid).put("type", type)
                .put("recordId", m.id).put("part", i).put("partCount", parts.size)
                .put("origin", m.dataOrigin.packageName).put("recordingMethod", m.recordingMethod)
                .put("modifiedUtcMillis", m.lastModifiedTime.toEpochMilli())
                .put("startUtcMillis", start).put("endUtcMillis", end)
                .put("device", JSONObject().put("manufacturer", m.device?.manufacturer ?: JSONObject.NULL)
                    .put("model", m.device?.model ?: JSONObject.NULL).put("type", m.device?.type ?: JSONObject.NULL))
                .put("data", data)
        }
    }
}
