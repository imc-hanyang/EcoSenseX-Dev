package com.example.healthdatacollector.assistant

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.compose.runtime.mutableStateOf
import com.example.healthdatacollector.MainActivity
import com.example.healthdatacollector.agent.AgentRuntime
import com.example.healthdatacollector.background.CollectionRuntime
import com.example.healthdatacollector.background.SessionGate
import com.example.healthdatacollector.collection.DeviceStateSources
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import org.json.JSONObject
import java.time.LocalDate
import java.util.Date
import java.util.Locale

/**
 * EcoSenseX assistant on the phone (implementation guide for Sam, 2026-11-25).
 *
 * Tier 1 (instant "Why?") and Tier 3 (KakaoTalk hand-off) always work. Tier 2 follows the study's
 * assistantMode: "api" (default) sends the question to the Cloud Function `answerHelpQuestion`,
 * which re-runs the checks and asks Gemini; "shadow" runs the checks on the phone only and
 * records what the assistant would have done; "off" hands off straight away. The assistant only talks: nothing here
 * changes a setting or triggers an agent action ("Fix it" only opens the system settings page,
 * the same page the agent's own request opens).
 *
 * Leaves the phone: the cleaned question, language, phone model, Android version, issue code and
 * the study code (participant id). No sensor values, location or account identifiers.
 */
object HelpDesk {
    const val STUDY_ID = "agentsense-testbed"
    const val KAKAO_PLACEHOLDER = "https://pf.kakao.com/_REPLACE_WITH_STUDY_CHANNEL"
    const val EXTRA_HELP_ISSUE = "help_issue"
    private const val CONFIG_REFRESH_MS = 30 * 60_000L
    private const val QUESTION_TTL_DAYS = 30L
    private const val OPENED_GRACE_MS = 2 * 60_000L

    /** Set by MainActivity (notification "Why?" / "Get help"); the dashboard opens the help screen. */
    val openRequest = mutableStateOf<String?>(null)

    fun korean(): Boolean = Locale.getDefault().language == "ko"

    // ------------------------------------------------------------------ per-study config

    data class Config(val mode: AssistantMode, val kakaoUrl: String, val timeoutSec: Int) {
        val kakaoSet get() = kakaoUrl.startsWith("http") && kakaoUrl != KAKAO_PLACEHOLDER
    }

    private fun prefs(c: Context) = c.getSharedPreferences("help_desk", Context.MODE_PRIVATE)

    /** Cached copy of Firestore studyConfig/{study}; defaults: api mode (Gemini via the server), placeholder channel, 20 s. */
    fun config(c: Context): Config = prefs(c).let {
        Config(AssistantMode.parse(it.getString("mode", "api")), it.getString("kakao", KAKAO_PLACEHOLDER) ?: KAKAO_PLACEHOLDER,
            it.getInt("timeout", 20))
    }

    /** Study teams change mode, channel link and timeout in Firestore, without an app update. */
    fun refreshConfig(c: Context) {
        val p = prefs(c)
        val now = System.currentTimeMillis()
        if (now - p.getLong("config_at", 0L) < CONFIG_REFRESH_MS) return
        p.edit().putLong("config_at", now).apply()
        try {
            FirebaseFirestore.getInstance().collection("studyConfig").document(STUDY_ID).get().addOnSuccessListener { d ->
                if (!d.exists()) return@addOnSuccessListener
                p.edit().apply {
                    d.getString("assistantMode")?.let { putString("mode", it) }
                    d.getString("kakaoChannelUrl")?.let { putString("kakao", it.trim()) }
                    d.getLong("answerTimeoutSec")?.let { putInt("timeout", it.toInt().coerceIn(5, 120)) }
                }.apply()
            }.addOnFailureListener { p.edit().putLong("config_at", 0L).apply() }
        } catch (_: Exception) { }
    }

    // ------------------------------------------------------------------ issues

    /** The system settings page for an issue: the same page the agent's request opens. */
    fun fixIntent(c: Context, issue: String?): Intent? {
        val details = Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${c.packageName}"))
        return when (issue) {
            "perm_location", "perm_location_background", "perm_activity" -> details
            "perm_usage_access" -> Intent(AndroidSettings.ACTION_USAGE_ACCESS_SETTINGS)
            "exemption" -> Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${c.packageName}"))
            "service", "remind" -> Intent(c, MainActivity::class.java)
            else -> null
        }
    }

    private fun granted(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** Whether the problem behind an issue is still there. */
    fun resolved(c: Context, issue: String): Boolean = when (issue) {
        "perm_location" -> granted(c, Manifest.permission.ACCESS_FINE_LOCATION) || granted(c, Manifest.permission.ACCESS_COARSE_LOCATION)
        "perm_location_background" -> Build.VERSION.SDK_INT < 29 || granted(c, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        "perm_activity" -> Build.VERSION.SDK_INT < 29 || granted(c, Manifest.permission.ACTIVITY_RECOGNITION)
        "perm_usage_access" -> DeviceStateSources.usageAccessGranted(c)
        "exemption" -> (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(c.packageName)
        "service" -> CollectionRuntime.get(c.applicationContext).running
        else -> true   // "remind": opening the app is the fix
    }

    // ------------------------------------------------------------------ "looks stuck" offers

    /** Called by ParticipantRequests each time the agent shows a request. */
    fun onRequestShown(c: Context, issue: String) {
        val p = prefs(c)
        val shown = p.getInt("shown_$issue", 0)
        // A request shown again while the problem is still there counts as ignored.
        p.edit().putInt("shown_$issue", shown + 1).putInt("ignored_$issue", if (shown > 0) p.getInt("ignored_$issue", 0) + 1 else 0)
            .putLong("last_shown_$issue", System.currentTimeMillis()).apply()
        log(c, "request_shown", issue)
    }

    /** Called when a request's button (or Fix it) opened the settings page. */
    fun onSettingsOpened(c: Context, issue: String) {
        prefs(c).edit().putLong("opened_$issue", System.currentTimeMillis()).apply()
        log(c, "settings_opened", issue)
    }

    private val TRACKED = listOf("perm_location", "perm_location_background", "perm_activity", "perm_usage_access", "exemption", "service")

    private fun clearIfResolved(c: Context, issue: String): Boolean {
        if (!resolved(c, issue)) return false
        val p = prefs(c)
        if (p.contains("shown_$issue") || p.contains("opened_$issue")) {
            p.edit().remove("shown_$issue").remove("ignored_$issue").remove("opened_$issue").remove("last_shown_$issue").apply()
            log(c, "issue_resolved", issue)
        }
        return true
    }

    /**
     * Offer help when someone looks stuck, without nagging: after the same request was ignored
     * twice, or a settings page was opened but the problem is still there 2 minutes later; at most
     * once per issue per day.
     */
    fun offerDue(c: Context, issue: String): Boolean {
        if (clearIfResolved(c, issue)) return false
        val p = prefs(c)
        if (p.getLong("offer_day_$issue", -1L) == LocalDate.now().toEpochDay()) return false
        val opened = p.getLong("opened_$issue", 0L)
        return p.getInt("ignored_$issue", 0) >= 2 || (opened > 0 && System.currentTimeMillis() - opened >= OPENED_GRACE_MS)
    }

    fun markOffered(c: Context, issue: String, where: String) {
        prefs(c).edit().putLong("offer_day_$issue", LocalDate.now().toEpochDay()).apply()
        log(c, "offer_shown", issue, JSONObject().put("where", where))
    }

    /** The issue to offer help for on the dashboard, if any. */
    fun dashboardOffer(c: Context): String? = TRACKED.firstOrNull { offerDue(c, it) }

    /** Most recent unresolved issue the agent asked about (for the help screen's "Why?"). */
    fun currentIssue(c: Context): String? {
        val p = prefs(c)
        return TRACKED.filter { p.contains("shown_$it") && !clearIfResolved(c, it) }
            .maxByOrNull { p.getLong("last_shown_$it", 0L) }
    }

    // ------------------------------------------------------------------ Tier 2 (shadow) + Tier 3

    private var index: HelpRules.Index? = null
    private fun index(c: Context): HelpRules.Index = index ?: HelpRules.Index(
        HelpRules.parseDocs(c.assets.open("assistant/approved_docs.json").bufferedReader().use { it.readText() })).also { index = it }

    private fun askedToday(c: Context): Int = prefs(c).getInt("asked_${LocalDate.now().toEpochDay()}", 0)

    /** What the help screen does next: show a hand-off now, or wait for the server's answer. */
    data class Asked(val triage: Triage, val pending: DocumentReference?)

    /** The server's reply: an answer, or a hand-off with its reason (timeout included). */
    data class Reply(val answer: String?, val reason: String)

    private val SERVER_MODES = setOf(AssistantMode.API, AssistantMode.SELF_HOSTED)

    /**
     * Runs the checks on the phone first (instant, offline). Always-a-person topics, the daily
     * limit, mode off and shadow mode are handed off right away; otherwise, in api/self-hosted
     * mode, the question is written as "pending" for the server (Cloud Function → Gemini).
     * Logs the outcome without the question text.
     */
    fun ask(c: Context, question: String, issue: String?): Asked {
        val started = System.currentTimeMillis()
        val cfg = config(c)
        val t = try { HelpRules.triage(question, cfg.mode, askedToday(c), index(c)) }
        catch (e: Exception) { Triage("person", "error_${e.javaClass.simpleName}", "person", null, HelpRules.scrub(question), emptyList(), HelpRules.language(question)) }
        val day = LocalDate.now().toEpochDay()
        prefs(c).edit().putInt("asked_$day", askedToday(c) + 1).apply()
        // The server re-runs every check and does its own retrieval, so "no_document" here still goes to it.
        val toServer = cfg.mode in SERVER_MODES && t.reason in setOf("shadow_no_model", "no_document")
        val pid = SessionGate.read(c)?.pid
        var ref: DocumentReference? = null
        if (pid != null) try {
            ref = FirebaseFirestore.getInstance().collection("participants").document(pid).collection("helpQuestions").document()
            ref.set(hashMapOf(
                "question" to t.cleaned.take(HelpRules.MAX_CHARS),
                "language" to t.language,
                "phoneModel" to Build.MODEL,
                "androidVersion" to Build.VERSION.RELEASE,
                "sdk" to Build.VERSION.SDK_INT,
                "issue" to (issue ?: "none"),
                "status" to if (toServer) "pending" else "escalated",
                "answer" to null,
                "escalationReason" to if (toServer) null else t.reason,
                "assistantMode" to cfg.mode.name.lowercase(),
                "clientTriage" to hashMapOf("wouldRoute" to t.wouldRoute, "reason" to t.reason, "topic" to t.topic,
                    "matchedDocs" to t.matches.map { it.id }, "topScore" to (t.matches.firstOrNull()?.score ?: 0.0)),
                "createdAt" to FieldValue.serverTimestamp(),
                "expireAt" to Timestamp(Date(System.currentTimeMillis() + QUESTION_TTL_DAYS * 86_400_000L))
            ))
        } catch (e: Exception) { android.util.Log.w("HelpDesk", "Question not recorded", e); ref = null }
        log(c, "question", issue, t.toLog().put("mode", cfg.mode.name.lowercase()).put("to_server", toServer && ref != null)
            .put("ms", System.currentTimeMillis() - started))
        return Asked(t, if (toServer) ref else null)
    }

    /**
     * Waits for the server to mark the question answered or escalated, at most the study's
     * timeout. Offline, slow or failing → a hand-off ("timeout"): the participant is never left waiting.
     */
    suspend fun awaitReply(c: Context, ref: DocumentReference): Reply {
        val started = System.currentTimeMillis()
        val timeoutMs = config(c).timeoutSec * 1000L
        val reply = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Reply> { cont ->
                var reg: ListenerRegistration? = null
                reg = ref.addSnapshotListener { snap, err ->
                    if (err != null) { if (cont.isActive) cont.resume(Reply(null, "listen_error")); reg?.remove(); return@addSnapshotListener }
                    if (snap == null || snap.metadata.hasPendingWrites()) return@addSnapshotListener
                    when (snap.getString("status")) {
                        "answered" -> snap.getString("answer")?.takeIf { it.isNotBlank() }?.let { a ->
                            if (cont.isActive) cont.resume(Reply(a, "answered")); reg?.remove()
                        }
                        "escalated" -> { if (cont.isActive) cont.resume(Reply(null, snap.getString("escalationReason") ?: "escalated")); reg?.remove() }
                    }
                }
                cont.invokeOnCancellation { reg?.remove() }
            }
        } ?: Reply(null, "timeout")
        log(c, "reply", null, JSONObject().put("reason", reply.reason).put("answered", reply.answer != null)
            .put("ms", System.currentTimeMillis() - started))
        return reply
    }

    /** "Was this helpful?" — stored on the question (rules allow only this field) and logged. */
    fun feedback(c: Context, ref: DocumentReference?, helpful: Boolean, issue: String?) {
        try { ref?.update("feedback", if (helpful) "helpful" else "not_helpful") } catch (_: Exception) { }
        log(c, "answer_feedback", issue, JSONObject().put("helpful", helpful))
    }

    /** Short summary for the study team; a channel link cannot pre-fill a message, so it goes to the clipboard. */
    fun summary(c: Context, issue: String?, cleanedQuestion: String?): String = buildString {
        append("[Study app help]\n")
        append("Study code: ").append(SessionGate.read(c)?.pid ?: "unknown").append('\n')
        append("Phone: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
        append("Android: ").append(Build.VERSION.RELEASE).append('\n')
        append("Issue: ").append(issue ?: "none")
        if (!cleanedQuestion.isNullOrBlank()) append("\nQuestion: ").append(cleanedQuestion)
    }

    /** Tier 3: copy the summary and open the study team's KakaoTalk channel. Returns false when no link is set. */
    fun openKakao(c: Context, issue: String?, cleanedQuestion: String?, entry: String): Boolean {
        val cfg = config(c)
        (c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("Study app help", summary(c, issue, cleanedQuestion)))
        log(c, "handoff", issue, JSONObject().put("entry", entry).put("channel_set", cfg.kakaoSet))
        if (!cfg.kakaoSet) return false
        return try {
            c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(cfg.kakaoUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
        } catch (e: Exception) { false }
    }

    /** Assistant events go to the agent log (stream "agent") without any question text. */
    fun log(c: Context, event: String, issue: String?, extra: JSONObject = JSONObject()) {
        val e = extra.put("type", "help").put("event", event).put("issue", issue ?: JSONObject.NULL).put("at_ms", System.currentTimeMillis())
        AgentRuntime.appendPending(c.applicationContext, e)
    }
}

/**
 * Notification button target: records that the participant opened the settings page for an
 * issue, then opens it. No UI.
 */
class HelpTrampolineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val issue = intent.getStringExtra(HelpDesk.EXTRA_HELP_ISSUE)
        if (issue != null) {
            HelpDesk.onSettingsOpened(this, issue)
            HelpDesk.fixIntent(this, issue)?.let { target ->
                try { startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                catch (_: Exception) { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }
        finish()
    }
}
