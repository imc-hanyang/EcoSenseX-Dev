package com.example.healthdatacollector.agent

import com.example.healthdatacollector.agent.forecast.Bins
import com.example.healthdatacollector.agent.forecast.ForecastEngine
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId
import java.util.Random
import kotlin.random.asKotlinRandom
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/** What the agent may observe about the phone right now. Implemented by the Android layer. */
interface AgentEnvironment {
    fun nowUtc(): Long
    fun zone(): ZoneId
    fun enabledStreams(): Set<String>
    fun permitted(stream: String): Boolean
    fun locationEnabled(): Boolean
    fun standbyRestricted(): Boolean
    fun interactiveNow(): Boolean
    fun notificationsAllowed(): Boolean
    /** This app's total network bytes, or null when the platform does not report them. */
    fun uidTrafficBytes(): Long?
}

/** What the agent may do. Every call here has already passed the consent, mode and budget gates. */
interface AgentEffects {
    fun restartStreams(ids: List<String>)
    fun setSampling(reduced: Boolean, reducedGps: Boolean)
    fun deferUploads(untilUtc: Long)
    fun flushUploads()
    /** Shows a participant request. Returns false if it could not be shown. */
    fun deliverRequest(action: String): Boolean
    fun log(record: JSONObject)
    fun save(state: AgentState)
}

data class AgentUi(
    val mode: AgentMode = AgentMode.SHADOW,
    val contractStatus: String = "",
    val windowLabel: String = "No window closed yet",
    /** Forecast probability that the current 6-hour bin is a data gap. */
    val risk: Double? = null,
    /** The forecast's alert (adaptive threshold, ~10% of bins), excluding silent-control holdouts. */
    val highRisk: Boolean = false,
    val forecastLabel: String = "No 6-hour forecast yet (needs one full 6-hour block with data)",
    val forecastReasons: List<String> = emptyList(),
    val matchedRules: List<String> = emptyList(),
    val decision: String = "—",
    val reason: String = "Waiting for the first full 15-minute window.",
    val decisionsToday: Int = 0,
    val actionsToday: Int = 0,
    val holdbacksToday: Int = 0,
    val requestsToday: Int = 0,
    val requestsMax: Int = 0,
    val effects: String = "None"
)

/** Thompson draws: Beta(a, b) from two Gamma variates (Marsaglia–Tsang). */
object BetaSampler {
    fun sample(a: Double, b: Double, rng: Random): Double {
        val x = gamma(a, rng)
        val y = gamma(b, rng)
        val s = x + y
        return if (s > 0 && !s.isNaN()) x / s else a / (a + b)
    }

    private fun gamma(shape: Double, rng: Random): Double {
        if (shape < 1.0) return gamma(shape + 1.0, rng) * rng.nextDouble().pow(1.0 / shape)
        val d = shape - 1.0 / 3.0
        val c = 1.0 / sqrt(9.0 * d)
        while (true) {
            var x: Double
            var v: Double
            do { x = rng.nextGaussian(); v = 1.0 + c * x } while (v <= 0.0)
            v *= v * v
            val u = rng.nextDouble()
            if (u < 1.0 - 0.0331 * x * x * x * x) return d * v
            if (ln(u) < 0.5 * x * x + d * (1.0 - v + ln(v))) return d * v
        }
    }
}

/**
 * AgentSense decision and learning loop (learning_spec.md), one turn per closed 15-minute window.
 * Main-thread confined: observations, ticks and mode changes all arrive on the main looper.
 */
class SensingAgent(
    private val pkg: AgentPackage,
    val state: AgentState,
    private val env: AgentEnvironment,
    private val effects: AgentEffects,
    private val rng: Random = Random()
) {
    private val contract get() = pkg.contract
    private val snapshot = DeviceSnapshot()
    private var acc: WindowAccumulator? = null
    private var closing = false
    var onUi: ((AgentUi) -> Unit)? = null
    private var ui = AgentUi(mode = state.mode, contractStatus = pkg.contract.status,
        requestsMax = pkg.contract.requestsMaxPerDay)
    private val forecaster = ForecastEngine(pkg.forecasterJson, state.forecast, rng.asKotlinRandom())

    private fun key(utc: Long) = Windows.key(utc, env.zone())
    private fun binKey(utc: Long) = Bins.key(utc, env.zone())
    /** A 6-hour bin has ended that the forecaster has not closed yet. */
    private fun binDue(utc: Long) = state.forecast.lastClosedKey?.let { binKey(utc) > it + 1 } == true

    // ------------------------------------------------------------------ lifecycle

    fun start() {
        val now = env.nowUtc()
        val current = key(now)
        backfill(current)
        state.trials.removeAll { t -> t.verifyAtKey != null && t.verifyAtKey!! < current }
        state.cleanStop = false
        state.openKey = current; state.openHadData = false; state.openInUse = false
        acc = WindowAccumulator(current, partial = true, seed = snapshot)
        if (state.mode == AgentMode.SHADOW) effects.setSampling(false, false)
        else effects.setSampling(state.reducedSampling, state.reducedGps)
        closeBins(now)
        effects.save(state)
        publish()
    }

    /** Clean stop (user Stop, consent withdrawn): the coming silence is not a gap. */
    fun stop() {
        acc?.let { state.openKey = it.key; state.openHadData = it.hadData; state.openInUse = it.inUse }
        state.cleanStop = true
        effects.save(state)
        acc = null
    }

    fun setMode(mode: AgentMode) {
        if (mode == state.mode) return
        val previous = state.mode
        state.mode = mode
        if (mode == AgentMode.SHADOW) {
            state.reducedSampling = false; state.reducedGps = false
            effects.setSampling(false, false)
            if (state.uploadsDeferredUntil > 0) { state.uploadsDeferredUntil = 0; state.deferReason = ""; effects.flushUploads() }
        }
        if (mode != AgentMode.FULL) state.trials.removeAll { it.participant && !it.delivered }
        effects.log(JSONObject().put("type", "mode").put("from", previous.name).put("to", mode.name)
            .put("atUtc", env.nowUtc()))
        effects.save(state)
        ui = ui.copy(mode = mode); publish()
    }

    // ------------------------------------------------------------------ inputs

    /** stream + receipt time for every observation; values only for battery, screen and network. */
    fun observe(stream: String, deviceState: JSONObject?) {
        val current = acc ?: return
        val now = env.nowUtc()
        if (!closing && (key(now) != current.key || binDue(now))) tick()
        // Forecaster bins count every saved record of every stream (README: count = all streams).
        state.forecast.record(stream, binKey(now))
        val a = acc ?: return
        val first = !a.hadData
        a.observe(stream, if (stream in Windows.DEVICE_STATE_STREAMS) deviceState else null, snapshot)
        if (first) {
            state.openKey = a.key; state.openHadData = true; state.openInUse = a.inUse
            effects.save(state)
        }
    }

    /** Called every few seconds by the recording service. Cheap unless a window boundary passed. */
    fun tick() {
        val a = acc ?: return
        val now = env.nowUtc()
        if (binDue(now)) { closeBins(now); effects.save(state); publish() }
        val nowKey = key(now)
        when {
            nowKey < a.key -> acc = WindowAccumulator(nowKey, partial = true, seed = snapshot) // clock moved back
            nowKey > a.key -> closeThrough(nowKey)
        }
        deliverQueuedRequests()
    }

    // ------------------------------------------------------------------ windows

    private fun closeThrough(nowKey: Long) {
        val old = acc ?: return
        if (closing) return
        closing = true
        try {
            // The new window is current first, so observations caused by actions taken while
            // closing the old one are attributed to the window they actually happen in.
            acc = WindowAccumulator(nowKey, partial = false, seed = snapshot)
            state.openKey = nowKey; state.openHadData = false; state.openInUse = false
            closeWindow(old)
            // Windows skipped while the main thread was not ticking saw no observations at all.
            val firstSkipped = max(old.key + 1, nowKey - Windows.NO_GAP_WINDOWS)
            for (k in firstSkipped until nowKey) closeWindow(WindowAccumulator(k, partial = false, seed = snapshot))
        } finally {
            closing = false
        }
        acc?.let { state.openHadData = it.hadData; state.openInUse = it.inUse }
        effects.save(state)
        publish()
    }

    /** Windows the agent did not see: a clean stop marks them off; anything else is silence. */
    private fun backfill(current: Long) {
        val last = state.lastClosedKey ?: return
        if (current <= last + 1) return
        val from = max(last + 1, current - Windows.NO_GAP_WINDOWS)
        var silent = 0; var off = 0
        for (k in from until current) {
            val record = when {
                k == state.openKey -> WindowRecord(k, state.openHadData, state.openInUse, off = false)
                state.cleanStop -> WindowRecord(k, hadData = false, inUse = false, off = true)
                else -> WindowRecord(k, hadData = false, inUse = false, off = false)
            }
            if (record.off) off++ else if (!record.hadData) silent++
            remember(record)
        }
        effects.log(JSONObject().put("type", "backfill").put("fromKey", from).put("toKey", current - 1)
            .put("silentWindows", silent).put("stoppedWindows", off).put("cleanStop", state.cleanStop)
            .put("confirmedGapsLastDay", state.gapStarts.count { it > current - Windows.PER_DAY }))
    }

    /** Appends a closed window and confirms gaps: data in g, none in g+1 and g+2. */
    private fun remember(record: WindowRecord) {
        state.recent.add(record)
        while (state.recent.size > 3) state.recent.removeAt(0)
        state.lastClosedKey = record.key
        if (state.recent.size == 3) {
            val (g, s1, s2) = state.recent
            if (s2.key == g.key + 2 && g.hadData && !g.off && !s1.hadData && !s1.off && !s2.hadData && !s2.off &&
                g.key !in state.gapStarts) state.gapStarts.add(g.key)
        }
        when {
            record.off -> state.silentRun = 0
            !record.hadData -> state.silentRun++
            else -> {
                if (state.silentRun >= 2) {
                    val hours = state.silentRun * Windows.MINUTES / 60.0
                    state.meanGapHours = 0.8 * state.meanGapHours + 0.2 * hours
                }
                state.silentRun = 0
            }
        }
        state.gapStarts.removeAll { it <= record.key - Windows.NO_GAP_WINDOWS }
    }

    private fun closeWindow(a: WindowAccumulator) {
        val now = env.nowUtc()
        state.rollDay(Windows.localDay(a.key))
        val previous = state.recent.lastOrNull()
        val record = a.close()
        remember(record)
        accountTraffic(a)

        val outcomes = JSONArray()
        val due = state.trials.filter { it.verifyAtKey == a.key }
        due.forEach { outcomes.put(verify(it, a)) }
        state.trials.removeAll(due.toSet())
        state.trials.removeAll { it.verifyAtKey != null && it.verifyAtKey!! < a.key }

        val housekeeping = housekeeping(a, now)

        val base = JSONObject().put("type", "window").put("windowKey", a.key)
            .put("windowStartLocal", Windows.localStart(a.key).toString())
            .put("mode", state.mode.name).put("partial", a.partial).put("hadData", a.hadData)
            .put("streams", JSONArray(a.streams.toList())).put("outcomes", outcomes)
            .put("housekeeping", housekeeping)
            .put("packageVersions", JSONObject().put("forecaster", pkg.forecasterVersion)
                .put("rules", pkg.rulesVersion).put("contract", contract.version))

        when {
            !a.hadData -> effects.log(base.put("decision", "none").put("reason", "no data in window; nothing to decide"))
            a.partial -> effects.log(base.put("decision", "none").put("reason", "partial window after start; no decision"))
            else -> decide(a, previous, base, now)
        }
    }

    // ------------------------------------------------------------------ decision

    private data class Candidate(
        val action: String,
        val entry: ActionMapEntry,
        val consent: Consent,
        val pMean: Double,
        val pDraw: Double,
        val cost: CostVector,
        val utility: Double,
        val dropped: String?
    ) {
        fun toJson(): JSONObject = JSONObject().put("action", action).put("situation", entry.situationKey)
            .put("consent", consent.name).put("pMean", pMean).put("pDraw", pDraw)
            .put("cost", cost.toJson()).put("utility", utility).put("dropped", dropped ?: JSONObject.NULL)
    }

    private fun decide(a: WindowAccumulator, previous: WindowRecord?, log: JSONObject, now: Long) {
        val features = FeatureBuilder.build(a, previous, state.gapStarts)
        // Risk now comes from the 6-hour forecaster: the forecast made for the bin this window is in.
        val windowStart = Windows.localStart(a.key)
        val fc = state.forecast.pending?.takeIf { it.binKey == binKey(now) }
        val risk = fc?.forecast?.probability
        val high = fc?.actionable == true
        val matched = pkg.rules.filter { r ->
            r.conditions.all { features[it] == 1.0 } && r.exceptions.none { exceptionApplies(it, features) }
        }

        val enabled = env.enabledStreams()
        val silent = enabled.filter { it in Windows.EXPECTED_CADENCE && it !in a.streams }.sorted()
        val situations = linkedSetOf<String>()
        listOf("battery_saver", "low_battery", "idle_30min", "offline", "mobile_data", "charging", "wifi")
            .forEach { if (features[it] == 1.0) situations.add(it) }
        if (silent.isNotEmpty()) situations.add("stream_silent")
        if (env.standbyRestricted()) situations.add("standby_restricted")
        if (enabled.any { !env.permitted(it) }) situations.add("permission_revoked")
        if ("location" in enabled && !env.locationEnabled()) situations.add("location_off")
        snapshot.temperatureC?.let { if (it > contract.heatDeferAboveC) situations.add("hot") }
        val floorsAtRisk = contract.floorsMaxIntervalMin
            .filter { (stream, minutes) -> minutes <= Windows.MINUTES && stream in enabled && stream !in a.streams }
            .keys.sorted()

        // D (hours of data at stake): silent streams -> learned gap length; otherwise only an
        // actionable forecast alert justifies acting, valued over what is left of the forecast bin.
        val binEndLocal = Bins.localStart(binKey(now) + 1)
        val leftHours = (java.time.Duration.between(windowStart, binEndLocal).toMinutes() / 60.0)
            .coerceIn(Windows.MINUTES / 60.0, Bins.HOURS.toDouble())
        val hours = when {
            silent.isNotEmpty() -> state.meanGapHours
            high -> risk!! * leftHours
            else -> 0.0
        }
        val candidates = pkg.actionMap.filter { e -> e.situations.all { it in situations } }
            .flatMap { e -> e.tries.map { action -> candidate(action, e, hours, a, situations, now) } }
        val viable = candidates.filter { it.dropped == null }.sortedByDescending { it.utility }

        var chosen: Candidate? = null
        var heldBack: Candidate? = null
        val reason: String
        val fixes = viable.filter { c -> c.entry.situations.any { it in FIX_SITUATIONS } }
        if (floorsAtRisk.isNotEmpty() && fixes.isNotEmpty()) {
            chosen = fixes.sortedWith(compareByDescending<Candidate> { it.pMean }
                .thenBy { if (it.consent == Consent.AGENT) 0 else 1 }
                .thenByDescending { it.utility }).first()
            reason = "data floor at risk (${floorsAtRisk.joinToString()}): most likely fix allowed by consent, regardless of U"
        } else if (viable.isNotEmpty() && viable[0].utility > 0.0) {
            val runnerUp = viable.getOrNull(1)?.utility?.coerceAtLeast(0.0) ?: 0.0 // waiting is worth 0
            val uncertain = abs(viable[0].utility - runnerUp) < HOLDBACK_MARGIN
            val eligible = (!contract.holdbackOnlyWhenUncertain || uncertain) &&
                !(contract.holdbackNeverWhenFloorAtRisk && floorsAtRisk.isNotEmpty())
            if (eligible && rng.nextDouble() < contract.holdbackProbability) {
                heldBack = viable[0]
                reason = "holdback: best two options within $HOLDBACK_MARGIN; waiting to measure the effect of acting"
            } else {
                chosen = viable[0]
                reason = "best utility > 0"
            }
        } else {
            reason = if (viable.isEmpty()) "no viable candidate; wait and re-check next window"
            else "best utility <= 0; wait and re-check next window"
        }

        val executed = chosen != null && state.mode != AgentMode.SHADOW
        val effect = if (executed) execute(chosen!!, silent, a, now) else null
        // The forecast's label is then not learned from (the action may have prevented the gap).
        if (executed) fc?.acted = true
        val participant = chosen?.consent == Consent.PARTICIPANT
        val targets = if (silent.isNotEmpty()) silent
        else enabled.filter { it in Windows.EXPECTED_CADENCE && it in a.streams }.sorted()
        state.trials.add(Trial(
            decidedKey = a.key,
            action = chosen?.action ?: "wait",
            situation = chosen?.entry?.situationKey ?: heldBack?.let { "holdback:${it.action}|${it.entry.situationKey}" } ?: "",
            executed = executed,
            holdback = heldBack != null,
            participant = participant && executed,
            targets = targets,
            verifyAtKey = if (participant && executed) null else a.key + 1,
            delivered = false,
            batteryStart = snapshot.batteryPct,
            temperatureStart = snapshot.temperatureC,
            trafficStart = env.uidTrafficBytes(),
            createdUtc = now
        ))
        state.decisionsToday++
        if (executed) state.actionsToday++
        if (heldBack != null) state.holdbacksToday++

        val decisionLabel = when {
            chosen != null && executed -> chosen.action
            chosen != null -> "${chosen.action} (not executed: ${state.mode.name} mode)"
            heldBack != null -> "wait (holdback of ${heldBack.action})"
            else -> "wait"
        }
        effects.log(log
            .put("features", JSONObject().apply { features.forEach { (k, v) -> put(k, v) } })
            .put("risk", risk ?: JSONObject.NULL).put("highRisk", high)
            .put("forecast", fc?.let { JSONObject().put("binKey", it.binKey).put("probability", it.forecast.probability)
                .put("alert", it.forecast.alert).put("holdout", it.holdout)
                .put("reasons", JSONArray(it.forecast.reasons)) } ?: JSONObject.NULL)
            .put("matchedRules", JSONArray(matched.map { it.id }))
            .put("situations", JSONArray(situations.toList()))
            .put("unavailableSituations", JSONObject()
                .put("stationary", "contract allows timestamps only for sensor streams")
                .put("service_stopped", "agent runs inside the recording service"))
            .put("silentStreams", JSONArray(silent)).put("floorsAtRisk", JSONArray(floorsAtRisk))
            .put("horizonHours", hours)
            .put("candidates", JSONArray(candidates.map { it.toJson() }))
            .put("decision", decisionLabel).put("chosen", chosen?.action ?: "wait")
            .put("executed", executed).put("effect", effect ?: JSONObject.NULL)
            .put("holdback", heldBack != null).put("heldBackAction", heldBack?.action ?: JSONObject.NULL)
            .put("reason", reason)
            .put("budgets", JSONObject().put("requestsToday", state.requestsToday)
                .put("agentBatteryPctToday", state.agentBatteryToday).put("mobileMbToday", state.mobileMbToday)))

        ui = ui.copy(
            windowLabel = "Window starting ${Windows.localStart(a.key).toLocalTime()}",
            risk = risk, highRisk = high,
            forecastReasons = fc?.forecast?.reasons ?: emptyList(),
            matchedRules = matched.sortedBy { abs(ln(it.rrWithin ?: 1.0)) }.reversed().take(3).map { it.id },
            decision = decisionLabel, reason = reason
        )
    }

    private fun candidate(
        action: String, entry: ActionMapEntry, hours: Double, a: WindowAccumulator,
        situations: Set<String>, now: Long
    ): Candidate {
        val consent = contract.consentFor(action)
        val post = state.posteriors["$action|${entry.situationKey}"] ?: prior(entry)
        val cost = state.costs[action]?.copy()
            ?: CostVector(requests = if (consent == Consent.PARTICIPANT) 1.0 else 0.0)
        val deferred = state.uploadsDeferredUntil > now
        val dropped: String? = when {
            consent == Consent.NONE -> "no consent in contract"
            consent == Consent.PARTICIPANT && state.mode == AgentMode.SAFE -> "SAFE mode excludes participant requests"
            post.trials >= 10 && post.mean < 0.2 -> "demoted: posterior mean < 0.2 after 10 trials"
            action == "lower_sampling" && state.reducedSampling -> "already in effect"
            action == "reduce_gps_rate" && (state.reducedGps || state.reducedSampling) -> "already in effect"
            action == "restore_sampling" && !state.reducedSampling && !state.reducedGps -> "already in effect"
            action == "defer_uploads" && deferred -> "already in effect"
            action == "restart_sensing" && "stream_silent" !in situations -> "no silent stream to restart"
            action == "flush_uploads" && "hot" in situations -> "heat budget: battery above ${contract.heatDeferAboveC} C"
            action == "flush_uploads" && a.mobileData && !a.wifi && state.mobileMbToday >= contract.mobileDataMbPerDay ->
                "mobile data budget reached"
            cost.batteryPct > 0 && state.agentBatteryToday >= contract.agentBatteryPctPerDay -> "agent battery budget reached"
            consent == Consent.PARTICIPANT && state.requestsToday >= contract.requestsMaxPerDay -> "request budget: daily maximum reached"
            consent == Consent.PARTICIPANT && now - state.lastRequestUtc < (contract.requestsMinGapHours * HOUR).toLong() ->
                "request budget: minimum gap since last request"
            consent == Consent.PARTICIPANT && !env.notificationsAllowed() -> "notifications not permitted"
            else -> null
        }
        val pDraw = if (dropped == null) BetaSampler.sample(post.alpha, post.beta, rng) else post.mean
        val utility = pDraw * contract.valuePerHour * hours - cost.priced(contract)
        return Candidate(action, entry, consent, post.mean, pDraw, cost, utility, dropped)
    }

    private fun prior(entry: ActionMapEntry) = Posterior(entry.n0 * entry.conf, entry.n0 * (1.0 - entry.conf))

    private fun exceptionApplies(e: String, f: Map<String, Double>): Boolean = when {
        e.startsWith("daypart=") -> f[e.removePrefix("daypart=")] == 1.0
        e == "weekend" -> f["weekend"] == 1.0
        e == "weekday" -> f["weekend"] == 0.0
        else -> false
    }

    // ------------------------------------------------------------------ actions

    private fun execute(c: Candidate, silent: List<String>, a: WindowAccumulator, now: Long): JSONObject {
        val out = JSONObject().put("action", c.action)
        when (c.action) {
            "restart_sensing" -> { effects.restartStreams(silent); out.put("streams", JSONArray(silent)) }
            "lower_sampling" -> { state.reducedSampling = true; effects.setSampling(true, state.reducedGps) }
            "restore_sampling" -> { state.reducedSampling = false; state.reducedGps = false; effects.setSampling(false, false) }
            "reduce_gps_rate" -> { state.reducedGps = true; effects.setSampling(state.reducedSampling, true) }
            "defer_uploads" -> {
                state.uploadsDeferredUntil = now + DEFER_HOURS * HOUR
                state.deferReason = if (a.offline) "offline" else "low_battery"
                effects.deferUploads(state.uploadsDeferredUntil)
                out.put("untilUtc", state.uploadsDeferredUntil).put("reason", state.deferReason)
            }
            "flush_uploads" -> { state.uploadsDeferredUntil = 0; state.deferReason = ""; effects.flushUploads() }
            "buffer_locally" -> out.put("note", "collection is already local-first; nothing to change")
            else -> if (c.consent == Consent.PARTICIPANT) out.put("queued", true).put("note", "delivered through the attention gate")
        }
        return out
    }

    /** Effects the agent undoes on its own once their trigger is gone. Logged, never silent. */
    private fun housekeeping(a: WindowAccumulator, now: Long): JSONArray {
        val done = JSONArray()
        if (state.mode == AgentMode.SHADOW) return done
        val lowBattery = a.lowBattery
        if ((state.reducedSampling || state.reducedGps) && !lowBattery &&
            contract.consentFor("restore_sampling") == Consent.AGENT) {
            state.reducedSampling = false; state.reducedGps = false
            effects.setSampling(false, false)
            done.put(JSONObject().put("action", "restore_sampling").put("reason", "low battery cleared"))
        }
        if (state.uploadsDeferredUntil > 0) {
            val why = when {
                a.charging -> "charging"
                now >= state.uploadsDeferredUntil -> "deferral expired"
                state.deferReason == "offline" && !a.offline -> "back online"
                else -> null
            }
            if (why != null) {
                state.uploadsDeferredUntil = 0; state.deferReason = ""
                if (contract.consentFor("flush_uploads") == Consent.AGENT) effects.flushUploads()
                done.put(JSONObject().put("action", "flush_uploads").put("reason", why))
            }
        }
        return done
    }

    private fun deliverQueuedRequests() {
        val queued = state.trials.filter { it.participant && !it.delivered }
        if (queued.isEmpty()) return
        val now = env.nowUtc()
        for (t in queued) {
            if (state.mode != AgentMode.FULL) { state.trials.remove(t); continue }
            if (now - t.createdUtc > REQUEST_TTL_HOURS * HOUR) {
                state.trials.remove(t)
                effects.log(JSONObject().put("type", "request").put("action", t.action).put("status", "expired")
                    .put("decidedKey", t.decidedKey).put("atUtc", now))
                effects.save(state)
                continue
            }
            if (!attentionGateOpen(now)) return
            if (effects.deliverRequest(t.action)) {
                t.delivered = true
                t.verifyAtKey = key(now) + 1
                t.batteryStart = snapshot.batteryPct
                t.temperatureStart = snapshot.temperatureC
                t.trafficStart = env.uidTrafficBytes()
                state.requestsToday++
                state.lastRequestUtc = now
                effects.log(JSONObject().put("type", "request").put("action", t.action).put("status", "delivered")
                    .put("decidedKey", t.decidedKey).put("atUtc", now).put("requestsToday", state.requestsToday))
            } else {
                state.trials.remove(t)
                effects.log(JSONObject().put("type", "request").put("action", t.action).put("status", "not shown")
                    .put("decidedKey", t.decidedKey).put("atUtc", now))
            }
            effects.save(state)
            publish()
            return // at most one request per tick; the minimum gap then applies
        }
    }

    /** Attention gate: allowed hours, phone in use, daily maximum and minimum gap. */
    private fun attentionGateOpen(now: Long): Boolean {
        val hour = Windows.localStart(key(now)).hour
        if (hour < contract.requestsAllowedFromHour || hour >= contract.requestsAllowedUntilHour) return false
        if (contract.requestsOnlyWhenInUse && !env.interactiveNow()) return false
        if (state.requestsToday >= contract.requestsMaxPerDay) return false
        return now - state.lastRequestUtc >= (contract.requestsMinGapHours * HOUR).toLong()
    }

    // ------------------------------------------------------------------ learning

    private fun verify(t: Trial, a: WindowAccumulator): JSONObject {
        val resumed: Boolean? = if (t.targets.isEmpty()) null else t.targets.all { it in a.streams }
        val observed = CostVector()
        val battery = snapshot.batteryPct
        if (t.batteryStart != null && battery != null && !a.charging) observed.batteryPct = t.batteryStart!! - battery
        val traffic = env.uidTrafficBytes()
        if (t.trafficStart != null && traffic != null) observed.mobileMb = max(0L, traffic - t.trafficStart!!) / 1_000_000.0
        val temp = snapshot.temperatureC
        if (t.temperatureStart != null && temp != null) observed.heatC = temp - t.temperatureStart!!

        val out = JSONObject().put("decidedKey", t.decidedKey).put("action", t.action).put("situation", t.situation)
            .put("executed", t.executed).put("holdback", t.holdback).put("targets", JSONArray(t.targets))
            .put("resumed", resumed ?: JSONObject.NULL).put("observedCost", observed.toJson())

        if (t.action == "wait") {
            // Real waits (including holdbacks) define what a window costs without any action.
            if (state.baselineSeen) state.baseline.blend(observed) else { state.baseline = observed.copy(); state.baselineSeen = true }
            return out
        }
        if (!t.executed) return out.put("learning", "not executed; no update")

        val marginal = CostVector(
            batteryPct = max(0.0, observed.batteryPct - state.baseline.batteryPct),
            mobileMb = max(0.0, observed.mobileMb - state.baseline.mobileMb),
            heatC = max(0.0, observed.heatC - state.baseline.heatC),
            requests = if (t.participant && t.delivered) 1.0 else 0.0
        )
        state.costs.getOrPut(t.action) { CostVector() }.blend(marginal)
        state.agentBatteryToday += marginal.batteryPct
        out.put("marginalCost", marginal.toJson())
        if (resumed != null) {
            val entry = pkg.actionMap.firstOrNull { it.situationKey == t.situation }
            val post = state.posteriors.getOrPut("${t.action}|${t.situation}") {
                entry?.let { prior(it) } ?: Posterior(1.0, 1.0)
            }
            val y = if (resumed) 1.0 else 0.0
            post.alpha += y; post.beta += 1.0 - y; post.trials++
            out.put("posterior", post.toJson())
        }
        return out
    }

    private fun accountTraffic(a: WindowAccumulator) {
        val t = env.uidTrafficBytes() ?: return
        val last = state.lastTraffic
        if (last != null && a.mobileData && !a.wifi) state.mobileMbToday += max(0L, t - last) / 1_000_000.0
        state.lastTraffic = t
    }

    // ------------------------------------------------------------------ 6-hour forecaster

    /** Labels and forecasts every 6-hour bin that ended since the last turn. Never throws upward. */
    private fun closeBins(now: Long) {
        val nStreams = env.enabledStreams().size
        val logs = forecaster.closeThrough(binKey(now), nStreams)
        logs.forEach { effects.log(it) }
        val p = state.forecast.pending?.takeIf { it.binKey == binKey(now) }
        ui = ui.copy(
            risk = p?.forecast?.probability,
            highRisk = p?.actionable == true,
            forecastReasons = p?.forecast?.reasons ?: emptyList(),
            forecastLabel = when {
                p != null -> "Next 6 hours (block from ${Bins.localStart(p.binKey).toLocalTime()})" +
                    if (p.holdout) " · silent control" else ""
                state.forecast.firstKey == null -> "No 6-hour forecast yet (needs one full 6-hour block with data)"
                else -> "No forecast for this 6-hour block (the previous block had no data)"
            }
        )
    }

    // ------------------------------------------------------------------ dashboard

    private fun publish() {
        val now = env.nowUtc()
        val effectsInForce = buildList {
            if (state.reducedSampling) add("reduced sampling")
            if (state.reducedGps) add("reduced GPS rate")
            if (state.uploadsDeferredUntil > now) add("uploads deferred (${state.deferReason})")
            val queued = state.trials.count { it.participant && !it.delivered }
            if (queued > 0) add("$queued request(s) waiting for the attention gate")
        }
        ui = ui.copy(
            mode = state.mode, decisionsToday = state.decisionsToday, actionsToday = state.actionsToday,
            holdbacksToday = state.holdbacksToday, requestsToday = state.requestsToday,
            effects = if (effectsInForce.isEmpty()) "None" else effectsInForce.joinToString("; ")
        )
        onUi?.invoke(ui)
    }

    companion object {
        /** "|U1 - U2| small", in hours of data. Not specified by the package; documented choice. */
        const val HOLDBACK_MARGIN = 0.05
        const val DEFER_HOURS = 6L
        const val REQUEST_TTL_HOURS = 2L
        const val HOUR = 3_600_000L
        /** Situations whose actions can restore a silent stream; only these count as floor fixes. */
        val FIX_SITUATIONS = setOf("stream_silent", "location_off", "permission_revoked", "service_stopped")
    }
}
