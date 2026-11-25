package com.example.healthdatacollector.agent.forecast

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** The model shipped in the app (assets/agentsense/gap_forecaster.json) is the one under test. */
internal fun shippedModel(): String = java.io.File("src/main/assets/agentsense/gap_forecaster.json").readText()

/** Checks the Kotlin forecaster against the Python export (test_vectors.csv in test resources). */
class GapForecasterTest {
    @Test fun matchesPython() {
        val res = javaClass.classLoader!!
        val json = shippedModel()
        val model = GapForecaster(json)
        val lines = File(res.getResource("test_vectors.csv").toURI()).readLines()
        val head = lines.first().split(",")
        val fIdx = model.features.map { head.indexOf(it) }
        val pIdx = head.indexOf("probability")
        var worst = 0.0
        for (line in lines.drop(1)) {
            val v = line.split(",")
            val x = DoubleArray(fIdx.size) { v[fIdx[it]].toDouble() }
            val diff = kotlin.math.abs(GapForecaster(json).predict(x).probability - v[pIdx].toDouble())
            if (diff > worst) worst = diff
        }
        assertEquals("max |p_kotlin - p_python|", 0.0, worst, 1e-6)
    }
}

/** Checks FeatureBuilder against feature_check.json (raw 6h bins + expected Python features). */
class FeatureBuilderTest {
    @Test fun matchesPython() {
        val res = javaClass.classLoader!!
        val root = org.json.JSONObject(res.getResource("feature_check.json").readText())
        val cases = root.getJSONArray("participants")
        var worst = 0.0
        for (c in 0 until cases.length()) {
            val p = cases.getJSONObject(c)
            val raw = p.getJSONArray("bins")
            val bins = List(raw.length()) {
                val b = raw.getJSONArray(it)
                Bin(java.time.LocalDateTime.parse(b.getString(0)), b.getInt(1), b.getInt(2))
            }
            val checks = p.getJSONArray("checks")
            for (k in 0 until checks.length()) {
                val ch = checks.getJSONObject(k)
                val i = ch.getInt("index")
                val exp = ch.getJSONArray("features")
                val got = FeatureBuilder.features(bins.subList(0, i + 1), p.getInt("n_streams"), root.getInt("min_records"))!!
                for (f in got.indices) worst = maxOf(worst, kotlin.math.abs(got[f] - exp.getDouble(f)))
            }
        }
        assertEquals("max |feature_kotlin - feature_python|", 0.0, worst, 1e-4)
    }
}

/** Checks the online self-calibration against Python (online_check.json: a stream of forecasts + labels). */
class OnlineUpdateTest {
    @Test fun matchesPython() {
        val res = javaClass.classLoader!!
        val model = GapForecaster(shippedModel())
        val root = org.json.JSONObject(res.getResource("online_check.json").readText())
        val steps = root.getJSONArray("steps")
        var worst = 0.0; var alertMismatch = 0
        for (k in 0 until steps.length()) {
            val s = steps.getJSONObject(k)
            val xa = s.getJSONArray("x")
            val f = model.predict(DoubleArray(xa.length()) { xa.getDouble(it) })
            worst = maxOf(worst, kotlin.math.abs(f.probability - s.getDouble("p")))
            if (f.alert != s.getBoolean("alert")) alertMismatch++
            model.update(f, s.getBoolean("gap"), s.getBoolean("acted"))
        }
        assertEquals("max |p_kotlin - p_python| over the stream", 0.0, worst, 1e-6)
        assertEquals("alert mismatches", 0, alertMismatch)
    }
}
