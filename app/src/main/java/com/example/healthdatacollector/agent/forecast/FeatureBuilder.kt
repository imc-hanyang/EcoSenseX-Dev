package com.example.healthdatacollector.agent.forecast

import java.time.Duration
import java.time.LocalDateTime
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin

/**
 * One 6-hour bin of the participant's own data.
 * start          local time at the start of the bin (00:00, 06:00, 12:00 or 18:00)
 * count          number of sensor records saved in the bin (all streams together)
 * activeStreams  number of different sensor streams that saved at least one record in the bin
 */
data class Bin(val start: LocalDateTime, val count: Int, val activeStreams: Int)

/**
 * Builds the 18 per-bin features exactly as the Python pipeline (gap_forecasting.py, participant_rows).
 * Check it against test_vectors.csv before using it in the study.
 */
object FeatureBuilder {
    const val BIN_HOURS = 6
    val FEATURES = listOf(
        "log_count", "log_count_mean_1d", "log_count_mean_7d", "log_count_trend",
        "gap_rate_1d", "gap_rate_7d", "log_bins_since_gap", "log_last_gap_len",
        "log_n_gaps", "log_study_day", "weekend",
        "tod_sin", "tod_cos", "dow_sin", "dow_cos", "frac_streams_active",
        "gap_same_tod_1d", "gap_rate_same_tod_7d"
    )

    /**
     * bins      contiguous 6h grid from the participant's FIRST bin with data up to the bin that just ended.
     *           Bins with no data must be included with count = 0.
     * nStreams  number of sensor streams the app collects for this participant.
     * Returns the features for forecasting the NEXT bin, or null if the last bin has no data
     * (the model only forecasts after a bin with data; an empty bin is already a gap).
     */
    fun features(bins: List<Bin>, nStreams: Int, minRecords: Int = 1): DoubleArray? {
        val n = bins.size
        if (n == 0) return null
        val i = n - 1
        val empty = BooleanArray(n) { bins[it].count < minRecords }
        if (empty[i]) return null
        val day = 24 / BIN_HOURS
        val logc = DoubleArray(n) { if (empty[it]) 0.0 else ln(1.0 + bins[it].count) }

        fun meanLast(w: Int, v: (Int) -> Double): Double {
            val from = max(0, i - w + 1)
            var s = 0.0
            for (k in from..i) s += v(k)
            return s / (i - from + 1)
        }
        val meanD = meanLast(day) { logc[it] }
        val meanW = meanLast(7 * day) { logc[it] }
        val grD = meanLast(day) { if (empty[it]) 1.0 else 0.0 }
        val grW = meanLast(7 * day) { if (empty[it]) 1.0 else 0.0 }

        // gap history up to and including bin i
        var cur = 0; var run = 0; var last = 0; var ng = 0
        for (k in 0..i) {
            if (empty[k]) { if (run == 0) ng += 1; run += 1; cur = 0 }
            else { if (run > 0) { last = run; run = 0 }; cur += 1 }
        }

        // same time-of-day slot as the NEXT bin, yesterday and over the last 7 days
        var same1d = 0.0; var sum7 = 0.0; var cnt7 = 0
        for (k in 1..7) {
            val lag = k * day - 1
            val idx = i - lag
            if (lag <= 0 || idx < 0) continue
            val v = if (empty[idx]) 1.0 else 0.0
            if (k == 1) same1d = v
            sum7 += v; cnt7 += 1
        }
        val same7d = if (cnt7 > 0) sum7 / cnt7 else 0.0

        val start = bins[i].start
        val studyDay = Duration.between(bins[0].start, start).toDays().toDouble()
        val hour = start.hour + BIN_HOURS / 2.0
        val dow = (start.dayOfWeek.value - 1).toDouble()          // Monday = 0 (as pandas)
        val act = bins[i].activeStreams.toDouble() / max(1, nStreams)

        return doubleArrayOf(
            logc[i], meanD, meanW, logc[i] - meanD,
            grD, grW,
            ln(1.0 + cur), ln(1.0 + last), ln(1.0 + ng), ln(1.0 + studyDay),
            if (dow >= 5) 1.0 else 0.0,
            sin(2 * PI * hour / 24), cos(2 * PI * hour / 24),
            sin(2 * PI * dow / 7), cos(2 * PI * dow / 7),
            act, same1d, same7d
        )
    }
}
