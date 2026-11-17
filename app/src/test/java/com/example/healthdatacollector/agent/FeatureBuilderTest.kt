package com.example.healthdatacollector.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.ln

class FeatureBuilderTest {
    @Test
    fun timeFeaturesUseLocalWindowStart() {
        val zone = ZoneId.of("Asia/Seoul")
        // Saturday 03:07 in Seoul -> window 03:00-03:15.
        val utc = ZonedDateTime.of(2026, 11, 21, 3, 7, 0, 0, zone).toInstant().toEpochMilli()
        val key = Windows.key(utc, zone)
        assertEquals(LocalDateTime.of(2026, 11, 21, 3, 0), Windows.localStart(key))

        val snapshot = DeviceSnapshot()
        val acc = WindowAccumulator(key, partial = false, seed = snapshot)
        acc.observe("battery", JSONObject().put("charging", true).put("levelPercent", 50.0), snapshot)
        val f = FeatureBuilder.build(acc, previous = null, confirmedGapStarts = emptyList())

        assertEquals(17, f.size)
        assertEquals(1.0, f["night"]!!, 0.0)
        assertEquals(0.0, f["morning"]!!, 0.0)
        assertEquals(1.0, f["weekend"]!!, 0.0)
        assertEquals(1.0, f["charging"]!!, 0.0)
        assertEquals(1.0 / 6.0, f["h_streams_now"]!!, 1e-12)
        assertEquals(1.0, f["h_prev_full"]!!, 0.0)          // "1 at start"
        assertEquals(ln(673.0), f["h_log_since_gap"]!!, 1e-12) // no gap in 7 days
        assertEquals(0.0, f["idle_30min"]!!, 0.0)           // no previous window
    }

    @Test
    fun gapsCountOnlyOnceConfirmed() {
        val snapshot = DeviceSnapshot()
        val acc = WindowAccumulator(1000, partial = false, seed = snapshot)
        acc.observe("steps", null, snapshot)
        // A gap starting at 999 is not confirmed until window 1001 closes.
        val f = FeatureBuilder.build(acc, WindowRecord(999, hadData = false, inUse = false, off = false), listOf(997L, 999L))
        assertEquals(1.0, f["h_gaps_last_day"]!!, 0.0)
        assertEquals(ln(1.0 + 3.0), f["h_log_since_gap"]!!, 1e-12)
        assertEquals(0.0, f["h_prev_full"]!!, 0.0)
        assertEquals(1.0, f["idle_30min"]!!, 0.0)
    }

    @Test
    fun stoppedPreviousWindowCountsAsStart() {
        val snapshot = DeviceSnapshot()
        val acc = WindowAccumulator(50, partial = false, seed = snapshot)
        acc.observe("screen", JSONObject().put("inUse", false), snapshot)
        val f = FeatureBuilder.build(acc, WindowRecord(49, hadData = false, inUse = false, off = true), emptyList())
        assertEquals(1.0, f["h_prev_full"]!!, 0.0)
        assertEquals(0.0, f["idle_30min"]!!, 0.0)
    }

    @Test
    fun emptyWindowIsNeverInUse() {
        val snapshot = DeviceSnapshot().apply { screenKnown = true; inUse = true }
        assertFalse(WindowAccumulator(7, partial = false, seed = snapshot).close().inUse)
    }
}
