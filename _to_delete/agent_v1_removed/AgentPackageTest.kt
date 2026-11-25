package com.example.healthdatacollector.agent

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** The shipped package (gap_forecaster.json, rules_pack.json, contract.json) loads and is consistent. */
class AgentPackageTest {
    private fun asset(name: String) = File("src/main/assets/agentsense/$name").readText()

    private val pack = AgentPackage.parse(asset("gap_forecaster.json"), asset("rules_pack.json"), asset("contract.json"))

    @Test
    fun loadsForecasterVersion() {
        assertEquals("20261123", pack.forecasterVersion)
    }

    @Test
    fun contractConsentStripsQualifiers() {
        assertEquals(Consent.AGENT, pack.contract.consentFor("lower_sampling"))
        assertEquals(Consent.PARTICIPANT, pack.contract.consentFor("request_location_on"))
        assertEquals(Consent.NONE, pack.contract.consentFor("run_heavy_jobs"))
    }
}
