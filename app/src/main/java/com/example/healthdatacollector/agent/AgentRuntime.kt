package com.example.healthdatacollector.agent

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.TrafficStats
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.util.AtomicFile
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.healthdatacollector.MainActivity
import com.example.healthdatacollector.background.SyncJobs
import com.example.healthdatacollector.collection.LocalCollector
import org.json.JSONObject
import java.io.File
import java.time.ZoneId
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Upload deferral shared with UploadWorker. A user "Sync now" clears it: user control wins.
 */
object UploadGate {
    private fun file(c: Context) = File(File(c.noBackupFilesDir, "agentsense").apply { mkdirs() }, "upload-gate.txt")

    fun deferredUntil(c: Context): Long = try { file(c).readText().trim().toLong() } catch (_: Exception) { 0L }

    fun deferred(c: Context): Boolean = deferredUntil(c) > System.currentTimeMillis()

    fun defer(c: Context, untilUtc: Long) = writeAtomic(file(c), untilUtc.toString())

    fun clear(c: Context) { file(c).delete() }
}

/** Participant-facing requests. Each only explains and opens a settings page; it changes nothing. */
object ParticipantRequests {
    private const val CHANNEL = "agentsense-requests"
    private const val NOTIFICATION_BASE = 2100

    fun allowed(c: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        return c.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
    }

    fun show(c: Context, action: String): Boolean {
        if (!allowed(c)) return false
        val (title, text, intent) = when (action) {
            "request_battery_exemption" -> Triple(
                "Your phone may be pausing study data",
                "Battery optimization can pause data collection. If you are comfortable with it, you can exclude Health Data Collector in the battery optimization settings. This is optional.",
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            )
            "request_location_on" -> Triple(
                "Location is turned off",
                "Study location data cannot be recorded while location is off. You can turn it on in Settings if you wish. This is optional.",
                Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            )
            "request_permission" -> Triple(
                "A study permission is off",
                "One of the permissions you granted for the study is no longer allowed. Open the app to see which one. Granting it again is your choice.",
                Intent(c, MainActivity::class.java)
            )
            else -> return false
        }
        return try {
            val manager = c.getSystemService(NotificationManager::class.java) ?: return false
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Study requests", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Occasional, optional requests that help keep study data complete"
                }
            )
            val index = listOf("request_battery_exemption", "request_location_on", "request_permission").indexOf(action)
            val content = PendingIntent.getActivity(
                c, NOTIFICATION_BASE + index, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = Notification.Builder(c, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title).setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(content).setAutoCancel(true).build()
            manager.notify(NOTIFICATION_BASE + index, notification)
            true
        } catch (e: Exception) {
            android.util.Log.w("AgentSense", "Participant request not shown", e)
            false
        }
    }
}

private class AndroidEnvironment(private val c: Context, private val collector: LocalCollector) : AgentEnvironment {
    private val power = c.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val keyguard = c.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

    override fun nowUtc() = System.currentTimeMillis()
    override fun zone(): ZoneId = ZoneId.systemDefault()
    override fun enabledStreams() = collector.rows.filter { it.enabled && it.available }.map { it.id }.toSet()
    override fun permitted(stream: String) = collector.permitted(stream)
    override fun locationEnabled() = try {
        c.getSystemService(LocationManager::class.java)?.isLocationEnabled ?: true
    } catch (_: Exception) { true }
    override fun standbyRestricted() = try {
        (c.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager).appStandbyBucket >=
            UsageStatsManager.STANDBY_BUCKET_RARE
    } catch (_: Exception) { false }
    override fun interactiveNow() = try { power.isInteractive && !keyguard.isKeyguardLocked } catch (_: Exception) { false }
    override fun notificationsAllowed() = ParticipantRequests.allowed(c)
    override fun uidTrafficBytes(): Long? {
        val uid = Process.myUid()
        val tx = TrafficStats.getUidTxBytes(uid)
        val rx = TrafficStats.getUidRxBytes(uid)
        return if (tx < 0 || rx < 0) null else tx + rx
    }
}

private class AndroidEffects(
    private val c: Context,
    private val collector: LocalCollector,
    private val io: ExecutorService
) : AgentEffects {
    override fun restartStreams(ids: List<String>) = collector.restartStreams(ids)
    override fun setSampling(reduced: Boolean, reducedGps: Boolean) = collector.setSampling(reduced, reducedGps)
    // One serial executor keeps defer/flush ordered.
    override fun deferUploads(untilUtc: Long) { io.execute { UploadGate.defer(c, untilUtc) } }
    override fun flushUploads() { io.execute { UploadGate.clear(c); SyncJobs.request(c) } }
    override fun deliverRequest(action: String) = ParticipantRequests.show(c, action)
    override fun log(record: JSONObject) {
        record.put("agent", "AgentSense").put("agentSchemaVersion", 1).put("loggedUtc", System.currentTimeMillis())
        collector.persistAgentRecord(record)
    }
    override fun save(state: AgentState) {
        val text = state.toJson().toString()
        io.execute { try { writeAtomic(AgentRuntime.stateFile(c), text) } catch (e: Exception) {
            android.util.Log.e("AgentSense", "Could not save agent state", e)
        } }
    }
}

private fun writeAtomic(file: File, text: String) {
    file.parentFile?.mkdirs()
    val target = AtomicFile(file)
    val out = target.startWrite()
    try { out.write(text.toByteArray(Charsets.UTF_8)); target.finishWrite(out) }
    catch (e: Exception) { target.failWrite(out); throw e }
}

/**
 * Owns the agent for the lifetime of a recording run. Attached by CollectionService after the
 * collector starts, detached before it stops; never outlives the foreground service.
 */
object AgentRuntime {
    private val main = Handler(Looper.getMainLooper())
    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private var pkg: AgentPackage? = null
    private var agent: SensingAgent? = null
    private var collectorRef: LocalCollector? = null

    var ui by mutableStateOf(AgentUi()); private set
    var problem by mutableStateOf<String?>(null); private set
    val running: Boolean get() = agent != null

    internal fun stateFile(c: Context) = File(File(c.noBackupFilesDir, "agentsense").apply { mkdirs() }, "state.json")

    private fun loadState(c: Context): AgentState = try {
        val text = AtomicFile(stateFile(c)).openRead().bufferedReader().use { it.readText() }
        AgentState.fromJson(JSONObject(text))
    } catch (_: java.io.FileNotFoundException) { AgentState() }
    catch (e: Exception) {
        android.util.Log.e("AgentSense", "Agent state unreadable; starting from priors", e)
        AgentState()
    }

    private fun loadPackage(c: Context): AgentPackage? = pkg ?: try {
        AgentPackage.load(c).also { pkg = it; problem = null }
    } catch (e: Exception) {
        android.util.Log.e("AgentSense", "AgentSense package could not be loaded", e)
        problem = "AgentSense package could not be loaded: ${e.javaClass.simpleName}. Collection continues without the agent."
        null
    }

    /** Main thread. Collection must already be running. */
    fun attach(c: Context, collector: LocalCollector) {
        if (agent != null) return
        val app = c.applicationContext
        val p = loadPackage(app) ?: return
        val state = loadState(app)
        val a = SensingAgent(p, state, AndroidEnvironment(app, collector), AndroidEffects(app, collector, io))
        a.onUi = { ui = it }
        agent = a
        collectorRef = collector
        collector.observer = { stream, values ->
            try { a.observe(stream, values) } catch (e: Exception) { fail("observation", e) }
        }
        try { a.start() } catch (e: Exception) { fail("start", e) }
    }

    /** Main thread. A clean stop: the silence that follows is not counted as a gap. */
    fun detach(collector: LocalCollector) {
        collector.observer = null
        collectorRef = null
        agent?.let { try { it.stop() } catch (e: Exception) { android.util.Log.w("AgentSense", "Agent stop failed", e) } }
        agent = null
    }

    /** Main thread, every service tick. The agent must never take collection down with it. */
    fun tick() {
        val a = agent ?: return
        try { a.tick() } catch (e: Exception) { fail("turn", e) }
    }

    /** Any agent failure pauses the agent for this run; collection itself is never affected. */
    private fun fail(where: String, e: Exception) {
        android.util.Log.e("AgentSense", "Agent $where failed; agent paused for this run", e)
        problem = "Agent $where failed (${e.javaClass.simpleName}); agent paused until collection restarts. Collection continues."
        collectorRef?.observer = null
        collectorRef = null
        agent = null
    }

    fun setMode(c: Context, mode: AgentMode) {
        ui = ui.copy(mode = mode)
        val a = agent
        if (a != null) { a.setMode(mode); return }
        val app = c.applicationContext
        io.execute {
            val state = loadState(app)
            if (state.mode != mode) {
                state.mode = mode
                if (mode == AgentMode.SHADOW) { state.reducedSampling = false; state.reducedGps = false; state.uploadsDeferredUntil = 0 }
                if (mode != AgentMode.FULL) state.trials.removeAll { it.participant && !it.delivered }
                writeAtomic(stateFile(app), state.toJson().toString())
                if (mode == AgentMode.SHADOW) UploadGate.clear(app)
            }
        }
    }

    /** Dashboard, when collection is not running: show the persisted mode and package status. */
    fun prime(c: Context) {
        if (agent != null) return
        val app = c.applicationContext
        io.execute {
            val state = loadState(app)
            val p = try { pkg ?: AgentPackage.load(app) } catch (_: Exception) { null }
            main.post {
                if (agent == null) ui = ui.copy(
                    mode = state.mode,
                    contractStatus = p?.contract?.status ?: ui.contractStatus,
                    requestsMax = p?.contract?.requestsMaxPerDay ?: ui.requestsMax,
                    decisionsToday = state.decisionsToday, actionsToday = state.actionsToday,
                    holdbacksToday = state.holdbacksToday, requestsToday = state.requestsToday
                )
            }
        }
    }
}
