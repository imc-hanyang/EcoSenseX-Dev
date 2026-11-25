package com.example.healthdatacollector.agent

import com.example.healthdatacollector.collection.SamplingPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

enum class Mode { FULL, IDLE, SLEEP }

/** What the controller sees each tick (Controller rules, sections 4 and 5). */
data class Signals(
    val now: Long,
    val zone: ZoneId,
    val still: Boolean,
    val screenOn: Boolean,
    val inCall: Boolean,
    val charging: Boolean,
    val batteryPct: Double?,
    val tempC: Double?,
    val thermalStatus: Int,                // -1 unknown
    val forecastAlert: Boolean,
    /** Minutes until the next alarm clock, or null. */
    val minutesToAlarm: Long?,
    /** Idle and Sleep possible: movement watch available and activity recognition granted. */
    val gatingCapable: Boolean
)

/** Feature switches from the test-plan setting and the contract consent keys. */
data class ControllerFlags(
    val modes: Boolean,          // Idle/Sleep + carry-forward (settings 3, 4, 5; consent gate_sensors)
    val lowBattery: Boolean,     // low-battery behaviour (settings 2, 4, 5; consent change_sampling)
    val forecastHint: Boolean,   // forecast alert feeds the low-battery flag (setting 5)
    val thermal: Boolean,        // safety: on in every setting that collects
    val minimal: Boolean         // setting 0 baseline
)

/**
 * The controller state machine (Controller rules): Full / Idle / Sleep, the low-battery flag and
 * the thermal pause (C-SAFE-HEAT). Pure; returns the events to log and the sampling policy.
 */
class Controller(private val state: ControllerState) {

    data class Result(val policy: SamplingPolicy, val events: List<JSONObject>, val modeChanged: Boolean)

    /** A trigger leaves Idle/Sleep at once (section 4): movement, screen_on, alarm, charger, wifi_change, value_changed. */
    fun trigger(name: String, now: Long): JSONObject? {
        state.quietSince = null
        if (state.mode == Mode.FULL) return null
        return change(Mode.FULL, name, now)
    }

    fun tick(s: Signals, flags: ControllerFlags, contract: Contract, budgetExceeded: Boolean, night: NightWindow): Result {
        val events = ArrayList<JSONObject>()
        var changed = false

        // ---- modes
        val quiet = s.still && !s.screenOn && !s.inCall
        if (!quiet) state.quietSince = null else if (state.quietSince == null) state.quietSince = s.now
        val held = state.quietSince?.let { (s.now - it) / MIN } ?: 0L
        val inNight = night.contains(s.now, s.zone)
        val alarmSoon = s.minutesToAlarm != null && s.minutesToAlarm <= 5
        val gate = flags.modes && s.gatingCapable && contract.allows("gate_sensors") && !flags.minimal
        val candidate = when {
            !gate || !quiet -> Mode.FULL
            inNight && !alarmSoon && held >= SLEEP_HOLD_MIN -> Mode.SLEEP
            held >= state.idleTimerMin -> Mode.IDLE
            else -> Mode.FULL
        }
        if (state.mode == Mode.SLEEP && alarmSoon) { events.add(change(Mode.FULL, "alarm", s.now)); state.quietSince = null; changed = true }
        else if (candidate != state.mode) {
            val trigger = when {
                candidate != Mode.FULL -> "conditions_held"
                !gate -> "gating_off"
                s.screenOn -> "screen_on"
                !s.still -> "movement"
                else -> "conditions_lost"
            }
            events.add(change(candidate, trigger, s.now)); changed = true
        }

        // ---- low-battery flag (section 7): a flag on top of the mode
        val pct = s.batteryPct
        val low = flags.lowBattery && contract.allows("change_sampling") && !flags.minimal
        val reasons = state.lowReasons
        val before = reasons.isNotEmpty()
        if (!low || s.charging) reasons.clear() else {
            if (pct != null && pct <= 20) reasons.add("battery") else if (pct != null && pct > 30) reasons.remove("battery")
            if (flags.forecastHint && s.forecastAlert && pct != null && pct <= 40) reasons.add("forecast_alert")
            else if (!s.forecastAlert) reasons.remove("forecast_alert")
            if (budgetExceeded) reasons.add("battery_budget") else reasons.remove("battery_budget")
        }
        if (before != reasons.isNotEmpty()) {
            events.add(JSONObject().put("type", "low_battery").put("on", reasons.isNotEmpty())
                .put("reasons", JSONArray(reasons.toList())).put("battery_pct", pct ?: JSONObject.NULL))
        }

        // ---- thermal pause (section 10): safety outranks everything, floors included
        if (flags.thermal) thermal(s, contract, events)

        return Result(policy(contract, flags), events, changed)
    }

    private fun thermal(s: Signals, c: Contract, events: MutableList<JSONObject>) {
        val t = state.thermal
        val temp = s.tempC
        val hotNow = (s.thermalStatus >= c.pauseThermalStatus) || (temp != null && temp >= c.pauseTempC)
        val warmCharging = s.charging && temp != null && temp > c.resumeTempC
        val cool = s.thermalStatus < c.pauseThermalStatus && (temp == null || temp < c.resumeTempC) && !warmCharging
        temp?.let { if (it > t.peakC) t.peakC = it }
        if ((hotNow || warmCharging) && t.paused.isEmpty() && t.resumeQueue.isEmpty()) {
            // Re-heat soon after a resume lengthens the wait: 5, then 10, then 20 min.
            if (t.resumedAt > 0 && s.now - t.resumedAt < 30 * MIN) t.backoffIdx = minOf(t.backoffIdx + 1, c.backoffMin.size - 1)
            else if (t.resumedAt > 0 && s.now - t.resumedAt >= 120 * MIN) t.backoffIdx = 0
            t.paused.clear(); t.paused.addAll(HEAVY_ORDER)
            t.pausedAt = s.now
            t.waitMin = c.backoffMin[t.backoffIdx]
            events.add(thermalEvent("pause", s, if (warmCharging && !hotNow) "charging_and_warm" else "hot", t.waitMin))
        } else if ((hotNow || warmCharging) && t.resumeQueue.isNotEmpty()) {
            // Heated up again while resuming: pause everything again.
            t.paused.addAll(t.resumeQueue + HEAVY_ORDER.filter { it !in t.paused }); t.resumeQueue.clear()
            t.backoffIdx = minOf(t.backoffIdx + 1, c.backoffMin.size - 1)
            t.pausedAt = s.now; t.waitMin = c.backoffMin[t.backoffIdx]
            events.add(thermalEvent("backoff", s, "re-heated while resuming", t.waitMin))
        } else if (t.paused.isNotEmpty() && cool && s.now - t.pausedAt >= t.waitMin * MIN && t.resumeQueue.isEmpty()) {
            t.resumeQueue.addAll(t.paused); t.lastResumeStep = 0  // removed from the end: accelerometer first, location last
        }
        if (t.paused.isNotEmpty() && t.pausedAt > 0) t.minutesPausedAccum = (s.now - t.pausedAt) / MIN
        // Resume one sensor at a time, one per minute (hysteresis).
        if (t.resumeQueue.isNotEmpty() && cool && s.now - t.lastResumeStep >= MIN) {
            val stream = t.resumeQueue.removeAt(t.resumeQueue.size - 1)
            t.paused.remove(stream)
            t.lastResumeStep = s.now
            events.add(thermalEvent("resume", s, stream, 0))
            if (t.resumeQueue.isEmpty() && t.paused.isEmpty()) {
                t.resumedAt = s.now
                events.add(JSONObject().put("type", "thermal").put("event", "cleared")
                    .put("peak_c", t.peakC).put("minutes_paused", (s.now - t.pausedAt) / MIN))
                t.peakC = 0.0; t.pausedAt = 0
            }
        }
    }

    private fun thermalEvent(event: String, s: Signals, detail: String, wait: Int) = JSONObject()
        .put("type", "thermal").put("event", event).put("detail", detail)
        .put("status", thermalName(s.thermalStatus)).put("temp_c", s.tempC ?: JSONObject.NULL).put("wait_min", wait)

    private fun change(to: Mode, trigger: String, now: Long): JSONObject {
        val from = state.mode
        val prev = (now - state.modeSince) / MIN
        state.modeMinutes[from.name.lowercase()] = (state.modeMinutes[from.name.lowercase()] ?: 0L) + prev
        state.mode = to
        state.modeSince = now
        return JSONObject().put("type", "mode_change").put("from", from.name.lowercase()).put("to", to.name.lowercase())
            .put("trigger", trigger).put("prev_minutes", prev)
            .put("rule_ids", JSONArray(when (to) { Mode.IDLE -> listOf("A1", "A12", "A13", "P1", "POP-IDLE", "PER-IDLE-TIMER")
                Mode.SLEEP -> listOf("A1", "A2", "A13", "P1", "POP-CHARGING", "PER-NIGHT"); Mode.FULL -> listOf("A2", "P3") }))
    }

    /** The sampling policy for the current mode, low-battery flag, thermal pause and contract floors. */
    fun policy(contract: Contract, flags: ControllerFlags): SamplingPolicy {
        if (flags.minimal) return SamplingPolicy.Minimal
        var p = when {
            state.lowReasons.isNotEmpty() -> SamplingPolicy.Low
            state.mode == Mode.IDLE -> SamplingPolicy.gated(SamplingPolicy.IDLE)
            state.mode == Mode.SLEEP -> SamplingPolicy.gated(SamplingPolicy.SLEEP)
            else -> SamplingPolicy.Full
        }
        val full = SamplingPolicy.Full
        fun gatingAllowed(stream: String) = contract.floor(stream)?.allowGating ?: true
        fun cap(stream: String, ms: Long): Long {
            val floorMin = contract.floor(stream)?.minRateMin ?: return ms
            return minOf(ms, floorMin * MIN)
        }
        if (p.name != SamplingPolicy.FULL) {
            // Streams whose contract forbids gating keep their Full rate; none goes below its floor.
            p = p.copy(
                locationIntervalMs = cap("location", if (gatingAllowed("location")) p.locationIntervalMs else full.locationIntervalMs),
                accelSummaryMs = cap("accelerometer", if (gatingAllowed("accelerometer")) p.accelSummaryMs else full.accelSummaryMs),
                gyroStrideMs = cap("gyroscope", if (gatingAllowed("gyroscope")) p.gyroStrideMs else full.gyroStrideMs),
                activityIntervalMs = cap("activity", if (gatingAllowed("activity")) p.activityIntervalMs else full.activityIntervalMs),
                appPollMs = cap("app_visibility", if (gatingAllowed("app_visibility")) p.appPollMs else full.appPollMs)
            )
        }
        val paused = state.thermal.paused
        return if (paused.isEmpty()) p else p.copy(paused = p.paused + paused)
    }

    companion object {
        const val MIN = 60_000L
        const val SLEEP_HOLD_MIN = 20L
        /** Heavy sensors stop first in a thermal pause (GPS and high-rate motion). */
        val HEAVY_ORDER = listOf("location", "gyroscope", "accelerometer")
        fun thermalName(s: Int) = when (s) { 0 -> "NONE"; 1 -> "LIGHT"; 2 -> "MODERATE"; 3 -> "SEVERE"; 4 -> "CRITICAL"
            5 -> "EMERGENCY"; 6 -> "SHUTDOWN"; else -> "UNKNOWN" }
    }
}

class ThermalState {
    val paused = linkedSetOf<String>()
    val resumeQueue = ArrayList<String>()
    var pausedAt = 0L
    var waitMin = 5
    var backoffIdx = 0
    var resumedAt = 0L
    var lastResumeStep = 0L
    var peakC = 0.0
    var minutesPausedAccum = 0L

    fun toJson(): JSONObject = JSONObject().put("paused", JSONArray(paused.toList())).put("resumeQueue", JSONArray(resumeQueue))
        .put("pausedAt", pausedAt).put("waitMin", waitMin).put("backoffIdx", backoffIdx).put("resumedAt", resumedAt)
        .put("peakC", peakC)

    companion object {
        fun fromJson(j: JSONObject?) = ThermalState().apply {
            if (j == null) return@apply
            j.optJSONArray("paused")?.let { a -> for (i in 0 until a.length()) paused.add(a.getString(i)) }
            j.optJSONArray("resumeQueue")?.let { a -> for (i in 0 until a.length()) resumeQueue.add(a.getString(i)) }
            pausedAt = j.optLong("pausedAt"); waitMin = j.optInt("waitMin", 5); backoffIdx = j.optInt("backoffIdx")
            resumedAt = j.optLong("resumedAt"); peakC = j.optDouble("peakC", 0.0)
        }
    }
}

class ControllerState {
    var mode = Mode.FULL
    var modeSince = 0L
    var quietSince: Long? = null
    var idleTimerMin = 10L
    val lowReasons = linkedSetOf<String>()
    var thermal = ThermalState()
    /** Minutes per mode since the last bin_summary (reset by AgentCore). */
    val modeMinutes = HashMap<String, Long>()

    fun toJson(): JSONObject = JSONObject().put("mode", mode.name).put("modeSince", modeSince)
        .put("quietSince", quietSince ?: JSONObject.NULL).put("idleTimerMin", idleTimerMin)
        .put("lowReasons", JSONArray(lowReasons.toList())).put("thermal", thermal.toJson())

    companion object {
        fun fromJson(j: JSONObject?) = ControllerState().apply {
            if (j == null) return@apply
            // After a restart the phone starts in Full: carrying never survives a restart.
            mode = Mode.FULL
            idleTimerMin = j.optLong("idleTimerMin", 10L).coerceIn(5L, 20L)
            j.optJSONArray("lowReasons")?.let { a -> for (i in 0 until a.length()) lowReasons.add(a.getString(i)) }
            thermal = ThermalState.fromJson(j.optJSONObject("thermal"))
        }
    }
}

/**
 * The night window (Controller rules, section 6; PER-NIGHT). Start and end are minutes after
 * local midnight; the window may wrap past midnight.
 */
class NightWindow(var startMin: Int = 0, var endMin: Int = 300, var learned: Boolean = false) {
    fun contains(now: Long, zone: ZoneId): Boolean {
        val t = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone)
        val m = t.hour * 60 + t.minute
        return if (startMin <= endMin) m in startMin until endMin else m >= startMin || m < endMin
    }
    fun toJson(): JSONObject = JSONObject().put("start", hhmm(startMin)).put("end", hhmm(endMin)).put("learned", learned)
    companion object { fun hhmm(m: Int) = String.format(java.util.Locale.US, "%02d:%02d", (m / 60) % 24, m % 60) }
}

/**
 * Learns the night window, the usual charging start (PER-CHARGE) from screen and charger
 * history. Pure; AgentCore feeds it events and calls [daily] once a day after 12:00.
 */
class PersonalLearner {
    /** Screen and charger events: [time, kind] with kind 0 = screen off, 1 = screen on, 2 = charger connected. */
    val events = ArrayList<LongArray>()
    /** Valid nights: [date epochDay, start minutes from 18:00, end minutes from 18:00]. */
    val nights = ArrayList<IntArray>()
    /** Charging starts: [epochDay, minute of day]. */
    val charges = ArrayList<IntArray>()
    var lastDailyDay = Long.MIN_VALUE
    val window = NightWindow()

    fun screen(on: Boolean, now: Long) = add(now, if (on) 1L else 0L)
    fun charger(now: Long, zone: ZoneId) {
        add(now, 2L)
        val t = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone)
        charges.add(intArrayOf(t.toLocalDate().toEpochDay().toInt(), t.hour * 60 + t.minute))
        while (charges.size > 60) charges.removeAt(0)
    }

    private fun add(now: Long, kind: Long) {
        events.add(longArrayOf(now, kind))
        val cutoff = now - 48 * 3_600_000L
        while (events.isNotEmpty() && events[0][0] < cutoff) events.removeAt(0)
    }

    /**
     * Section 6, steps 2 to 5, for the night that ended this morning. Returns learned_param events.
     * [defaultStart]/[defaultEnd] come from the contract.
     */
    fun daily(now: Long, zone: ZoneId, defaultStart: Int, defaultEnd: Int, learn: Boolean): List<JSONObject> {
        val today = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone).toLocalDate()
        if (today.toEpochDay() == lastDailyDay) return emptyList()
        lastDailyDay = today.toEpochDay()
        val out = ArrayList<JSONObject>()
        val from = today.minusDays(1).atTime(18, 0).atZone(zone).toInstant().toEpochMilli()
        val to = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val core0 = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val core1 = today.atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
        // Screen-off periods inside [from, to].
        var offStart: Long? = null
        var best: Pair<Long, Long>? = null
        val evs = events.filter { it[1] != 2L && it[0] in from..to }
        // State at "from": the last screen event before it.
        val before = events.lastOrNull { it[1] != 2L && it[0] < from }
        if (before == null || before[1] == 0L) offStart = from
        fun close(end: Long) {
            val s = offStart ?: return
            val overlap = minOf(end, core1) - maxOf(s, core0)
            if (overlap >= 2 * 3_600_000L && (best == null || end - s > best!!.second - best!!.first)) best = s to end
            offStart = null
        }
        for (e in evs) if (e[1] == 0L) { if (offStart == null) offStart = e[0] } else close(e[0])
        close(to)
        best?.let { (s0, e0) ->
            var s = s0
            // Charging that started within 60 min before the start moves the start to it.
            events.filter { it[1] == 2L && it[0] in (s0 - 3_600_000L)..s0 }.minByOrNull { it[0] }?.let { s = it[0] }
            fun fromSix(t: Long) = ((t - from) / 60_000L).toInt()
            nights.add(intArrayOf(today.toEpochDay().toInt(), fromSix(s), fromSix(e0)))
            while (nights.size > 30) nights.removeAt(0)
        }
        val recent = nights.filter { today.toEpochDay() - it[0] < 14 }
        val old = window.toJson().toString()
        if (!learn || recent.size < 4) {
            window.startMin = defaultStart; window.endMin = defaultEnd; window.learned = false
        } else if (nights.size >= 7) {
            val starts = recent.map { it[1] }.sorted(); val ends = recent.map { it[2] }.sorted()
            var st = starts[starts.size / 2]; var en = ends[ends.size / 2]
            val len = (en - st).coerceIn(180, 600)
            en = st + len
            window.startMin = (st + 18 * 60) % 1440; window.endMin = (en + 18 * 60) % 1440; window.learned = true
        }
        if (window.toJson().toString() != old) out.add(JSONObject().put("type", "learned_param").put("rule_id", "PER-NIGHT")
            .put("old", JSONObject(old)).put("new", window.toJson()))
        out.add(JSONObject().put("type", "night_window").put("window", window.toJson()).put("valid_nights_14d", recent.size)
            .put("last_night", best?.let { JSONObject().put("start", Instant.ofEpochMilli(it.first).toString()).put("end", Instant.ofEpochMilli(it.second).toString()) } ?: JSONObject.NULL))
        // PER-CHARGE: median charging start per weekday over the last 14 days (logged; informs decisions later).
        val perDay = charges.filter { today.toEpochDay() - it[0] < 14 }.groupBy { LocalDate.ofEpochDay(it[0].toLong()).dayOfWeek.value }
        if (perDay.isNotEmpty()) out.add(JSONObject().put("type", "learned_param").put("rule_id", "PER-CHARGE").put("old", JSONObject.NULL)
            .put("new", JSONObject().apply { perDay.forEach { (d, l) -> val m = l.map { it[1] }.sorted(); put(d.toString(), NightWindow.hhmm(m[m.size / 2])) } }))
        return out
    }

    fun toJson(): JSONObject = JSONObject()
        .put("events", JSONArray(events.map { JSONArray(it.toList()) }))
        .put("nights", JSONArray(nights.map { JSONArray(it.toList()) }))
        .put("charges", JSONArray(charges.map { JSONArray(it.toList()) }))
        .put("lastDailyDay", lastDailyDay).put("window", window.toJson())

    companion object {
        fun fromJson(j: JSONObject?, defaultStart: Int, defaultEnd: Int) = PersonalLearner().apply {
            window.startMin = defaultStart; window.endMin = defaultEnd
            if (j == null) return@apply
            j.optJSONArray("events")?.let { a -> for (i in 0 until a.length()) { val x = a.getJSONArray(i); events.add(longArrayOf(x.getLong(0), x.getLong(1))) } }
            j.optJSONArray("nights")?.let { a -> for (i in 0 until a.length()) { val x = a.getJSONArray(i); nights.add(intArrayOf(x.getInt(0), x.getInt(1), x.getInt(2))) } }
            j.optJSONArray("charges")?.let { a -> for (i in 0 until a.length()) { val x = a.getJSONArray(i); charges.add(intArrayOf(x.getInt(0), x.getInt(1))) } }
            lastDailyDay = j.optLong("lastDailyDay", Long.MIN_VALUE)
            j.optJSONObject("window")?.let { w ->
                fun m(s: String) = s.split(":").let { it[0].toInt() * 60 + it[1].toInt() }
                window.startMin = m(w.optString("start", NightWindow.hhmm(defaultStart)))
                window.endMin = m(w.optString("end", NightWindow.hhmm(defaultEnd)))
                window.learned = w.optBoolean("learned", false)
            }
        }
    }
}
