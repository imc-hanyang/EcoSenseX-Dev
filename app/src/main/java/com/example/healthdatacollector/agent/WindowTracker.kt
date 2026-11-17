package com.example.healthdatacollector.agent

import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.ln
import kotlin.math.min

/** 15-minute windows aligned to local clock time (feature_spec.md). */
object Windows {
    const val MINUTES = 15
    const val MILLIS = MINUTES * 60_000L
    const val PER_DAY = 96
    /** ln(1 + 672): the "no gap in the last 7 days" value of h_log_since_gap. */
    const val NO_GAP_WINDOWS = 672L

    /** Streams whose presence defines h_streams_now, in the published order. */
    val PREDICTOR_STREAMS = listOf("activity", "app_visibility", "battery", "light", "location", "steps")

    /** Device state the agent may read. Every other stream is seen as timestamps only (contract "never"). */
    val DEVICE_STATE_STREAMS = setOf("battery", "screen", "network")

    /**
     * Streams expected to report at least once per window while healthy. Steps are event-driven
     * (silent whenever the participant is still), so their absence is not evidence of a fault.
     */
    val EXPECTED_CADENCE = setOf(
        "accelerometer", "gyroscope", "location", "activity", "light",
        "battery", "screen", "network", "app_visibility"
    )

    fun key(utcMillis: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        val offsetMillis = zone.rules.getOffset(Instant.ofEpochMilli(utcMillis)).totalSeconds * 1000L
        return Math.floorDiv(utcMillis + offsetMillis, MILLIS)
    }

    /** Local wall-clock start of a window; the key is already in local time. */
    fun localStart(key: Long): LocalDateTime =
        LocalDateTime.ofEpochSecond(Math.multiplyExact(key, MILLIS) / 1000L, 0, ZoneOffset.UTC)

    fun localDay(key: Long): Long = Math.floorDiv(key, PER_DAY.toLong())
}

/** A closed window as remembered across turns and process restarts. */
data class WindowRecord(val key: Long, val hadData: Boolean, val inUse: Boolean, val off: Boolean) {
    fun toJson(): JSONObject = JSONObject().put("key", key).put("hadData", hadData).put("inUse", inUse).put("off", off)

    companion object {
        fun fromJson(j: JSONObject) = WindowRecord(
            j.getLong("key"), j.getBoolean("hadData"), j.getBoolean("inUse"), j.optBoolean("off", false)
        )
    }
}

/** Last known device state in this run, used to seed each new window ("at any time in the window"). */
class DeviceSnapshot {
    var batteryKnown = false
    var screenKnown = false
    var networkKnown = false
    var charging = false
    var lowBattery = false
    var batterySaver = false
    var batteryPct: Double? = null
    var temperatureC: Double? = null
    var inUse = false
    var wifi = false
    var mobileData = false
    var offline = false
}

/**
 * Accumulates one window. Only presence (stream id + receipt time) is recorded for sensor
 * streams; values are read for battery, screen and network alone.
 */
class WindowAccumulator(val key: Long, val partial: Boolean, seed: DeviceSnapshot) {
    val streams = linkedSetOf<String>()
    var charging = seed.batteryKnown && seed.charging
    var lowBattery = seed.batteryKnown && seed.lowBattery
    var batterySaver = seed.batteryKnown && seed.batterySaver
    var inUse = seed.screenKnown && seed.inUse
    var wifi = seed.networkKnown && seed.wifi
    var mobileData = seed.networkKnown && seed.mobileData
    var offline = seed.networkKnown && seed.offline

    val hadData: Boolean get() = streams.isNotEmpty()

    fun observe(stream: String, deviceState: JSONObject?, snapshot: DeviceSnapshot) {
        streams.add(stream)
        if (deviceState == null) return
        when (stream) {
            "battery" -> {
                val c = deviceState.optBoolean("charging", false)
                val low = deviceState.optBoolean("lowBattery", false)
                val saver = deviceState.optBoolean("batterySaver", false)
                charging = charging || c
                lowBattery = lowBattery || low
                batterySaver = batterySaver || saver
                snapshot.batteryKnown = true
                snapshot.charging = c; snapshot.lowBattery = low; snapshot.batterySaver = saver
                deviceState.optDouble("levelPercent", Double.NaN).takeIf { !it.isNaN() && it >= 0 }
                    ?.let { snapshot.batteryPct = it }
                deviceState.optDouble("temperatureCelsius", Double.NaN).takeIf { !it.isNaN() }
                    ?.let { snapshot.temperatureC = it }
            }
            "screen" -> {
                val use = deviceState.optBoolean("inUse", false)
                inUse = inUse || use
                snapshot.screenKnown = true; snapshot.inUse = use
            }
            "network" -> {
                val w = deviceState.optBoolean("wifi", false)
                val m = deviceState.optBoolean("mobileData", false)
                val o = deviceState.optBoolean("offline", false)
                wifi = wifi || w; mobileData = mobileData || m; offline = offline || o
                snapshot.networkKnown = true
                snapshot.wifi = w; snapshot.mobileData = m; snapshot.offline = o
            }
        }
    }

    /** A window with no observations has no evidence of use, whatever the seed said. */
    fun close(): WindowRecord = WindowRecord(key, hadData, inUse && hadData, off = false)
}

/** Feature vector exactly as defined in feature_spec.md, computed at the END of the window. */
object FeatureBuilder {
    fun build(acc: WindowAccumulator, previous: WindowRecord?, confirmedGapStarts: List<Long>): Map<String, Double> {
        val w = acc.key
        val start = Windows.localStart(w)
        val hour = start.hour
        // "Previous window" only counts when it is the immediately preceding, non-stopped window.
        val prev = previous?.takeIf { it.key == w - 1 && !it.off }
        val idle = !acc.inUse && prev != null && !prev.inUse

        // A gap starting at window g is confirmed after two silent windows: count g <= w - 2.
        val confirmed = confirmedGapStarts.filter { it <= w - 2 }
        val lastDay = confirmed.count { it > w - Windows.PER_DAY }
        val since = confirmed.maxOrNull()?.let { min(w - it, Windows.NO_GAP_WINDOWS) } ?: Windows.NO_GAP_WINDOWS

        fun b(v: Boolean) = if (v) 1.0 else 0.0
        return linkedMapOf(
            "charging" to b(acc.charging),
            // Per sample "level < 20% and not charging", OR-ed over the window.
            "low_battery" to b(acc.lowBattery),
            "battery_saver" to b(acc.batterySaver),
            "in_use" to b(acc.inUse),
            "idle_30min" to b(idle),
            "wifi" to b(acc.wifi),
            "mobile_data" to b(acc.mobileData),
            "offline" to b(acc.offline),
            "night" to b(hour in 0..5),
            "morning" to b(hour in 6..11),
            "afternoon" to b(hour in 12..17),
            "evening" to b(hour in 18..23),
            "weekend" to b(start.dayOfWeek == DayOfWeek.SATURDAY || start.dayOfWeek == DayOfWeek.SUNDAY),
            "h_gaps_last_day" to lastDay.toDouble(),
            "h_log_since_gap" to ln(1.0 + since.toDouble()),
            "h_streams_now" to Windows.PREDICTOR_STREAMS.count { it in acc.streams } / Windows.PREDICTOR_STREAMS.size.toDouble(),
            // "1 at start": no usable previous window.
            "h_prev_full" to if (prev == null) 1.0 else b(prev.hadData)
        )
    }
}
