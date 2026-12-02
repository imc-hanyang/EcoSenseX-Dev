package com.example.healthdatacollector.agent

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings as AndroidSettings
import android.util.AtomicFile
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.healthdatacollector.MainActivity
import com.example.healthdatacollector.assistant.HelpDesk
import com.example.healthdatacollector.assistant.HelpTrampolineActivity
import com.example.healthdatacollector.R
import com.example.healthdatacollector.background.SyncJobs
import com.example.healthdatacollector.collection.DeviceStateSources
import com.example.healthdatacollector.collection.LocalCollector
import com.example.healthdatacollector.collection.SamplingPolicy
import com.google.firebase.firestore.FirebaseFirestore
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.ZoneId
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Upload policy shared with UploadWorker. In low-battery mode (or when the daily upload budget is
 * used) uploads wait for Wi-Fi or charging. A participant's "Sync now" overrides it for an hour.
 */
object UploadGate {
    private fun dir(c: Context) = File(c.noBackupFilesDir, "agentsense").apply { mkdirs() }
    private fun flag(c: Context) = File(dir(c), "upload-wifi-or-charging.txt")
    private fun override(c: Context) = File(dir(c), "upload-override.txt")

    fun wifiOrChargingOnly(c: Context, on: Boolean) { if (on) flag(c).writeText("1") else flag(c).delete() }

    fun clear(c: Context) { override(c).writeText((System.currentTimeMillis() + 3_600_000L).toString()) }

    /** True when uploads should wait now (flag set, no override, neither Wi-Fi nor charging). */
    fun deferred(c: Context): Boolean {
        if (!flag(c).exists()) return false
        val until = try { override(c).readText().trim().toLong() } catch (_: Exception) { 0L }
        if (until > System.currentTimeMillis()) return false
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val charging = (c.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).isCharging
        return !(wifi || charging)
    }
}

/** Participant-facing messages (Action table, section 4). Each only explains and opens a settings page. */
object ParticipantRequests {
    private const val CHANNEL = "agentsense-requests"
    private const val NOTIFICATION_BASE = 2100

    fun allowed(c: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        return c.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
    }

    fun show(c: Context, kind: String): Boolean {
        if (!allowed(c)) return false
        val (title, text, label) = when (kind) {
            "perm_location", "perm_location_background" -> Triple("Study data paused",
                "Location access was turned off, so the study can't record your location.", "Turn on")
            "perm_activity" -> Triple("Study data paused",
                "Physical activity access was turned off, so the study can't record your steps and activity.", "Turn on")
            "perm_usage_access" -> Triple("Study data paused",
                "Usage access was turned off, so the study can't record which apps are in use.", "Turn on")
            "exemption" -> Triple("Keep the study running",
                "Your phone may stop the study app to save battery. Allow it to run in the background?", "Allow")
            "service" -> Triple("Study app stopped", "The study app stopped and could not restart by itself.", "Restart")
            "remind" -> Triple("Quick check", "The study app may lose data soon. Opening it once keeps it running.", "Open")
            else -> return false
        }
        return try {
            val manager = c.getSystemService(NotificationManager::class.java) ?: return false
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Study requests", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Occasional, optional requests that help keep study data complete"
            })
            val id = NOTIFICATION_BASE + (kind.hashCode() and 0xff)
            // The fix button goes through the help trampoline so "opened settings but still stuck" can be noticed.
            val fix = PendingIntent.getActivity(c, id, Intent(c, HelpTrampolineActivity::class.java)
                .putExtra(HelpDesk.EXTRA_HELP_ISSUE, kind).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            // Assistant Tier 1: "Why?" opens the instant explanation; after the participant looks stuck it becomes "Get help".
            val offer = HelpDesk.offerDue(c, kind)
            val why = PendingIntent.getActivity(c, id + 0x100, Intent(c, MainActivity::class.java)
                .putExtra(HelpDesk.EXTRA_HELP_ISSUE, kind)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.notify(id, Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_collection).setContentTitle(title).setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(fix).setAutoCancel(true)
                .addAction(Notification.Action.Builder(null, label, fix).build())
                .addAction(Notification.Action.Builder(null, if (offer) "Get help" else "Why?", why).build()).build())
            HelpDesk.onRequestShown(c, kind)
            if (offer) HelpDesk.markOffered(c, kind, "notification")
            true
        } catch (e: Exception) {
            android.util.Log.w("EcoSenseX", "Participant request not shown", e)
            false
        }
    }
}

/** Test-plan setting and device tier, chosen on the debug screen; participants keep setting 5. */
object AgentPrefs {
    private fun p(c: Context) = c.getSharedPreferences("agentsense", Context.MODE_PRIVATE)
    fun setting(c: Context) = p(c).getInt("setting", Settings.FULL_AGENT)
    fun tier(c: Context) = p(c).getString("tier", "unknown") ?: "unknown"
    fun setSetting(c: Context, v: Int) = p(c).edit().putInt("setting", v).apply()
    fun setTier(c: Context, v: String) = p(c).edit().putString("tier", v).apply()
}

private class AndroidEnv(private val c: Context, private val collector: LocalCollector) : AgentEnv {
    private val power = c.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val keyguard = c.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
    private val batteryManager = c.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    private val sensors = c.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val version = try { c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "?" } catch (_: Exception) { "?" }

    override fun now() = System.currentTimeMillis()
    override fun zone(): ZoneId = ZoneId.systemDefault()
    override fun sdk() = Build.VERSION.SDK_INT
    override fun deviceModel(): String = Build.MODEL
    override fun appVersion() = version
    override fun enabledStreams() = collector.rows.filter { it.enabled && it.available }.map { it.id }.toSet()
    private fun granted(p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    override fun permissions(): Map<String, Boolean> = buildMap {
        put("location", granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION))
        if (Build.VERSION.SDK_INT >= 29) {
            put("location_background", granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
            put("activity", granted(Manifest.permission.ACTIVITY_RECOGNITION))
        }
        put("notifications", ParticipantRequests.allowed(c))
        put("usage_access", DeviceStateSources.usageAccessGranted(c))
    }
    override fun screenOn() = try { power.isInteractive } catch (_: Exception) { true }
    override fun unlocked() = try { power.isInteractive && !keyguard.isKeyguardLocked } catch (_: Exception) { false }
    override fun inCall(): Boolean = try {
        val m = (c.getSystemService(Context.AUDIO_SERVICE) as AudioManager).mode
        m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION
    } catch (_: Exception) { false }
    override fun battery(): BatterySnapshot {
        val i = try { c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) } catch (_: Exception) { null }
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val tenths = i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val plugged = i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val cc = try { batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) } catch (_: Exception) { Int.MIN_VALUE }
        return BatterySnapshot(
            pct = if (level >= 0 && scale > 0) level * 100.0 / scale else null,
            charging = plugged != 0 || batteryManager.isCharging,
            tempC = if (tenths != Int.MIN_VALUE) tenths / 10.0 else null,
            chargeCounterUah = cc.takeIf { it > 0 }?.toLong(),
            saver = try { power.isPowerSaveMode } catch (_: Exception) { false }
        )
    }
    override fun thermalStatus() = if (Build.VERSION.SDK_INT >= 29) try { power.currentThermalStatus } catch (_: Exception) { -1 } else -1
    override fun standbyBucket() = try {
        (c.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager).appStandbyBucket
    } catch (_: Exception) { 10 }
    override fun batteryOptimizationExempt() = try { power.isIgnoringBatteryOptimizations(c.packageName) } catch (_: Exception) { true }
    override fun network(): NetSnapshot {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val net = cm?.activeNetwork
        val caps = net?.let { cm.getNetworkCapabilities(it) }
        val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        // Only a hash of the network handle is kept, never the network name.
        val hash = if (wifi && net != null) MessageDigest.getInstance("SHA-256").digest(net.networkHandle.toString().toByteArray())
            .take(6).joinToString("") { "%02x".format(it) } else null
        return NetSnapshot(caps != null, wifi, caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true, hash)
    }
    override fun minutesToAlarm(): Long? = try {
        (c.getSystemService(Context.ALARM_SERVICE) as AlarmManager).nextAlarmClock?.triggerTime
            ?.let { (it - System.currentTimeMillis()) / 60_000L }?.takeIf { it >= 0 }
    } catch (_: Exception) { null }
    override fun gatingCapable(): Boolean {
        val movement = sensors.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) != null ||
            (sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.fifoMaxEventCount ?: 0) > 0
        val ar = Build.VERSION.SDK_INT < 29 || granted(Manifest.permission.ACTIVITY_RECOGNITION)
        return movement && ar
    }
    override fun lastSavedAt(stream: String) = collector.lastSavedAt[stream]
    override fun cpuTimeMs() = Process.getElapsedCpuTime()
    override fun uidBytes(): Long? {
        val uid = Process.myUid()
        val tx = TrafficStats.getUidTxBytes(uid); val rx = TrafficStats.getUidRxBytes(uid)
        return if (tx < 0 || rx < 0) null else tx + rx
    }
}

private class AndroidEffects(
    private val c: Context,
    private val collector: LocalCollector,
    private val io: ExecutorService,
    private val onMovement: () -> Unit
) : AgentEffects {
    private val sensors = c.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sigMotion = sensors.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
    private var watching = false
    private val listener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            watching = false   // one-shot: re-armed on the next Idle/Sleep entry
            Handler(Looper.getMainLooper()).post { onMovement() }
        }
    }

    override fun applyPolicy(policy: SamplingPolicy) = collector.applyPolicy(policy)
    override fun reregister(streams: List<String>) = collector.restartStreams(streams)
    override fun restartCollection() = collector.restartStreams(collector.rows.filter { it.enabled }.map { it.id })
    override fun notify(kind: String) = ParticipantRequests.show(c, kind)
    override fun uploadsOnlyOnWifiOrCharging(on: Boolean) { io.execute { UploadGate.wifiOrChargingOnly(c, on); if (!on) SyncJobs.request(c) } }
    override fun movementWatch(on: Boolean) {
        val s = sigMotion ?: return
        try {
            if (on && !watching) watching = sensors.requestTriggerSensor(listener, s)
            else if (!on && watching) { sensors.cancelTriggerSensor(listener, s); watching = false }
        } catch (_: Exception) { watching = false }
    }
    override fun log(event: JSONObject) {
        AgentRuntime.remember(event)
        collector.persistAgentRecord(event)
    }
    override fun save(state: JSONObject) {
        val text = state.toString()
        io.execute { try { writeAtomic(AgentRuntime.stateFile(c), text) } catch (e: Exception) {
            android.util.Log.e("EcoSenseX", "Could not save agent state", e)
        } }
    }
}

internal fun writeAtomic(file: File, text: String) {
    file.parentFile?.mkdirs()
    val target = AtomicFile(file)
    val out = target.startWrite()
    try { out.write(text.toByteArray(Charsets.UTF_8)); target.finishWrite(out) }
    catch (e: Exception) { target.failWrite(out); throw e }
}

/**
 * Owns the v2 agent for the lifetime of a recording run. Attached by CollectionService after the
 * collector starts, ticked every 5 s, detached before it stops. Any agent failure pauses the agent
 * for the run and restores Full sampling; collection continues.
 */
object AgentRuntime {
    private val main = Handler(Looper.getMainLooper())
    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private var core: AgentCore? = null
    private var collectorRef: LocalCollector? = null
    private var effectsRef: AndroidEffects? = null
    private var lastHeartbeatWrite = 0L
    private var lastContractFetch = 0L

    var ui by mutableStateOf(AgentUi()); private set
    var problem by mutableStateOf<String?>(null); private set
    /** Last events, newest first, for the debug screen. */
    var recent by mutableStateOf(listOf<String>()); private set
    val running: Boolean get() = core != null

    internal fun stateFile(c: Context) = File(File(c.noBackupFilesDir, "agentsense").apply { mkdirs() }, "state-v2.json")
    private fun contractFile(c: Context) = File(File(c.noBackupFilesDir, "agentsense").apply { mkdirs() }, "contract.json")
    fun heartbeatFile(c: Context) = File(File(c.noBackupFilesDir, "agentsense").apply { mkdirs() }, "heartbeat.txt")
    fun pendingFile(c: Context) = File(File(c.noBackupFilesDir, "agentsense").apply { mkdirs() }, "pending.jsonl")
    private val pendingLock = Any()

    /** Events written outside the agent (watchdog, assistant); folded into the agent log on the next tick or attach. */
    fun appendPending(c: Context, e: JSONObject) {
        synchronized(pendingLock) { try { pendingFile(c).appendText(e.toString() + "\n") } catch (_: Exception) { } }
    }

    internal fun remember(e: JSONObject) {
        val detail = e.optString("action", "").ifEmpty { e.optString("chosen", "").ifEmpty { e.optString("to", "") } }
        val line = "${e.optString("ts").take(19).replace('T', ' ')}  ${e.optString("type")}  $detail"
        main.post { recent = (listOf(line) + recent).take(60) }
    }

    private fun asset(c: Context, name: String) = c.assets.open("agentsense/$name").bufferedReader().use { it.readText() }

    /** Last valid contract on the phone, else the bundled v1 (Contract format, section 5). */
    fun loadContract(c: Context): Contract {
        val saved = try { contractFile(c).readText() } catch (_: Exception) { null }
        if (saved != null) try { return Contract.parse(saved) } catch (_: InvalidContract) { }
        return Contract.parse(asset(c, "contract.json"))
    }

    private fun loadState(c: Context): AgentState2 = try {
        AgentState2.fromJson(JSONObject(AtomicFile(stateFile(c)).openRead().bufferedReader().use { it.readText() }))
    } catch (_: java.io.FileNotFoundException) { AgentState2() }
    catch (e: Exception) {
        android.util.Log.e("EcoSenseX", "Agent state unreadable; starting from priors", e)
        AgentState2()
    }

    /** Main thread. Collection must already be running. */
    fun attach(c: Context, collector: LocalCollector) {
        if (core != null) return
        val app = c.applicationContext
        val a = try {
            val pack = RulePack.parse(asset(app, "rules.json"))
            val model = asset(app, "gap_forecaster.json")
            var holder: AgentCore? = null
            val effects = AndroidEffects(app, collector, io) { holder?.let { h -> safe("movement") { h.trigger("movement") } } }
            effectsRef = effects
            AgentCore(pack, loadContract(app), model, loadState(app), AndroidEnv(app, collector), effects,
                AgentPrefs.setting(app), AgentPrefs.tier(app)).also { holder = it }
        } catch (e: Exception) {
            android.util.Log.e("EcoSenseX", "Agent could not be created", e)
            problem = "EcoSenseX could not start (${e.javaClass.simpleName}). Collection continues without the agent."
            return
        }
        a.onUi = { ui = it }
        core = a
        collectorRef = collector
        problem = null
        collector.observer = { stream, values, ts -> safe("observation") { a.observe(stream, values, ts) } }
        safe("start") { a.start() }
        if (core != null) flushPending(app, a)
        com.example.healthdatacollector.background.WatchdogWorker.install(app)
    }

    /** Main thread. A clean stop. */
    fun detach(collector: LocalCollector) {
        collector.observer = null
        collectorRef = null
        effectsRef?.movementWatch(false)
        core?.let { try { it.stop() } catch (e: Exception) { android.util.Log.w("EcoSenseX", "Agent stop failed", e) } }
        core = null
    }

    /** Main thread, every service tick. */
    fun tick(c: Context) {
        val a = core ?: return
        safe("turn") { a.tick() }
        val now = System.currentTimeMillis()
        if (now - lastHeartbeatWrite >= 60_000L) {
            lastHeartbeatWrite = now
            val f = heartbeatFile(c.applicationContext)
            io.execute { try { f.writeText(now.toString()) } catch (_: Exception) { } }
            flushPending(c.applicationContext, a)
        }
        if (core != null && now - lastContractFetch >= 24 * 3_600_000L) { lastContractFetch = now; fetchContract(c.applicationContext, a) }
    }

    private fun safe(where: String, block: () -> Unit) {
        try { block() } catch (e: Exception) { fail(where, e) }
    }

    private fun fail(where: String, e: Exception) {
        android.util.Log.e("EcoSenseX", "Agent $where failed; agent paused for this run", e)
        problem = "Agent $where failed (${e.javaClass.simpleName}); agent paused until collection restarts. Collection continues."
        effectsRef?.movementWatch(false)
        collectorRef?.let { it.observer = null; it.applyPolicy(SamplingPolicy.Full) }
        collectorRef = null
        core = null
    }

    /** Events the watchdog wrote while the service was down (e.g. a silent restart). */
    private fun flushPending(c: Context, a: AgentCore) {
        val f = pendingFile(c)
        val lines = synchronized(pendingLock) {
            val l = try { if (f.exists()) f.readLines() else emptyList() } catch (_: Exception) { emptyList() }
            if (l.isNotEmpty()) f.delete()
            l
        }
        if (lines.isEmpty()) return
        lines.mapNotNull { try { JSONObject(it) } catch (_: Exception) { null } }.forEach { e -> safe("pending") { a.external(e) } }
    }

    /**
     * v2 contract fetch (Contract format, section 6): once a day on Wi-Fi or charging, read
     * contracts/{study_id} (field "json"); a valid higher version applies at the next bin boundary.
     */
    private fun fetchContract(c: Context, a: AgentCore) {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val wifi = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val charging = (c.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).isCharging
        if (!wifi && !charging) { lastContractFetch = 0L; return }
        try {
            FirebaseFirestore.getInstance().collection("contracts").document(a.contract.studyId).get()
                .addOnSuccessListener { doc ->
                    val text = doc.getString("json") ?: return@addOnSuccessListener
                    try {
                        val next = Contract.parse(text)
                        if (next.version > a.contract.version) {
                            io.execute { try { writeAtomic(contractFile(c), text) } catch (_: Exception) { } }
                            main.post { safe("contract") { a.offerContract(next) } }
                        }
                    } catch (e: InvalidContract) {
                        main.post { safe("contract") { a.rejectContract(e.field, e.message ?: "") } }
                    }
                }
        } catch (_: Exception) { }
    }

    // ---------------------------------------------------------------- debug screen

    fun setSetting(c: Context, s: Int) { AgentPrefs.setSetting(c, s); core?.let { safe("setting") { it.changeSetting(s) } } }
    fun setTier(c: Context, t: String) { AgentPrefs.setTier(c, t); core?.tier = t }
    fun mark(label: String) { core?.let { safe("mark") { it.mark(label) } } }
    fun timingLoop(): String = core?.timingLoop()?.let {
        String.format(java.util.Locale.US, "features %.3f / %.3f ms · predict %.3f / %.3f ms (median / p95) · heap %d KB",
            it.getDouble("features_ms_median"), it.getDouble("features_ms_p95"), it.getDouble("predict_ms_median"),
            it.getDouble("predict_ms_p95"), it.getLong("heap_kb"))
    } ?: "Needs at least one closed 6-hour block with data."
    fun reportNow() { core?.let { safe("report") { it.reportNow() } } }
}
