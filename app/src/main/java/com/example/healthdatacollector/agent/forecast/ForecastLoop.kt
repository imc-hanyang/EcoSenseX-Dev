package com.example.healthdatacollector.agent.forecast

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.random.Random

/** 6-hour bins aligned to local clock time: 00-06, 06-12, 12-18, 18-24 (README_for_Sam). */
object Bins {
    const val HOURS = FeatureBuilder.BIN_HOURS
    const val MILLIS = HOURS * 3_600_000L

    fun key(utcMillis: Long, zone: ZoneId): Long {
        val offsetMillis = zone.rules.getOffset(Instant.ofEpochMilli(utcMillis)).totalSeconds * 1000L
        return Math.floorDiv(utcMillis + offsetMillis, MILLIS)
    }

    /** Local wall-clock start of a bin; the key is already in local time. */
    fun localStart(key: Long): LocalDateTime =
        LocalDateTime.ofEpochSecond(Math.multiplyExact(key, MILLIS) / 1000L, 0, ZoneOffset.UTC)
}

/** Forecast for one bin, kept until that bin has ended and its label is known. */
class PendingForecast(
    val binKey: Long,
    val forecast: Forecast,
    /** Silent control: an alert the agent must not act on, so unbiased labels keep flowing. */
    val holdout: Boolean,
    /** Set when the agent executed an action while this forecast was current (never in SHADOW). */
    var acted: Boolean = false
) {
    /** Alert the agent may act on. */
    val actionable: Boolean get() = forecast.alert && !holdout

    fun toJson(): JSONObject = JSONObject().put("binKey", binKey).put("holdout", holdout).put("acted", acted)
        .put("forecast", forecast.toJson())

    companion object {
        fun fromJson(j: JSONObject) = PendingForecast(
            j.getLong("binKey"), forecastFromJson(j.getJSONObject("forecast")),
            j.optBoolean("holdout", false), j.optBoolean("acted", false)
        )
    }
}

internal fun Forecast.toJson(): JSONObject = JSONObject()
    .put("probability", probability).put("alert", alert).put("ruleLogit", ruleLogit)
    .put("contributions", JSONArray(contributions.toList()))
    .put("reasons", JSONArray(reasons))
    .put("ruleStd", JSONArray(ruleStd.toList())).put("zFixed", zFixed)

internal fun forecastFromJson(j: JSONObject): Forecast {
    fun doubles(a: JSONArray) = DoubleArray(a.length()) { a.getDouble(it) }
    val r = j.getJSONArray("reasons")
    return Forecast(
        j.getDouble("probability"), j.getBoolean("alert"), j.getDouble("ruleLogit"),
        doubles(j.getJSONArray("contributions")), List(r.length()) { r.getString(it) },
        doubles(j.getJSONArray("ruleStd")), j.getDouble("zFixed")
    )
}

/**
 * Everything the forecaster keeps across turns and process restarts: the 6-hour bin grid from the
 * participant's first bin with data, the online state and the forecast awaiting its label.
 * Main-thread confined (owned by AgentState).
 */
class ForecastState {
    var firstKey: Long? = null
    /** counts[i] / active[i] belong to bin firstKey + i; bins with no data stay 0. */
    val counts = ArrayList<Int>()
    val active = ArrayList<Int>()
    /** Expected records for carried streams (Carry-forward spec, section 4), per bin. */
    val carried = ArrayList<Int>()
    /** Last bin already closed (labelled and used for a forecast). */
    var lastClosedKey: Long? = null
    var online: OnlineState? = null
    var pending: PendingForecast? = null
    private var streamsKey: Long? = null
    private val streams = HashSet<String>()

    /** Every saved record from every stream (agent records excluded by the caller). */
    fun record(stream: String, binKey: Long) {
        val first = firstKey ?: binKey.also { firstKey = it; lastClosedKey = it - 1 }
        if (binKey < first) return // clock moved back before the first bin: ignore
        extendTo(binKey)
        val i = (binKey - first).toInt()
        counts[i] = counts[i] + 1
        if (streamsKey != binKey) { streamsKey = binKey; streams.clear() }
        if (streams.add(stream)) active[i] = streams.size
    }

    private fun extendTo(binKey: Long) {
        val first = firstKey ?: return
        while (first + counts.size <= binKey) { counts.add(0); active.add(0) }
        while (carried.size < counts.size) carried.add(0)
    }

    /** Carried slots for a bin; carried streams count as active (Carry-forward spec, section 4). */
    fun addCarried(binKey: Long, slots: Long, carriedStreams: Set<String>) {
        val first = firstKey ?: return
        if (binKey < first) return
        extendTo(binKey)
        val i = (binKey - first).toInt()
        carried[i] = (carried[i] + slots).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (streamsKey == binKey) carriedStreams.forEach { if (streams.add(it)) active[i] = streams.size }
        else active[i] = active[i] + carriedStreams.size   // bin no longer open: its real stream set is gone
    }

    fun carriedCount(binKey: Long): Int = firstKey?.let { f ->
        val i = binKey - f
        if (i in 0 until carried.size) carried[i.toInt()] else 0
    } ?: 0

    fun count(binKey: Long): Int = firstKey?.let { f ->
        val i = binKey - f
        if (i in 0 until counts.size) counts[i.toInt()] else 0
    } ?: 0

    /** Contiguous grid firstKey..upTo, zero-filled, as FeatureBuilder expects. */
    fun bins(upTo: Long): List<Bin> {
        val first = firstKey ?: return emptyList()
        if (upTo < first) return emptyList()
        extendTo(upTo)
        return (0..(upTo - first).toInt()).map { i -> Bin(Bins.localStart(first + i), counts[i] + carried[i], active[i]) }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("firstKey", firstKey ?: JSONObject.NULL)
        .put("counts", JSONArray(counts)).put("active", JSONArray(active)).put("carried", JSONArray(carried))
        .put("lastClosedKey", lastClosedKey ?: JSONObject.NULL)
        .put("online", online?.let { JSONObject(it.toJson()) } ?: JSONObject.NULL)
        .put("pending", pending?.toJson() ?: JSONObject.NULL)

    companion object {
        fun fromJson(j: JSONObject): ForecastState = ForecastState().apply {
            firstKey = if (j.isNull("firstKey")) null else j.getLong("firstKey")
            j.optJSONArray("counts")?.let { a -> for (i in 0 until a.length()) counts.add(a.getInt(i)) }
            j.optJSONArray("active")?.let { a -> for (i in 0 until a.length()) active.add(a.getInt(i)) }
            while (active.size < counts.size) active.add(0)
            j.optJSONArray("carried")?.let { a -> for (i in 0 until a.length()) carried.add(a.getInt(i)) }
            while (carried.size < counts.size) carried.add(0)
            lastClosedKey = if (j.isNull("lastClosedKey")) null else j.getLong("lastClosedKey")
            online = j.optJSONObject("online")?.let { OnlineState.fromJson(it.toString()) }
            pending = j.optJSONObject("pending")?.let { PendingForecast.fromJson(it) }
        }
    }
}

/**
 * Runs the forecaster at bin boundaries (Action table, section 5): close the bin, label the
 * previous forecast and self-calibrate, then forecast the next bin. Emits the Logging-spec
 * events bin_summary, forecast_label, forecast and perf. Pure Kotlin, runs in JVM unit tests.
 */
class ForecastEngine(
    modelJson: String,
    private val state: ForecastState,
    private val rng: Random = Random.Default,
    alertShare: Double? = null
) {
    private val forecaster = GapForecaster(modelJson, state.online, alertShare).also { state.online = it.state }
    private val model = JSONObject(modelJson)
    val version: String = model.optString("version", "unknown")
    val minRecords = model.optInt("min_records", 1)
    private val silentShare = model.optJSONObject("online")?.optDouble("silent_control_share", 0.05) ?: 0.05
    val features: List<String> get() = forecaster.features

    /** Hooks AgentCore provides: carried slots per bin and mode minutes per bin. */
    var carriedFor: (Long) -> Pair<Long, Set<String>> = { 0L to emptySet() }
    var modeMinutesFor: (Long) -> JSONObject? = { null }
    var isoOf: (Long) -> String = { Bins.localStart(it).toString() }

    /**
     * Closes every bin before [currentKey] that has not been closed yet and returns the events.
     * [nStreams] is the number of streams the app currently collects.
     */
    fun closeThrough(currentKey: Long, nStreams: Int): List<JSONObject> {
        val first = state.firstKey ?: return emptyList()
        var k = maxOf(state.lastClosedKey ?: (first - 1), first - 1) + 1
        val logs = ArrayList<JSONObject>()
        while (k < currentKey) { logs.addAll(close(k, nStreams)); state.lastClosedKey = k; k++ }
        return logs
    }

    private fun close(k: Long, nStreams: Int): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        val (slots, carriedStreams) = carriedFor(k)
        if (slots > 0 || carriedStreams.isNotEmpty()) state.addCarried(k, slots, carriedStreams)
        val bins = state.bins(k)
        val bin = bins.last()
        val real = state.count(k)
        out.add(JSONObject().put("type", "bin_summary").put("bin_start", isoOf(k)).put("count_real", real)
            .put("count_carried", state.carriedCount(k)).put("active_streams", bin.activeStreams)
            .put("n_streams", nStreams).put("mode_minutes", modeMinutesFor(k) ?: JSONObject()))

        // 1. Label the forecast made for this bin, then self-calibrate (skipped when the agent acted).
        state.pending?.let { p ->
            if (p.binKey == k) {
                val gap = bin.count < minRecords
                val t0 = System.nanoTime()
                forecaster.update(p.forecast, gapHappened = gap, agentActed = p.acted)
                lastUpdateMs = (System.nanoTime() - t0) / 1e6
                out.add(JSONObject().put("type", "forecast_label").put("bin_start", isoOf(k)).put("gap", gap)
                    .put("agent_acted", p.acted).put("held_out", p.holdout).put("probability", p.forecast.probability)
                    .put("alert", p.forecast.alert)
                    .put("state", JSONObject().put("w", JSONArray(forecaster.state.w.toList())).put("b", forecaster.state.b)
                        .put("threshold_logit", forecaster.state.thresholdLogit).put("updates", forecaster.state.updates)))
            }
            if (p.binKey <= k) state.pending = null
        }

        // 2. Forecast the next bin. An empty bin is already a gap: the health checks handle it.
        val t0 = System.nanoTime()
        val x = FeatureBuilder.features(bins, nStreams, minRecords)
        val featuresMs = (System.nanoTime() - t0) / 1e6
        if (x != null) {
            val t1 = System.nanoTime()
            val fc = forecaster.predict(x)
            val predictMs = (System.nanoTime() - t1) / 1e6
            val holdout = fc.alert && forecaster.shouldHoldOut(rng, silentShare)
            state.pending = PendingForecast(k + 1, fc, holdout)
            out.add(JSONObject().put("type", "forecast").put("bin_start", isoOf(k + 1)).put("probability", fc.probability)
                .put("alert", fc.alert).put("reasons", JSONArray(fc.reasons)).put("held_out", holdout)
                .put("features", JSONArray(x.toList())).put("rule_logit", fc.ruleLogit))
            val rt = Runtime.getRuntime()
            out.add(JSONObject().put("type", "perf").put("predict_ms", predictMs).put("update_ms", lastUpdateMs ?: JSONObject.NULL)
                .put("features_ms", featuresMs).put("heap_kb", (rt.totalMemory() - rt.freeMemory()) / 1024))
        }
        lastUpdateMs = null
        return out
    }

    private var lastUpdateMs: Double? = null

    /** Debug-screen timing loop: [n] calls of features + predict on the current history. */
    fun timingLoop(n: Int, nStreams: Int): JSONObject? {
        val last = state.lastClosedKey ?: return null
        val bins = state.bins(last)
        val probe = GapForecaster(model.toString(), OnlineState(forecaster.state.w.copyOf(), forecaster.state.b, forecaster.state.thresholdLogit))
        val fTimes = DoubleArray(n); val pTimes = DoubleArray(n)
        var x: DoubleArray? = null
        for (i in 0 until n) {
            val t0 = System.nanoTime(); x = FeatureBuilder.features(bins, nStreams, minRecords); fTimes[i] = (System.nanoTime() - t0) / 1e6
            val xx = x ?: return null
            val t1 = System.nanoTime(); probe.predict(xx); pTimes[i] = (System.nanoTime() - t1) / 1e6
        }
        fTimes.sort(); pTimes.sort()
        fun p(a: DoubleArray, q: Double) = a[minOf(a.size - 1, (q * (a.size - 1)).toInt())]
        val rt = Runtime.getRuntime()
        return JSONObject().put("type", "perf_loop").put("calls", n)
            .put("features_ms_median", p(fTimes, 0.5)).put("features_ms_p95", p(fTimes, 0.95))
            .put("predict_ms_median", p(pTimes, 0.5)).put("predict_ms_p95", p(pTimes, 0.95))
            .put("heap_kb", (rt.totalMemory() - rt.freeMemory()) / 1024)
    }
}
