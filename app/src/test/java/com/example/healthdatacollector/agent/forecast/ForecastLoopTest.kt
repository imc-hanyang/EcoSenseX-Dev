package com.example.healthdatacollector.agent.forecast

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import kotlin.random.Random

/** The on-phone bin grid and forecast loop, checked against the Python features (feature_check.json). */
class ForecastLoopTest {
    private val root = JSONObject(javaClass.classLoader!!.getResource("feature_check.json")!!.readText())

    /** Replays one participant's bins as individual records, the way the phone sees them. */
    private fun replay(p: JSONObject): Pair<ForecastState, List<Long>> {
        val state = ForecastState()
        val keys = ArrayList<Long>()
        val raw = p.getJSONArray("bins")
        for (i in 0 until raw.length()) {
            val b = raw.getJSONArray(i)
            val start = java.time.LocalDateTime.parse(b.getString(0))
            val key = Bins.key(start.toInstant(ZoneOffset.UTC).toEpochMilli(), ZoneOffset.UTC)
            keys.add(key)
            val count = b.getInt(1); val active = b.getInt(2)
            for (r in 0 until count) state.record(if (r < active) "s$r" else "s0", key)
        }
        return state to keys
    }

    @Test fun gridFromRecordsMatchesPythonFeatures() {
        val cases = root.getJSONArray("participants")
        var worst = 0.0
        for (c in 0 until cases.length()) {
            val p = cases.getJSONObject(c)
            val (state, keys) = replay(p)
            val checks = p.getJSONArray("checks")
            for (k in 0 until checks.length()) {
                val ch = checks.getJSONObject(k)
                val i = ch.getInt("index")
                val exp = ch.getJSONArray("features")
                val got = FeatureBuilder.features(state.bins(keys[i]), p.getInt("n_streams"), root.getInt("min_records"))!!
                for (f in got.indices) worst = maxOf(worst, kotlin.math.abs(got[f] - exp.getDouble(f)))
            }
        }
        assertEquals("max |feature_from_records - feature_python|", 0.0, worst, 1e-4)
    }

    @Test fun emptyBinsAreZeroFilledAndGetNoForecast() {
        val state = ForecastState()
        state.record("battery", 100); state.record("screen", 100); state.record("battery", 100)
        state.record("battery", 103)
        assertEquals(listOf(3, 0, 0, 1), state.bins(103).map { it.count })
        assertEquals(listOf(2, 0, 0, 1), state.bins(103).map { it.activeStreams })
        val engine = ForecastEngine(shippedModel(), state, Random(7))
        val logs = engine.closeThrough(103, 12)            // closes 100, 101, 102
        val types = logs.map { it.getString("type") }
        assertEquals(listOf("bin_summary", "forecast", "perf", "bin_summary", "forecast_label", "bin_summary"), types)
        assertNotNull(logs[1].opt("probability"))                         // 100 had data -> forecast 101
        assertTrue(logs[4].getBoolean("gap"))                              // 101 was empty -> labelled a gap
        assertEquals(3, logs[0].getInt("count_real"))
        assertNull(state.pending)                                          // 102 empty -> no forecast for 103
        assertEquals(102L, state.lastClosedKey)
    }

    @Test fun restartMidStudyGivesTheSameForecasts() {
        val p = root.getJSONArray("participants").getJSONObject(0)
        val (full, keys) = replay(p)
        val (part, _) = replay(p)
        val n = p.getInt("n_streams")
        val a = ForecastEngine(shippedModel(), full, Random(1))
        val straight = keys.drop(1).map { k -> a.closeThrough(k, n); full.pending?.forecast?.probability }

        val half = keys.size / 2
        var st = part
        var b = ForecastEngine(shippedModel(), st, Random(1))
        val resumed = keys.drop(1).mapIndexed { idx, k ->
            if (idx == half) {   // process death: persist, restore, rebuild the engine
                st = ForecastState.fromJson(JSONObject(st.toJson().toString()))
                b = ForecastEngine(shippedModel(), st, Random(1))
            }
            b.closeThrough(k, n); st.pending?.forecast?.probability
        }
        assertEquals(straight.size, resumed.size)
        for (i in straight.indices) assertEquals("bin $i", straight[i] ?: -1.0, resumed[i] ?: -1.0, 1e-12)
        assertEquals(full.online!!.thresholdLogit, st.online!!.thresholdLogit, 1e-12)
        assertEquals(full.online!!.b, st.online!!.b, 1e-12)
    }
}
