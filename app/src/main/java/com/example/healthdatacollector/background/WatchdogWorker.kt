package com.example.healthdatacollector.background

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.example.healthdatacollector.agent.AgentPrefs
import com.example.healthdatacollector.agent.AgentRuntime
import com.example.healthdatacollector.agent.ParticipantRequests
import com.example.healthdatacollector.agent.Settings
import com.example.healthdatacollector.settings.ConsentPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * ACT-RESTART-SERVICE (Action table): if collection was left running but the service has not
 * written a heartbeat for 45 min (killed by the OS or an OEM battery killer), restart it silently.
 * At most 3 tries in an hour, then one notification with a Restart button. Runs only with the full
 * agent (setting 5) and contract consent silent_restart. The agent logs these events on its next start.
 */
class WatchdogWorker(c: Context, p: WorkerParameters) : Worker(c, p) {
    override fun doWork(): Result {
        val c = applicationContext
        try {
            if (AgentPrefs.setting(c) != Settings.FULL_AGENT) return Result.success()
            val s = SessionGate.read(c) ?: return Result.success()
            val prefs = ConsentPreferences(c)
            if (!prefs.collectionAllowed(s.uid) || !prefs.collectionIntent(s.uid)) return Result.success()
            val contract = AgentRuntime.loadContract(c)
            val last = try { AgentRuntime.heartbeatFile(c).readText().trim().toLong() } catch (_: Exception) { return Result.success() }
            val now = System.currentTimeMillis()
            if (now - last < 45 * MIN) return Result.success()
            val triesFile = File(AgentRuntime.heartbeatFile(c).parentFile, "watchdog-tries.txt")
            val tries = try { triesFile.readLines().mapNotNull { it.trim().toLongOrNull() } } catch (_: Exception) { emptyList() }
                .filter { now - it < 60 * MIN }
            val pending = AgentRuntime.pendingFile(c)
            fun write(e: JSONObject) = pending.appendText(e.toString() + "\n")
            if (tries.size < 3) {
                if (!contract.allows("silent_restart")) {
                    write(JSONObject().put("type", "shield_block").put("action", "ACT-RESTART-SERVICE").put("reason", "consent")
                        .put("detail", "contract consent.silent_restart is false").put("at_ms", now))
                    return Result.success()
                }
                triesFile.writeText((tries + now).joinToString("\n"))
                write(JSONObject().put("type", "action").put("action_id", UUID.randomUUID().toString())
                    .put("action", "ACT-RESTART-SERVICE").put("trigger", "SERVICE_DOWN (no heartbeat for ${(now - last) / MIN} min)")
                    .put("consent_key", "silent_restart").put("user_facing", false).put("rule_ids", JSONArray(listOf("HEALTH-SERVICE", "P8")))
                    .put("cls", 0).put("executed", true).put("at_ms", now))
                CollectionService.resume(c)
            } else if (contract.allows("notify_user")) {
                val noted = File(triesFile.parentFile, "watchdog-notified.txt")
                val lastNote = try { noted.readText().trim().toLong() } catch (_: Exception) { 0L }
                if (now - lastNote > 24 * 60 * MIN && ParticipantRequests.show(c, "service")) {
                    noted.writeText(now.toString())
                    write(JSONObject().put("type", "action").put("action_id", UUID.randomUUID().toString())
                        .put("action", "ACT-SERVICE-NOTIFY").put("trigger", "3 silent restarts failed in 1 h")
                        .put("consent_key", "notify_user").put("user_facing", true).put("rule_ids", JSONArray(listOf("HEALTH-SERVICE")))
                        .put("executed", true).put("at_ms", now))
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("Watchdog", "Watchdog check failed", e)
        }
        return Result.success()
    }

    companion object {
        private const val MIN = 60_000L
        fun install(c: Context) {
            WorkManager.getInstance(c).enqueueUniquePeriodicWork("agentsense-watchdog", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES).build())
        }
    }
}
