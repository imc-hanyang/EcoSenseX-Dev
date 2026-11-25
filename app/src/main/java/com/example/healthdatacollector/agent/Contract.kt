package com.example.healthdatacollector.agent

import org.json.JSONObject

/**
 * The participation contract (AgentSense v2 Contract format): safety, data floors, budgets,
 * consent, prices and the night window. Parsed and validated against the "Allowed" column; an
 * invalid contract is rejected as a whole so the caller can keep the last valid one.
 * Pure Kotlin + org.json, so it runs in JVM unit tests.
 */
data class Floor(val minRateMin: Int?, val allowGating: Boolean, val allowCarryForward: Boolean)

data class Contract(
    val studyId: String,
    val version: Int,
    val pauseThermalStatus: Int,          // Android THERMAL_STATUS_* (2 moderate, 3 severe, 4 critical)
    val pauseTempC: Double,
    val resumeTempC: Double,
    val backoffMin: List<Int>,
    val floors: Map<String, Floor>,
    val batteryPctPerDay: Double,
    val alertShare: Double,
    val notificationsPerDay: Int,
    val requestGapH: Double,
    val requestFromMin: Int,              // minutes after midnight
    val requestUntilMin: Int,
    val uploadMbPerDay: Double,
    val consent: Map<String, Boolean>,
    val valuePerHour: Double,
    val priceBatPerMah: Double,
    val priceDataPerMb: Double,
    val priceHeatPerMin: Double,
    val priceAttPerRequest: Double,
    val nightStartMin: Int,
    val nightEndMin: Int,
    val nightLearned: Boolean,
    val reportEveryDays: Int,
    val raw: String
) {
    fun allows(consentKey: String?): Boolean = consentKey == null || consent[consentKey] == true
    fun floor(stream: String): Floor? = floors[streamKey(stream)]

    companion object {
        val CONSENT_KEYS = listOf("silent_restart", "change_sampling", "gate_sensors", "notify_user", "ask_user")
        private val THERMAL = mapOf("MODERATE" to 2, "SEVERE" to 3, "CRITICAL" to 4)

        /** The contract calls the foreground-app stream "app_usage"; the collector calls it app_visibility. */
        fun streamKey(stream: String) = if (stream == "app_visibility") "app_usage" else stream

        /** Parses and validates; throws [InvalidContract] naming the first invalid field. */
        fun parse(text: String): Contract {
            val j = try { JSONObject(text) } catch (e: Exception) { throw InvalidContract("json", e.message ?: "not JSON") }
            fun bad(field: String, why: String): Nothing = throw InvalidContract(field, why)
            fun num(o: JSONObject, k: String, path: String, lo: Double? = null, hi: Double? = null): Double {
                if (!o.has(k)) bad(path, "missing")
                val v = o.optDouble(k, Double.NaN)
                if (v.isNaN()) bad(path, "not a number")
                if (lo != null && v < lo) bad(path, "below $lo")
                if (hi != null && v > hi) bad(path, "above $hi")
                return v
            }
            fun hhmm(s: String, path: String): Int {
                val m = Regex("^(\\d{1,2}):(\\d{2})$").find(s) ?: bad(path, "not HH:MM")
                val h = m.groupValues[1].toInt(); val mi = m.groupValues[2].toInt()
                if (h > 24 || mi > 59) bad(path, "not a time")
                return h * 60 + mi
            }

            val studyId = j.optString("study_id", "")
            if (studyId.isBlank()) bad("study_id", "empty")
            val version = j.optInt("version", -1)
            if (version < 1) bad("version", "must be a positive integer")

            val safety = j.optJSONObject("safety") ?: bad("safety", "missing")
            val status = THERMAL[safety.optString("pause_thermal_status")] ?: bad("safety.pause_thermal_status", "MODERATE, SEVERE or CRITICAL")
            val pause = num(safety, "pause_temp_c", "safety.pause_temp_c", 38.0, 45.0)
            val resume = num(safety, "resume_temp_c", "safety.resume_temp_c")
            if (resume >= pause) bad("safety.resume_temp_c", "must be below pause_temp_c")
            val backoffJson = safety.optJSONArray("backoff_min") ?: bad("safety.backoff_min", "missing")
            val backoff = (0 until backoffJson.length()).map { backoffJson.optInt(it, -1) }
            if (backoff.isEmpty() || backoff.any { it <= 0 } || backoff.zipWithNext().any { (a, b) -> b <= a })
                bad("safety.backoff_min", "must be positive and increasing")

            val floorsJson = j.optJSONObject("data_floors") ?: bad("data_floors", "missing")
            val floors = floorsJson.keys().asSequence().associateWith { k ->
                val f = floorsJson.getJSONObject(k)
                val rate = if (f.has("min_rate_min")) num(f, "min_rate_min", "data_floors.$k.min_rate_min", 1.0, 60.0).toInt() else null
                val carry = f.optBoolean("allow_carry_forward", false)
                if (carry && k !in CARRY_STREAMS) bad("data_floors.$k.allow_carry_forward", "only for carry-forward streams")
                Floor(rate, f.optBoolean("allow_gating", false), carry)
            }

            val budgets = j.optJSONObject("budgets") ?: bad("budgets", "missing")
            val hours = budgets.optJSONArray("request_hours") ?: bad("budgets.request_hours", "missing")
            if (hours.length() != 2) bad("budgets.request_hours", "two times")
            val from = hhmm(hours.getString(0), "budgets.request_hours")
            val until = hhmm(hours.getString(1), "budgets.request_hours")
            if (until <= from) bad("budgets.request_hours", "must be within a day")

            val consentJson = j.optJSONObject("consent") ?: bad("consent", "missing")
            val consent = CONSENT_KEYS.associateWith { k ->
                if (!consentJson.has(k)) bad("consent.$k", "missing")
                consentJson.getBoolean(k)
            }

            val prices = j.optJSONObject("prices") ?: bad("prices", "missing")
            val night = j.optJSONObject("night_window") ?: bad("night_window", "missing")
            val ns = hhmm(night.optString("start"), "night_window.start")
            val ne = hhmm(night.optString("end"), "night_window.end")
            val len = ((ne - ns + 1440) % 1440) / 60.0
            if (len < 3.0 || len > 10.0) bad("night_window", "must last 3 to 10 h")
            val report = j.optJSONObject("report") ?: JSONObject()
            val every = report.optInt("every_days", 7)
            if (every !in 1..14) bad("report.every_days", "1 to 14")

            return Contract(
                studyId = studyId, version = version,
                pauseThermalStatus = status, pauseTempC = pause, resumeTempC = resume, backoffMin = backoff,
                floors = floors,
                batteryPctPerDay = num(budgets, "battery_pct_per_day", "budgets.battery_pct_per_day", 1.0, 30.0),
                alertShare = num(budgets, "alert_share", "budgets.alert_share", 0.01, 0.30),
                notificationsPerDay = num(budgets, "notifications_per_day", "budgets.notifications_per_day", 0.0, 10.0).toInt(),
                requestGapH = num(budgets, "request_gap_h", "budgets.request_gap_h", 1.0, 12.0),
                requestFromMin = from, requestUntilMin = until,
                uploadMbPerDay = num(budgets, "upload_mb_per_day", "budgets.upload_mb_per_day", 0.0),
                consent = consent,
                valuePerHour = num(j, "value_per_hour", "value_per_hour", 1e-9),
                priceBatPerMah = num(prices, "bat_per_mah", "prices.bat_per_mah", 0.0),
                priceDataPerMb = num(prices, "data_per_mb", "prices.data_per_mb", 0.0),
                priceHeatPerMin = num(prices, "heat_per_min_above_resume", "prices.heat_per_min_above_resume", 0.0),
                priceAttPerRequest = num(prices, "att_per_request", "prices.att_per_request", 0.0),
                nightStartMin = ns, nightEndMin = ne, nightLearned = night.optBoolean("learned", true),
                reportEveryDays = every, raw = text
            )
        }

        /** Streams that may be carried forward (Carry-forward spec, section 1). */
        val CARRY_STREAMS = setOf("location", "accelerometer", "gyroscope", "activity")
    }
}

class InvalidContract(val field: String, why: String) : Exception("$field: $why")
