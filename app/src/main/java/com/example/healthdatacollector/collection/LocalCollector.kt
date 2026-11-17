package com.example.healthdatacollector.collection

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.*
import android.location.*
import android.os.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import com.example.healthdatacollector.export.FirestoreSync
import com.example.healthdatacollector.settings.ConsentPreferences

data class StreamRow(val id: String, val title: String, val available: Boolean,
                     val enabled: Boolean = false, val status: String = "Off", val reading: String = "No reading yet",
                     val savedAt: Long? = null)

class LocalCollector(private val context: Context) : SensorEventListener, LocationListener {
    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val locations = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val main = Handler(Looper.getMainLooper())
    private val executor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(256), ThreadPoolExecutor.AbortPolicy())
    private val directory = File(context.noBackupFilesDir, "collection").apply { mkdirs() }
    private val types = mapOf("steps" to Sensor.TYPE_STEP_COUNTER,
        "accelerometer" to Sensor.TYPE_ACCELEROMETER, "gyroscope" to Sensor.TYPE_GYROSCOPE)
    private val STATE_STREAMS = setOf(DeviceStateSources.BATTERY, DeviceStateSources.SCREEN,
        DeviceStateSources.NETWORK, DeviceStateSources.LIGHT, DeviceStateSources.APP_VISIBILITY)
    private var session = ""
    private var stepBaseline: Float? = null
    private var lastStepCounter: Float? = null
    private val lastAccepted = mutableMapOf<String, Long>()
    private val runId = UUID.randomUUID().toString()
    private val clockAnchor = JSONObject().put("elapsedNanos", SystemClock.elapsedRealtimeNanos())
        .put("utcMillis", System.currentTimeMillis())
    private var closed = false
    /**
     * AgentSense observation hook, main thread. Receives every saved observation's stream id;
     * values only for device-state streams (contract: timestamps only for sensor streams).
     */
    var observer: ((String, JSONObject?) -> Unit)? = null
    // Sampling policy set by the agent; never below the contract's data floors.
    private var motionPeriodUs = MOTION_PERIOD_US
    private var motionStrideNanos = MOTION_STRIDE_NANOS
    private var locationIntervalMs = LOCATION_INTERVAL_MS
    // Writer-thread only: cached total size of the collection directory, -1 when a rescan is due.
    private var storedBytes = -1L
    private var writesSinceScan = 0

    val cloud = FirestoreSync(context)
    private val stateSources = DeviceStateSources(context, main) { acceptStateSample(it) }
    private val activitySource = ActivitySource(context)
    var rows by mutableStateOf(listOf(
        StreamRow("steps", "Steps", sensors.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null),
        StreamRow("location", "Location", locations.allProviders.any { it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER }),
        StreamRow("accelerometer", "Accelerometer", sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null),
        StreamRow("gyroscope", "Gyroscope", sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null),
        StreamRow("activity", "Physical activity", activitySource.available()),
        StreamRow("light", "Ambient light", stateSources.available(DeviceStateSources.LIGHT)),
        StreamRow("battery", "Battery and power state", stateSources.available(DeviceStateSources.BATTERY)),
        StreamRow("screen", "Screen and unlock state", stateSources.available(DeviceStateSources.SCREEN)),
        StreamRow("network", "Network connectivity", stateSources.available(DeviceStateSources.NETWORK)),
        StreamRow("app_visibility", "Foreground app", stateSources.available(DeviceStateSources.APP_VISIBILITY))))
        private set
    var running by mutableStateOf(false); private set
    var count by mutableStateOf(0L); private set
    var bytes by mutableStateOf(0L); private set
    var lastSaved by mutableStateOf<Long?>(null); private set
    var notice by mutableStateOf("Loading local storage…"); private set
    var ready by mutableStateOf(false); private set

    init {
        executor.execute {
            try {
                cloud.recoverClosedFiles()
                val logs = directory.listFiles()?.filter { it.extension == "jsonl" }.orEmpty()
                val size = logs.sumOf { it.length() }
                var total = 0L
                var latest: Long? = null
                logs.forEach { file -> file.forEachLine { line ->
                    try { val item = JSONObject(line); total++
                        val t = item.getLong("savedTimeUtcMillis")
                        latest = maxOf(latest ?: t, t)
                    } catch (_: Exception) { }
                } }
                main.post { bytes = size; count = total; lastSaved = latest; ready = true
                    notice = "Local storage ready. Background collection requires consent and Start." }
            } catch (_: Exception) { main.post { notice = "Cannot read local storage. Collection is disabled." } }
        }
    }

    fun permissions(id: String): Array<String> = when {
        id == "location" -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        (id == "steps" || id == "activity") && Build.VERSION.SDK_INT >= 29 -> arrayOf(Manifest.permission.ACTIVITY_RECOGNITION)
        else -> emptyArray()
    }
    /** True when this stream needs a special permission granted in system Settings, not a dialog. */
    fun needsSpecialAccess(id: String): Boolean = id == "app_visibility"
    fun permitted(id: String): Boolean {
        if (id == "app_visibility") return DeviceStateSources.usageAccessGranted(context)
        val p = permissions(id)
        return p.isEmpty() || p.any { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }
    private fun update(id: String, transform: (StreamRow) -> StreamRow) {
        rows = rows.map { if (it.id == id) transform(it) else it }
    }
    fun denied(id: String) { update(id) { it.copy(enabled = false, status = "Permission required") } }
    fun toggle(id: String, enabled: Boolean) {
        if (!rows.any { it.id == id && it.available }) return
        if (enabled && !permitted(id)) { denied(id); return }
        update(id) { it.copy(enabled = enabled, status = if (enabled) "Ready" else "Stopped") }
        if (running) { if (enabled) startStream(id) else stopStream(id) }
    }
    fun start() {
        if (!ready || closed || running || rows.none { it.enabled }) return
        session = UUID.randomUUID().toString()
        try {
            cloud.registerSession(session)
        } catch (e: Exception) {
            notice = "Cannot bind session to account. Sign in again or check local storage."
            return
        }
        stepBaseline = null
        lastStepCounter = null
        lastAccepted.clear(); running = true
        rows.filter { it.enabled }.forEach { startStream(it.id) }
        notice = "Recording in foreground service. Use Stop to end collection."
    }
    fun stop(message: String = "Stopped. Saved observations remain on this device.") {
        if (closed) return
        running = false
        sensors.unregisterListener(this); locations.removeUpdates(this)
        stateSources.stopAll(); activitySource.stop()
        rows = rows.map { if (it.enabled) it.copy(status = "Stopped") else it }
        notice = message
        val stoppedSession = session
        if (stoppedSession.isNotEmpty()) {
            try {
                executor.execute { cloud.sealSession(stoppedSession) }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                notice = "Could not seal session. Local data retained; do not upload yet."
            }
        }
    }

    fun rotateForBackground() {
        if (closed || !running) return
        val previousSession = session
        val nextSession = UUID.randomUUID().toString()
        try {
            cloud.registerSession(nextSession)
            // Sensor callbacks and this method run on main, so queued records already
            // captured their previous session before the serial sealing operation.
            session = nextSession
            executor.execute { cloud.sealSession(previousSession) }
        } catch (e: Exception) {
            stop("Could not rotate local chunk. Collection stopped; saved data retained.")
        }
    }

    fun uploadSavedData() {
        if (closed || running || cloud.busy) return
        try {
            executor.execute {
                main.post { cloud.uploadCompleted() }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            notice = "Recorder queue unavailable. Try again after writes finish."
        }
    }
    @Suppress("MissingPermission")
    private fun startStream(id: String) {
        if (!permitted(id)) { denied(id); return }
        try {
            val ok = when {
                id == "location" -> {
                    val precise = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    val providers = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
                        .filter { locations.allProviders.contains(it) && locations.isProviderEnabled(it) && (precise || it != LocationManager.GPS_PROVIDER) }
                    providers.forEach { locations.requestLocationUpdates(it, locationIntervalMs, 0f, this, Looper.getMainLooper()) }
                    providers.isNotEmpty()
                }
                id == "activity" -> activitySource.start()
                id in STATE_STREAMS -> stateSources.start(id)
                else -> {
                    val sensor = types[id]?.let { sensors.getDefaultSensor(it) }
                    sensor != null && sensors.registerListener(this, sensor, motionPeriodUs)
                }
            }
            update(id) { it.copy(status = if (ok) "Waiting for reading" else "Source unavailable") }
        } catch (_: SecurityException) { denied(id) }
        catch (_: Exception) { update(id) { it.copy(status = "Could not start source") } }
    }
    private fun stopStream(id: String) {
        when {
            id == "location" -> locations.removeUpdates(this)
            id == "activity" -> activitySource.stop()
            id in STATE_STREAMS -> stateSources.stop(id)
            else -> types[id]?.let { sensors.getDefaultSensor(it) }?.let { sensors.unregisterListener(this, it) }
        }
    }

    /**
     * Entry point for sources that produce their own observations (device state, activity
     * recognition). Persistence stays in this class so session binding, the serial writer and the
     * storage limit are enforced in one place.
     */
    fun acceptStateSample(sample: StateSample) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { acceptStateSample(sample) }; return }
        if (closed || !running || rows.none { it.id == sample.stream && it.enabled }) return
        persist(sample.stream, sample.values, sample.text, sample.unit,
            sample.eventTimeUtcMillis, sample.monotonicTimeNanos, sample.source,
            System.currentTimeMillis(), sample.quality)
    }

    /** AgentSense restart_sensing: re-register silent sources that are selected and running. */
    fun restartStreams(ids: List<String>) {
        if (closed || !running) return
        ids.filter { id -> rows.any { it.id == id && it.enabled } }.forEach { id ->
            try { stopStream(id); startStream(id) }
            catch (e: Exception) { android.util.Log.w("LocalCollector", "Restart of $id failed", e) }
        }
    }

    /**
     * AgentSense lower/restore_sampling and reduce_gps_rate. Reduced rates stay far above the
     * contract floors (15 minutes): motion 1 Hz, location once a minute.
     */
    fun setSampling(reduced: Boolean, reducedGps: Boolean) {
        val motionUs = if (reduced) REDUCED_MOTION_PERIOD_US else MOTION_PERIOD_US
        val strideNs = if (reduced) REDUCED_MOTION_STRIDE_NANOS else MOTION_STRIDE_NANOS
        val locationMs = if (reduced || reducedGps) REDUCED_LOCATION_INTERVAL_MS else LOCATION_INTERVAL_MS
        val motionChanged = motionUs != motionPeriodUs
        val locationChanged = locationMs != locationIntervalMs
        motionPeriodUs = motionUs; motionStrideNanos = strideNs; locationIntervalMs = locationMs
        if (closed || !running) return
        val restart = mutableListOf<String>()
        if (motionChanged) restart += listOf("accelerometer", "gyroscope")
        if (locationChanged) restart += "location"
        restartStreams(restart)
    }

    /** Agent decision records ride the same session files and export path as observations. */
    fun persistAgentRecord(record: JSONObject) {
        if (closed || !running) return
        val now = System.currentTimeMillis()
        persist(AGENT_STREAM, record, record.optString("decision", record.optString("type", "agent")),
            "record", now, SystemClock.elapsedRealtimeNanos(), "agentsense", now, JSONObject())
    }

    /**
     * Driven by the recording service tick. Takes a direct read of any active device-state stream
     * that has gone quiet, so no 15-minute window is empty merely because nothing changed.
     */
    fun heartbeat() {
        if (closed || !running) return
        try { stateSources.heartbeat() }
        catch (e: Exception) { android.util.Log.w("LocalCollector", "Device-state heartbeat failed", e) }
    }
    override fun onSensorChanged(event: SensorEvent) {
        val id = types.entries.firstOrNull { it.value == event.sensor.type }?.key ?: return
        if (!running || rows.none { it.id == id && it.enabled }) return
        if (id != "steps") {
            val previous = lastAccepted[id]
            if (previous != null && event.timestamp - previous < motionStrideNanos) return
            lastAccepted[id] = event.timestamp
        }
        val received = System.currentTimeMillis()
        val values = JSONObject()
        val text: String
        val unit: String
        if (id == "steps") {
            val raw = event.values[0]
            val reset = lastStepCounter?.let { raw < it } ?: false
            if (stepBaseline == null || reset) stepBaseline = raw
            lastStepCounter = raw
            val delta = (raw - (stepBaseline ?: raw)).toLong()
            values.put("rawCounter", raw.toDouble()).put("stepsSinceBaseline", delta).put("counterReset", reset)
            text = "$delta steps since baseline"; unit = "steps"
        } else {
            values.put("x", event.values[0].toDouble()).put("y", event.values[1].toDouble()).put("z", event.values[2].toDouble())
            unit = if (id == "accelerometer") "m/s²" else "rad/s"
            text = String.format(java.util.Locale.US, "X %.3f   Y %.3f   Z %.3f %s", event.values[0], event.values[1], event.values[2], unit)
        }
        val utc = received - (SystemClock.elapsedRealtimeNanos() - event.timestamp) / 1_000_000L
        persist(id, values, text, unit, utc, event.timestamp, event.sensor.name, received,
            JSONObject().put("sensorAccuracy", event.accuracy))
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    override fun onLocationChanged(location: Location) {
        if (!running || rows.none { it.id == "location" && it.enabled }) return
        val value = JSONObject().put("latitude", location.latitude).put("longitude", location.longitude)
        if (location.hasAccuracy()) value.put("accuracyMeters", location.accuracy.toDouble())
        val text = String.format(java.util.Locale.US, "%.5f, %.5f · ±%.0f m", location.latitude, location.longitude, location.accuracy)
        persist("location", value, text, "degrees", location.time, location.elapsedRealtimeNanos,
            location.provider ?: "unknown", System.currentTimeMillis(), JSONObject())
    }
    override fun onProviderDisabled(provider: String) {
        if (running) update("location") { it.copy(status = "Provider disabled; waiting for location") }
    }
    override fun onProviderEnabled(provider: String) = Unit
    @Deprecated("Legacy location callback")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    private fun persist(id: String, values: JSONObject, text: String, unit: String,
                        eventUtc: Long, monotonic: Long, source: String, received: Long, quality: JSONObject) {
        if (id != AGENT_STREAM) observer?.let { hook ->
            try { hook(id, if (id in AGENT_VISIBLE_STREAMS) values else null) }
            catch (e: Exception) { android.util.Log.w("LocalCollector", "Agent observer failed", e) }
        }
        val activeSession = session
        val record = JSONObject().put("schemaVersion", 1).put("observationId", UUID.randomUUID().toString())
            .put("sessionId", activeSession).put("clockContextId", runId).put("clockAnchor", clockAnchor)
            .put("stream", id).put("eventTimeUtcMillis", eventUtc).put("receivedTimeUtcMillis", received)
            .put("monotonicTimeNanos", monotonic).put("source", source).put("values", values)
            .put("units", unit).put("quality", quality).put("policyVersion", "background-phone-v3")
            .put("consentVersion", ConsentPreferences.COLLECTION_VERSION)
        try {
            executor.execute {
                try {
                    val saved = System.currentTimeMillis()
                    record.put("savedTimeUtcMillis", saved)
                    val data = (record.toString() + "\n").toByteArray(Charsets.UTF_8)
                    // Rescan on first write, every RESCAN_EVERY writes, and whenever the cached
                    // total is near the cap, so uploads pruning files cannot strand the counter high.
                    if (storedBytes < 0 || writesSinceScan >= RESCAN_EVERY ||
                        storedBytes > STORAGE_LIMIT_BYTES * 8 / 10) {
                        storedBytes = directory.listFiles()?.sumOf { it.length() } ?: 0L
                        writesSinceScan = 0
                    }
                    check(storedBytes + data.size <= STORAGE_LIMIT_BYTES) { "Storage limit reached" }
                    val file = File(directory, "$activeSession.jsonl")
                    java.io.FileOutputStream(file, true).use { out -> out.write(data); out.fd.sync() }
                    storedBytes += data.size
                    writesSinceScan++
                    val total = storedBytes
                    main.post {
                        if (!closed) {
                            count++; bytes = total; lastSaved = saved
                            update(id) { it.copy(reading = text, savedAt = saved,
                                status = if (running && it.enabled) "Recording" else "Stopped") }
                        }
                    }
                } catch (_: Exception) {
                    storedBytes = -1L
                    main.post { if (!closed) stop("Storage write failed or 50 MB limit reached. Collection stopped.") }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            stop("Local writer queue is full. Collection stopped; some incoming data was not saved.")
        }
    }
    fun close() {
        if (closed) return
        stop(); closed = true; executor.shutdown()
    }

    /**
     * Only these streams are derived from physical-activity recognition. Device state, light,
     * network and foreground-app streams must not drag ACTIVITY_RECOGNITION into their start path.
     */
    fun needsActivityRecognition(): Boolean = rows.any { it.enabled && it.id in RECOGNITION_STREAMS }

    /** Streams that make the foreground service a health workload rather than a location one. */
    fun hasSensorStreams(): Boolean = rows.any { it.enabled && it.id != "location" }

    companion object {
        val RECOGNITION_STREAMS = setOf("steps", "activity")
        const val STORAGE_LIMIT_BYTES = 50L * 1024 * 1024
        private const val RESCAN_EVERY = 500
        const val AGENT_STREAM = "agent"
        /** The only streams whose values the agent may read: device state, not sensors. */
        val AGENT_VISIBLE_STREAMS = setOf("battery", "screen", "network")
        private const val MOTION_PERIOD_US = 200_000
        private const val MOTION_STRIDE_NANOS = 200_000_000L
        private const val LOCATION_INTERVAL_MS = 5_000L
        private const val REDUCED_MOTION_PERIOD_US = 1_000_000
        private const val REDUCED_MOTION_STRIDE_NANOS = 1_000_000_000L
        private const val REDUCED_LOCATION_INTERVAL_MS = 60_000L
    }
}
