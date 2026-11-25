package com.example.healthdatacollector.agent

import com.example.healthdatacollector.collection.SamplingPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Random

private fun asset(name: String) = File("src/main/assets/agentsense/$name").readText()
private val ZONE: ZoneId = ZoneOffset.ofHours(9)
private fun at(s: String) = LocalDateTime.parse(s).atZone(ZONE).toInstant().toEpochMilli()
private const val MIN = 60_000L

/** M5: contract loading and validation (Contract format, sections 3 and 5). */
class ContractTest {
    private val good = JSONObject(asset("contract.json"))
    private fun with(path: String, value: Any?): String {
        val j = JSONObject(good.toString())
        val parts = path.split(".")
        var o = j
        parts.dropLast(1).forEach { o = o.getJSONObject(it) }
        if (value == null) o.remove(parts.last()) else o.put(parts.last(), value)
        return j.toString()
    }
    private fun rejects(text: String, field: String) {
        try { Contract.parse(text); throw AssertionError("accepted invalid $field") }
        catch (e: InvalidContract) { assertTrue("${e.field} vs $field", e.field.startsWith(field)) }
    }

    @Test fun bundledContractIsValid() {
        val c = Contract.parse(asset("contract.json"))
        assertEquals(1, c.version); assertEquals(3, c.pauseThermalStatus); assertEquals(10, c.floor("location")!!.minRateMin)
        assertTrue(c.floor("app_visibility")!!.allowGating.not())
        assertEquals(9 * 60, c.requestFromMin); assertEquals(300, c.nightEndMin)
    }

    @Test fun invalidFieldsAreRejected() {
        rejects(with("safety.pause_temp_c", 50), "safety.pause_temp_c")
        rejects(with("safety.resume_temp_c", 42), "safety.resume_temp_c")
        rejects(with("safety.backoff_min", org.json.JSONArray(listOf(10, 5))), "safety.backoff_min")
        rejects(with("budgets.alert_share", 0.5), "budgets.alert_share")
        rejects(with("budgets.notifications_per_day", 11), "budgets.notifications_per_day")
        rejects(with("consent.notify_user", null), "consent.notify_user")
        rejects(with("night_window.end", "02:00"), "night_window")
        rejects(with("version", 0), "version")
        rejects(with("data_floors.location.min_rate_min", 90), "data_floors.location.min_rate_min")
        rejects(JSONObject(good.toString()).apply { getJSONObject("data_floors").getJSONObject("app_usage").put("allow_carry_forward", true) }.toString(),
            "data_floors.app_usage.allow_carry_forward")
    }
}

/** M3: controller modes, low-battery flag and thermal pause (Controller rules). */
class ControllerTest {
    private val contract = Contract.parse(asset("contract.json"))
    private val flags = Settings.flags(Settings.FULL_AGENT)
    private fun sig(t: Long, still: Boolean = true, screen: Boolean = false, pct: Double = 80.0, charging: Boolean = false,
                    temp: Double = 30.0, status: Int = 0, alert: Boolean = false, alarm: Long? = null) =
        Signals(t, ZONE, still, screen, false, charging, pct, temp, status, alert, alarm, true)

    @Test fun idleAfterTenMinutesStillAndScreenOff_fullOnTrigger() {
        val st = ControllerState(); val c = Controller(st); val night = NightWindow()
        val t0 = at("2026-12-01T14:00:00")
        c.tick(sig(t0), flags, contract, false, night)
        c.tick(sig(t0 + 9 * MIN), flags, contract, false, night)
        assertEquals(Mode.FULL, st.mode)
        val r = c.tick(sig(t0 + 10 * MIN), flags, contract, false, night)
        assertEquals(Mode.IDLE, st.mode)
        assertEquals(10 * MIN, r.policy.locationIntervalMs)
        assertEquals(10 * MIN, r.policy.accelSummaryMs)
        val e = c.trigger("screen_on", t0 + 11 * MIN)!!
        assertEquals("full", e.getString("to")); assertEquals("screen_on", e.getString("trigger"))
        assertEquals(Mode.FULL, st.mode)
        // Timers restart from zero after leaving Idle.
        c.tick(sig(t0 + 12 * MIN), flags, contract, false, night)
        assertEquals(Mode.FULL, st.mode)
    }

    @Test fun sleepAtNightAfterTwentyMinutes_alarmWakes() {
        val st = ControllerState(); val c = Controller(st); val night = NightWindow(0, 300)
        val t0 = at("2026-12-01T01:00:00")
        c.tick(sig(t0), flags, contract, false, night)
        c.tick(sig(t0 + 10 * MIN), flags, contract, false, night)
        assertEquals(Mode.IDLE, st.mode)
        c.tick(sig(t0 + 20 * MIN), flags, contract, false, night)
        assertEquals(Mode.SLEEP, st.mode)
        val r = c.tick(sig(t0 + 60 * MIN, alarm = 4), flags, contract, false, night)
        assertEquals(Mode.FULL, st.mode)
        assertEquals("alarm", r.events.first { it.getString("type") == "mode_change" }.getString("trigger"))
    }

    @Test fun modesOffInPlainAppSetting() {
        val st = ControllerState(); val c = Controller(st)
        val t0 = at("2026-12-01T14:00:00")
        repeat(30) { c.tick(sig(t0 + it * MIN), Settings.flags(Settings.PLAIN), contract, false, NightWindow()) }
        assertEquals(Mode.FULL, st.mode)
    }

    @Test fun lowBatteryFlagOnAtTwentyOffAboveThirtyOrCharging() {
        val st = ControllerState(); val c = Controller(st); val n = NightWindow()
        val t = at("2026-12-01T14:00:00")
        c.tick(sig(t, still = false, pct = 21.0), flags, contract, false, n); assertTrue(st.lowReasons.isEmpty())
        val r = c.tick(sig(t + MIN, still = false, pct = 20.0), flags, contract, false, n)
        assertTrue(st.lowReasons.contains("battery")); assertEquals(SamplingPolicy.LOW, r.policy.name)
        c.tick(sig(t + 2 * MIN, still = false, pct = 25.0), flags, contract, false, n); assertTrue(st.lowReasons.isNotEmpty())
        c.tick(sig(t + 3 * MIN, still = false, pct = 31.0), flags, contract, false, n); assertTrue(st.lowReasons.isEmpty())
        c.tick(sig(t + 4 * MIN, still = false, pct = 35.0, alert = true), flags, contract, false, n)
        assertTrue(st.lowReasons.contains("forecast_alert"))
        c.tick(sig(t + 5 * MIN, still = false, pct = 35.0, alert = true, charging = true), flags, contract, false, n)
        assertTrue(st.lowReasons.isEmpty())
    }

    @Test fun thermalPauseResumesOneSensorAtATimeWithBackoff() {
        val st = ControllerState(); val c = Controller(st); val n = NightWindow()
        val t = at("2026-12-01T14:00:00")
        val r = c.tick(sig(t, still = false, temp = 42.5), flags, contract, false, n)
        assertEquals(setOf("location", "gyroscope", "accelerometer"), r.policy.paused)
        // Still warm after 5 min: stays paused.
        assertEquals(3, c.tick(sig(t + 5 * MIN, still = false, temp = 39.0), flags, contract, false, n).policy.paused.size)
        // Cool and waited: resume accelerometer first, then gyroscope, then location, one per minute.
        val r1 = c.tick(sig(t + 6 * MIN, still = false, temp = 37.0), flags, contract, false, n)
        assertEquals(setOf("location", "gyroscope"), r1.policy.paused)
        val r2 = c.tick(sig(t + 7 * MIN, still = false, temp = 37.0), flags, contract, false, n)
        assertEquals(setOf("location"), r2.policy.paused)
        val r3 = c.tick(sig(t + 8 * MIN, still = false, temp = 37.0), flags, contract, false, n)
        assertTrue(r3.policy.paused.isEmpty())
        // Re-heat within 30 min: the next wait is 10 min.
        c.tick(sig(t + 15 * MIN, still = false, temp = 43.0), flags, contract, false, n)
        assertEquals(10, st.thermal.waitMin)
    }

    @Test fun contractForbiddingGatingKeepsFullRate() {
        val text = JSONObject(asset("contract.json")).apply {
            getJSONObject("data_floors").getJSONObject("location").put("allow_gating", false)
        }.toString()
        val st = ControllerState().apply { mode = Mode.IDLE }
        val p = Controller(st).policy(Contract.parse(text), flags)
        assertEquals(5 * MIN, p.locationIntervalMs)
        assertEquals(10 * MIN, p.accelSummaryMs)
    }
}

/** M4: carry-forward markers, expiry and the counting rule (Carry-forward spec). */
class CarryForwardTest {
    private fun loc(lat: Double, lon: Double) = JSONObject().put("latitude", lat).put("longitude", lon).put("accuracyMeters", 100.0)

    @Test fun workedExample_sleepBinCountsLikeFull() {
        val st = CarryState().apply { zone = ZONE }; val cf = CarryForward(st)
        val t0 = at("2026-12-01T00:00:00")
        cf.noteReal("location", loc(37.5572, 127.0451), t0)
        cf.start(listOf("location"), "sleep", t0, ZONE)
        // A real sample every 10 min, unchanged: 36 in the bin (the first at 00:10, the last at 06:00).
        for (i in 1..36) cf.onReal("location", loc(37.5572, 127.0451), t0 + i * 10 * MIN, ZONE)
        cf.tick(t0 + 360 * MIN, ZONE)
        val bin = CarryForward.binOf(t0, ZONE)
        val (slots, streams) = st.drainBin(bin)
        // 360 carried minutes / 5-min Full interval = 72 slots, minus the 35 real samples inside the bin.
        assertEquals(72L - 35L, slots)
        assertEquals(setOf("location"), streams)
    }

    @Test fun expiresTenMinutesAfterTheLastRealSample() {
        val st = CarryState().apply { zone = ZONE }; val cf = CarryForward(st)
        val t0 = at("2026-12-01T02:00:00")
        cf.noteReal("location", loc(37.0, 127.0), t0)
        cf.start(listOf("location"), "sleep", t0, ZONE)
        assertTrue(cf.tick(t0 + 9 * MIN, ZONE).isEmpty())
        val ev = cf.tick(t0 + 11 * MIN, ZONE)
        assertEquals("expired", ev.single().getString("ended_by"))
        assertFalse(cf.carrying("location"))
        val (slots, _) = st.drainBin(CarryForward.binOf(t0, ZONE))
        assertEquals(2L, slots)   // only the 10 valid minutes are carried
    }

    @Test fun movedMoreThan150mEndsCarrying() {
        val st = CarryState().apply { zone = ZONE }; val cf = CarryForward(st)
        val t0 = at("2026-12-01T02:00:00")
        cf.noteReal("location", loc(37.0, 127.0), t0)
        cf.start(listOf("location"), "idle", t0, ZONE)
        assertFalse(cf.onReal("location", loc(37.0005, 127.0), t0 + 10 * MIN, ZONE).second)   // ~55 m
        val (events, changed) = cf.onReal("location", loc(37.003, 127.0), t0 + 20 * MIN, ZONE)  // ~330 m
        assertTrue(changed)
        val end = events.single()
        assertEquals("value_changed", end.getString("ended_by")); assertEquals(2, end.getInt("real_samples"))
        assertEquals(1, end.getInt("changed_samples"))
    }

    @Test fun restartClosesOpenCarry() {
        val st = CarryState().apply { zone = ZONE }; val cf = CarryForward(st)
        val t0 = at("2026-12-01T02:00:00")
        cf.noteReal("accelerometer", JSONObject().put("magnitudeStd", 0.01), t0)
        cf.start(listOf("accelerometer"), "sleep", t0, ZONE)
        val restored = CarryState.fromJson(JSONObject(st.toJson().toString())).apply { zone = ZONE }
        val ev = CarryForward(restored).closeAfterRestart(ZONE).single()
        assertEquals("app_restart", ev.getString("ended_by"))
    }
}

/** M6a/M6b: shield, utility, floor override, holdback, demotion (Rule framework, sections 3, 6, 7). */
class ArbiterTest {
    private val pack = RulePack.parse(asset("rules.json"))
    private val contract = Contract.parse(asset("contract.json"))
    private val t = at("2026-12-01T14:00:00")
    private fun input(items: Set<String>, issues: List<Issue>, floors: List<String> = emptyList(), block: String? = null,
                      allowed: Set<String> = Settings.scoredActions(Settings.FULL_AGENT, pack), now: Long = t) =
        ArbiterInput(now, items, 34, issues, 0.01, floors, block, false, allowed)

    @Test fun staleStreamProposesReregisterWithRuleIds() {
        val d = Arbiter(pack, ArbiterState(), Random(1)).decide(
            input(setOf("stale_stream", "not_charging"), listOf(Issue("stale_stream", "location", 1.0))), contract)
        val c = d.chosen ?: d.heldBack!!
        assertEquals("ACT-REREGISTER-SENSOR", c.action); assertEquals("location", c.target)
        assertTrue(c.ruleIds.contains("HEALTH-STALE"))
    }

    @Test fun shieldRemovesActionsWithoutConsentOrBudget() {
        val noRestart = Contract.parse(JSONObject(contract.raw).apply { getJSONObject("consent").put("silent_restart", false) }.toString())
        val d = Arbiter(pack, ArbiterState(), Random(1)).decide(
            input(setOf("stale_stream"), listOf(Issue("stale_stream", "location", 1.0))), noRestart)
        assertNull(d.chosen)
        assertEquals("consent", d.candidates.single().blocked)
        val d2 = Arbiter(pack, ArbiterState(), Random(1)).decide(
            input(setOf("permission_revoked"), listOf(Issue("permission_revoked", "location", 6.0)), block = "outside request_hours"), contract)
        assertEquals("budget", d2.candidates.single { it.action == "ACT-PERM-PROMPT" }.blocked)
        // Other settings run no scored actions at all.
        val d3 = Arbiter(pack, ArbiterState(), Random(1)).decide(
            input(setOf("stale_stream"), listOf(Issue("stale_stream", "location", 1.0)), allowed = emptySet()), contract)
        assertNull(d3.chosen)
    }

    @Test fun cooldownThenRetryCap() {
        val st = ArbiterState(); val a = Arbiter(pack, st, Random(1))
        val i = input(setOf("stale_stream"), listOf(Issue("stale_stream", "gyroscope", 1.0)))
        a.recordTry("ACT-REREGISTER-SENSOR", "gyroscope", t)
        assertEquals("budget", a.decide(i, contract).candidates.single().blocked)                   // 10-min cooldown
        a.recordTry("ACT-REREGISTER-SENSOR", "gyroscope", t + 11 * MIN)
        val later = input(setOf("stale_stream"), listOf(Issue("stale_stream", "gyroscope", 1.0)), now = t + 25 * MIN)
        assertTrue(a.decide(later, contract).candidates.single().detail!!.contains("tries"))        // 2 tries in 1 h
    }

    @Test fun demotedAfterFiveFailuresButFloorOverrideStillFixes() {
        val st = ArbiterState(); val a = Arbiter(pack, st, Random(1))
        val cls = contextClass(setOf("stale_stream"))
        repeat(6) { a.recordOutcome("ACT-REREGISTER-SENSOR", cls, false) }
        assertTrue(a.demoted("ACT-REREGISTER-SENSOR", cls))
        val i = input(setOf("stale_stream"), listOf(Issue("stale_stream", "location", 1.0)), now = t + 300 * MIN)
        assertEquals("demoted", a.decide(i, contract).candidates.single().blocked)
        val f = a.decide(input(setOf("stale_stream"), listOf(Issue("stale_stream", "location", 1.0)), floors = listOf("location"), now = t + 300 * MIN), contract)
        assertTrue(f.floorOverride); assertEquals("ACT-REREGISTER-SENSOR", f.chosen!!.action)
    }

    @Test fun holdbackAboutTenPercentOfCloseCalls() {
        // A single candidate with a tiny utility is a "close call" against waiting (U = 0).
        var held = 0; var acted = 0
        for (seed in 0 until 2000) {
            val d = Arbiter(pack, ArbiterState(), Random(seed.toLong())).decide(
                input(setOf("stale_stream"), listOf(Issue("stale_stream", "location", 0.02))), contract)
            if (d.heldBack != null) held++ else if (d.chosen != null) acted++
        }
        val share = held.toDouble() / (held + acted)
        assertTrue("holdback share $share", share in 0.05..0.15)
    }

    @Test fun posteriorFusesPriorWithOutcomes() {
        val st = ArbiterState(); val a = Arbiter(pack, st, Random(1))
        val (a0, b0) = a.posterior("ACT-REREGISTER-SENSOR", 0)
        assertEquals(1.2, a0, 1e-9); assertEquals(0.8, b0, 1e-9)          // prior 0.6, weight 2
        a.recordOutcome("ACT-REREGISTER-SENSOR", 0, true)
        val (a1, b1) = a.posterior("ACT-REREGISTER-SENSOR", 0)
        assertEquals(2.2, a1, 1e-9); assertEquals(0.8, b1, 1e-9)
        val upd = a.recordCost("ACT-REREGISTER-SENSOR", CostVector(batMah = 2.5))
        assertEquals(0.5 * 0.9 + 2.5 * 0.1, upd.first().getDouble("estimate"), 1e-9)
    }
}

/** PER-NIGHT: the night window learned from screen-off history (Controller rules, section 6). */
class NightWindowTest {
    @Test fun learnsMedianWindowAfterSevenNights() {
        val l = PersonalLearner.fromJson(null, 0, 300)
        var day = java.time.LocalDate.of(2026, 12, 1)
        repeat(8) {
            val off = LocalDateTime.of(day, java.time.LocalTime.of(23, 30)).atZone(ZONE).toInstant().toEpochMilli()
            val on = LocalDateTime.of(day.plusDays(1), java.time.LocalTime.of(6, 30)).atZone(ZONE).toInstant().toEpochMilli()
            l.screen(true, off - 60 * MIN); l.screen(false, off); l.screen(true, on)
            day = day.plusDays(1)
            l.daily(at("${day}T12:30:00"), ZONE, 0, 300, true)
        }
        assertTrue(l.window.learned)
        assertEquals(23 * 60 + 30, l.window.startMin)
        assertEquals(6 * 60 + 30, l.window.endMin)
        assertTrue(l.window.contains(at("${day}T02:00:00"), ZONE))
        assertFalse(l.window.contains(at("${day}T12:00:00"), ZONE))
    }
}

/** End to end on a fake phone: modes, carry markers, bins and the common log fields (M2 to M4). */
class AgentCoreTest {
    private class FakePhone : AgentEnv, AgentEffects {
        var t = at("2026-12-01T22:00:00")
        var screen = false
        var pct = 80.0
        val saved = HashMap<String, Long>()
        val events = ArrayList<JSONObject>()
        var policy: SamplingPolicy = SamplingPolicy.Full
        override fun now() = t
        override fun zone() = ZONE
        override fun sdk() = 34
        override fun deviceModel() = "TEST"
        override fun appVersion() = "1.5"
        override fun enabledStreams() = setOf("location", "accelerometer", "gyroscope", "activity", "battery", "screen")
        override fun permissions() = mapOf("location" to true, "location_background" to true, "activity" to true, "notifications" to true, "usage_access" to true)
        override fun screenOn() = screen
        override fun unlocked() = screen
        override fun inCall() = false
        override fun battery() = BatterySnapshot(pct, false, 30.0, (pct * 40_000).toLong(), false)
        override fun thermalStatus() = 0
        override fun standbyBucket() = 10
        override fun batteryOptimizationExempt() = true
        override fun network() = NetSnapshot(true, true, false, "abc")
        override fun minutesToAlarm(): Long? = null
        override fun gatingCapable() = true
        override fun lastSavedAt(stream: String) = saved[stream]
        override fun cpuTimeMs() = 0L
        override fun uidBytes(): Long? = 0L
        override fun applyPolicy(policy: SamplingPolicy) { this.policy = policy }
        override fun reregister(streams: List<String>) {}
        override fun restartCollection() {}
        override fun notify(kind: String) = true
        override fun uploadsOnlyOnWifiOrCharging(on: Boolean) {}
        override fun movementWatch(on: Boolean) {}
        override fun log(event: JSONObject) { events.add(event) }
        override fun save(state: JSONObject) {}
    }

    @Test fun stillPhoneAtNightGoesToSleepCarriesAndLogsBins() {
        val phone = FakePhone()
        val core = AgentCore(RulePack.parse(asset("rules.json")), Contract.parse(asset("contract.json")), asset("gap_forecaster.json"),
            AgentState2(), phone, phone, Settings.FULL_AGENT, "mid", Random(3))
        core.start()
        val still = JSONObject().put("mostProbableActivity", "still").put("stationary", true)
        val loc = JSONObject().put("latitude", 37.0).put("longitude", 127.0)
        val acc = JSONObject().put("magnitudeStd", 0.01).put("magnitudeMean", 9.8)
        fun real(stream: String, v: JSONObject) { phone.saved[stream] = phone.t; core.observe(stream, v, phone.t) }
        // 10 hours, a tick every minute; real samples at the current policy's rates.
        var lastLoc = 0L; var lastAcc = 0L
        repeat(600) {
            if (phone.t - lastLoc >= phone.policy.locationIntervalMs) { real("location", loc); lastLoc = phone.t }
            if (phone.t - lastAcc >= phone.policy.accelSummaryMs) { real("accelerometer", acc); real("gyroscope", JSONObject().put("x", 0.0).put("y", 0.0).put("z", 0.0)); lastAcc = phone.t }
            if (it % 10 == 0) { real("activity", still); real("battery", JSONObject().put("charging", false)); real("screen", JSONObject().put("screenOn", false)) }
            core.tick()
            phone.t += MIN
        }
        val types = phone.events.map { it.getString("type") }
        System.getenv("AGENT_DUMP")?.let { File(it).writeText(phone.events.joinToString("\n")) }
        assertTrue(types.contains("mode_change"))
        assertTrue(phone.events.any { it.optString("type") == "mode_change" && it.optString("to") == "sleep" })
        assertTrue(types.contains("carry_start"))
        val summaries = phone.events.filter { it.getString("type") == "bin_summary" }
        assertTrue(summaries.isNotEmpty())
        assertTrue("carried slots counted", summaries.any { it.getInt("count_carried") > 0 })
        assertTrue(types.contains("decision"))
        assertTrue(types.count { it == "battery" } >= 39)       // every 15 min for 10 h
        // Common fields on every event (Logging spec, section 2).
        phone.events.forEach { e ->
            listOf("ts", "device_model", "device_tier", "app_version", "model_version", "contract_version", "setting", "rule_pack_version")
                .forEach { f -> assertTrue("$f missing in ${e.getString("type")}", e.has(f)) }
        }
        // Every action names the rules that proposed it.
        phone.events.filter { it.getString("type") == "action" }.forEach { assertTrue(it.getJSONArray("rule_ids").length() > 0) }
        // Screen on is a trigger: back to Full at once.
        phone.screen = true
        core.observe("screen", JSONObject().put("screenOn", true).put("keyguardLocked", false), phone.t)
        assertEquals(SamplingPolicy.FULL, phone.policy.name)
    }
}
