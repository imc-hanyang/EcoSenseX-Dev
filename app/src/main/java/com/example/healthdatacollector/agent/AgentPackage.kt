package com.example.healthdatacollector.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp

/**
 * The versioned AgentSense package (predictor.json, rules_pack.json, contract.json), bundled in
 * assets/agentsense. A new package version replaces those files without code changes.
 *
 * Parsing is plain org.json so the same code runs in JVM unit tests.
 */
data class PredictorModel(
    val version: String,
    val intercept: Double,
    val featureOrder: List<String>,
    val weights: Map<String, Double>,
    val highRiskThreshold: Double
)

/** p = sigmoid(intercept + w . x), with x taken in the published feature order. */
class GapPredictor(val model: PredictorModel) {
    fun logit(features: Map<String, Double>): Double {
        var z = model.intercept
        for (name in model.featureOrder) {
            val x = features[name] ?: throw IllegalArgumentException("Missing feature $name")
            z += model.weights.getValue(name) * x
        }
        return z
    }

    fun probability(features: Map<String, Double>): Double = 1.0 / (1.0 + exp(-logit(features)))

    fun highRisk(probability: Double): Boolean = probability >= model.highRiskThreshold
}

data class Rule(
    val id: String,
    val layer: String,
    val conditions: List<String>,
    val then: String,
    val effect: String,
    val rrWithin: Double?,
    val exceptions: List<String>
)

data class ActionMapEntry(
    val situations: List<String>,
    val tries: List<String>,
    val basis: String,
    val n0: Double,
    val conf: Double
) {
    /** Learning is per (action, situation); the situation key is the entry's sorted condition set. */
    val situationKey: String = situations.sorted().joinToString("+")
}

data class Contract(
    val version: String,
    val status: String,
    val floorsMaxIntervalMin: Map<String, Int>,
    val requestsMaxPerDay: Int,
    val requestsMinGapHours: Double,
    val requestsAllowedFromHour: Int,
    val requestsAllowedUntilHour: Int,
    val requestsOnlyWhenInUse: Boolean,
    val mobileDataMbPerDay: Double,
    val agentBatteryPctPerDay: Double,
    val heatDeferAboveC: Double,
    val agentMay: Set<String>,
    val participantMustApprove: Set<String>,
    val never: List<String>,
    val verificationWindowMin: Int,
    val serverOutreachAfterSilenceHours: Int,
    val valuePerHour: Double,
    val priceBatteryPct: Double,
    val priceMobileMb: Double,
    val priceHeat: Double,
    val priceRequest: Double,
    val holdbackProbability: Double,
    val holdbackOnlyWhenUncertain: Boolean,
    val holdbackNeverWhenFloorAtRisk: Boolean
) {
    fun consentFor(action: String): Consent = when (action) {
        in agentMay -> Consent.AGENT
        in participantMustApprove -> Consent.PARTICIPANT
        else -> Consent.NONE
    }
}

enum class Consent { AGENT, PARTICIPANT, NONE }

data class AgentPackage(
    val predictor: GapPredictor,
    val rules: List<Rule>,
    val actionMap: List<ActionMapEntry>,
    val contract: Contract,
    val rulesVersion: String
) {
    companion object {
        private const val DIR = "agentsense"

        fun load(context: Context): AgentPackage {
            fun asset(name: String) = context.assets.open("$DIR/$name").bufferedReader().use { it.readText() }
            return parse(asset("predictor.json"), asset("rules_pack.json"), asset("contract.json"))
        }

        fun parse(predictorJson: String, rulesJson: String, contractJson: String): AgentPackage {
            val rules = JSONObject(rulesJson)
            return AgentPackage(
                predictor = GapPredictor(parsePredictor(predictorJson)),
                rules = parseRules(rules.getJSONArray("rules")),
                actionMap = parseActionMap(rules.getJSONArray("action_map")),
                contract = parseContract(JSONObject(contractJson)),
                rulesVersion = rules.optString("version", "unknown")
            )
        }

        fun parsePredictor(text: String): PredictorModel {
            val j = JSONObject(text)
            val order = strings(j.getJSONArray("feature_order"))
            val w = j.getJSONObject("weights")
            val weights = order.associateWith { w.getDouble(it) }
            return PredictorModel(
                version = j.optString("version", "unknown"),
                intercept = j.getDouble("intercept"),
                featureOrder = order,
                weights = weights,
                highRiskThreshold = j.getJSONObject("thresholds").getDouble("high_risk")
            )
        }

        private fun parseRules(a: JSONArray): List<Rule> = (0 until a.length()).map { i ->
            val r = a.getJSONObject(i)
            Rule(
                id = r.getString("id"),
                layer = r.optString("layer", "population"),
                conditions = strings(r.getJSONArray("if")),
                then = r.optString("then", "gap_next:any"),
                effect = r.optString("effect", ""),
                rrWithin = if (r.has("rr_within") && !r.isNull("rr_within")) r.getDouble("rr_within") else null,
                exceptions = r.optJSONArray("exceptions")?.let { strings(it) } ?: emptyList()
            )
        }

        private fun parseActionMap(a: JSONArray): List<ActionMapEntry> = (0 until a.length()).map { i ->
            val e = a.getJSONObject(i)
            val prior = e.optJSONObject("prior") ?: JSONObject()
            ActionMapEntry(
                situations = strings(e.getJSONArray("when")),
                tries = strings(e.getJSONArray("try")),
                basis = e.optString("basis", ""),
                n0 = prior.optDouble("n0", 2.0),
                conf = prior.optDouble("conf", 0.5)
            )
        }

        private fun parseContract(j: JSONObject): Contract {
            val floors = j.getJSONObject("data_floors")
            val budgets = j.getJSONObject("budgets")
            val requests = budgets.getJSONObject("participant_requests")
            val hours = requests.getJSONArray("allowed_hours")
            val consent = j.getJSONObject("consent")
            val utility = j.getJSONObject("utility")
            val prices = utility.getJSONObject("prices")
            val exploration = j.getJSONObject("exploration")
            return Contract(
                version = j.optString("version", "unknown"),
                status = j.optString("status", ""),
                floorsMaxIntervalMin = floors.keys().asSequence()
                    .associateWith { floors.getJSONObject(it).getInt("max_interval_min") },
                requestsMaxPerDay = requests.getInt("max_per_day"),
                requestsMinGapHours = requests.getDouble("min_gap_hours"),
                requestsAllowedFromHour = hours.getInt(0),
                requestsAllowedUntilHour = hours.getInt(1),
                requestsOnlyWhenInUse = requests.optBoolean("only_when_phone_in_use", true),
                mobileDataMbPerDay = budgets.getDouble("mobile_data_mb_per_day"),
                agentBatteryPctPerDay = budgets.getDouble("agent_battery_pct_per_day"),
                heatDeferAboveC = budgets.getDouble("heat_defer_heavy_work_above_c"),
                // Entries may carry a qualifier, e.g. "lower_sampling (never below floor)".
                agentMay = strings(consent.getJSONArray("agent_may")).map { it.substringBefore(' ').trim() }.toSet(),
                participantMustApprove = strings(consent.getJSONArray("participant_must_approve")).toSet(),
                never = strings(consent.getJSONArray("never")),
                verificationWindowMin = j.optInt("verification_window_min", 15),
                serverOutreachAfterSilenceHours = j.optInt("server_outreach_after_silence_hours", 24),
                valuePerHour = utility.getDouble("value_per_hour_of_data"),
                priceBatteryPct = prices.getDouble("battery_pct"),
                priceMobileMb = prices.getDouble("mobile_data_mb"),
                priceHeat = prices.getDouble("heat"),
                priceRequest = prices.getDouble("participant_request"),
                holdbackProbability = exploration.getDouble("holdback_probability"),
                holdbackOnlyWhenUncertain = exploration.optBoolean("only_when_uncertain", true),
                holdbackNeverWhenFloorAtRisk = exploration.optBoolean("never_when_floor_at_risk", true)
            )
        }

        private fun strings(a: JSONArray): List<String> = (0 until a.length()).map { a.getString(it) }
    }
}
