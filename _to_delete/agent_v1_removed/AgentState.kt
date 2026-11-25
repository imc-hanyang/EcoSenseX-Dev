package com.example.healthdatacollector.agent

import com.example.healthdatacollector.agent.forecast.ForecastState
import org.json.JSONArray
import org.json.JSONObject

/**
 * SHADOW: decide and log, never act. SAFE: act only with agent consent. FULL: also send
 * participant requests through the attention gate.
 */
enum class AgentMode { SHADOW, SAFE, FULL }

/** Beta posterior for one (action, situation) pair. */
class Posterior(var alpha: Double, var beta: Double, var trials: Int = 0) {
    val mean: Double get() = alpha / (alpha + beta)
    fun toJson(): JSONObject = JSONObject().put("alpha", alpha).put("beta", beta).put("trials", trials)

    companion object {
        fun fromJson(j: JSONObject) = Posterior(j.getDouble("alpha"), j.getDouble("beta"), j.optInt("trials", 0))
    }
}

/** Learned (or observed) cost of an action on each priced resource. */
class CostVector(
    var batteryPct: Double = 0.0,
    var mobileMb: Double = 0.0,
    var heatC: Double = 0.0,
    var requests: Double = 0.0
) {
    /** learning_spec: cost <- 0.8 * cost + 0.2 * observed. */
    fun blend(observed: CostVector) {
        batteryPct = 0.8 * batteryPct + 0.2 * observed.batteryPct
        mobileMb = 0.8 * mobileMb + 0.2 * observed.mobileMb
        heatC = 0.8 * heatC + 0.2 * observed.heatC
        requests = 0.8 * requests + 0.2 * observed.requests
    }

    fun priced(c: Contract): Double =
        c.priceBatteryPct * batteryPct + c.priceMobileMb * mobileMb + c.priceHeat * heatC + c.priceRequest * requests

    fun copy() = CostVector(batteryPct, mobileMb, heatC, requests)

    fun toJson(): JSONObject = JSONObject().put("batteryPct", batteryPct).put("mobileMb", mobileMb)
        .put("heatC", heatC).put("requests", requests)

    companion object {
        fun fromJson(j: JSONObject) = CostVector(
            j.optDouble("batteryPct", 0.0), j.optDouble("mobileMb", 0.0),
            j.optDouble("heatC", 0.0), j.optDouble("requests", 0.0)
        )
    }
}

/**
 * One decision awaiting its outcome. "wait" and holdbacks are trials too: every turn logs its
 * outcome, and waits provide the baseline that action costs are measured against.
 */
class Trial(
    val decidedKey: Long,
    val action: String,
    val situation: String,
    val executed: Boolean,
    val holdback: Boolean,
    val participant: Boolean,
    val targets: List<String>,
    var verifyAtKey: Long?,
    var delivered: Boolean,
    var batteryStart: Double?,
    var temperatureStart: Double?,
    var trafficStart: Long?,
    val createdUtc: Long
) {
    fun toJson(): JSONObject = JSONObject()
        .put("decidedKey", decidedKey).put("action", action).put("situation", situation)
        .put("executed", executed).put("holdback", holdback).put("participant", participant)
        .put("targets", JSONArray(targets)).put("verifyAtKey", verifyAtKey ?: JSONObject.NULL)
        .put("delivered", delivered)
        .put("batteryStart", batteryStart ?: JSONObject.NULL)
        .put("temperatureStart", temperatureStart ?: JSONObject.NULL)
        .put("trafficStart", trafficStart ?: JSONObject.NULL)
        .put("createdUtc", createdUtc)

    companion object {
        fun fromJson(j: JSONObject): Trial {
            val t = j.getJSONArray("targets")
            fun optD(k: String) = if (j.isNull(k)) null else j.getDouble(k)
            fun optL(k: String) = if (j.isNull(k)) null else j.getLong(k)
            return Trial(
                j.getLong("decidedKey"), j.getString("action"), j.getString("situation"),
                j.getBoolean("executed"), j.getBoolean("holdback"), j.getBoolean("participant"),
                (0 until t.length()).map { t.getString(it) }, optL("verifyAtKey"),
                j.optBoolean("delivered", false), optD("batteryStart"), optD("temperatureStart"),
                optL("trafficStart"), j.getLong("createdUtc")
            )
        }
    }
}

/** Everything the agent must remember across turns and process restarts. Main-thread confined. */
class AgentState {
    var mode = AgentMode.SHADOW

    // ---- window history
    var lastClosedKey: Long? = null
    val recent = ArrayList<WindowRecord>()          // last three closed windows
    val gapStarts = ArrayList<Long>()               // confirmed gap starts, last 7 days
    var cleanStop = true                            // false while a run is live; true after Stop
    var openKey: Long? = null                       // the window open when last saved
    var openHadData = false
    var openInUse = false
    var silentRun = 0
    /** Learned mean all-stream gap length; D for already-silent streams. Prior: 1 h. */
    var meanGapHours = 1.0

    // ---- learning
    val posteriors = HashMap<String, Posterior>()   // "action|situation"
    val costs = HashMap<String, CostVector>()       // per action
    var baseline = CostVector()                     // per-window resource use while waiting
    var baselineSeen = false
    val trials = ArrayList<Trial>()

    // ---- effects in force
    var reducedSampling = false
    var reducedGps = false
    var uploadsDeferredUntil = 0L
    var deferReason = ""

    // ---- daily budgets (local day of the window key)
    var budgetDay = Long.MIN_VALUE
    var requestsToday = 0
    var lastRequestUtc = 0L
    var agentBatteryToday = 0.0
    var mobileMbToday = 0.0
    var lastTraffic: Long? = null

    // ---- counters shown on the dashboard
    var decisionsToday = 0
    var actionsToday = 0
    var holdbacksToday = 0

    // ---- 6-hour gap forecaster (bins, online calibration, forecast awaiting its label)
    var forecast = ForecastState()

    fun rollDay(day: Long) {
        if (day == budgetDay) return
        budgetDay = day
        requestsToday = 0; agentBatteryToday = 0.0; mobileMbToday = 0.0
        decisionsToday = 0; actionsToday = 0; holdbacksToday = 0
    }

    fun toJson(): JSONObject {
        val post = JSONObject(); posteriors.forEach { (k, v) -> post.put(k, v.toJson()) }
        val cost = JSONObject(); costs.forEach { (k, v) -> cost.put(k, v.toJson()) }
        return JSONObject()
            .put("schemaVersion", 2)
            .put("mode", mode.name)
            .put("lastClosedKey", lastClosedKey ?: JSONObject.NULL)
            .put("recent", JSONArray(recent.map { it.toJson() }))
            .put("gapStarts", JSONArray(gapStarts))
            .put("cleanStop", cleanStop)
            .put("openKey", openKey ?: JSONObject.NULL)
            .put("openHadData", openHadData).put("openInUse", openInUse)
            .put("silentRun", silentRun).put("meanGapHours", meanGapHours)
            .put("posteriors", post).put("costs", cost)
            .put("baseline", baseline.toJson()).put("baselineSeen", baselineSeen)
            .put("trials", JSONArray(trials.map { it.toJson() }))
            .put("reducedSampling", reducedSampling).put("reducedGps", reducedGps)
            .put("uploadsDeferredUntil", uploadsDeferredUntil).put("deferReason", deferReason)
            .put("budgetDay", budgetDay).put("requestsToday", requestsToday)
            .put("lastRequestUtc", lastRequestUtc).put("agentBatteryToday", agentBatteryToday)
            .put("mobileMbToday", mobileMbToday).put("lastTraffic", lastTraffic ?: JSONObject.NULL)
            .put("decisionsToday", decisionsToday).put("actionsToday", actionsToday)
            .put("holdbacksToday", holdbacksToday)
            .put("forecast", forecast.toJson())
    }

    companion object {
        fun fromJson(j: JSONObject): AgentState = AgentState().apply {
            mode = runCatching { AgentMode.valueOf(j.optString("mode", "SHADOW")) }.getOrDefault(AgentMode.SHADOW)
            lastClosedKey = if (j.isNull("lastClosedKey")) null else j.getLong("lastClosedKey")
            j.optJSONArray("recent")?.let { a -> for (i in 0 until a.length()) recent.add(WindowRecord.fromJson(a.getJSONObject(i))) }
            j.optJSONArray("gapStarts")?.let { a -> for (i in 0 until a.length()) gapStarts.add(a.getLong(i)) }
            cleanStop = j.optBoolean("cleanStop", true)
            openKey = if (j.isNull("openKey")) null else j.getLong("openKey")
            openHadData = j.optBoolean("openHadData", false)
            openInUse = j.optBoolean("openInUse", false)
            silentRun = j.optInt("silentRun", 0)
            meanGapHours = j.optDouble("meanGapHours", 1.0)
            j.optJSONObject("posteriors")?.let { o -> o.keys().forEach { posteriors[it] = Posterior.fromJson(o.getJSONObject(it)) } }
            j.optJSONObject("costs")?.let { o -> o.keys().forEach { costs[it] = CostVector.fromJson(o.getJSONObject(it)) } }
            j.optJSONObject("baseline")?.let { baseline = CostVector.fromJson(it) }
            baselineSeen = j.optBoolean("baselineSeen", false)
            j.optJSONArray("trials")?.let { a -> for (i in 0 until a.length()) trials.add(Trial.fromJson(a.getJSONObject(i))) }
            reducedSampling = j.optBoolean("reducedSampling", false)
            reducedGps = j.optBoolean("reducedGps", false)
            uploadsDeferredUntil = j.optLong("uploadsDeferredUntil", 0L)
            deferReason = j.optString("deferReason", "")
            budgetDay = j.optLong("budgetDay", Long.MIN_VALUE)
            requestsToday = j.optInt("requestsToday", 0)
            lastRequestUtc = j.optLong("lastRequestUtc", 0L)
            agentBatteryToday = j.optDouble("agentBatteryToday", 0.0)
            mobileMbToday = j.optDouble("mobileMbToday", 0.0)
            lastTraffic = if (j.isNull("lastTraffic")) null else j.getLong("lastTraffic")
            decisionsToday = j.optInt("decisionsToday", 0)
            actionsToday = j.optInt("actionsToday", 0)
            holdbacksToday = j.optInt("holdbacksToday", 0)
            j.optJSONObject("forecast")?.let { forecast = ForecastState.fromJson(it) }
        }
    }
}
