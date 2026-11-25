package com.example.healthdatacollector.agent

import org.json.JSONArray
import org.json.JSONObject

/** One rule of the library (Rule framework, section 2). Every layer uses the same record. */
data class Rule(
    val id: String,
    val layer: String,                 // contract, expert, population, personal, fix_outcome
    val kind: String,                  // predictive or action
    val condition: List<String>,       // context items, all must hold
    val lift: Double?,
    val action: String?,
    val androidMin: Int?,
    val source: String,
    val verdict: String,
    val priorWeight: Double,
    val trigger: Boolean,
    val learnable: List<String>
) {
    fun matches(items: Set<String>, sdk: Int): Boolean =
        trigger && condition.all { it in items } && (androidMin == null || sdk >= sdkFor(androidMin))

    /** Rule scopes use Android versions (6, 9, ...); map them to API levels. */
    private fun sdkFor(android: Int) = when (android) { 6 -> 23; 7 -> 24; 8 -> 26; 9 -> 28; 10 -> 29; 11 -> 30; 12 -> 31; else -> 1 }
}

data class CostVector(val batMah: Double = 0.0, val dataMb: Double = 0.0, val heatMin: Double = 0.0, val att: Double = 0.0) {
    fun priced(c: Contract) = c.priceBatPerMah * batMah + c.priceDataPerMb * dataMb + c.priceHeatPerMin * heatMin +
        c.priceAttPerRequest * att
    fun toJson(): JSONObject = JSONObject().put("bat_mah", batMah).put("data_mb", dataMb).put("heat_min", heatMin).put("att", att)
    companion object {
        fun fromJson(j: JSONObject) = CostVector(j.optDouble("bat_mah", 0.0), j.optDouble("data_mb", 0.0),
            j.optDouble("heat_min", 0.0), j.optDouble("att", 0.0))
    }
}

/** One entry of the action catalog (Rule framework, section 5.2). */
data class ActionSpec(
    val id: String,
    val consentClass: String?,
    val userFacing: Boolean,
    /** Chosen by the arbiter's utility (true) or applied by the controller under the shield (false). */
    val scored: Boolean,
    val precondition: String,
    val cost: CostVector,
    val probe: String,
    val probeWindowMin: Int,
    val priorP: Double,
    val priorWeight: Double,
    val cooldownMin: Int,
    val maxTries: Int,
    val triesWindowMin: Int
)

data class PowerModel(
    val cpuMaPerCore: Double, val locationFixMahBalanced: Double, val locationFixMahLow: Double,
    val locationFixMahHigh: Double, val sensorMaFull: Double, val sensorMaBatched: Double,
    val radioMahPerMbWifi: Double, val radioMahPerMbCell: Double, val defaultCapacityMah: Double
)

data class RuleParams(
    val holdbackP: Double, val holdbackMargin: Double, val demoteBelow: Double, val demoteMinTrials: Int,
    val costEta: Double, val periodMin: Int, val defaultGapHours: Double, val requestTtlMin: Int, val power: PowerModel
)

data class RulePack(val version: Int, val rules: List<Rule>, val actions: Map<String, ActionSpec>, val params: RuleParams) {
    fun action(id: String) = actions[id]

    /** Rules of kind "action" that propose [actionId] and match the context. */
    fun proposers(actionId: String, items: Set<String>, sdk: Int) =
        rules.filter { it.kind == "action" && it.action == actionId && it.matches(items, sdk) }

    /** Predictive rules that hold now (for provenance in the decision log). */
    fun predictiveMatches(items: Set<String>, sdk: Int) = rules.filter { it.kind == "predictive" && it.matches(items, sdk) }

    companion object {
        fun parse(text: String): RulePack {
            val j = JSONObject(text)
            fun strings(a: JSONArray?) = a?.let { arr -> (0 until arr.length()).map { arr.getString(it) } } ?: emptyList()
            val rules = j.getJSONArray("rules").let { a ->
                (0 until a.length()).map { i ->
                    val r = a.getJSONObject(i)
                    val effect = r.optJSONObject("effect") ?: JSONObject()
                    val scope = r.optJSONObject("scope") ?: JSONObject()
                    Rule(
                        id = r.getString("id"), layer = r.getString("layer"), kind = r.getString("kind"),
                        condition = strings(r.optJSONArray("condition")),
                        lift = if (effect.has("lift")) effect.getDouble("lift") else null,
                        action = effect.optString("action", "").ifEmpty { null },
                        androidMin = if (scope.has("android_min")) scope.getInt("android_min") else null,
                        source = r.optString("source", ""), verdict = r.optString("verdict", "to_test"),
                        priorWeight = r.optDouble("prior_weight", 0.0),
                        trigger = r.optBoolean("trigger", true), learnable = strings(r.optJSONArray("learnable"))
                    )
                }
            }
            val actions = j.getJSONArray("actions").let { a ->
                (0 until a.length()).associate { i ->
                    val x = a.getJSONObject(i)
                    val cost = x.optJSONObject("cost") ?: JSONObject()
                    val probe = x.optJSONObject("probe") ?: JSONObject()
                    x.getString("id") to ActionSpec(
                        id = x.getString("id"),
                        consentClass = if (x.isNull("consent_class")) null else x.optString("consent_class", "").ifEmpty { null },
                        userFacing = x.optBoolean("user_facing", false), scored = x.optBoolean("scored", false),
                        precondition = x.optString("precondition", ""),
                        cost = CostVector(cost.optDouble("bat", 0.0), cost.optDouble("data", 0.0) / 1024.0,
                            cost.optDouble("heat", 0.0), cost.optDouble("att", 0.0)),
                        probe = probe.optString("check", "none"), probeWindowMin = probe.optInt("window_min", 15),
                        priorP = x.optDouble("prior_p", 0.5), priorWeight = x.optDouble("prior_weight", 1.0),
                        cooldownMin = x.optInt("cooldown_min", 0), maxTries = x.optInt("max_tries", Int.MAX_VALUE),
                        triesWindowMin = x.optInt("tries_window_min", 60)
                    )
                }
            }
            val p = j.optJSONObject("params") ?: JSONObject()
            val pm = p.optJSONObject("power_model") ?: JSONObject()
            val params = RuleParams(
                holdbackP = p.optDouble("holdback_p", 0.1), holdbackMargin = p.optDouble("holdback_margin", 0.05),
                demoteBelow = p.optDouble("demote_below", 0.2), demoteMinTrials = p.optInt("demote_min_trials", 5),
                costEta = p.optDouble("cost_eta", 0.1), periodMin = p.optInt("period_min", 15),
                defaultGapHours = p.optDouble("default_gap_hours", 1.0), requestTtlMin = p.optInt("request_ttl_min", 240),
                power = PowerModel(pm.optDouble("cpu_ma_per_core", 150.0), pm.optDouble("location_fix_mah_balanced", 0.3),
                    pm.optDouble("location_fix_mah_low", 0.1), pm.optDouble("location_fix_mah_high", 1.5),
                    pm.optDouble("sensor_ma_full", 0.6), pm.optDouble("sensor_ma_batched", 0.15),
                    pm.optDouble("radio_mah_per_mb_wifi", 0.5), pm.optDouble("radio_mah_per_mb_cell", 3.0),
                    pm.optDouble("default_capacity_mah", 4000.0))
            )
            return RulePack(j.optInt("version", 1), rules, actions, params)
        }
    }
}
