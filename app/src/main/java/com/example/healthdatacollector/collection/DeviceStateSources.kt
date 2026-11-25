package com.example.healthdatacollector.collection

import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.app.usage.StorageStatsManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * One observation produced by a device-state source. LocalCollector owns persistence; these
 * sources never write to disk themselves, so session binding, the serial writer and the
 * storage limit stay in exactly one place.
 */
data class StateSample(
    val stream: String,
    val values: JSONObject,
    val text: String,
    val unit: String,
    val eventTimeUtcMillis: Long,
    val monotonicTimeNanos: Long,
    val source: String,
    val quality: JSONObject = JSONObject()
)

/**
 * Device-state streams required by the AgentSense feature specification:
 * battery (level/charging/saver/temperature), screen (in_use), network (wifi/mobile/offline),
 * light, and app_visibility; plus device_health (thermal state, this app's CPU use and storage),
 * which is for monitoring the collector itself and is not read by the agent.
 *
 * Each stream is recorded two ways on purpose:
 *  - event callbacks capture transitions, which is what "1 if X at any time in the window" needs;
 *  - [heartbeat] takes a direct synchronous read, which guarantees at least one sample per
 *    15-minute window even when the platform defers broadcasts in Doze. h_streams_now and the
 *    contract data floors are presence tests, so a window must never be empty merely because
 *    nothing changed.
 *
 * All callbacks are delivered on the handler's thread (the main looper), matching the threading
 * LocalCollector.persist expects.
 */
class DeviceStateSources(
    private val context: Context,
    private val handler: Handler,
    private val sink: (StateSample) -> Unit
) {
    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val usage = if (Build.VERSION.SDK_INT >= 22)
        context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager else null

    private val active = mutableSetOf<String>()
    private var lastLightNanos = 0L
    private var lastLightLux: Float? = null
    private var lastHeartbeat = mutableMapOf<String, Long>()
    private var usageCursor = 0L
    private var lastForegroundKey: String? = null

    fun available(id: String): Boolean = when (id) {
        BATTERY, SCREEN, NETWORK, DEVICE_HEALTH, APP_RUNTIME -> true
        LIGHT -> sensors.getDefaultSensor(Sensor.TYPE_LIGHT) != null
        APP_VISIBILITY -> usage != null
        else -> false
    }

    /** Usage access is a special permission; the participant grants it in system Settings. */
    fun permitted(id: String): Boolean = when (id) {
        APP_VISIBILITY -> usageAccessGranted(context)
        else -> true
    }

    fun start(id: String): Boolean {
        if (!available(id) || !permitted(id) || id in active) return id in active
        val ok = when (id) {
            BATTERY -> registerBattery()
            SCREEN -> registerScreen()
            NETWORK -> registerNetwork()
            LIGHT -> registerLight()
            APP_VISIBILITY -> registerAppVisibility()
            DEVICE_HEALTH -> registerDeviceHealth()
            APP_RUNTIME -> registerRuntime()
            else -> false
        }
        if (ok) {
            active.add(id)
            lastHeartbeat.remove(id)
            sampleNow(id)
        }
        return ok
    }

    fun stop(id: String) {
        if (!active.remove(id)) return
        try {
            when (id) {
                BATTERY -> context.unregisterReceiver(batteryReceiver)
                SCREEN -> context.unregisterReceiver(screenReceiver)
                NETWORK -> connectivity.unregisterNetworkCallback(networkCallback)
                LIGHT -> { lightRegistered = false; sensors.unregisterListener(lightListener) }
                DEVICE_HEALTH -> unregisterDeviceHealth()
                APP_RUNTIME -> context.unregisterReceiver(runtimeReceiver)
            }
        } catch (_: Exception) {
            // Already torn down by the platform; nothing further to release.
        }
    }

    fun stopAll() = active.toList().forEach { stop(it) }

    /**
     * Called from the recording service tick. Emits a direct read for any active stream that has
     * not produced a sample recently, so every 15-minute window holds at least one observation.
     */
    private var appPollMillis = APP_POLL_MILLIS
    private var heartbeatMillis = STATE_HEARTBEAT_MILLIS

    /** v2 sampling policy: app usage poll and state heartbeat intervals. */
    fun setIntervals(appPollMs: Long, heartbeatMs: Long) {
        appPollMillis = appPollMs
        heartbeatMillis = heartbeatMs
    }

    fun heartbeat() {
        checkRuntimeChange()
        val now = SystemClock.elapsedRealtime()
        active.toList().forEach { id ->
            val interval = if (id == APP_VISIBILITY) appPollMillis else heartbeatMillis
            if (now - (lastHeartbeat[id] ?: 0L) >= interval) sampleNow(id)
        }
    }

    private fun sampleNow(id: String) {
        lastHeartbeat[id] = SystemClock.elapsedRealtime()
        when (id) {
            BATTERY -> emitBattery("heartbeat")
            SCREEN -> emitScreen("heartbeat")
            NETWORK -> emitNetwork("heartbeat")
            LIGHT -> if (power.isInteractive) repeatLight() // read only while the screen is on
            APP_VISIBILITY -> drainUsageEvents()
            DEVICE_HEALTH -> emitDeviceHealth("heartbeat")
            APP_RUNTIME -> emitRuntime(runtimeState(), "heartbeat")
        }
    }

    private fun emit(
        stream: String, values: JSONObject, text: String, unit: String, source: String
    ) = sink(
        StateSample(
            stream = stream,
            values = values,
            text = text,
            unit = unit,
            eventTimeUtcMillis = System.currentTimeMillis(),
            monotonicTimeNanos = SystemClock.elapsedRealtimeNanos(),
            source = source
        )
    )

    // ---------------------------------------------------------------- battery

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            val reason = when (intent?.action) {
                Intent.ACTION_POWER_CONNECTED -> "power-connected"
                Intent.ACTION_POWER_DISCONNECTED -> "power-disconnected"
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> "power-save-changed"
                else -> "battery-changed"
            }
            // ACTION_BATTERY_CHANGED fires on every level/voltage/temperature tick; those wait for
            // the 3-minute sample. Plugging, unplugging and battery saver are recorded at once.
            if (reason == "battery-changed") return
            emitBattery(reason)
            lastHeartbeat[BATTERY] = SystemClock.elapsedRealtime()
        }
    }

    private fun registerBattery(): Boolean = try {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33)
            context.registerReceiver(batteryReceiver, filter, null, handler, Context.RECEIVER_NOT_EXPORTED)
        else context.registerReceiver(batteryReceiver, filter, null, handler)
        true
    } catch (_: Exception) { false }

    private fun emitBattery(source: String) {
        // Sticky read: works while broadcasts are deferred in Doze.
        val sticky = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) { null } ?: return
        val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) level * 100.0 / scale else -1.0
        val plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val charging = plugged != 0 ||
            status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val saver = try { power.isPowerSaveMode } catch (_: Exception) { false }
        // Tenths of a degree Celsius, per BatteryManager; the contract's heat budget is in Celsius.
        val tenths = sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val values = JSONObject()
            .put("levelPercent", percent)
            .put("charging", charging)
            .put("pluggedType", when (plugged) {
                BatteryManager.BATTERY_PLUGGED_AC -> "ac"
                BatteryManager.BATTERY_PLUGGED_USB -> "usb"
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
                0 -> "none"
                else -> "other"
            })
            .put("batterySaver", saver)
            .put("lowBattery", percent in 0.0..19.999 && !charging)
        if (tenths != Int.MIN_VALUE) values.put("temperatureCelsius", tenths / 10.0)
        val text = buildString {
            append(if (percent >= 0) String.format(java.util.Locale.US, "%.0f%%", percent) else "level unknown")
            append(if (charging) " · charging" else " · on battery")
            if (saver) append(" · battery saver")
        }
        emit(BATTERY, values, text, "percent", source)
    }

    // ----------------------------------------------------------------- screen

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            if (LIGHT in active) when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> lightOn()
                Intent.ACTION_SCREEN_OFF -> lightOff()
            }
            emitScreen(
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> "screen-on"
                    Intent.ACTION_SCREEN_OFF -> "screen-off"
                    Intent.ACTION_USER_PRESENT -> "user-present"
                    else -> "screen-changed"
                }
            )
            lastHeartbeat[SCREEN] = SystemClock.elapsedRealtime()
        }
    }

    private fun registerScreen(): Boolean = try {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33)
            context.registerReceiver(screenReceiver, filter, null, handler, Context.RECEIVER_NOT_EXPORTED)
        else context.registerReceiver(screenReceiver, filter, null, handler)
        true
    } catch (_: Exception) { false }

    private fun emitScreen(source: String) {
        val interactive = try { power.isInteractive } catch (_: Exception) { false }
        val locked = try { keyguard.isKeyguardLocked } catch (_: Exception) { true }
        // feature_spec in_use: screen on OR phone unlocked at any time in the window.
        val inUse = interactive || !locked
        val values = JSONObject()
            .put("screenOn", interactive)
            .put("keyguardLocked", locked)
            .put("inUse", inUse)
        emit(SCREEN, values, if (inUse) "In use" else "Idle", "boolean", source)
    }

    // ---------------------------------------------------------------- network

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) = post("available")
        override fun onLost(network: android.net.Network) = post("lost")
        override fun onCapabilitiesChanged(network: android.net.Network, caps: NetworkCapabilities) = post("capabilities")
        private fun post(reason: String) {
            handler.post {
                // Capability callbacks also fire for signal-strength updates; record only a real
                // change of connection type, offline, validated or metered state.
                if (NETWORK in active && networkKey() != lastNetworkKey) {
                    emitNetwork(reason)
                    lastHeartbeat[NETWORK] = SystemClock.elapsedRealtime()
                }
            }
        }
    }

    private fun registerNetwork(): Boolean = try {
        connectivity.registerDefaultNetworkCallback(networkCallback, handler)
        true
    } catch (_: Exception) { false }

    private var lastNetworkKey: String? = null

    private fun networkKey(): String {
        val caps = try {
            connectivity.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
        } catch (_: Exception) { null } ?: return "none"
        return listOf(
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        ).joinToString(",")
    }

    private fun emitNetwork(source: String) {
        lastNetworkKey = networkKey()
        val caps = try {
            connectivity.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
        } catch (_: Exception) { null }
        val transport = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
            else -> "other"
        }
        val values = JSONObject()
            .put("transport", transport)
            .put("wifi", transport == "wifi")
            .put("mobileData", transport == "cellular")
            .put("offline", caps == null)
            .put("validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: false)
            .put("metered", !(caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ?: false))
        emit(NETWORK, values, transport, "category", source)
    }

    // ------------------------------------------------------------------ light

    private val lightListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val lux = event.values.firstOrNull() ?: return
            val first = lastLightLux == null
            val due = event.timestamp - lastLightNanos >= LIGHT_MIN_INTERVAL_NANOS
            if (!first && !due) return
            lastLightNanos = event.timestamp
            lastLightLux = lux
            lastHeartbeat[LIGHT] = SystemClock.elapsedRealtime()
            val utc = System.currentTimeMillis() -
                (SystemClock.elapsedRealtimeNanos() - event.timestamp) / 1_000_000L
            sink(
                StateSample(
                    stream = LIGHT,
                    values = JSONObject().put("illuminanceLux", lux.toDouble()),
                    text = String.format(java.util.Locale.US, "%.1f lx", lux),
                    unit = "lx",
                    eventTimeUtcMillis = utc,
                    monotonicTimeNanos = event.timestamp,
                    source = event.sensor.name,
                    quality = JSONObject().put("sensorAccuracy", event.accuracy)
                )
            )
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** Constant light produces no sensor events; repeat the last reading so every 3 min has one. */
    private fun repeatLight() {
        val lux = lastLightLux ?: return
        lastLightNanos = SystemClock.elapsedRealtimeNanos()
        sink(StateSample(LIGHT, JSONObject().put("illuminanceLux", lux.toDouble()).put("unchangedSincePreviousSample", true),
            String.format(java.util.Locale.US, "%.1f lx", lux), "lx", System.currentTimeMillis(),
            SystemClock.elapsedRealtimeNanos(), "heartbeat"))
    }

    private var lightRegistered = false

    /** Light is read only while the screen is on; it never wakes the phone (Controller rules, section 5). */
    private fun registerLight(): Boolean {
        if (sensors.getDefaultSensor(Sensor.TYPE_LIGHT) == null) return false
        lastLightNanos = 0L
        lastLightLux = null
        if (power.isInteractive) lightOn()
        return true
    }

    private fun lightOn() {
        if (lightRegistered) return
        val sensor = sensors.getDefaultSensor(Sensor.TYPE_LIGHT) ?: return
        lightRegistered = try {
            sensors.registerListener(lightListener, sensor, SensorManager.SENSOR_DELAY_NORMAL, handler)
        } catch (_: Exception) { false }
    }

    private fun lightOff() {
        if (!lightRegistered) return
        lightRegistered = false
        try { sensors.unregisterListener(lightListener) } catch (_: Exception) { }
    }

    // --------------------------------------------------------- app visibility

    /**
     * UsageStatsManager has no callback, so foreground changes are drained on the heartbeat.
     *
     * The feature specification uses app_visibility only as a member of h_streams_now, i.e. it
     * needs to know that a sample exists, not which application it was. Raw package names are
     * therefore pseudonymised with a per-installation salt kept in app-private no-backup storage.
     * Set RECORD_RAW_PACKAGE_NAMES to true only if the approved protocol covers them.
     */
    private fun registerAppVisibility(): Boolean {
        if (usage == null || !usageAccessGranted(context)) return false
        usageCursor = System.currentTimeMillis() - 60_000L
        lastForegroundKey = null
        return true
    }

    private fun drainUsageEvents() {
        val manager = usage ?: return
        if (!usageAccessGranted(context)) return
        val now = System.currentTimeMillis()
        val from = if (usageCursor <= 0L) now - APP_POLL_MILLIS else usageCursor
        val events = try { manager.queryEvents(from, now) } catch (_: Exception) { return }
        val event = UsageEvents.Event()
        var latestPackage: String? = null
        var latestAt = 0L
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val resumed = if (Build.VERSION.SDK_INT >= 29)
                event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
            else @Suppress("DEPRECATION") (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND)
            if (resumed && event.timeStamp >= latestAt) {
                latestAt = event.timeStamp
                latestPackage = event.packageName
            }
        }
        usageCursor = now
        if (latestPackage != null) {
            emitAppVisibility(latestPackage, if (latestAt > 0L) latestAt else now, unchanged = false)
            return
        }
        // No resume event in this interval: the previously observed app is still in front.
        // Record presence so the window is not empty, flagged so analysis can tell the two apart.
        lastForegroundKey?.let { emitAppVisibility(it, now, unchanged = true) }
    }

    private fun emitAppVisibility(packageName: String, at: Long, unchanged: Boolean) {
        val identifier = if (RECORD_RAW_PACKAGE_NAMES) packageName else pseudonym(packageName)
        lastForegroundKey = packageName
        val values = JSONObject()
            .put("foregroundApp", identifier)
            .put("identifierType", if (RECORD_RAW_PACKAGE_NAMES) "package_name" else "salted_sha256")
            .put("isCollectorApp", packageName == context.packageName)
            .put("unchangedSincePreviousSample", unchanged)
        appCategory(packageName)?.let { values.put("appCategory", it) }
        sink(
            StateSample(
                stream = APP_VISIBILITY,
                values = values,
                text = if (packageName == context.packageName) "This app in foreground" else "Another app in foreground",
                unit = "category",
                eventTimeUtcMillis = at,
                monotonicTimeNanos = SystemClock.elapsedRealtimeNanos(),
                source = "usage_stats"
            )
        )
    }

    private fun appCategory(packageName: String): String? = try {
        if (Build.VERSION.SDK_INT < 26) null else {
            val info = context.packageManager.getApplicationInfo(packageName, 0)
            android.content.pm.ApplicationInfo.getCategoryTitle(context, info.category)?.toString()
        }
    } catch (_: PackageManager.NameNotFoundException) { null } catch (_: Exception) { null }

    private fun pseudonym(packageName: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(salt())
        digest.update(packageName.toByteArray(Charsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }.take(32)
    }

    private fun salt(): ByteArray {
        cachedSalt?.let { return it }
        val file = File(context.noBackupFilesDir, "app-visibility-salt.bin")
        val value = try {
            if (file.exists() && file.length() == 32L) file.readBytes()
            else ByteArray(32).also { SecureRandom().nextBytes(it); file.writeBytes(it) }
        } catch (_: Exception) {
            // Never fall back to an unsalted hash; a volatile salt is still not reversible.
            ByteArray(32).also { SecureRandom().nextBytes(it) }
        }
        cachedSalt = value
        return value
    }

    private var cachedSalt: ByteArray? = null

    // ---------------------------------------------------------- device health

    /*
     * Monitoring of the phone and of the collector itself, not of the participant:
     *  - thermal: PowerManager thermal status (API 29+) and headroom (API 30+), plus battery
     *    temperature. Android does not expose CPU or skin temperatures to ordinary apps.
     *  - CPU: this app's own process only. Since Android 8, /proc/stat is closed to apps, so
     *    phone-wide CPU usage cannot be measured without root or system privileges.
     *  - storage: this app's code, data and cache (StorageStatsManager, own package, no
     *    permission needed), the unsent collection files, and free space on the phone.
     */
    private var lastCpuMillis = -1L
    private var lastCpuWallMillis = 0L
    private var storageCache: JSONObject? = null
    private var storageSampledAt = 0L
    private var thermalListener: Any? = null

    private fun registerDeviceHealth(): Boolean {
        lastCpuMillis = -1L
        storageCache = null
        if (Build.VERSION.SDK_INT >= 29) try {
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                handler.post {
                    if (DEVICE_HEALTH in active && status != lastThermalStatus) {
                        emitDeviceHealth("thermal-changed")
                        lastHeartbeat[DEVICE_HEALTH] = SystemClock.elapsedRealtime()
                    }
                }
            }
            power.addThermalStatusListener(listener)
            thermalListener = listener
        } catch (_: Exception) {
            // Thermal callbacks are optional; the heartbeat still reads the status.
        }
        return true
    }

    private fun unregisterDeviceHealth() {
        if (Build.VERSION.SDK_INT >= 29) (thermalListener as? PowerManager.OnThermalStatusChangedListener)?.let {
            try { power.removeThermalStatusListener(it) } catch (_: Exception) { }
        }
        thermalListener = null
    }

    private var lastThermalStatus = -1

    private fun emitDeviceHealth(source: String) {
        val values = JSONObject()
        // Thermal state.
        val status = if (Build.VERSION.SDK_INT >= 29)
            try { power.currentThermalStatus } catch (_: Exception) { -1 } else -1
        lastThermalStatus = status
        val batteryTemp = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?.takeIf { it != Int.MIN_VALUE }?.let { it / 10.0 }
        } catch (_: Exception) { null }
        values.put("thermalStatus", status)
        values.put("thermalStatusLabel", thermalLabel(status))
        if (Build.VERSION.SDK_INT >= 30) try {
            // 1.0 means the device has reached its throttling limit; NaN when unsupported.
            val headroom = power.getThermalHeadroom(THERMAL_FORECAST_SECONDS)
            if (!headroom.isNaN()) values.put("thermalHeadroom", headroom.toDouble())
        } catch (_: Exception) { }
        batteryTemp?.let { values.put("batteryTemperatureCelsius", it) }
        val overheating = if (status >= 0) status >= PowerManager.THERMAL_STATUS_SEVERE
            else (batteryTemp ?: 0.0) >= OVERHEAT_BATTERY_CELSIUS
        values.put("overheating", overheating)
        values.put("overheatingBasis", if (status >= 0) "thermal_status>=severe" else "battery_temperature>=45C")

        // This app's CPU use since the previous sample.
        val cpu = Process.getElapsedCpuTime()
        val wall = SystemClock.elapsedRealtime()
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        values.put("appCpuTimeMillis", cpu)
        values.put("cpuCores", cores)
        if (lastCpuMillis >= 0 && wall > lastCpuWallMillis) {
            val oneCore = (cpu - lastCpuMillis) * 100.0 / (wall - lastCpuWallMillis)
            values.put("appCpuPercentOfOneCore", oneCore)
            values.put("appCpuPercentOfDevice", oneCore / cores)
            values.put("appCpuIntervalSeconds", (wall - lastCpuWallMillis) / 1000.0)
        }
        lastCpuMillis = cpu
        lastCpuWallMillis = wall

        // Storage, refreshed every 15 minutes; it changes slowly and the query costs a binder call.
        val storage = storageCache?.takeIf { wall - storageSampledAt < STORAGE_REFRESH_MILLIS }
            ?: readStorage().also { storageCache = it; storageSampledAt = wall }
        storage.keys().forEach { values.put(it, storage.get(it)) }
        values.put("storageSampleAgeSeconds", (wall - storageSampledAt) / 1000)

        val text = buildString {
            append(thermalLabel(status).replaceFirstChar { it.uppercase() })
            batteryTemp?.let { append(String.format(java.util.Locale.US, " · %.1f °C", it)) }
            if (values.has("appCpuPercentOfDevice"))
                append(String.format(java.util.Locale.US, " · CPU %.1f%%", values.getDouble("appCpuPercentOfDevice")))
            if (storage.has("appTotalBytes"))
                append(String.format(java.util.Locale.US, " · %.1f MiB", storage.getLong("appTotalBytes") / 1_048_576.0))
        }
        emit(DEVICE_HEALTH, values, text, "mixed", source)
    }

    private fun readStorage(): JSONObject {
        val out = JSONObject()
        if (Build.VERSION.SDK_INT >= 26) try {
            val manager = context.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
            val stats = manager.queryStatsForPackage(StorageManager.UUID_DEFAULT, context.packageName, Process.myUserHandle())
            out.put("appCodeBytes", stats.appBytes)
            out.put("appDataBytes", stats.dataBytes) // includes cache
            out.put("appCacheBytes", stats.cacheBytes)
            out.put("appTotalBytes", stats.appBytes + stats.dataBytes)
        } catch (_: Exception) { }
        try {
            val pending = File(context.noBackupFilesDir, "collection").listFiles()?.sumOf { it.length() } ?: 0L
            out.put("unsentCollectionBytes", pending)
        } catch (_: Exception) { }
        try {
            val fs = StatFs(Environment.getDataDirectory().path)
            out.put("deviceFreeBytes", fs.availableBytes)
            out.put("deviceTotalBytes", fs.totalBytes)
        } catch (_: Exception) { }
        return out
    }

    private fun thermalLabel(status: Int): String = when (status) {
        0 -> "normal"
        1 -> "light"
        2 -> "moderate"
        3 -> "severe"
        4 -> "critical"
        5 -> "emergency"
        6 -> "shutdown"
        else -> "unknown"
    }

    // ------------------------------------------------------------- app runtime

    /*
     * How the system is treating the collector: Doze, App Standby bucket, battery saver,
     * battery-optimization exemption, permission state, and process starts with the reason the
     * previous process ended (Android 11+). Sampled every 3 minutes and recorded at once when any
     * of these change; `changed` lists which. Health Connect grants are checked by the importer,
     * not here (that check is asynchronous).
     */
    private var lastRuntimeKey: String? = null
    private var runtimeFirst = true

    private val runtimeReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) { checkRuntimeChange() }
    }

    private fun registerRuntime(): Boolean = try {
        val filter = IntentFilter().apply {
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) addAction("android.os.action.LIGHT_DEVICE_IDLE_MODE_CHANGED")
        }
        if (Build.VERSION.SDK_INT >= 33)
            context.registerReceiver(runtimeReceiver, filter, null, handler, Context.RECEIVER_NOT_EXPORTED)
        else context.registerReceiver(runtimeReceiver, filter, null, handler)
        lastRuntimeKey = null
        true
    } catch (_: Exception) { false }

    /** Cheap; called on every service tick so permission and bucket changes are caught quickly. */
    private fun checkRuntimeChange() {
        if (APP_RUNTIME !in active) return
        val state = runtimeState()
        val key = state.toString()
        if (key == lastRuntimeKey) return
        emitRuntime(state, "changed")
        lastHeartbeat[APP_RUNTIME] = SystemClock.elapsedRealtime()
    }

    private fun runtimeState(): JSONObject {
        val s = JSONObject()
        s.put("dozeDeep", try { power.isDeviceIdleMode } catch (_: Exception) { false })
        if (Build.VERSION.SDK_INT >= 33) s.put("dozeLight", try { power.isDeviceLightIdleMode } catch (_: Exception) { false })
        s.put("batterySaver", try { power.isPowerSaveMode } catch (_: Exception) { false })
        s.put("batteryOptimizationExempt", try { power.isIgnoringBatteryOptimizations(context.packageName) } catch (_: Exception) { false })
        if (Build.VERSION.SDK_INT >= 28) usage?.let {
            val bucket = try { it.appStandbyBucket } catch (_: Exception) { -1 }
            s.put("standbyBucket", bucket).put("standbyBucketLabel", bucketLabel(bucket))
        }
        val perms = JSONObject()
        fun p(name: String, permission: String) =
            perms.put(name, context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
        p("locationPrecise", android.Manifest.permission.ACCESS_FINE_LOCATION)
        p("locationApproximate", android.Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 29) {
            p("locationAllTheTime", android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            p("physicalActivity", android.Manifest.permission.ACTIVITY_RECOGNITION)
        }
        if (Build.VERSION.SDK_INT >= 33) p("notifications", android.Manifest.permission.POST_NOTIFICATIONS)
        perms.put("notificationsEnabled", try {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).areNotificationsEnabled()
        } catch (_: Exception) { false })
        perms.put("usageAccess", usageAccessGranted(context))
        perms.put("locationServicesOn", try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled else true
        } catch (_: Exception) { false })
        s.put("permissions", perms)
        return s
    }

    private fun emitRuntime(state: JSONObject, source: String) {
        val previous = lastRuntimeKey?.let { try { JSONObject(it) } catch (_: Exception) { null } }
        lastRuntimeKey = state.toString()
        val values = JSONObject(state.toString())
        if (previous != null) {
            val changed = org.json.JSONArray()
            state.keys().forEach { k ->
                if (k == "permissions") {
                    val now = state.getJSONObject(k); val before = previous.optJSONObject(k) ?: JSONObject()
                    now.keys().forEach { pk -> if (now.opt(pk) != before.opt(pk)) changed.put("permissions.$pk") }
                } else if (state.opt(k) != previous.opt(k)) changed.put(k)
            }
            values.put("changed", changed)
        }
        if (runtimeFirst) {
            runtimeFirst = false
            values.put("processStart", true)
            values.put("processUptimeSeconds", (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()) / 1000)
            previousExit()?.let { values.put("previousProcessExit", it) }
        }
        val text = buildString {
            append(if (values.optBoolean("dozeDeep")) "Doze" else "Active")
            values.optString("standbyBucketLabel").takeIf { it.isNotEmpty() }?.let { append(" · bucket $it") }
            if (values.optBoolean("batterySaver")) append(" · battery saver")
            val off = state.getJSONObject("permissions").let { p -> p.keys().asSequence().filter { !p.optBoolean(it) }.toList() }
            if (off.isNotEmpty()) append(" · missing: ${off.joinToString()}")
        }
        emit(APP_RUNTIME, values, text, "state", source)
    }

    /** Why the previous process of this app ended (Android 11+): low memory, crash, force-stop… */
    private fun previousExit(): JSONObject? {
        if (Build.VERSION.SDK_INT < 30) return null
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val info = am.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() ?: return null
            JSONObject().put("reason", info.reason).put("reasonLabel", exitLabel(info.reason))
                .put("timestampUtcMillis", info.timestamp).put("importance", info.importance)
                .put("description", info.description ?: "")
        } catch (_: Exception) { null }
    }

    private fun exitLabel(reason: Int): String = when (reason) {
        1 -> "exit_self"; 2 -> "signaled"; 3 -> "low_memory"; 4 -> "crash"; 5 -> "crash_native"
        6 -> "anr"; 7 -> "initialization_failure"; 8 -> "permission_change"; 9 -> "excessive_resource_usage"
        10 -> "user_requested"; 11 -> "user_stopped"; 12 -> "dependency_died"; 13 -> "other"
        14 -> "freezer"; 15 -> "package_state_change"; 16 -> "package_updated"
        else -> "unknown"
    }

    private fun bucketLabel(bucket: Int): String = when (bucket) {
        5 -> "exempted"; 10 -> "active"; 20 -> "working_set"; 30 -> "frequent"
        40 -> "rare"; 45 -> "restricted"; 50 -> "never"
        else -> "unknown"
    }

    companion object {
        const val BATTERY = "battery"
        const val SCREEN = "screen"
        const val NETWORK = "network"
        const val LIGHT = "light"
        const val APP_VISIBILITY = "app_visibility"
        const val DEVICE_HEALTH = "device_health"
        const val APP_RUNTIME = "app_runtime"

        /** Streams whose presence defines h_streams_now in the AgentSense feature specification. */
        val PREDICTOR_STREAMS = listOf("activity", "app_visibility", "battery", "light", "location", "steps")

        /** Set true only when the approved study protocol covers raw foreground package names. */
        const val RECORD_RAW_PACKAGE_NAMES = false

        // Sampling policy: one reading per stream every 3 minutes (plus instant state changes for
        // screen, network, charging/battery saver and thermal status).
        private const val LIGHT_MIN_INTERVAL_NANOS = 180_000_000_000L
        private const val STATE_HEARTBEAT_MILLIS = 180_000L
        private const val APP_POLL_MILLIS = 180_000L
        private const val STORAGE_REFRESH_MILLIS = 15 * 60_000L
        private const val THERMAL_FORECAST_SECONDS = 10
        private const val OVERHEAT_BATTERY_CELSIUS = 45.0

        fun usageAccessGranted(context: Context): Boolean = try {
            val ops = context.getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
            val mode = if (Build.VERSION.SDK_INT >= 29)
                ops.unsafeCheckOpNoThrow(
                    android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(), context.packageName
                )
            else @Suppress("DEPRECATION") ops.checkOpNoThrow(
                android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(), context.packageName
            )
            if (mode == android.app.AppOpsManager.MODE_DEFAULT)
                context.checkSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS) ==
                    PackageManager.PERMISSION_GRANTED
            else mode == android.app.AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) { false }

        fun usageAccessSettings(): Intent =
            Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS)
    }
}
