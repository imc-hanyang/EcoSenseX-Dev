package com.example.healthdatacollector.export

import android.content.Context
import android.util.AtomicFile
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.healthdatacollector.background.*
import com.example.healthdatacollector.settings.ConsentPreferences
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

class FirestoreSync(private val context: Context) {
    private val directory = File(context.noBackupFilesDir, "collection").apply { mkdirs() }
    private val state = File(context.noBackupFilesDir, "cloud-state").apply { mkdirs() }
    private val preferences = ConsentPreferences(context)
    private val auth = FirebaseAuth.getInstance()
    private val db = FirebaseFirestore.getInstance()
    private var owner: BoundSession? = null
    /** True once enrollment is bound in this process (after reboot the service binds it itself). */
    val bound: Boolean get() = owner != null
    val busy: Boolean get() = false // WorkManager owns execution; no separate UI upload loop.
    val status: String get() = SyncStatus.message
    var consent by mutableStateOf(false); private set
    fun bindEnrollment(uid: String, pid: String) {
        check(auth.currentUser?.uid == uid)
        check(pid.matches(Regex("[0-9]{2,}")))
        owner = SessionGate.activate(context, uid, pid)
        consent = preferences.exportAllowed(uid)
        if (consent) SyncJobs.install(context)
    }
    fun clearEnrollment() {
        owner = null; consent = false
        SessionGate.clear(context)
        SyncJobs.cancel(context)
    }
    fun updateConsent(value: Boolean) {
        val s = owner ?: return
        if (!SessionGate.valid(context, s)) return
        if (!value) SessionGate.exportSuspended = true
        try {
            preferences.saveExport(s.uid, value)
            SessionGate.exportSuspended = false
            consent = value
            if (value) { SyncJobs.resume(context); SyncJobs.install(context) }
            else { SyncJobs.cancel(context); SyncStatus.set("Automatic export off; local files retained.") }
        } catch (e: Exception) {
            SessionGate.exportSuspended = true
            consent = false
            SyncJobs.cancel(context)
            SyncStatus.set("Could not save export consent. Stop collection and retry before closing the app.")
        }
    }
    private fun atomic(file: File, text: String) {
        val target = AtomicFile(file); val stream = target.startWrite()
        try { stream.write(text.toByteArray(Charsets.UTF_8)); target.finishWrite(stream) }
        catch (e: Exception) { target.failWrite(stream); throw e }
    }
    private fun read(file: File): String = AtomicFile(file).openRead().bufferedReader().use { it.readText() }
    fun registerSession(sessionId: String) {
        val s = owner ?: error("Sign in and restore enrollment first")
        check(SessionGate.valid(context, s) && preferences.collectionAllowed(s.uid))
        val file = File(state, "$sessionId.owner.json")
        check(!file.exists())
        atomic(file, JSONObject().put("uid", s.uid).put("pid", s.pid)
            .put("sessionId", sessionId).put("autoManaged", true).toString())
    }
    fun sealSession(sessionId: String) {
        if (sessionId.isNotEmpty() && File(state, "$sessionId.owner.json").exists()) {
            // Sealed sessions wait for the scheduled upload (SyncJobs.UPLOAD_INTERVAL_MINUTES).
            atomic(File(state, "$sessionId.sealed"), "sealed")
        }
    }
    fun uploadCompleted() { SyncJobs.resume(context) }
    /** Only call once on the collector writer queue after cold process creation.
     * Never modifies a source file: malformed tails remain on device for review.
     */
    fun recoverClosedFiles() {
        state.listFiles()?.filter { it.name.endsWith(".owner.json") }?.forEach { marker ->
            try {
                val m = JSONObject(read(marker)); val sid = m.getString("sessionId")
                val source = File(directory, "$sid.jsonl")
                if (!File(state, "$sid.sealed").exists() && source.exists()) {
                    source.forEachLine { line -> check(JSONObject(line).getString("sessionId") == sid) }
                    sealSession(sid)
                }
            } catch (e: Exception) {
                android.util.Log.e("FirestoreSync", "Unfinished source needs recovery review; retained unchanged", e)
            }
        }
    }
    /** Bounded background drain. Exact sample adapter and chunk boundaries retained. */
    fun drain(s: BoundSession, keepRunning: () -> Boolean): Boolean {
        var sent = 0
        val markers = state.listFiles()?.filter { it.name.endsWith(".owner.json") }?.sortedBy { it.name }.orEmpty()
        for (marker in markers) {
            if (!SessionGate.canExport(context, s) || !keepRunning()) return true
            val meta = JSONObject(read(marker))
            if (meta.getString("uid") != s.uid || meta.getString("pid") != s.pid) continue
            val sid = meta.getString("sessionId")
            if (!File(state, "$sid.sealed").exists()) continue
            val source = File(directory, "$sid.jsonl")
            if (!source.exists()) continue
            val samples = mutableListOf<Map<String, Any?>>()
            var budget = 0
            var chunk = 0
            var exhausted = false
            fun flush(): Boolean {
                if (samples.isEmpty()) return true
                val id = "${sid}_${chunk.toString().padStart(6, '0')}"
                chunk++
                val ack = File(state, "$id.ack")
                if (!ack.exists()) {
                    // No per-run batch cap: a cap forced retry() with exponential back-off, so a
                    // backlog drained ever more slowly. WorkManager's stop signal still bounds the run.
                    if (!SessionGate.canExport(context, s) || !keepRunning()) return false
                    // Upload time (server and phone clock) and the app/phone build, so delay
                    // = uploadedAt - each sample's savedTimeUtcMillis, and data can be split by
                    // app version or OS after updates.
                    val body = mapOf<String, Any?>("schemaVersion" to 2L, "payloadFormat" to "phone-raw-v1",
                        "uid" to s.uid, "pid" to s.pid, "sessionId" to sid,
                        "n" to samples.size.toLong(), "samples" to samples.toList(),
                        "uploadedAt" to FieldValue.serverTimestamp(),
                        "clientUploadTimeUtcMillis" to System.currentTimeMillis(),
                        "device" to deviceInfo)
                    SyncStatus.set("Uploading saved batch ${sent + 1}; waiting for server acknowledgement…")
                    Tasks.await(db.collection("participants").document(s.pid).collection("batches").document(id).set(body),
                        20, TimeUnit.SECONDS)
                    atomic(ack, "acknowledged")
                    sent++
                }
                samples.clear(); budget = 0
                return true
            }
            source.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    check(line.isNotBlank()) { "Blank observation in $sid" }
                    val record = JSONObject(line)
                    check(record.getString("sessionId") == sid)
                    val item = sample(record)
                    val size = JSONObject(item).toString().toByteArray(Charsets.UTF_8).size
                    check(size <= 128_000)
                    if (samples.size >= 100 || budget + size > 128_000) {
                        if (!flush()) { exhausted = true; break }
                    }
                    samples.add(item); budget += size
                }
                if (!exhausted && !flush()) exhausted = true
            }
            if (exhausted) return false
            // Only newly auto-managed chunks may be pruned, AFTER every batch ACK.
            // Legacy manual session files are retained.
            if (meta.optBoolean("autoManaged", false)) {
                if (source.delete()) {
                    marker.delete(); File(state, "$sid.sealed").delete()
                    state.listFiles()?.filter { it.name.startsWith("${sid}_") && it.name.endsWith(".ack") }
                        ?.forEach { it.delete() }
                }
            }
        }
        SyncStatus.set("Sync complete: $sent new batch(es) acknowledged by server.")
        return true
    }
    private fun sample(record: JSONObject): Map<String, Any?> {
        val stream = record.getString("stream")
        val name = ADAPTERS[stream]
        checkNotNull(name) { "No approved export adapter for $stream" }
        val values = record.getJSONObject("values")
        val data: Map<String, Any?> = if (stream == "location") {
            buildMap {
                put("lat", values.getDouble("latitude"))
                put("lon", values.getDouble("longitude"))
                if (values.has("accuracyMeters")) put("acc", values.getDouble("accuracyMeters"))
            }
        } else objectMap(values)
        return mapOf(
            "s" to name, "t" to record.getLong("eventTimeUtcMillis"), "d" to data,
            "observationId" to record.getString("observationId"),
            "units" to record.getString("units"),
            "source" to record.getString("source"),
            "receivedTimeUtcMillis" to record.getLong("receivedTimeUtcMillis"),
            "savedTimeUtcMillis" to record.getLong("savedTimeUtcMillis"),
            "monotonicTimeNanos" to record.getLong("monotonicTimeNanos"),
            "clockContextId" to record.getString("clockContextId"),
            "clockAnchor" to objectMap(record.getJSONObject("clockAnchor")),
            "quality" to objectMap(record.getJSONObject("quality")),
            "policyVersion" to record.getString("policyVersion"),
            "consentVersion" to record.getString("consentVersion")
        )
    }
    private companion object {
        /**
         * Export adapter registry. A stream absent here throws, and UploadWorker treats that as a
         * permanent failure, so every stream LocalCollector can persist must have an entry.
         */
        val ADAPTERS = mapOf(
            "accelerometer" to "accelerometer_summary",
            "gyroscope" to "gyroscope_raw",
            "steps" to "phone_steps",
            "location" to "location",
            "activity" to "activity_recognition",
            "light" to "ambient_light",
            "battery" to "battery_state",
            "screen" to "screen_state",
            "network" to "network_state",
            "app_visibility" to "app_visibility",
            "device_health" to "device_health",
            "app_runtime" to "app_runtime",
            "agent" to "agent_decision"
        )
    }

    private val deviceInfo: Map<String, Any?> by lazy {
        val pkg = try { context.packageManager.getPackageInfo(context.packageName, 0) } catch (_: Exception) { null }
        mapOf(
            "appVersionName" to (pkg?.versionName ?: ""),
            "appVersionCode" to (pkg?.let { if (android.os.Build.VERSION.SDK_INT >= 28) it.longVersionCode else 0L } ?: 0L),
            "manufacturer" to android.os.Build.MANUFACTURER,
            "model" to android.os.Build.MODEL,
            "androidRelease" to android.os.Build.VERSION.RELEASE,
            "androidSdk" to android.os.Build.VERSION.SDK_INT.toLong(),
            "securityPatch" to android.os.Build.VERSION.SECURITY_PATCH
        )
    }

    private fun objectMap(obj: JSONObject): Map<String, Any?> = obj.keys().asSequence()
        .associateWith { key -> jsonValue(obj.get(key)) }
    private fun jsonValue(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> objectMap(value)
        is JSONArray -> (0 until value.length()).map { jsonValue(value.get(it)) }
        else -> value
    }
}
