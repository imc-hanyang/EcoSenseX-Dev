package com.example.healthdatacollector.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * feature_spec.md "Check": every case in test_cases.json must match within its tolerance (1e-6).
 * Gradle runs JVM unit tests with the module directory as the working directory.
 */
class GapPredictorTest {
    private fun asset(name: String) = File("src/main/assets/agentsense/$name").readText()

    private val pack = AgentPackage.parse(asset("predictor.json"), asset("rules_pack.json"), asset("contract.json"))

    @Test
    fun matchesEveryPublishedTestCase() {
        val text = javaClass.classLoader!!.getResource("agentsense/test_cases.json")!!.readText()
        val root = JSONObject(text)
        val tolerance = root.getDouble("tolerance")
        val cases = root.getJSONArray("cases")
        assertTrue(cases.length() > 0)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val f = c.getJSONObject("features")
            val features = f.keys().asSequence().associateWith { f.getDouble(it) }
            val p = pack.predictor.probability(features)
            assertEquals("case ${c.getInt("case")}", c.getDouble("expected_probability"), p, tolerance)
        }
    }

    @Test
    fun usesPublishedFeatureOrderAndThreshold() {
        assertEquals(17, pack.predictor.model.featureOrder.size)
        assertEquals(0.005939, pack.predictor.model.highRiskThreshold, 0.0)
    }

    @Test
    fun contractConsentStripsQualifiers() {
        assertEquals(Consent.AGENT, pack.contract.consentFor("lower_sampling"))
        assertEquals(Consent.PARTICIPANT, pack.contract.consentFor("request_location_on"))
        assertEquals(Consent.NONE, pack.contract.consentFor("run_heavy_jobs"))
    }
}
