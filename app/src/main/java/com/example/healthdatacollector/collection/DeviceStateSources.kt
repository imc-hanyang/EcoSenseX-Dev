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
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.PowerManager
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
 * light, and app_visibility.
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
        BATTERY, SCREEN, NETWORK -> true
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
                LIGHT -> sensors.unregisterListener(lightListener)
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
    fun heartbeat() {
        val now = SystemClock.elapsedRealtime()
        active.toList().forEach { id ->
            val interval = if (id == APP_VISIBILITY) APP_POLL_MILLIS else STATE_HEARTBEAT_MILLIS
            if (now - (lastHeartbeat[id] ?: 0L) >= interval) sampleNow(id)
        }
    }

    private fun sampleNow(id: String) {
        lastHeartbeat[id] = SystemClock.elapsedRealtime()
        when (id) {
            BATTERY -> emitBattery("heartbeat")
            SCREEN -> emitScreen("heartbeat")
            NETWORK -> emitNetwork("heartbeat")
            LIGHT -> Unit // sensor-driven; the listener decimates to at least one per minute
            APP_VISIBILITY -> drainUsageEvents()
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
                if (NETWORK in active) {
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

    private fun emitNetwork(source: String) {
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
            val changed = lastLightLux?.let { kotlin.math.abs(lux - it) >= LIGHT_CHANGE_LUX } ?: true
            val due = event.timestamp - lastLightNanos >= LIGHT_MIN_INTERVAL_NANOS
            if (!changed && !due) return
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

    private fun registerLight(): Boolean = try {
        val sensor = sensors.getDefaultSensor(Sensor.TYPE_LIGHT)
        lastLightNanos = 0L
        lastLightLux = null
        sensor != null && sensors.registerListener(
            lightListener, sensor, SensorManager.SENSOR_DELAY_NORMAL, handler
        )
    } catch (_: Exception) { false }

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

    companion object {
        const val BATTERY = "battery"
        const val SCREEN = "screen"
        const val NETWORK = "network"
        const val LIGHT = "light"
        const val APP_VISIBILITY = "app_visibility"

        /** Streams whose presence defines h_streams_now in the AgentSense feature specification. */
        val PREDICTOR_STREAMS = listOf("activity", "app_visibility", "battery", "light", "location", "steps")

        /** Set true only when the approved study protocol covers raw foreground package names. */
        const val RECORD_RAW_PACKAGE_NAMES = false

        private const val LIGHT_MIN_INTERVAL_NANOS = 60_000_000_000L
        private const val LIGHT_CHANGE_LUX = 10f
        private const val STATE_HEARTBEAT_MILLIS = 120_000L
        private const val APP_POLL_MILLIS = 60_000L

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
