package com.example.healthdatacollector.agent

import org.json.JSONArray
import org.json.JSONObject
import java.util.Random
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Context class (Rule framework, section 6.2): 4 bits — battery_low, charging, phone_in_use,
 * bucket_restricted. Fix-outcome posteriors are kept per (action, class).
 */
fun contextClass(items: Set<String>): Int =
    (if ("battery_low" in items) 1 else 0) or (if ("charging" in items) 2 else 0) or
        (if ("phone_in_use" in items) 4 else 0) or (if ("bucket_restricted" in items) 8 else 0)

/** A problem the health checks found; the target is a stream, a permission or null. */
data class Issue(val item: String, val target: String?, val hoursAtStake: Double)

/** Everything the arbiter needs about "now". Built by AgentCore from the phone's state. */
data class ArbiterInput(
    val now: Long,
    val items: Set<String>,
    val sdk: Int,
    val issues: List<Issue>,
    val forecastRisk: Double?,
    val floorsAtRisk: List<String>,
    /** User-facing gate (C-BUDGET-ATT): hours, night window, in use, battery, gap and daily count. */
    val userFacingBlock: String?,
    /** Battery budget exceeded today: actions that cost battery are removed (C-BUDGET-BAT). */
    val batteryBudgetExceeded: Boolean,
    /** Test-plan setting: which action classes may run at all. */
    val allowedActions: Set<String>
)

/** Thompson draws from Beta(a, b) via two Gamma variates (Marsaglia–Tsang). */
object Beta {
    fun sample(a: Double, b: Double, rng: Random): Double {
        val x = gamma(a, rng); val y = gamma(b, rng); val s = x + y
        return if (s > 0 && !s.isNaN()) x / s else a / (a + b)
    }

    private fun gamma(shape: Double, rng: Random): Double {
        if (shape < 1.0) return gamma(shape + 1.0, rng) * rng.nextDouble().pow(1.0 / shape)
        val d = shape - 1.0 / 3.0
        val c = 1.0 / sqrt(9.0 * d)
        while (true) {
            var x: Double; var v: Double
            do { x = rng.nextGaussian(); v = 1.0 + c * x } while (v <= 0.0)
            v *= v * v
            val u = rng.nextDouble()
            if (u < 1.0 - 0.0331 * x * x * x * x) return d * v
            if (ln(u) < 0.5 * x * x + d * (1.0 - v + ln(v))) return d * v
        }
    }
}

/** Learned state of the arbiter. Main-thread confined, persisted inside AgentState. */
class ArbiterState {
    /** "action|cls" -> [successes, trials] from this phone's verified outcomes. */
    val outcomes = HashMap<String, IntArray>()
    /** Learned cost per action (starts at the catalog prior). */
    val costs = HashMap<String, CostVector>()
    /** "action|target" -> start times of recent tries (cooldowns and retry caps). */
    val tries = HashMap<String, MutableList<Long>>()

    fun toJson(): JSONObject = JSONObject()
        .put("outcomes", JSONObject().apply { outcomes.forEach { (k, v) -> put(k, JSONArray(v.toList())) } })
        .put("costs", JSONObject().apply { costs.forEach { (k, v) -> put(k, v.toJson()) } })
        .put("tries", JSONObject().apply { tries.forEach { (k, v) -> put(k, JSONArray(v)) } })

    companion object {
        fun fromJson(j: JSONObject?): ArbiterState = ArbiterState().apply {
            if (j == null) return@apply
            j.optJSONObject("outcomes")?.let { o -> o.keys().forEach { k -> val a = o.getJSONArray(k); outcomes[k] = intArrayOf(a.getInt(0), a.getInt(1)) } }
            j.optJSONObject("costs")?.let { o -> o.keys().forEach { k -> costs[k] = CostVector.fromJson(o.getJSONObject(k)) } }
            j.optJSONObject("tries")?.let { o -> o.keys().forEach { k -> val a = o.getJSONArray(k); tries[k] = MutableList(a.length()) { a.getLong(it) } } }
        }
    }
}

data class Candidate(
    val action: String,
    val target: String?,
    val ruleIds: List<String>,
    val pMean: Double,
    val sampledP: Double,
    val utility: Double,
    val blocked: String?,          // shield reason: safety, consent, floor, budget
    val detail: String?
) {
    fun toJson(): JSONObject = JSONObject().put("action", action).put("target", target ?: JSONObject.NULL)
        .put("rule_ids", JSONArray(ruleIds)).put("p_mean", pMean).put("sampled_p", sampledP).put("utility", utility)
        .put("blocked", blocked ?: JSONObject.NULL).put("detail", detail ?: JSONObject.NULL)
}

data class Decision(
    val chosen: Candidate?,
    val heldBack: Candidate?,
    val candidates: List<Candidate>,
    val cls: Int,
    val dHours: Double,
    val floorOverride: Boolean,
    val reason: String
)

/**
 * Tier 1 shield + tier 2 evidence-weighted fusion (Rule framework, sections 3, 6 and 7).
 * Pure: the caller executes the chosen action and later reports its verified outcome.
 */
class Arbiter(private val pack: RulePack, private val state: ArbiterState, private val rng: Random = Random()) {

    /** Fused Beta: expert prior pseudo-observations + this phone's verified outcomes (κ_p = 0 today). */
    fun posterior(action: String, cls: Int): Pair<Double, Double> {
        val spec = pack.action(action)
        val pe = spec?.priorP ?: 0.5
        val ke = spec?.priorWeight ?: 1.0
        val o = state.outcomes["$action|$cls"] ?: intArrayOf(0, 0)
        return Pair(ke * pe + o[0], ke * (1 - pe) + (o[1] - o[0]))
    }

    fun trials(action: String, cls: Int) = state.outcomes["$action|$cls"]?.get(1) ?: 0

    fun demoted(action: String, cls: Int): Boolean {
        val (a, b) = posterior(action, cls)
        return trials(action, cls) >= pack.params.demoteMinTrials && a / (a + b) < pack.params.demoteBelow
    }

    fun cost(action: String): CostVector = state.costs[action] ?: pack.action(action)?.cost ?: CostVector()

    /** Scored actions proposed now, one per (action, target), with the rules that proposed them. */
    private fun proposals(input: ArbiterInput): List<Triple<String, String?, List<String>>> {
        val out = ArrayList<Triple<String, String?, List<String>>>()
        for (spec in pack.actions.values.filter { it.scored }) {
            val ruleIds = pack.proposers(spec.id, input.items, input.sdk).map { it.id }
            if (ruleIds.isEmpty()) continue
            val targets = when (spec.id) {
                "ACT-REREGISTER-SENSOR" -> input.issues.filter { it.item == "stale_stream" }.map { it.target }
                "ACT-PERM-PROMPT" -> input.issues.filter { it.item == "permission_revoked" }.map { it.target }.take(1)
                else -> listOf(null)
            }.ifEmpty { listOf(null) }
            targets.forEach { out.add(Triple(spec.id, it, ruleIds)) }
        }
        return out
    }

    /** Shield, in order: safety, consent, floors, budgets. Returns (reason, detail) or null. */
    private fun shield(action: String, target: String?, input: ArbiterInput, contract: Contract): Pair<String, String>? {
        val spec = pack.action(action) ?: return "consent" to "unknown action"
        if ("hot" in input.items && action == "ACT-REREGISTER-SENSOR" && target in HEAVY)
            return "safety" to "thermal pause: heavy sensor stays off"
        if (action !in input.allowedActions) return "consent" to "not enabled in this test setting"
        if (!contract.allows(spec.consentClass)) return "consent" to "contract consent.${spec.consentClass} is false"
        if (input.batteryBudgetExceeded && cost(action).batMah > 0 && input.floorsAtRisk.isEmpty())
            return "budget" to "battery budget reached today"
        if (spec.userFacing && input.userFacingBlock != null) return "budget" to input.userFacingBlock
        val key = "$action|${target ?: "-"}"
        val recent = state.tries[key].orEmpty()
        val cls = contextClass(input.items)
        // Cooldowns and retry caps are starting behaviour only: after 5 verified outcomes the posterior decides.
        if (trials(action, cls) < pack.params.demoteMinTrials) {
            if (recent.isNotEmpty() && input.now - recent.last() < spec.cooldownMin * MIN)
                return "budget" to "cooldown ${spec.cooldownMin} min"
            if (recent.count { input.now - it < spec.triesWindowMin * MIN } >= spec.maxTries)
                return "budget" to "${spec.maxTries} tries in ${spec.triesWindowMin} min"
        }
        return null
    }

    fun decide(input: ArbiterInput, contract: Contract): Decision {
        val cls = contextClass(input.items)
        val ongoing = input.issues.maxOfOrNull { it.hoursAtStake }
        val dHours = ongoing ?: ((input.forecastRisk ?: 0.0) * 6.0)
        val floorRisk = input.floorsAtRisk.isNotEmpty()
        val candidates = proposals(input).map { (action, target, ruleIds) ->
            val (a, b) = posterior(action, cls)
            val mean = a / (a + b)
            val block = shield(action, target, input, contract)
            val demote = block == null && !floorRisk && demoted(action, cls)
            val p = if (block == null && !demote) Beta.sample(a, b, rng) else mean
            val hours = input.issues.firstOrNull { it.target == target && target != null }?.hoursAtStake ?: dHours
            val u = p * contract.valuePerHour * hours - cost(action).priced(contract)
            Candidate(action, target, ruleIds, mean, p, u,
                block?.first ?: if (demote) "demoted" else null,
                block?.second ?: if (demote) "posterior mean < ${pack.params.demoteBelow} after ${pack.params.demoteMinTrials} trials" else null)
        }
        val allowed = candidates.filter { it.blocked == null }.sortedByDescending { it.utility }

        if (floorRisk) {
            // Floors over utility: the most likely allowed fix, even with negative utility.
            val fixes = allowed.filter { it.action in FIXES && (it.target == null || it.target in input.floorsAtRisk || it.action != "ACT-REREGISTER-SENSOR") }
            fixes.maxByOrNull { it.pMean }?.let {
                return Decision(it, null, candidates, cls, dHours, true,
                    "data floor at risk (${input.floorsAtRisk.joinToString()}): most likely allowed fix")
            }
        }
        if (allowed.isEmpty()) return Decision(null, null, candidates, cls, dHours, false,
            if (candidates.isEmpty()) "no rule proposes an action" else "every proposed action was removed by the shield")
        val best = allowed[0]
        if (best.utility <= 0) return Decision(null, null, candidates, cls, dHours, false, "best utility <= 0: wait for a cheaper moment")
        val runnerUp = allowed.getOrNull(1)?.utility?.coerceAtLeast(0.0) ?: 0.0   // waiting is worth 0
        if (!floorRisk && best.utility - runnerUp < pack.params.holdbackMargin && rng.nextDouble() < pack.params.holdbackP)
            return Decision(null, best, candidates, cls, dHours, false, "holdback: top two within ${pack.params.holdbackMargin}")
        return Decision(best, null, candidates, cls, dHours, false, "best utility > 0")
    }

    /** The chosen action is about to run: remember the try (cooldowns, retry caps). */
    fun recordTry(action: String, target: String?, now: Long) {
        val list = state.tries.getOrPut("$action|${target ?: "-"}") { mutableListOf() }
        list.add(now)
        while (list.size > 10) list.removeAt(0)
    }

    /** Verified outcome (probe): one observation into the (action, class) posterior. */
    fun recordOutcome(action: String, cls: Int, success: Boolean): JSONObject {
        val o = state.outcomes.getOrPut("$action|$cls") { intArrayOf(0, 0) }
        if (success) o[0]++
        o[1]++
        val (a, b) = posterior(action, cls)
        return JSONObject().put("action", action).put("cls", cls).put("y", if (success) 1 else 0)
            .put("alpha", a).put("beta", b).put("trials", o[1]).put("demoted", demoted(action, cls))
    }

    /** Cost learning: c <- (1 - eta) c + eta * observed, per resource. Returns cost_update events. */
    fun recordCost(action: String, observed: CostVector): List<JSONObject> {
        val eta = pack.params.costEta
        val old = cost(action)
        val new = CostVector(
            (1 - eta) * old.batMah + eta * observed.batMah, (1 - eta) * old.dataMb + eta * observed.dataMb,
            (1 - eta) * old.heatMin + eta * observed.heatMin, (1 - eta) * old.att + eta * observed.att
        )
        state.costs[action] = new
        return listOf(
            Triple("bat_mah", observed.batMah, new.batMah), Triple("data_mb", observed.dataMb, new.dataMb),
            Triple("heat_min", observed.heatMin, new.heatMin), Triple("att", observed.att, new.att)
        ).map { (r, o, e) -> JSONObject().put("action", action).put("resource", r).put("observed", o).put("estimate", e) }
    }

    companion object {
        const val MIN = 60_000L
        val HEAVY = setOf("location", "gyroscope", "accelerometer")
        /** Actions that can restore a silent stream: the only ones the floor override may pick. */
        val FIXES = setOf("ACT-REREGISTER-SENSOR", "ACT-RESTART-SERVICE", "ACT-PERM-PROMPT", "ACT-EXEMPTION")
    }
}
