package com.example.healthdatacollector.health

import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Pressure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class HealthRecordEncoderTest {
    private val t0 = Instant.parse("2026-11-18T01:00:00Z")
    private val z = ZoneOffset.ofHours(9)

    @Test
    fun unitsBecomeValueAndCanonicalUnit() {
        val d = HealthRecordEncoder.data(WeightRecord(t0, z, Mass.kilograms(70.5), Metadata.manualEntry()))
        assertEquals(70.5, d.getJSONObject("weight").getDouble("value"), 1e-9)
        assertEquals("kg", d.getJSONObject("weight").getString("unit"))
        assertEquals(t0.toEpochMilli(), d.getLong("time"))
        assertEquals(9 * 3600, d.getInt("zoneOffset"))
        assertFalse(d.has("metadata"))
    }

    @Test
    fun summariesAreReadable() {
        val bp = BloodPressureRecord(t0, z, Metadata.manualEntry(), Pressure.millimetersOfMercury(121.0),
            Pressure.millimetersOfMercury(79.0), 0, 0)
        assertEquals("121/79 mmHg", HealthRecordEncoder.summary("blood_pressure", HealthRecordEncoder.data(bp)))
        val steps = StepsRecord(t0, z, t0.plusSeconds(900), z, 1234, Metadata.manualEntry())
        assertEquals("1234 steps", HealthRecordEncoder.summary("steps", HealthRecordEncoder.data(steps)))
    }

    @Test
    fun longSeriesSplitWithoutLosingSamples() {
        val samples = (0 until 30_000).map { HeartRateRecord.Sample(t0.plusSeconds(it.toLong()), 60L + it % 40) }
        val record = HeartRateRecord(t0, z, t0.plusSeconds(30_001), z, samples, Metadata.manualEntry())
        val parts = HealthRecordEncoder.parts(HealthRecordEncoder.data(record))
        assertTrue(parts.size > 1)
        assertEquals(30_000, parts.sumOf { it.getJSONArray("samples").length() })
        assertTrue(parts.all { it.toString().toByteArray().size <= HealthRecordEncoder.PART_LIMIT_BYTES })
    }

    @Test
    fun registryIsConsistent() {
        assertEquals(41, HealthTypes.ALL.size)
        assertEquals(HealthTypes.ALL.size, HealthTypes.ALL.map { it.key }.toSet().size)
        if (!HealthTypes.INCLUDE_REPRODUCTIVE_HEALTH) assertTrue(HealthTypes.COLLECTED.none { it.reproductive })
    }
}
