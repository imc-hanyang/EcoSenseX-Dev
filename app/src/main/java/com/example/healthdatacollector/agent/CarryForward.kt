package com.example.healthdatacollector.agent

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Carry-forward (AgentSense v2 Carry-forward spec). While Idle or Sleep, the last real value of a
 * gated stream stands for the minutes between its 10-minute real samples. A carried value is valid
 * for at most 10 min after the last real sample, so a dead app still shows up as a real gap.
 * Pure; AgentCore feeds it real samples, triggers and ticks, and logs the events it returns.
 */
class CarryForward(private val state: CarryState) {

    /** Last real value per stream (kept even when not carrying, to start a carry). */
    fun noteReal(stream: String, values: JSONObject, ts: Long) {
        if (stream !in FULL_INTERVAL_MIN) return
        state.lastReal[stream] = values to ts
    }

    /** Entering Idle/Sleep: one carry_start per eligible stream with a recent real value. */
    fun start(streams: Collection<String>, mode: String, now: Long, zone: ZoneId): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        for (stream in streams) {
            if (stream in state.active) continue
            val (values, ts) = state.lastReal[stream] ?: continue
            if (now - ts > EXPIRY_MS) continue
            val c = Carry(stream, values, ts, ts, mode, confirmedBy(stream), now)
            state.active[stream] = c
            out.add(JSONObject().put("type", "carry_start").put("stream", stream).put("ts", iso(now, zone))
                .put("values", values).put("last_real_ts", iso(ts, zone)).put("confirmed_by", c.confirmedBy).put("mode", mode))
        }
        return out
    }

    /**
     * A real sample arrived. Returns (events, changed): when the value differs from the carried
     * one, carrying ends with value_changed and the caller returns the phone to Full.
     */
    fun onReal(stream: String, values: JSONObject, ts: Long, zone: ZoneId): Pair<List<JSONObject>, Boolean> {
        noteReal(stream, values, ts)
        val c = state.active[stream] ?: return emptyList<JSONObject>() to false
        account(c, ts)
        c.real++
        state.realInBin(binOf(ts, zone), stream)
        if (changed(stream, c.values, values)) {
            c.changed++
            return listOf(end(c, "value_changed", ts, zone)) to true
        }
        c.lastRealTs = ts
        return emptyList<JSONObject>() to false
    }

    /** Any trigger (movement, screen_on, alarm, charger, wifi_change): every carry ends. */
    fun endAll(reason: String, now: Long, zone: ZoneId): List<JSONObject> =
        state.active.values.toList().map { c -> account(c, now); end(c, reason, now, zone) }

    /** Expiry check and minute accounting; call every tick and at bin boundaries. */
    fun tick(now: Long, zone: ZoneId): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        for (c in state.active.values.toList()) {
            val validUntil = c.lastRealTs + EXPIRY_MS
            if (now > validUntil) { account(c, validUntil); out.add(end(c, "expired", validUntil, zone)) }
            else account(c, now)
        }
        return out
    }

    /** App start: a carry without an end is closed at its last real sample + 10 min. */
    fun closeAfterRestart(zone: ZoneId): List<JSONObject> = state.active.values.toList().map { c ->
        val t = c.lastRealTs + EXPIRY_MS
        account(c, t); end(c, "app_restart", t, zone)
    }

    fun carrying(stream: String) = stream in state.active

    private fun end(c: Carry, reason: String, ts: Long, zone: ZoneId): JSONObject {
        state.active.remove(c.stream)
        state.weekReal += c.real; state.weekChanged += c.changed
        return JSONObject().put("type", "carry_end").put("stream", c.stream).put("ts", iso(ts, zone))
            .put("ended_by", reason).put("real_samples", c.real).put("changed_samples", c.changed)
    }

    /** Adds carried minutes from c.accountedUntil to [until] into the 6-hour bins they fall in. */
    private fun account(c: Carry, until: Long) {
        val zone = state.zone ?: return
        var t = c.accountedUntil
        val end = minOf(until, c.lastRealTs + EXPIRY_MS)
        while (t < end) {
            val bin = binOf(t, zone)
            val binEnd = binStart(bin + 1, zone)
            val stop = minOf(end, binEnd)
            state.addMinutes(bin, c.stream, (stop - t) / 60_000.0)
            t = stop
        }
        c.accountedUntil = maxOf(c.accountedUntil, end)
    }

    private fun changed(stream: String, carried: JSONObject, now: JSONObject): Boolean = when (stream) {
        "location" -> distanceM(carried, now)?.let { it > LOCATION_CHANGE_M } ?: false
        "accelerometer" -> now.optDouble("magnitudeStd", 0.0) > ACCEL_CHANGE_STD
        "gyroscope" -> {
            val x = now.optDouble("x", 0.0); val y = now.optDouble("y", 0.0); val z = now.optDouble("z", 0.0)
            sqrt(x * x + y * y + z * z) > GYRO_CHANGE_RAD_S
        }
        "activity" -> now.has("transition") || now.optString("mostProbableActivity") != carried.optString("mostProbableActivity")
        else -> false
    }

    private fun confirmedBy(stream: String) = when (stream) {
        "location" -> "no_motion"
        "accelerometer", "gyroscope", "activity" -> "still_activity"
        else -> "no_motion"
    }

    companion object {
        const val EXPIRY_MS = 10 * 60_000L
        const val LOCATION_CHANGE_M = 150.0
        const val ACCEL_CHANGE_STD = 0.15
        const val GYRO_CHANGE_RAD_S = 0.1
        /** Each stream's Full interval in minutes: carried slots = carried minutes / this. */
        val FULL_INTERVAL_MIN = mapOf("location" to 5.0, "accelerometer" to 1.0, "gyroscope" to 1.0 / 60.0, "activity" to 5.0)
        private const val BIN_MS = 6 * 3_600_000L

        fun binOf(utc: Long, zone: ZoneId): Long {
            val off = zone.rules.getOffset(Instant.ofEpochMilli(utc)).totalSeconds * 1000L
            return Math.floorDiv(utc + off, BIN_MS)
        }
        fun binStart(bin: Long, zone: ZoneId): Long {
            val local = bin * BIN_MS
            val off = zone.rules.getOffset(Instant.ofEpochMilli(local)).totalSeconds * 1000L
            return local - off
        }
        fun iso(t: Long, zone: ZoneId): String = Instant.ofEpochMilli(t).atZone(zone).toOffsetDateTime().toString()

        fun distanceM(a: JSONObject, b: JSONObject): Double? {
            if (!a.has("latitude") || !b.has("latitude")) return null
            val r = 6_371_000.0
            val la1 = Math.toRadians(a.getDouble("latitude")); val la2 = Math.toRadians(b.getDouble("latitude"))
            val dLa = la2 - la1; val dLo = Math.toRadians(b.getDouble("longitude") - a.getDouble("longitude"))
            val h = sin(dLa / 2) * sin(dLa / 2) + cos(la1) * cos(la2) * sin(dLo / 2) * sin(dLo / 2)
            return 2 * r * atan2(sqrt(h), sqrt(1 - h))
        }
    }
}

class Carry(
    val stream: String, val values: JSONObject, var lastRealTs: Long, val firstRealTs: Long,
    val mode: String, val confirmedBy: String, var accountedUntil: Long,
    var real: Int = 0, var changed: Int = 0
) {
    fun toJson(): JSONObject = JSONObject().put("stream", stream).put("values", values).put("lastRealTs", lastRealTs)
        .put("firstRealTs", firstRealTs).put("mode", mode).put("confirmedBy", confirmedBy)
        .put("accountedUntil", accountedUntil).put("real", real).put("changed", changed)
    companion object {
        fun fromJson(j: JSONObject) = Carry(j.getString("stream"), j.getJSONObject("values"), j.getLong("lastRealTs"),
            j.getLong("firstRealTs"), j.getString("mode"), j.getString("confirmedBy"), j.getLong("accountedUntil"),
            j.optInt("real"), j.optInt("changed"))
    }
}

/** Persisted carry-forward state, plus per-bin carried minutes for the forecaster's count. */
class CarryState {
    var zone: ZoneId? = null
    val active = LinkedHashMap<String, Carry>()
    val lastReal = HashMap<String, Pair<JSONObject, Long>>()
    /** bin -> stream -> carried minutes. */
    val minutes = HashMap<Long, HashMap<String, Double>>()
    /** bin -> stream -> real samples taken during a carry. */
    val realDuring = HashMap<Long, HashMap<String, Int>>()
    /** Wrong-skip accounting for PER-IDLE-TIMER (reset weekly). */
    var weekReal = 0
    var weekChanged = 0

    fun addMinutes(bin: Long, stream: String, m: Double) {
        val map = minutes.getOrPut(bin) { HashMap() }
        map[stream] = (map[stream] ?: 0.0) + m
    }
    fun realInBin(bin: Long, stream: String) {
        val map = realDuring.getOrPut(bin) { HashMap() }
        map[stream] = (map[stream] ?: 0) + 1
    }

    /**
     * Counting rule (section 4): carried slots = carried minutes / Full interval − real samples
     * taken during the carry, per stream. Returns (slots, streams carried) and forgets the bin.
     */
    fun drainBin(bin: Long): Pair<Long, Set<String>> {
        val m = minutes.remove(bin) ?: HashMap()
        val r = realDuring.remove(bin) ?: HashMap()
        var slots = 0L
        for ((stream, mins) in m) {
            val interval = CarryForward.FULL_INTERVAL_MIN[stream] ?: continue
            slots += maxOf(0L, Math.round(mins / interval) - (r[stream] ?: 0))
        }
        // Forget stale bins (older than any bin we could still close).
        minutes.keys.filter { it < bin - 8 }.forEach { minutes.remove(it) }
        realDuring.keys.filter { it < bin - 8 }.forEach { realDuring.remove(it) }
        return slots to m.filterValues { it > 0.0 }.keys
    }

    fun toJson(): JSONObject = JSONObject()
        .put("active", JSONArray(active.values.map { it.toJson() }))
        .put("lastReal", JSONObject().apply { lastReal.forEach { (k, v) -> put(k, JSONObject().put("values", v.first).put("ts", v.second)) } })
        .put("minutes", JSONObject().apply { minutes.forEach { (b, m) -> put(b.toString(), JSONObject(m as Map<*, *>)) } })
        .put("realDuring", JSONObject().apply { realDuring.forEach { (b, m) -> put(b.toString(), JSONObject(m as Map<*, *>)) } })
        .put("weekReal", weekReal).put("weekChanged", weekChanged)

    companion object {
        fun fromJson(j: JSONObject?) = CarryState().apply {
            if (j == null) return@apply
            j.optJSONArray("active")?.let { a -> for (i in 0 until a.length()) Carry.fromJson(a.getJSONObject(i)).let { active[it.stream] = it } }
            j.optJSONObject("lastReal")?.let { o -> o.keys().forEach { k -> val x = o.getJSONObject(k); lastReal[k] = x.getJSONObject("values") to x.getLong("ts") } }
            j.optJSONObject("minutes")?.let { o -> o.keys().forEach { b -> val m = o.getJSONObject(b); minutes[b.toLong()] = HashMap(m.keys().asSequence().associateWith { m.getDouble(it) }) } }
            j.optJSONObject("realDuring")?.let { o -> o.keys().forEach { b -> val m = o.getJSONObject(b); realDuring[b.toLong()] = HashMap(m.keys().asSequence().associateWith { m.getInt(it) }) } }
            weekReal = j.optInt("weekReal"); weekChanged = j.optInt("weekChanged")
        }
    }
}
