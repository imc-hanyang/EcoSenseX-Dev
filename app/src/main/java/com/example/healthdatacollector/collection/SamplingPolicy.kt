package com.example.healthdatacollector.collection

import com.google.android.gms.location.Priority

/**
 * How fast each stream runs (AgentSense v2 Controller rules, section 3). The agent's controller
 * picks one policy per mode; the collector applies it. Every rate here is "at most this often":
 * the contract floor (1 real sample per 10 min) is enforced by the controller, not here.
 */
data class SamplingPolicy(
    val name: String = FULL,
    val locationIntervalMs: Long = 5 * MIN,
    val locationPriority: Int = Priority.PRIORITY_BALANCED_POWER_ACCURACY,
    /** Lets the platform deliver location in batches (0 = as soon as available). */
    val locationMaxDelayMs: Long = 0,
    /** One accelerometer summary record per window (mean, std of magnitude, n). */
    val accelSummaryMs: Long = MIN,
    val accelPeriodUs: Int = 200_000,
    /** At most one raw gyroscope record per stride. */
    val gyroStrideMs: Long = 1_000,
    val gyroPeriodUs: Int = 1_000_000,
    /** Hardware batching for motion sensors (sensor hub buffers samples). */
    val motionLatencyUs: Int = 60_000_000,
    val activityIntervalMs: Long = 5 * MIN,
    val appPollMs: Long = 10 * MIN,
    /** Heartbeat for battery, screen, network, device health and app runtime. */
    val stateHeartbeatMs: Long = 10 * MIN,
    /** Streams switched off entirely (thermal pause, baseline setting). */
    val paused: Set<String> = emptySet()
) {
    companion object {
        const val MIN = 60_000L
        const val FULL = "full"
        const val LOW = "low"
        const val IDLE = "idle"
        const val SLEEP = "sleep"
        const val MINIMAL = "minimal"

        /** Full mode (Controller rules, section 3): location 5 min, accelerometer summary 1 min. */
        val Full = SamplingPolicy()

        /** Low-battery steps 1 to 3: batching, cheap location, every stream at its Low rate. */
        val Low = SamplingPolicy(
            name = LOW, locationIntervalMs = 10 * MIN, locationPriority = Priority.PRIORITY_LOW_POWER,
            locationMaxDelayMs = 10 * MIN, accelSummaryMs = 10 * MIN, accelPeriodUs = 1_000_000,
            gyroStrideMs = 10 * MIN, motionLatencyUs = 600_000_000, activityIntervalMs = 10 * MIN,
            appPollMs = 10 * MIN, stateHeartbeatMs = 15 * MIN
        )

        /** Idle and Sleep: 1 real sample per 10 min for gated streams; the minutes between are carried. */
        fun gated(name: String) = SamplingPolicy(
            name = name, locationIntervalMs = 10 * MIN, locationMaxDelayMs = 0,
            accelSummaryMs = 10 * MIN, accelPeriodUs = 1_000_000, gyroStrideMs = 10 * MIN,
            motionLatencyUs = 600_000_000, activityIntervalMs = 10 * MIN, appPollMs = 10 * MIN,
            stateHeartbeatMs = 10 * MIN
        )

        /** Test-plan setting 0 (baseline): only the battery stream and the agent's battery log run. */
        val Minimal = SamplingPolicy(
            name = MINIMAL, stateHeartbeatMs = 15 * MIN,
            paused = setOf("steps", "location", "accelerometer", "gyroscope", "activity", "light",
                "screen", "network", "app_visibility", "device_health", "app_runtime")
        )
    }
}
