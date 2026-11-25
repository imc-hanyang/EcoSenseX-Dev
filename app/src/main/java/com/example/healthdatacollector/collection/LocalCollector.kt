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
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority

data class StreamRow(val id: String, val title: String, val available: Boolean,
                     val enabled: Boolean = false, val status: String = "Off", val reading: String = "No reading yet",
                     val savedAt: Long? = null)

class LocalCollector(private val context: Context) : SensorEventListener {
    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val locations = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val main = Handler(Looper.getMainLooper())
    private val executor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(256), ThreadPoolExecutor.AbortPolicy())
    private val directory = File(context.noBackupFilesDir, "collection").apply { mkdirs() }
    private val types = mapOf("steps" to Sensor.TYPE_STEP_COUNTER,
        "accelerometer" to Sensor.TYPE_ACCELEROMETER, "gyroscope" to Sensor.TYPE_GYROSCOPE)
    private val STATE_STREAMS = setOf(DeviceStateSources.BATTERY, DeviceStateSources.SCREEN,
        DeviceStateSources.NETWORK, DeviceStateSources.LIGHT, DeviceStateSources.APP_VISIBILITY,
        DeviceStateSources.DEVICE_HEALTH, DeviceStateSources.APP_RUNTIME)
    private var session = ""
    private var stepBaseline: Float? = null
    private var lastStepCounter: Float? = null
    private val lastAccepted = mutableMapOf<String, Long>()
    private val runId = UUID.randomUUID().toString()
    private val clockAnchor = JSONObject().put("elapsedNanos", SystemClock.elapsedRealtimeNanos())
        .put("utcMillis", System.currentTimeMillis())
    private var closed = false
    /**
     * AgentSense observation hook, main thread: every saved observation's stream id, values and
     * event time (v2 needs values for carry-forward comparisons and mode triggers).
     */
    var observer: ((String, JSONObject, Long) -> Unit)? = null
    /** Sampling policy set by the agent's controller (v2: Full, Low, Idle, Sleep, Minimal). */
    var policy: SamplingPolicy = SamplingPolicy.Full
        private set
    /** Wall-clock time of the last saved record per stream (main thread), for health checks. */
    val lastSavedAt = HashMap<String, Long>()
    private val fused = LocationServices.getFusedLocationProviderClient(context)
    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) { result.locations.forEach { onLocationChanged(it) } }
    }
    // Accelerometer summary accumulator (sensor timestamps, so batched delivery is fine).
    private var accStartNanos = -1L
    private var accN = 0
    private var accSx = 0.0; private var accSy = 0.0; private var accSz = 0.0
    private var accSm = 0.0; private var accSm2 = 0.0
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
        StreamRow("app_visibility", "Foreground app", stateSources.available(DeviceStateSources.APP_VISIBILITY)),
        StreamRow("device_health", "Phone temperature, app CPU and storage", stateSources.available(DeviceStateSources.DEVICE_HEALTH)),
        StreamRow("app_runtime", "App running state and permissions", stateSources.available(DeviceStateSources.APP_RUNTIME))))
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
    fun backgroundLocationGranted(): Boolean = Build.VERSION.SDK_INT < 29 ||
        context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    /**
     * Default-on selection without the UI: every available, permitted stream the participant has
     * not opted out of. A service started in the background may only use location with
     * "Allow all the time"; otherwise Android 14+ refuses the location service type.
     */
    fun enableDefaults(optedOut: Set<String>, startedInBackground: Boolean) {
        rows.filter { it.available && !it.enabled && it.id !in optedOut }.forEach { row ->
            if (row.id == "location" && startedInBackground && !backgroundLocationGranted()) return@forEach
            if (permitted(row.id)) toggle(row.id, true)
        }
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
        if (running) flushAccelerometer()
        running = false
        sensors.unregisterListener(this); fused.removeLocationUpdates(locationCallback)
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
        if (id in policy.paused) { update(id) { it.copy(status = "Paused (${policy.name})") }; return }
        try {
            val ok = when {
                id == "location" -> {
                    val precise = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    // Fused provider (Controller rules, section 5): balanced power in Full, low power
                    // in low-battery; high accuracy is never requested without precise permission.
                    val priority = if (!precise && policy.locationPriority == Priority.PRIORITY_HIGH_ACCURACY)
                        Priority.PRIORITY_BALANCED_POWER_ACCURACY else policy.locationPriority
                    val request = LocationRequest.Builder(priority, policy.locationIntervalMs)
                        .setMinUpdateIntervalMillis(policy.locationIntervalMs)
                        .setMaxUpdateDelayMillis(policy.locationMaxDelayMs)
                        .build()
                    fused.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
                    true
                }
                id == "activity" -> activitySource.start(policy.activityIntervalMs)
                id in STATE_STREAMS -> stateSources.start(id)
                id == "accelerometer" -> {
                    accStartNanos = -1L
                    val sensor = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                    sensor != null && sensors.registerListener(this, sensor, policy.accelPeriodUs, policy.motionLatencyUs)
                }
                id == "gyroscope" -> {
                    val sensor = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
                    sensor != null && sensors.registerListener(this, sensor, policy.gyroPeriodUs, policy.motionLatencyUs)
                }
                else -> {
                    val sensor = types[id]?.let { sensors.getDefaultSensor(it) }
                    sensor != null && sensors.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
                }
            }
            update(id) { it.copy(status = if (ok) "Waiting for reading" else "Source unavailable") }
        } catch (_: SecurityException) { denied(id) }
        catch (_: Exception) { update(id) { it.copy(status = "Could not start source") } }
    }
    private fun stopStream(id: String) {
        when {
            id == "location" -> fused.removeLocationUpdates(locationCallback)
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
     * AgentSense v2 controller: switch to another sampling policy. Only the streams whose
     * settings changed are re-registered; paused streams stop until a later policy resumes them.
     */
    fun applyPolicy(next: SamplingPolicy) {
        val old = policy
        policy = next
        stateSources.setIntervals(next.appPollMs, next.stateHeartbeatMs)
        if (closed || !running) return
        val restart = mutableListOf<String>()
        if (old.locationIntervalMs != next.locationIntervalMs || old.locationPriority != next.locationPriority ||
            old.locationMaxDelayMs != next.locationMaxDelayMs) restart += "location"
        if (old.accelPeriodUs != next.accelPeriodUs || old.motionLatencyUs != next.motionLatencyUs ||
            old.accelSummaryMs != next.accelSummaryMs) restart += "accelerometer"
        if (old.gyroPeriodUs != next.gyroPeriodUs || old.motionLatencyUs != next.motionLatencyUs) restart += "gyroscope"
        if (old.activityIntervalMs != next.activityIntervalMs) restart += "activity"
        rows.filter { it.enabled }.forEach { row ->
            val wasPaused = row.id in old.paused; val isPaused = row.id in next.paused
            when {
                isPaused && !wasPaused -> { stopStream(row.id); update(row.id) { it.copy(status = "Paused (${next.name})") } }
                !isPaused && wasPaused -> startStream(row.id)
                !isPaused && row.id in restart -> { flushAccelerometer(); stopStream(row.id); startStream(row.id) }
            }
        }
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
        flushPendingStep()
        try { stateSources.heartbeat() }
        catch (e: Exception) { android.util.Log.w("LocalCollector", "Device-state heartbeat failed", e) }
    }
    override fun onSensorChanged(event: SensorEvent) {
        val id = types.entries.firstOrNull { it.value == event.sensor.type }?.key ?: return
        if (!running || rows.none { it.id == id && it.enabled }) return
        if (id == "accelerometer") { accumulateAccelerometer(event); return }
        if (id == "gyroscope") {
            // 950 ms tolerance at 1 Hz so normal jitter does not drop every other sample.
            val stride = if (policy.gyroStrideMs <= 1_000) 950_000_000L else policy.gyroStrideMs * 1_000_000L
            val previous = lastAccepted[id]
            if (previous != null && event.timestamp - previous < stride) return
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
        val quality = JSONObject().put("sensorAccuracy", event.accuracy)
        if (id == "steps") {
            // The counter is cumulative, so keeping only the latest value loses no steps. Save at
            // most one reading per STEP_INTERVAL; heartbeat() flushes the held one when due.
            val due = event.timestamp - lastStepSavedNanos >= STEP_INTERVAL_NANOS
            if (!due) { pendingStep = PendingStep(values, text, utc, event.timestamp, event.sensor.name, received, quality); return }
            pendingStep = null
            lastStepSavedNanos = event.timestamp
        }
        persist(id, values, text, unit, utc, event.timestamp, event.sensor.name, received, quality)
    }

    private data class PendingStep(val values: JSONObject, val text: String, val utc: Long, val nanos: Long,
                                   val source: String, val received: Long, val quality: JSONObject)
    private var pendingStep: PendingStep? = null
    private var lastStepSavedNanos = Long.MIN_VALUE / 2

    private fun flushPendingStep() {
        val p = pendingStep ?: return
        if (SystemClock.elapsedRealtimeNanos() - lastStepSavedNanos < STEP_INTERVAL_NANOS) return
        pendingStep = null
        if (!running || rows.none { it.id == "steps" && it.enabled }) return
        lastStepSavedNanos = SystemClock.elapsedRealtimeNanos()
        persist("steps", p.values, p.text, "steps", p.utc, p.nanos, p.source, p.received, p.quality)
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** One summary per policy window: mean x/y/z, mean and std of magnitude (v2 accelerometer summary). */
    private fun accumulateAccelerometer(event: SensorEvent) {
        if (accStartNanos < 0) accStartNanos = event.timestamp
        val x = event.values[0].toDouble(); val y = event.values[1].toDouble(); val z = event.values[2].toDouble()
        val m = kotlin.math.sqrt(x * x + y * y + z * z)
        accN++; accSx += x; accSy += y; accSz += z; accSm += m; accSm2 += m * m
        if (event.timestamp - accStartNanos >= policy.accelSummaryMs * 1_000_000L) flushAccelerometer(event.timestamp)
    }

    private fun flushAccelerometer(endNanos: Long = SystemClock.elapsedRealtimeNanos()) {
        if (accN == 0 || accStartNanos < 0) { accStartNanos = -1L; return }
        val n = accN.toDouble()
        val mean = accSm / n
        val std = kotlin.math.sqrt(kotlin.math.max(0.0, accSm2 / n - mean * mean))
        val values = JSONObject().put("x", accSx / n).put("y", accSy / n).put("z", accSz / n)
            .put("magnitudeMean", mean).put("magnitudeStd", std).put("n", accN)
            .put("windowSeconds", (endNanos - accStartNanos) / 1e9)
        val received = System.currentTimeMillis()
        val utc = received - (SystemClock.elapsedRealtimeNanos() - endNanos) / 1_000_000L
        accN = 0; accSx = 0.0; accSy = 0.0; accSz = 0.0; accSm = 0.0; accSm2 = 0.0; accStartNanos = -1L
        persist("accelerometer", values, String.format(java.util.Locale.US, "|a| %.2f ± %.3f m/s² (n=%d)", mean, std, n.toInt()),
            "m/s²", utc, endNanos, "accelerometer_summary", received, JSONObject().put("summary", true))
    }

    fun onLocationChanged(location: Location) {
        if (!running || rows.none { it.id == "location" && it.enabled }) return
        val value = JSONObject().put("latitude", location.latitude).put("longitude", location.longitude)
        if (location.hasAccuracy()) value.put("accuracyMeters", location.accuracy.toDouble())
        val text = String.format(java.util.Locale.US, "%.5f, %.5f · ±%.0f m", location.latitude, location.longitude, location.accuracy)
        persist("location", value, text, "degrees", location.time, location.elapsedRealtimeNanos,
            location.provider ?: "unknown", System.currentTimeMillis(), JSONObject())
    }

    private fun persist(id: String, values: JSONObject, text: String, unit: String,
                        eventUtc: Long, monotonic: Long, source: String, received: Long, quality: JSONObject) {
        if (id != AGENT_STREAM) {
            lastSavedAt[id] = System.currentTimeMillis()
            observer?.let { hook ->
                try { hook(id, values, eventUtc) }
                catch (e: Exception) { android.util.Log.w("LocalCollector", "Agent observer failed", e) }
            }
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
        // 1 GiB: about 1.5 days offline at ~0.5 MB/min. Uploads every 10 min normally keep a few MB queued.
        const val STORAGE_LIMIT_BYTES = 1024L * 1024 * 1024
        private const val RESCAN_EVERY = 500
        const val AGENT_STREAM = "agent"
        /* Rates come from SamplingPolicy (AgentSense v2, 2026-11-25). Steps stay event-driven,
         * saved at most every 3 minutes (the counter is cumulative, so nothing is lost). */
        private const val STEP_INTERVAL_NANOS = 180_000_000_000L
    }
}
