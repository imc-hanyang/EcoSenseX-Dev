package com.example.healthdatacollector.agent.forecast

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp
import kotlin.math.ln

/** Output of one forecast. Keep it until the label arrives (one bin later), then call update(). */
data class Forecast(
    val probability: Double,            // chance that the next 6h bin is a data gap
    val alert: Boolean,                 // above the adaptive threshold (~ alert budget share of bins)
    val ruleLogit: Double,              // the rules' starting point (logit), with the current online weights
    val contributions: DoubleArray,     // per-feature EBM contribution (logit units), same order as features
    val reasons: List<String>,          // top reasons (features that raised the risk most)
    internal val ruleStd: DoubleArray,  // standardized rule scores (for the online update)
    internal val zFixed: Double         // EBM part (fixed, never updated on the phone)
)

/**
 * Online state: the only numbers that change on the phone. Persist it (e.g. SharedPreferences) after
 * every predict()/update() with toJson(), and restore it with fromJson().
 */
class OnlineState(var w: DoubleArray, var b: Double, var thresholdLogit: Double, var updates: Int = 0) {
    fun toJson(): String = JSONObject().put("w", JSONArray(w.toList())).put("b", b)
        .put("thresholdLogit", thresholdLogit).put("updates", updates).toString()
    companion object {
        fun fromJson(s: String): OnlineState {
            val o = JSONObject(s)
            val a = o.getJSONArray("w")
            return OnlineState(DoubleArray(a.length()) { a.getDouble(it) }, o.getDouble("b"),
                o.getDouble("thresholdLogit"), o.optInt("updates", 0))
        }
    }
}

/**
 * EBM + rule start, loaded from model.json, with on-device self-calibration.
 *   logit = ruleLogit + ebmIntercept + sum_f score_f(bin_f(x_f))
 *   ruleLogit = b + sum_r w_r * (rule_r - mean_r) / scale_r          (w, b start from model.json, then adapt)
 *   bin_f(x) = number of cuts <= x            (NaN -> missing score)
 * Online (validated offline on 7 unseen studies): after each label, b and w take one small gradient step;
 * the alert threshold tracks a running quantile so that ~budget of bins are flagged. EBM tables stay fixed.
 */
class GapForecaster(modelJson: String, state: OnlineState? = null, budgetOverride: Double? = null) {
    private val m = JSONObject(modelJson)
    val features: List<String> = m.getJSONArray("features").let { a -> List(a.length()) { a.getString(it) } }
    private val idx = features.withIndex().associate { it.value to it.index }
    private val rule = m.getJSONObject("rule_start")
    private val ruleNames = rule.getJSONArray("rules").let { a -> List(a.length()) { a.getString(it) } }
    private val rMean = rule.getJSONArray("mean").toDoubles()
    private val rScale = rule.getJSONArray("scale").toDoubles()
    private val ebm = m.getJSONObject("ebm")
    private val intercept = ebm.getDouble("intercept")
    private val terms = ebm.getJSONObject("terms")
    private val cuts = features.map { terms.getJSONObject(it).getJSONArray("cuts").toDoubles() }
    private val scores = features.map { terms.getJSONObject(it).getJSONArray("scores").toDoubles() }
    private val missing = features.map { terms.getJSONObject(it).getDouble("missing_score") }
    private val reasonText = m.getJSONObject("reasons")
    private val online = m.optJSONObject("online") ?: JSONObject()
    // ANCHORDataCollector change: the contract's alert_share replaces the model's 10% budget (Contract format, section 4).
    val budget = budgetOverride ?: online.optDouble("budget", 0.10)
    private val lrBias = online.optDouble("lr_bias", 0.01)
    private val lrRules = online.optDouble("lr_rules", 0.002)
    private val lrThreshold = online.optDouble("lr_threshold", 0.02)

    /** Current online state (save it after every call). Starts from model.json if none is given. */
    val state: OnlineState = state ?: run {
        val thresholds = m.getJSONObject("thresholds")
        val key = "${Math.round(budget * 100)}pct"
        // A share without its own starting threshold starts from the nearest one; the running quantile adapts it.
        val thr = if (thresholds.has(key)) thresholds.getDouble(key) else thresholds.keys().asSequence()
            .minByOrNull { kotlin.math.abs(it.removeSuffix("pct").toDouble() / 100 - budget) }!!.let { thresholds.getDouble(it) }
        OnlineState(rule.getJSONArray("coef").toDoubles(), rule.getDouble("intercept"), ln(thr / (1 - thr)))
    }

    private fun ruleScore(name: String, x: DoubleArray): Double = when (name) {
        "low_count" -> -x[idx.getValue("log_count")]
        "slot_empty_yesterday" -> x[idx.getValue("gap_same_tod_1d")] + 0.01 * x[idx.getValue("gap_rate_7d")]
        "recent_gap_rate" -> x[idx.getValue("gap_rate_7d")]
        else -> error("unknown rule $name")
    }

    private fun binOf(c: DoubleArray, v: Double): Int {          // number of cuts <= v (binary search)
        var lo = 0; var hi = c.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (c[mid] <= v) lo = mid + 1 else hi = mid }
        return lo
    }

    private fun sigmoid(z: Double) = 1.0 / (1.0 + exp(-z))

    /** Forecast the next bin. Also moves the adaptive threshold one step (call once per bin). */
    fun predict(x: DoubleArray, nReasons: Int = 2): Forecast {
        require(x.size == features.size) { "expected ${features.size} features" }
        val rs = DoubleArray(ruleNames.size) { (ruleScore(ruleNames[it], x) - rMean[it]) / rScale[it] }
        var ruleLogit = state.b
        for (r in rs.indices) ruleLogit += state.w[r] * rs[r]
        val contrib = DoubleArray(features.size) { f ->
            if (x[f].isNaN()) missing[f] else scores[f][binOf(cuts[f], x[f])]
        }
        val zFixed = intercept + contrib.sum()
        val z = ruleLogit + zFixed
        val alert = z > state.thresholdLogit
        state.thresholdLogit += lrThreshold * ((if (alert) 1.0 else 0.0) - budget)   // running quantile
        val reasons = contrib.withIndex().filter { it.value > 0 }.sortedByDescending { it.value }
            .take(nReasons).mapNotNull { reasonText.optString(features[it.index], null) }.distinct()
        return Forecast(sigmoid(z), alert, ruleLogit, contrib, reasons, rs, zFixed)
    }

    /**
     * Learn from a forecast once its label is known (one bin later).
     * gapHappened  true if the forecast bin had no data.
     * agentActed   true if the agent intervened for this forecast. Those labels are skipped, because the
     *              action may have prevented the gap (feedback loop); hold-out alerts (see shouldHoldOut)
     *              keep a stream of untouched labels.
     */
    fun update(f: Forecast, gapHappened: Boolean, agentActed: Boolean) {
        if (agentActed) return
        var z = state.b + f.zFixed
        for (r in f.ruleStd.indices) z += state.w[r] * f.ruleStd[r]
        val err = (if (gapHappened) 1.0 else 0.0) - sigmoid(z)
        state.b += lrBias * err
        for (r in state.w.indices) state.w[r] += lrRules * err * f.ruleStd[r]
        state.updates += 1
    }

    /** Silent control: skip acting on a small random share of alerts so the model keeps unbiased labels. */
    fun shouldHoldOut(rng: kotlin.random.Random = kotlin.random.Random.Default, share: Double = 0.05) =
        rng.nextDouble() < share

    private fun JSONArray.toDoubles() = DoubleArray(length()) { getDouble(it) }
}
