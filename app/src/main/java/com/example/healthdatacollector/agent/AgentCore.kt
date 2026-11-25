package com.example.healthdatacollector.agent

import com.example.healthdatacollector.agent.forecast.Bins
import com.example.healthdatacollector.agent.forecast.ForecastEngine
import com.example.healthdatacollector.agent.forecast.ForecastState
import com.example.healthdatacollector.collection.SamplingPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Random
import java.util.UUID
import kotlin.random.asKotlinRandom

/** Test-plan settings 0 to 5 (Test plan, section 1). Participants run 5. */
object Settings {
    const val BASELINE = 0; const val PLAIN = 1; const val RATE = 2; const val SLOWING = 3; const val SLOW_RATE = 4; const val FULL_AGENT = 5
    fun flags(setting: Int) = ControllerFlags(
        modes = setting in setOf(SLOWING, SLOW_RATE, FULL_AGENT),
        lowBattery = setting in setOf(RATE, SLOW_RATE, FULL_AGENT),
        forecastHint = setting == FULL_AGENT,
        thermal = setting != BASELINE,
        minimal = setting == BASELINE
    )
    /** Scored actions (health fixes and participant requests) run only with the full agent. */
    fun scoredActions(setting: Int, pack: RulePack): Set<String> =
        if (setting == FULL_AGENT) pack.actions.values.filter { it.scored }.map { it.id }.toSet() else emptySet()
    fun label(setting: Int) = when (setting) {
        0 -> "0 Baseline (app idle)"; 1 -> "1 Plain app (fixed rates)"; 2 -> "2 Rate adaptation only"
        3 -> "3 Slowing + carry-forward"; 4 -> "4 Slowing + rate adaptation"; else -> "5 Full agent"
    }
}

data class BatterySnapshot(val pct: Double?, val charging: Boolean, val tempC: Double?, val chargeCounterUah: Long?, val saver: Boolean)
data class NetSnapshot(val online: Boolean, val wifi: Boolean, val cellular: Boolean, val wifiHash: String?)

/** What the agent can observe about the phone. Implemented by the Android runtime; faked in tests. */
interface AgentEnv {
    fun now(): Long
    fun zone(): ZoneId
    fun sdk(): Int
    fun deviceModel(): String
    fun appVersion(): String
    fun enabledStreams(): Set<String>
    /** Permission name -> granted: location, location_background, activity, notifications, usage_access. */
    fun permissions(): Map<String, Boolean>
    fun screenOn(): Boolean
    fun unlocked(): Boolean
    fun inCall(): Boolean
    fun battery(): BatterySnapshot
    fun thermalStatus(): Int
    fun standbyBucket(): Int
    fun batteryOptimizationExempt(): Boolean
    fun network(): NetSnapshot
    fun minutesToAlarm(): Long?
    fun gatingCapable(): Boolean
    fun lastSavedAt(stream: String): Long?
    fun cpuTimeMs(): Long
    fun uidBytes(): Long?
}

/** What the agent may change. Every call has already passed the shield. */
interface AgentEffects {
    fun applyPolicy(policy: SamplingPolicy)
    fun reregister(streams: List<String>)
    fun restartCollection()
    /** kind: perm_<permission>, exemption, remind, service. Returns false if it could not be shown. */
    fun notify(kind: String): Boolean
    fun uploadsOnlyOnWifiOrCharging(on: Boolean)
    fun movementWatch(on: Boolean)
    fun log(event: JSONObject)
    fun save(state: JSONObject)
}

data class AgentUi(
    val setting: Int = Settings.FULL_AGENT,
    val mode: String = "full",
    val lowBattery: Boolean = false,
    val thermal: String = "normal",
    val forecast: String = "No 6-hour forecast yet",
    val risk: Double? = null,
    val alert: Boolean = false,
    val reasons: List<String> = emptyList(),
    val decision: String = "—",
    val reason: String = "",
    val actionsToday: Int = 0,
    val notificationsToday: Int = 0,
    val carrying: List<String> = emptyList(),
    val nightWindow: String = "00:00–05:00",
    val versions: String = ""
)

/** A verification in progress (probe), Rule framework section 7 step 8. */
class Probe(
    val actionId: String, val action: String, val target: String?, val cls: Int, val check: String,
    val startedAt: Long, val deadline: Long, val chargeStartUah: Long?, val bytesStart: Long?, val cellular: Boolean,
    val userFacing: Boolean, var heatMin: Double = 0.0, val forecastBin: Long?
) {
    fun toJson(): JSONObject = JSONObject().put("actionId", actionId).put("action", action).put("target", target ?: JSONObject.NULL)
        .put("cls", cls).put("check", check).put("startedAt", startedAt).put("deadline", deadline)
        .put("chargeStartUah", chargeStartUah ?: JSONObject.NULL).put("bytesStart", bytesStart ?: JSONObject.NULL)
        .put("cellular", cellular).put("userFacing", userFacing).put("heatMin", heatMin).put("forecastBin", forecastBin ?: JSONObject.NULL)
    companion object {
        fun fromJson(j: JSONObject) = Probe(j.getString("actionId"), j.getString("action"), if (j.isNull("target")) null else j.getString("target"),
            j.getInt("cls"), j.getString("check"), j.getLong("startedAt"), j.getLong("deadline"),
            if (j.isNull("chargeStartUah")) null else j.getLong("chargeStartUah"), if (j.isNull("bytesStart")) null else j.getLong("bytesStart"),
            j.optBoolean("cellular"), j.optBoolean("userFacing"), j.optDouble("heatMin", 0.0), if (j.isNull("forecastBin")) null else j.getLong("forecastBin"))
    }
}

/** Daily and weekly counters for contract_check and contract_report. */
class Ledger {
    var day = Long.MIN_VALUE
    var notifications = 0
    var lastRequestUtc = 0L
    var uploadMb = 0.0
    var studyMah = 0.0
    var alerts = 0
    var forecasts = 0
    val floorSlots = HashMap<String, IntArray>()       // stream -> [met, total] today
    val violations = JSONArray()
    // weekly
    var weekStartDay = Long.MIN_VALUE
    val weekFloorSlots = HashMap<String, IntArray>()
    var weekNotifications = 0
    var weekStudyMah = 0.0
    var weekDays = 0
    val weekActions = HashMap<String, IntArray>()        // action -> [taken, resumed within 1 h]
    val weekModeMin = HashMap<String, Double>()
    val weekCarried = HashMap<String, DoubleArray>()     // stream -> [carried min, total min]
    var weekGaps = 0; var weekGapsForecast = 0
    var weekHeatMin = 0.0; var weekPauses = 0
    val weekShield = HashMap<String, Int>()
    var weekHoldbacks = 0
    var weekViolations = 0

    fun toJson(): JSONObject = JSONObject().put("day", day).put("notifications", notifications).put("lastRequestUtc", lastRequestUtc)
        .put("uploadMb", uploadMb).put("studyMah", studyMah).put("alerts", alerts).put("forecasts", forecasts)
        .put("floorSlots", JSONObject().apply { floorSlots.forEach { (k, v) -> put(k, JSONArray(v.toList())) } })
        .put("violations", violations).put("weekStartDay", weekStartDay)
        .put("weekFloorSlots", JSONObject().apply { weekFloorSlots.forEach { (k, v) -> put(k, JSONArray(v.toList())) } })
        .put("weekNotifications", weekNotifications).put("weekStudyMah", weekStudyMah).put("weekDays", weekDays)
        .put("weekActions", JSONObject().apply { weekActions.forEach { (k, v) -> put(k, JSONArray(v.toList())) } })
        .put("weekModeMin", JSONObject(weekModeMin as Map<*, *>))
        .put("weekCarried", JSONObject().apply { weekCarried.forEach { (k, v) -> put(k, JSONArray(v.toList())) } })
        .put("weekGaps", weekGaps).put("weekGapsForecast", weekGapsForecast).put("weekHeatMin", weekHeatMin)
        .put("weekPauses", weekPauses).put("weekShield", JSONObject(weekShield as Map<*, *>)).put("weekHoldbacks", weekHoldbacks)
        .put("weekViolations", weekViolations)

    companion object {
        private fun ints(o: JSONObject?, into: HashMap<String, IntArray>) =
            o?.keys()?.forEach { k -> val a = o.getJSONArray(k); into[k] = IntArray(a.length()) { a.getInt(it) } }
        fun fromJson(j: JSONObject?) = Ledger().apply {
            if (j == null) return@apply
            day = j.optLong("day", Long.MIN_VALUE); notifications = j.optInt("notifications"); lastRequestUtc = j.optLong("lastRequestUtc")
            uploadMb = j.optDouble("uploadMb", 0.0); studyMah = j.optDouble("studyMah", 0.0); alerts = j.optInt("alerts"); forecasts = j.optInt("forecasts")
            ints(j.optJSONObject("floorSlots"), floorSlots)
            j.optJSONArray("violations")?.let { a -> for (i in 0 until a.length()) violations.put(a.get(i)) }
            weekStartDay = j.optLong("weekStartDay", Long.MIN_VALUE)
            ints(j.optJSONObject("weekFloorSlots"), weekFloorSlots)
            weekNotifications = j.optInt("weekNotifications"); weekStudyMah = j.optDouble("weekStudyMah", 0.0); weekDays = j.optInt("weekDays")
            ints(j.optJSONObject("weekActions"), weekActions)
            j.optJSONObject("weekModeMin")?.let { o -> o.keys().forEach { weekModeMin[it] = o.getDouble(it) } }
            j.optJSONObject("weekCarried")?.let { o -> o.keys().forEach { k -> val a = o.getJSONArray(k); weekCarried[k] = doubleArrayOf(a.getDouble(0), a.getDouble(1)) } }
            weekGaps = j.optInt("weekGaps"); weekGapsForecast = j.optInt("weekGapsForecast"); weekHeatMin = j.optDouble("weekHeatMin", 0.0)
            weekPauses = j.optInt("weekPauses"); j.optJSONObject("weekShield")?.let { o -> o.keys().forEach { weekShield[it] = o.getInt(it) } }
            weekHoldbacks = j.optInt("weekHoldbacks"); weekViolations = j.optInt("weekViolations")
        }
    }
}

/** Everything the v2 agent remembers across turns and restarts. */
class AgentState2 {
    var forecast = ForecastState()
    var arbiter = ArbiterState()
    var controller = ControllerState()
    var carry = CarryState()
    var learner: PersonalLearner? = null
    var ledger = Ledger()
    val probes = ArrayList<Probe>()
    var lastArbiterRun = 0L
    var lastBatteryEvent = 0L
    var lastHeartbeat = 0L
    var lastSlot = -1L
    var lastWeeklyIdleAdjustDay = Long.MIN_VALUE
    var baselineMahPerHour = -1.0
    var lastPermissions = JSONObject()
    var permissionChangedAt = 0L
    var meanGapHours = 1.0
    var contractVersion = 0
    var lastIdleAt = 0L

    fun toJson(): JSONObject = JSONObject().put("schemaVersion", 2)
        .put("forecast", forecast.toJson()).put("arbiter", arbiter.toJson()).put("controller", controller.toJson())
        .put("carry", carry.toJson()).put("learner", learner?.toJson() ?: JSONObject.NULL).put("ledger", ledger.toJson())
        .put("probes", JSONArray(probes.map { it.toJson() })).put("lastArbiterRun", lastArbiterRun)
        .put("lastBatteryEvent", lastBatteryEvent).put("lastHeartbeat", lastHeartbeat).put("lastSlot", lastSlot)
        .put("lastWeeklyIdleAdjustDay", lastWeeklyIdleAdjustDay).put("baselineMahPerHour", baselineMahPerHour)
        .put("lastPermissions", lastPermissions).put("permissionChangedAt", permissionChangedAt)
        .put("meanGapHours", meanGapHours).put("contractVersion", contractVersion)

    companion object {
        fun fromJson(j: JSONObject?): AgentState2 = AgentState2().apply {
            if (j == null || j.optInt("schemaVersion") != 2) return@apply
            j.optJSONObject("forecast")?.let { forecast = ForecastState.fromJson(it) }
            arbiter = ArbiterState.fromJson(j.optJSONObject("arbiter"))
            controller = ControllerState.fromJson(j.optJSONObject("controller"))
            carry = CarryState.fromJson(j.optJSONObject("carry"))
            learner = j.optJSONObject("learner")?.let { PersonalLearner.fromJson(it, 0, 300) }
            ledger = Ledger.fromJson(j.optJSONObject("ledger"))
            j.optJSONArray("probes")?.let { a -> for (i in 0 until a.length()) probes.add(Probe.fromJson(a.getJSONObject(i))) }
            lastArbiterRun = j.optLong("lastArbiterRun"); lastBatteryEvent = j.optLong("lastBatteryEvent")
            lastHeartbeat = j.optLong("lastHeartbeat"); lastSlot = j.optLong("lastSlot", -1)
            lastWeeklyIdleAdjustDay = j.optLong("lastWeeklyIdleAdjustDay", Long.MIN_VALUE)
            baselineMahPerHour = j.optDouble("baselineMahPerHour", -1.0)
            lastPermissions = j.optJSONObject("lastPermissions") ?: JSONObject()
            permissionChangedAt = j.optLong("permissionChangedAt"); meanGapHours = j.optDouble("meanGapHours", 1.0)
            contractVersion = j.optInt("contractVersion")
        }
    }
}

/**
 * The AgentSense v2 agent: controller, carry-forward, forecaster, arbiter, budgets and logs.
 * Main-thread confined; driven by [tick] (every few seconds), [observe] (every saved record) and
 * [trigger] (movement watch, alarm). Android specifics live behind [AgentEnv] and [AgentEffects].
 */
class AgentCore(
    private val pack: RulePack,
    contract: Contract,
    private val modelJson: String,
    val state: AgentState2,
    private val env: AgentEnv,
    private val effects: AgentEffects,
    setting: Int,
    var tier: String,
    private val rng: Random = Random()
) {
    var contract: Contract = contract; private set
    var setting: Int = setting; private set
    private var pendingContract: Contract? = null
    private val controller = Controller(state.controller)
    private val carry = CarryForward(state.carry)
    private val arbiter = Arbiter(pack, state.arbiter, rng)
    private var forecaster = newForecaster()
    private var appliedPolicy: SamplingPolicy? = null
    private var lastTick = 0L
    private var lastWifiHash: String? = null
    private var lastScreenOn: Boolean? = null
    private var lastCharging: Boolean? = null
    private var screenOnAt = 0L
    private var unlockedAt = 0L
    private var lastStill = false
    private var lastActivity: String? = null
    private var stillSinceForIdle30: Long? = null
    private var startedAt = 0L
    private var cpuLast = -1L
    private var bytesLast: Long? = null
    private var binModeMin = HashMap<String, Double>()
    private var currentBin = Long.MIN_VALUE
    private var lastViolationAt = 0L
    private var lastDecision = "—"
    private var lastReason = ""
    private var actionsToday = 0
    var onUi: ((AgentUi) -> Unit)? = null

    init {
        val l = state.learner ?: PersonalLearner.fromJson(null, contract.nightStartMin, contract.nightEndMin)
        state.learner = l
        if (!contract.nightLearned || !l.window.learned) { l.window.startMin = contract.nightStartMin; l.window.endMin = contract.nightEndMin }
    }

    private fun newForecaster() = ForecastEngine(modelJson, state.forecast, rng.asKotlinRandom(), contract.alertShare).also { f ->
        f.carriedFor = { bin -> state.carry.drainBin(bin) }
        f.modeMinutesFor = { bin -> if (bin == currentBin) JSONObject(binModeMin.mapValues { Math.round(it.value) } as Map<*, *>) else null }
        f.isoOf = { bin -> CarryForward.iso(CarryForward.binStart(bin, env.zone()), env.zone()) }
    }

    private val learner get() = state.learner!!
    private fun zone() = env.zone()
    private fun binKey(t: Long) = Bins.key(t, zone())

    // ---------------------------------------------------------------- logging

    /** Common fields (Logging spec, section 2) on every event. */
    private fun log(e: JSONObject) {
        val now = env.now()
        e.put("ts", CarryForward.iso(now, zone())).put("device_model", env.deviceModel()).put("device_tier", tier)
            .put("app_version", env.appVersion()).put("model_version", forecaster.version)
            .put("contract_version", contract.version).put("setting", setting).put("rule_pack_version", pack.version)
        effects.log(e)
    }

    // ---------------------------------------------------------------- lifecycle

    fun start() {
        val now = env.now()
        startedAt = now
        state.carry.zone = zone()
        log(JSONObject().put("type", "rule_pack").put("version", pack.version).put("rules", pack.rules.size).put("actions", pack.actions.size))
        if (state.contractVersion != contract.version) {
            log(JSONObject().put("type", "contract_loaded").put("study_id", contract.studyId).put("version", contract.version))
            state.contractVersion = contract.version
        }
        if (state.lastHeartbeat > 0 && now - state.lastHeartbeat > 45 * MIN)
            log(JSONObject().put("type", "health").put("issue", "SERVICE_DOWN").put("silent_minutes", (now - state.lastHeartbeat) / MIN))
        carry.closeAfterRestart(zone()).forEach { log(it) }
        state.controller.modeSince = now
        closeBins(now)
        apply(controller.policy(contract, Settings.flags(setting)), force = true)
        save(); publish()
    }

    fun stop() {
        carry.endAll("app_restart", env.now(), zone()).forEach { log(it) }
        save()
    }

    fun changeSetting(next: Int) {
        if (next == setting) return
        log(JSONObject().put("type", "setting").put("from", setting).put("to", next))
        setting = next
        if (!Settings.flags(next).modes) { exitToFull("setting_change") }
        apply(controller.policy(contract, Settings.flags(setting)), force = true)
        save(); publish()
    }

    /** A new valid contract takes effect at the next bin boundary (Contract format, section 6). */
    fun offerContract(next: Contract) {
        if (next.version > contract.version) pendingContract = next
    }

    // ---------------------------------------------------------------- inputs

    fun observe(stream: String, values: JSONObject, ts: Long) {
        val now = env.now()
        if (binKey(now) > (state.forecast.lastClosedKey ?: Long.MAX_VALUE - 1) + 1) closeBins(now)
        state.forecast.record(stream, binKey(now))
        when (stream) {
            "screen" -> {
                val on = values.optBoolean("screenOn", false)
                if (lastScreenOn != on) {
                    learner.screen(on, now)
                    if (on) { screenOnAt = now; trigger("screen_on") }
                }
                if (!values.optBoolean("keyguardLocked", true)) unlockedAt = now
                lastScreenOn = on
            }
            "battery" -> {
                val charging = values.optBoolean("charging", false)
                if (lastCharging != null && lastCharging != charging) {
                    if (charging) learner.charger(now, zone())
                    trigger("charger")
                }
                lastCharging = charging
            }
            "activity" -> {
                val act = values.optString("mostProbableActivity", "")
                val transition = values.optString("transition", "")
                lastStill = values.optBoolean("stationary", act == "still")
                if (transition.isNotEmpty() && transition != "still_enter") trigger("movement")
                lastActivity = act
            }
        }
        if (stream in CarryForward.FULL_INTERVAL_MIN) {
            val (events, changed) = carry.onReal(stream, values, ts, zone())
            events.forEach { log(it) }
            if (changed) trigger("value_changed")
        }
    }

    /** Leave Idle/Sleep at once (movement watch, alarm, screen, charger, Wi-Fi change, value change). */
    fun trigger(name: String) {
        if (state.controller.mode == Mode.FULL) { state.controller.quietSince = null; return }
        exitToFull(name)
        apply(controller.policy(contract, Settings.flags(setting)))
        save(); publish()
    }

    private fun exitToFull(reason: String) {
        val now = env.now()
        carry.endAll(reason, now, zone()).forEach { log(it) }
        controller.trigger(reason, now)?.let { log(it.put("night_window", learner.window.toJson())) }
        effects.movementWatch(false)
    }

    // ---------------------------------------------------------------- tick

    fun tick() {
        val now = env.now()
        val dt = if (lastTick == 0L) 0L else (now - lastTick).coerceIn(0L, 60_000L)
        lastTick = now
        state.lastHeartbeat = now
        state.carry.zone = zone()
        val bin = binKey(now)
        if (bin != currentBin) { currentBin = bin; binModeMin = HashMap() }
        val modeName = state.controller.mode.name.lowercase()
        binModeMin[modeName] = (binModeMin[modeName] ?: 0.0) + dt / 60_000.0
        state.ledger.weekModeMin[modeName] = (state.ledger.weekModeMin[modeName] ?: 0.0) + dt / 60_000.0

        val battery = env.battery()
        val net = env.network()
        if (lastStill && !env.screenOn()) { if (stillSinceForIdle30 == null) stillSinceForIdle30 = now } else stillSinceForIdle30 = null
        rollDay(now, battery)
        accountStudyCost(dt, net)

        // Wi-Fi change is a trigger (hash of the network id only).
        if (net.wifiHash != lastWifiHash) { if (lastWifiHash != null) trigger("wifi_change"); lastWifiHash = net.wifiHash }

        // Bins and forecasts.
        if (binKey(now) > (state.forecast.lastClosedKey ?: Long.MAX_VALUE - 1) + 1) closeBins(now)

        // Controller.
        val flags = Settings.flags(setting)
        val fc = currentForecast(now)
        val signals = Signals(now, zone(), still = lastStill, screenOn = env.screenOn(), inCall = env.inCall(),
            charging = battery.charging, batteryPct = battery.pct, tempC = battery.tempC, thermalStatus = env.thermalStatus(),
            forecastAlert = fc?.actionable == true, minutesToAlarm = env.minutesToAlarm(), gatingCapable = env.gatingCapable())
        val wasMode = state.controller.mode
        val wasLow = state.controller.lowReasons.isNotEmpty()
        val r = controller.tick(signals, flags, contract, budgetExceeded(battery), learner.window)
        r.events.forEach { e ->
            if (e.optString("type") == "mode_change") e.put("night_window", learner.window.toJson())
            if (e.optString("type") == "thermal") { if (e.optString("event") == "pause") state.ledger.weekPauses++; logThermalAction(e, now) }
            log(e)
        }
        val mode = state.controller.mode
        if (mode != wasMode) {
            if (mode == Mode.FULL) carry.endAll("conditions_lost", now, zone()).forEach { log(it) }
            else {
                if (wasMode == Mode.FULL) {
                    val eligible = contract.floors.filterValues { it.allowCarryForward }.keys
                        .filter { it in env.enabledStreams() }
                    carry.start(eligible, mode.name.lowercase(), now, zone()).forEach { log(it) }
                    effects.movementWatch(true)
                    state.lastIdleAt = now
                }
                if (mode == Mode.IDLE) logControllerAction("ACT-IDLE", now, listOf("A1", "A12", "A13", "P1", "POP-IDLE", "PER-IDLE-TIMER"))
                else logControllerAction("ACT-SLEEP", now, listOf("A1", "A2", "A13", "P1", "POP-CHARGING", "PER-NIGHT"))
            }
        }
        val isLow = state.controller.lowReasons.isNotEmpty()
        if (isLow != wasLow) {
            if (isLow) logControllerAction("ACT-LOW-BATTERY", now, listOf("P9-ACT", "POP-LOWBAT", "A3", "A4", "A7", "A13"))
            effects.uploadsOnlyOnWifiOrCharging(isLow || dataBudgetReached())
        }
        carry.tick(now, zone()).forEach { log(it) }
        apply(r.policy)

        // Heat minutes for probes and the weekly report.
        if (battery.tempC != null && battery.tempC > contract.resumeTempC) {
            val m = dt / 60_000.0
            state.ledger.weekHeatMin += m
            state.probes.forEach { it.heatMin += m }
        }

        floorSlots(now)
        batteryEvent(now, battery)
        verifyProbes(now, battery, net)
        dailyAndWeekly(now)
        if (now - state.lastArbiterRun >= pack.params.periodMin * MIN) arbitrate(now, battery, net)
        publish()
    }

    // ---------------------------------------------------------------- bins

    private fun closeBins(now: Long) {
        pendingContract?.let { c ->
            contract = c; pendingContract = null; state.contractVersion = c.version
            forecaster = newForecaster()
            log(JSONObject().put("type", "contract_loaded").put("study_id", c.studyId).put("version", c.version))
        }
        val before = state.forecast.pending
        val events = forecaster.closeThrough(binKey(now), env.enabledStreams().size)
        events.forEach { e ->
            when (e.optString("type")) {
                "forecast" -> { state.ledger.forecasts++; if (e.optBoolean("alert")) state.ledger.alerts++ }
                "forecast_label" -> if (e.optBoolean("gap")) {
                    state.ledger.weekGaps++; if (e.optBoolean("alert")) state.ledger.weekGapsForecast++
                }
            }
            log(e)
        }
        // Probes waiting for "data in the next bin".
        state.probes.filter { it.check == "data_next_bin" && it.forecastBin != null && (state.forecast.lastClosedKey ?: -1) >= it.forecastBin }
            .forEach { p -> finishProbe(p, state.forecast.count(p.forecastBin!!) + state.forecast.carriedCount(p.forecastBin) > 0, now, null, null) }
        // Arbiter runs after each forecast.
        if (state.forecast.pending != null && state.forecast.pending !== before) state.lastArbiterRun = 0L
        save()
    }

    private fun currentForecast(now: Long) = state.forecast.pending?.takeIf { it.binKey == binKey(now) }

    // ---------------------------------------------------------------- policy

    private fun apply(p: SamplingPolicy, force: Boolean = false) {
        if (!force && p == appliedPolicy) return
        appliedPolicy = p
        effects.applyPolicy(p)
    }

    // ---------------------------------------------------------------- health and context

    private fun expectedMs(stream: String, p: SamplingPolicy): Long? = when (stream) {
        "location" -> p.locationIntervalMs + p.locationMaxDelayMs
        "accelerometer" -> maxOf(p.accelSummaryMs, p.motionLatencyUs / 1000L)
        "gyroscope" -> maxOf(p.gyroStrideMs, p.motionLatencyUs / 1000L)
        "activity" -> if (lastStill) null else p.activityIntervalMs
        "app_visibility" -> p.appPollMs
        "battery", "network", "device_health", "app_runtime" -> p.stateHeartbeatMs
        "screen" -> p.stateHeartbeatMs
        else -> null   // steps (event-driven), light (screen-dependent)
    }

    private fun issues(now: Long, items: MutableSet<String>): Pair<List<Issue>, List<String>> {
        val p = appliedPolicy ?: SamplingPolicy.Full
        val out = ArrayList<Issue>()
        val floors = ArrayList<String>()
        val running = now - startedAt
        for (stream in env.enabledStreams()) {
            if (stream in p.paused) continue
            val expected = expectedMs(stream, p) ?: continue
            val last = env.lastSavedAt(stream) ?: if (stream == "app_visibility") continue else startedAt
            val age = now - last
            if (running > 2 * expected + MIN && age > 2 * expected + MIN) {
                out.add(Issue("stale_stream", stream, state.meanGapHours)); items.add("stale_stream")
                val key = "ACT-REREGISTER-SENSOR|$stream"
                val tries = state.arbiter.tries[key].orEmpty().count { now - it < 60 * MIN }
                if (tries >= (pack.action("ACT-REREGISTER-SENSOR")?.maxTries ?: 2)) items.add("stale_retries_exhausted")
            }
            val floor = contract.floor(stream)?.minRateMin
            if (floor != null && running > floor * MIN + 2 * MIN && age > floor * MIN + 2 * MIN && !carry.carrying(stream)) floors.add(stream)
        }
        val perms = env.permissions()
        val needed = buildList {
            val enabled = env.enabledStreams()
            if ("location" in enabled) { add("location"); add("location_background") }
            if (enabled.any { it == "activity" || it == "steps" }) add("activity")
            if ("app_visibility" in enabled) add("usage_access")
            add("notifications")
        }
        val permJson = JSONObject(perms as Map<*, *>)
        if (state.lastPermissions.length() > 0 && permJson.toString() != state.lastPermissions.toString()) state.permissionChangedAt = now
        state.lastPermissions = permJson
        if (now - state.permissionChangedAt < 60 * MIN) items.add("permission_changed")
        for (perm in needed) if (perms[perm] == false) { out.add(Issue("permission_revoked", perm, 6.0)); items.add("permission_revoked") }
        if (!env.batteryOptimizationExempt() || env.standbyBucket() >= 40) { out.add(Issue("restricted", null, 6.0)); items.add("restricted") }
        if (out.any { it.item == "stale_stream" || it.item == "permission_revoked" }) items.add("health_check_failed")
        return out to floors
    }

    private fun contextItems(now: Long, battery: BatterySnapshot, net: NetSnapshot): MutableSet<String> {
        val items = HashSet<String>()
        val screenOn = env.screenOn()
        val pct = battery.pct
        if (pct != null && pct <= 20) items.add("battery_low")
        if (pct != null && pct <= 40) items.add("battery_le_40")
        items.add(if (battery.charging) "charging" else "not_charging")
        if (stillSinceForIdle30 != null && now - stillSinceForIdle30!! >= 30 * MIN) items.add("idle_30")
        if (screenOn || now - unlockedAt < 5 * MIN || env.unlocked()) items.add("phone_in_use")
        if (now - screenOnAt < 2 * MIN) items.add("wake")
        if (battery.saver) items.add("battery_saver_on")
        if (env.standbyBucket() >= 40) items.add("bucket_restricted")
        if (!net.online) items.add("offline")
        if (net.cellular && !net.wifi) items.add("on_cellular")
        if (state.controller.thermal.paused.isNotEmpty()) items.add("hot")
        if (learner.window.contains(now, zone())) items.add("night")
        if (lastStill) items.add("still")
        if (!screenOn) items.add("screen_off")
        if (state.controller.lowReasons.isNotEmpty()) items.add("low_battery_flag")
        items.add("upload_not_urgent")
        if (dataBudgetReached()) items.add("data_budget_reached")
        if (currentForecast(now)?.actionable == true) items.add("forecast_alert")
        return items
    }

    /** C-BUDGET-ATT: returns why a user-facing request may not be shown now, or null. */
    private fun userFacingBlock(now: Long, items: Set<String>): String? {
        val l = state.ledger
        val t = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone())
        val m = t.hour * 60 + t.minute
        return when {
            l.notifications >= contract.notificationsPerDay -> "notifications_per_day reached (${contract.notificationsPerDay})"
            now - l.lastRequestUtc < (contract.requestGapH * 3_600_000).toLong() -> "request_gap_h (${contract.requestGapH} h)"
            m < contract.requestFromMin || m >= contract.requestUntilMin -> "outside request_hours"
            "night" in items -> "inside the night window"
            "battery_low" in items -> "battery low (A9)"
            "phone_in_use" !in items -> "phone not in use (A8)"
            else -> null
        }
    }

    // ---------------------------------------------------------------- arbiter

    private fun arbitrate(now: Long, battery: BatterySnapshot, net: NetSnapshot) {
        state.lastArbiterRun = now
        val items = contextItems(now, battery, net)
        val (iss, floors) = issues(now, items)
        val fc = currentForecast(now)
        val input = ArbiterInput(now, items, env.sdk(), iss, fc?.forecast?.probability, floors,
            userFacingBlock(now, items), budgetExceeded(battery), Settings.scoredActions(setting, pack))
        val d = arbiter.decide(input, contract)
        log(JSONObject().put("type", "decision")
            .put("candidates", JSONArray(d.candidates.map { it.toJson() }))
            .put("chosen", d.chosen?.action ?: "wait").put("target", d.chosen?.target ?: JSONObject.NULL)
            .put("cls", d.cls).put("d_hours", d.dHours).put("floor_override", d.floorOverride).put("reason", d.reason)
            .put("items", JSONArray(items.sorted())).put("issues", JSONArray(iss.map { "${it.item}:${it.target ?: "-"}" }))
            .put("floors_at_risk", JSONArray(floors))
            .put("predictive_rules", JSONArray(pack.predictiveMatches(items, env.sdk()).map { it.id }))
            .put("forecast", fc?.let { JSONObject().put("probability", it.forecast.probability).put("alert", it.forecast.alert).put("held_out", it.holdout) } ?: JSONObject.NULL))
        d.candidates.filter { it.blocked != null }.forEach { c ->
            state.ledger.weekShield[c.blocked!!] = (state.ledger.weekShield[c.blocked] ?: 0) + 1
            log(JSONObject().put("type", "shield_block").put("action", c.action).put("reason", c.blocked)
                .put("detail", c.detail ?: "").put("target", c.target ?: JSONObject.NULL).put("rule_ids", JSONArray(c.ruleIds)))
        }
        d.heldBack?.let {
            state.ledger.weekHoldbacks++
            log(JSONObject().put("type", "holdback").put("action", it.action).put("margin", pack.params.holdbackMargin).put("cls", d.cls)
                .put("rule_ids", JSONArray(it.ruleIds)))
        }
        lastDecision = d.chosen?.let { "${it.action}${it.target?.let { t -> " ($t)" } ?: ""}" } ?: if (d.heldBack != null) "wait (holdback)" else "wait"
        lastReason = d.reason
        d.chosen?.let { execute(it, d, now, battery, net) }
        save()
    }

    private fun execute(c: Candidate, d: Decision, now: Long, battery: BatterySnapshot, net: NetSnapshot) {
        val spec = pack.action(c.action) ?: return
        val ok = when (c.action) {
            "ACT-REREGISTER-SENSOR" -> { effects.reregister(listOfNotNull(c.target)); true }
            "ACT-RESTART-SERVICE" -> { effects.restartCollection(); true }
            "ACT-PERM-PROMPT" -> effects.notify("perm_${c.target}")
            "ACT-EXEMPTION" -> effects.notify("exemption")
            "ACT-REMIND" -> effects.notify("remind")
            else -> false
        }
        arbiter.recordTry(c.action, c.target, now)
        val actionId = UUID.randomUUID().toString()
        val fc = currentForecast(now)
        log(JSONObject().put("type", "action").put("action_id", actionId).put("action", c.action)
            .put("target", c.target ?: JSONObject.NULL).put("trigger", d.reason)
            .put("consent_key", spec.consentClass ?: "safety").put("user_facing", spec.userFacing)
            .put("forecast_bin", fc?.let { CarryForward.iso(CarryForward.binStart(it.binKey, zone()), zone()) } ?: JSONObject.NULL)
            .put("rule_ids", JSONArray(c.ruleIds)).put("cls", d.cls).put("sampled_p", c.sampledP).put("utility", c.utility)
            .put("executed", ok))
        if (!ok) return
        fc?.acted = true
        actionsToday++
        state.ledger.weekActions.getOrPut(c.action) { intArrayOf(0, 0) }[0]++
        if (spec.userFacing) {
            state.ledger.notifications++; state.ledger.weekNotifications++; state.ledger.lastRequestUtc = now
        }
        val window = when (spec.probe) {
            "stream_resumed" -> maxOf(spec.probeWindowMin.toLong() * MIN, 2 * (expectedMs(c.target ?: "", appliedPolicy ?: SamplingPolicy.Full) ?: 10 * MIN))
            else -> spec.probeWindowMin * MIN
        }
        state.probes.add(Probe(actionId, c.action, c.target, d.cls, spec.probe, now, now + window, battery.chargeCounterUah,
            env.uidBytes(), net.cellular && !net.wifi, spec.userFacing,
            forecastBin = if (spec.probe == "data_next_bin") binKey(now) else null))
    }

    /** Controller-applied actions (modes, low battery, thermal) are logged like arbiter actions. */
    private fun logControllerAction(action: String, now: Long, ruleIds: List<String>) {
        val spec = pack.action(action) ?: return
        val battery = env.battery(); val net = env.network()
        val items = contextItems(now, battery, net)
        val cls = contextClass(items)
        val actionId = UUID.randomUUID().toString()
        log(JSONObject().put("type", "action").put("action_id", actionId).put("action", action).put("target", JSONObject.NULL)
            .put("trigger", "controller").put("consent_key", spec.consentClass ?: "safety").put("user_facing", false)
            .put("forecast_bin", JSONObject.NULL).put("rule_ids", JSONArray(ruleIds)).put("cls", cls)
            .put("sampled_p", JSONObject.NULL).put("utility", JSONObject.NULL).put("executed", true))
        currentForecast(now)?.acted = true
        state.ledger.weekActions.getOrPut(action) { intArrayOf(0, 0) }[0]++
        state.probes.add(Probe(actionId, action, null, cls, spec.probe, now, now + spec.probeWindowMin * MIN,
            battery.chargeCounterUah, env.uidBytes(), net.cellular && !net.wifi, false, forecastBin = null))
    }

    private fun logThermalAction(e: JSONObject, now: Long) {
        if (e.optString("event") == "pause") logControllerAction("ACT-THERMAL-PAUSE", now, listOf("C-SAFE-HEAT", "A7", "A15"))
    }

    // ---------------------------------------------------------------- probes

    private fun verifyProbes(now: Long, battery: BatterySnapshot, net: NetSnapshot) {
        for (p in state.probes.toList()) {
            val success: Boolean? = when (p.check) {
                "stream_resumed" -> if ((env.lastSavedAt(p.target ?: "") ?: 0L) > p.startedAt) true else null
                "permission_granted" -> if (env.permissions()[p.target] == true) true else null
                "exemption_granted" -> if (env.batteryOptimizationExempt()) true else null
                "cooled" -> if (state.controller.thermal.paused.isEmpty()) true else null
                "not_dead_before_charge" -> if (battery.charging) true else null
                "floors_met" -> null      // decided at the deadline
                "data_next_bin" -> null   // decided at the bin boundary
                "upload_done" -> if (!net.cellular || battery.charging) true else null
                else -> null
            }
            when {
                success == true -> finishProbe(p, true, now, battery, net)
                now >= p.deadline -> finishProbe(p, when (p.check) {
                    "floors_met" -> lastViolationAt < p.startedAt
                    "not_dead_before_charge" -> (battery.pct ?: 100.0) > 2.0
                    "upload_done" -> true
                    else -> false
                }, now, battery, net)
            }
        }
    }

    private fun finishProbe(p: Probe, success: Boolean, now: Long, battery: BatterySnapshot?, net: NetSnapshot?) {
        state.probes.remove(p)
        val minutes = ((now - p.startedAt) / MIN).toInt()
        log(JSONObject().put("type", "action_outcome").put("action_id", p.actionId).put("action", p.action)
            .put("resumed", success).put("minutes_to_resume", if (success) minutes else JSONObject.NULL))
        if (success && now - p.startedAt <= 60 * MIN) state.ledger.weekActions.getOrPut(p.action) { intArrayOf(0, 0) }[1]++
        log(arbiter.recordOutcome(p.action, p.cls, success).put("type", "posterior_update"))
        // Cost: battery over the probe window minus the no-action baseline, data on cellular, heat, attention.
        val b = battery ?: env.battery()
        val hours = (now - p.startedAt) / 3_600_000.0
        val bat = if (p.chargeStartUah != null && b.chargeCounterUah != null && !b.charging)
            maxOf(0.0, (p.chargeStartUah - b.chargeCounterUah) / 1000.0 - maxOf(0.0, state.baselineMahPerHour) * hours) else 0.0
        val bytes = env.uidBytes()
        val data = if (p.cellular && p.bytesStart != null && bytes != null) maxOf(0L, bytes - p.bytesStart) / 1_048_576.0 else 0.0
        arbiter.recordCost(p.action, CostVector(bat, data, p.heatMin, if (p.userFacing) 1.0 else 0.0))
            .forEach { log(it.put("type", "cost_update")) }
    }

    // ---------------------------------------------------------------- budgets and reports

    private fun dataBudgetReached() = state.ledger.uploadMb >= contract.uploadMbPerDay

    private fun capacityMah(b: BatterySnapshot): Double {
        val pct = b.pct; val cc = b.chargeCounterUah
        return if (pct != null && pct > 5 && cc != null && cc > 0) cc / 1000.0 / (pct / 100.0) else pack.params.power.defaultCapacityMah
    }

    private fun budgetExceeded(b: BatterySnapshot) = state.ledger.studyMah / capacityMah(b) * 100 > contract.batteryPctPerDay

    /** A14 self-cost meter (PowerBooter-style): CPU time, location fixes, sensors and radio, in mAh. */
    private fun accountStudyCost(dtMs: Long, net: NetSnapshot) {
        val pm = pack.params.power
        val cpu = env.cpuTimeMs()
        if (cpuLast >= 0 && cpu >= cpuLast) state.ledger.studyMah += (cpu - cpuLast) * pm.cpuMaPerCore / 3_600_000.0
        cpuLast = cpu
        val p = appliedPolicy ?: SamplingPolicy.Full
        val h = dtMs / 3_600_000.0
        if ("location" !in p.paused && p.locationIntervalMs > 0) {
            val fixesPerHour = 3_600_000.0 / p.locationIntervalMs
            val perFix = when (p.locationPriority) { 100 -> pm.locationFixMahHigh; 104 -> pm.locationFixMahLow; else -> pm.locationFixMahBalanced }
            state.ledger.studyMah += fixesPerHour * h * perFix
        }
        val sensorMa = if (p.motionLatencyUs >= 600_000_000) pm.sensorMaBatched else pm.sensorMaFull
        state.ledger.studyMah += sensorMa * 2 * h * (if (p.name == SamplingPolicy.MINIMAL) 0 else 1)
        val bytes = env.uidBytes()
        val last = bytesLast
        if (bytes != null && last != null && bytes >= last) {
            val mb = (bytes - last) / 1_048_576.0
            state.ledger.studyMah += mb * if (net.wifi) pm.radioMahPerMbWifi else pm.radioMahPerMbCell
            if (net.cellular && !net.wifi) state.ledger.uploadMb += mb
        }
        bytesLast = bytes
        // Baseline drain without actions (for marginal action costs).
        val b = env.battery()
        if (state.probes.isEmpty() && !b.charging && b.chargeCounterUah != null && dtMs > 0) baselineSample(b.chargeCounterUah, dtMs)
    }

    private var baseCc: Long? = null
    private var baseMs = 0L
    private fun baselineSample(cc: Long, dtMs: Long) {
        val start = baseCc
        if (start == null) { baseCc = cc; baseMs = 0; return }
        baseMs += dtMs
        if (baseMs >= 15 * MIN) {
            val rate = maxOf(0.0, (start - cc) / 1000.0) / (baseMs / 3_600_000.0)
            state.baselineMahPerHour = if (state.baselineMahPerHour < 0) rate else 0.9 * state.baselineMahPerHour + 0.1 * rate
            baseCc = cc; baseMs = 0
        }
    }

    /** Floors met: share of 10-min slots with a real sample while the sensor was meant to run. */
    private fun floorSlots(now: Long) {
        val slot = now / (10 * MIN)
        if (state.lastSlot < 0) { state.lastSlot = slot; return }
        if (slot == state.lastSlot) return
        val slotStart = state.lastSlot * 10 * MIN
        val paused = (appliedPolicy ?: SamplingPolicy.Full).paused
        for ((stream, floor) in contract.floors) {
            if (floor.minRateMin == null) continue
            val s = if (stream == "app_usage") "app_visibility" else stream
            if (s !in env.enabledStreams() || s in paused || slotStart < startedAt) continue
            if (s == "activity" && lastStill) continue
            val met = (env.lastSavedAt(s) ?: 0L) >= slotStart
            val d = state.ledger.floorSlots.getOrPut(stream) { intArrayOf(0, 0) }; d[1]++; if (met) d[0]++
            val w = state.ledger.weekFloorSlots.getOrPut(stream) { intArrayOf(0, 0) }; w[1]++; if (met) w[0]++
            if (!met) {
                lastViolationAt = now
                state.ledger.weekViolations++
                if (state.ledger.violations.length() < 50) state.ledger.violations.put(JSONObject().put("kind", "floor")
                    .put("stream", stream).put("slot_start", CarryForward.iso(slotStart, zone())))
            }
        }
        // Carried share per stream (for the weekly report).
        for (stream in Contract.CARRY_STREAMS) {
            val c = state.ledger.weekCarried.getOrPut(stream) { doubleArrayOf(0.0, 0.0) }
            c[1] += 10.0; if (carry.carrying(stream)) c[0] += 10.0
        }
        state.lastSlot = slot
    }

    private fun rollDay(now: Long, battery: BatterySnapshot) {
        val day = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone()).toLocalDate().toEpochDay()
        val l = state.ledger
        if (l.day == Long.MIN_VALUE) { l.day = day; if (l.weekStartDay == Long.MIN_VALUE) l.weekStartDay = day; return }
        if (day == l.day) return
        // contract_check for the day that ended.
        log(JSONObject().put("type", "contract_check").put("date", java.time.LocalDate.ofEpochDay(l.day).toString())
            .put("floors_met", JSONObject().apply { l.floorSlots.forEach { (k, v) -> put(k, if (v[1] > 0) v[0].toDouble() / v[1] else 1.0) } })
            .put("budgets_used", JSONObject().put("battery_pct", l.studyMah / capacityMah(battery) * 100)
                .put("notifications", l.notifications).put("upload_mb", l.uploadMb)
                .put("alert_share", if (l.forecasts > 0) l.alerts.toDouble() / l.forecasts else 0.0))
            .put("violations", l.violations))
        l.weekStudyMah += l.studyMah; l.weekDays++
        l.day = day; l.notifications = 0; l.uploadMb = 0.0; l.studyMah = 0.0; l.alerts = 0; l.forecasts = 0
        l.floorSlots.clear(); while (l.violations.length() > 0) l.violations.remove(0)
        actionsToday = 0
        state.controller.lowReasons.remove("battery_budget")
    }

    private fun dailyAndWeekly(now: Long) {
        val t = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone())
        if (t.hour >= 12) learner.daily(now, zone(), contract.nightStartMin, contract.nightEndMin, contract.nightLearned).forEach { log(it) }
        val day = t.toLocalDate().toEpochDay()
        val l = state.ledger
        if (l.weekStartDay != Long.MIN_VALUE && day - l.weekStartDay >= contract.reportEveryDays) {
            weeklyReport(now, day)
            l.weekStartDay = day
        }
    }

    private fun weeklyReport(now: Long, day: Long) {
        val l = state.ledger
        val days = maxOf(1, l.weekDays)
        val battery = env.battery()
        val totalMode = l.weekModeMin.values.sum().coerceAtLeast(1.0)
        log(JSONObject().put("type", "contract_report").put("study_id", contract.studyId)
            .put("period", JSONObject().put("from", java.time.LocalDate.ofEpochDay(l.weekStartDay).toString())
                .put("to", java.time.LocalDate.ofEpochDay(day - 1).toString()))
            .put("floors_met", JSONObject().apply { l.weekFloorSlots.forEach { (k, v) -> put(k, if (v[1] > 0) v[0].toDouble() / v[1] else 1.0) } })
            .put("battery_pct_per_day", l.weekStudyMah / days / capacityMah(battery) * 100)
            .put("notifications_per_day", l.weekNotifications.toDouble() / days)
            .put("actions", JSONObject().apply { l.weekActions.forEach { (k, v) -> put(k, JSONObject().put("taken", v[0]).put("resumed_1h", v[1])) } })
            .put("mode_share", JSONObject().apply { l.weekModeMin.forEach { (k, v) -> put(k, v / totalMode) } })
            .put("carry", JSONObject().apply { l.weekCarried.forEach { (k, v) -> put(k, JSONObject().put("carried_share", if (v[1] > 0) v[0] / v[1] else 0.0)) } }
                .put("wrong_skip_rate", if (state.carry.weekReal > 0) state.carry.weekChanged.toDouble() / state.carry.weekReal else 0.0))
            .put("gaps", JSONObject().put("count", l.weekGaps).put("hours", l.weekGaps * 6).put("forecast_before", l.weekGapsForecast))
            .put("heat", JSONObject().put("minutes_above_resume", l.weekHeatMin).put("pauses", l.weekPauses))
            .put("shield_blocks", JSONObject(l.weekShield as Map<*, *>)).put("holdbacks", l.weekHoldbacks)
            .put("learning", JSONObject().apply { state.arbiter.outcomes.forEach { (k, v) ->
                val (a, cls) = k.split("|").let { it[0] to it[1].toInt() }
                val (al, be) = arbiter.posterior(a, cls)
                put(k, JSONObject().put("trials", v[1]).put("success", al / (al + be)).put("demoted", arbiter.demoted(a, cls))) } })
            .put("violations", l.weekViolations))
        // PER-IDLE-TIMER: wrong-skip rate above 5% lengthens the Idle timer by 5 min, below 1% shortens it (5 to 20 min).
        val real = state.carry.weekReal
        if (real >= 20) {
            val rate = state.carry.weekChanged.toDouble() / real
            val old = state.controller.idleTimerMin
            val new = when { rate > 0.05 -> old + 5; rate < 0.01 -> old - 5; else -> old }.coerceIn(5L, 20L)
            if (new != old) {
                state.controller.idleTimerMin = new
                log(JSONObject().put("type", "learned_param").put("rule_id", "PER-IDLE-TIMER").put("old", old).put("new", new)
                    .put("wrong_skip_rate", rate))
            }
        }
        state.carry.weekReal = 0; state.carry.weekChanged = 0
        l.weekFloorSlots.clear(); l.weekNotifications = 0; l.weekStudyMah = 0.0; l.weekDays = 0; l.weekActions.clear()
        l.weekModeMin.clear(); l.weekCarried.clear(); l.weekGaps = 0; l.weekGapsForecast = 0; l.weekHeatMin = 0.0
        l.weekPauses = 0; l.weekShield.clear(); l.weekHoldbacks = 0; l.weekViolations = 0
    }

    /** An invalid contract from the server: the last valid one stays (Contract format, section 5). */
    fun rejectContract(field: String, why: String) =
        log(JSONObject().put("type", "contract_check").put("invalid_field", field).put("detail", why).put("kept_version", contract.version))

    /**
     * An event the watchdog wrote while the service was down. A silent restart is verified here:
     * the service running again within 10 min is success (probe heartbeat_and_samples).
     */
    fun external(e: JSONObject) {
        log(e)
        if (e.optString("type") == "action" && e.optString("action") == "ACT-RESTART-SERVICE") {
            val at = e.optLong("at_ms", env.now())
            val ok = env.now() - at <= 10 * MIN
            log(JSONObject().put("type", "action_outcome").put("action_id", e.optString("action_id")).put("action", "ACT-RESTART-SERVICE")
                .put("resumed", ok).put("minutes_to_resume", if (ok) ((env.now() - at) / MIN).toInt() else JSONObject.NULL))
            log(arbiter.recordOutcome("ACT-RESTART-SERVICE", e.optInt("cls", 0), ok).put("type", "posterior_update"))
            state.ledger.weekActions.getOrPut("ACT-RESTART-SERVICE") { intArrayOf(0, 0) }.let { it[0]++; if (ok) it[1]++ }
        }
    }

    /** Debug screen: report now (for the M5 dry run). */
    fun reportNow() { val now = env.now(); weeklyReport(now, LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone()).toLocalDate().toEpochDay() + 1) }

    fun mark(label: String) = log(JSONObject().put("type", "mark").put("label", label))

    fun timingLoop(): JSONObject? = forecaster.timingLoop(1000, env.enabledStreams().size)?.also { log(it) }

    private fun batteryEvent(now: Long, b: BatterySnapshot) {
        if (now - state.lastBatteryEvent < 15 * MIN) return
        state.lastBatteryEvent = now
        log(JSONObject().put("type", "battery").put("level", b.pct?.let { Math.round(it) } ?: JSONObject.NULL)
            .put("charging", b.charging).put("temp_c", b.tempC ?: JSONObject.NULL)
            .put("charge_counter_uah", b.chargeCounterUah ?: JSONObject.NULL)
            .put("mode", state.controller.mode.name.lowercase()).put("low_battery", state.controller.lowReasons.isNotEmpty()))
    }

    private fun save() = effects.save(state.toJson())

    private fun publish() {
        val now = env.now()
        val fc = currentForecast(now)
        val t = state.controller.thermal
        onUi?.invoke(AgentUi(
            setting = setting, mode = state.controller.mode.name.lowercase(),
            lowBattery = state.controller.lowReasons.isNotEmpty(),
            thermal = if (t.paused.isNotEmpty()) "paused (${t.paused.joinToString()})" else if (t.resumeQueue.isNotEmpty()) "resuming" else "normal",
            forecast = fc?.let { "Next 6 hours (from ${Bins.localStart(it.binKey).toLocalTime()})" + if (it.holdout) " · silent control" else "" }
                ?: if (state.forecast.firstKey == null) "No 6-hour forecast yet (needs one full 6-hour block with data)" else "No forecast for this block",
            risk = fc?.forecast?.probability, alert = fc?.actionable == true, reasons = fc?.forecast?.reasons ?: emptyList(),
            decision = lastDecision, reason = lastReason, actionsToday = actionsToday,
            notificationsToday = state.ledger.notifications, carrying = state.carry.active.keys.toList(),
            nightWindow = "${NightWindow.hhmm(learner.window.startMin)}–${NightWindow.hhmm(learner.window.endMin)}" +
                if (learner.window.learned) " (learned)" else "",
            versions = "contract v${contract.version} · rules v${pack.version} · model ${forecaster.version}"
        ))
    }

    companion object { const val MIN = 60_000L }
}
