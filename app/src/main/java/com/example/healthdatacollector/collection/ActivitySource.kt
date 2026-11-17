package com.example.healthdatacollector.collection

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.example.healthdatacollector.background.CollectionRuntime
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityRecognitionResult
import com.google.android.gms.location.DetectedActivity
import org.json.JSONArray
import org.json.JSONObject

/**
 * Detected-activity stream. It is one of the six streams h_streams_now is defined over, and it
 * supplies the "stationary" situation the AgentSense action map uses to justify reduce_gps_rate.
 *
 * Results arrive from Google Play services as broadcasts, so the sample is built in
 * [ActivityUpdatesReceiver] and handed to the collector that owns persistence.
 */
class ActivitySource(private val context: Context) {

    fun available(): Boolean = try {
        GoogleApiAvailability.getInstance()
            .isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    } catch (_: Exception) { false }

    fun permitted(): Boolean = Build.VERSION.SDK_INT < 29 ||
        context.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) ==
        PackageManager.PERMISSION_GRANTED

    @Suppress("MissingPermission")
    fun start(): Boolean {
        if (!available() || !permitted()) return false
        return try {
            ActivityRecognition.getClient(context)
                .requestActivityUpdates(DETECTION_INTERVAL_MILLIS, pendingIntent())
            true
        } catch (_: SecurityException) { false } catch (_: Exception) { false }
    }

    fun stop() {
        try { ActivityRecognition.getClient(context).removeActivityUpdates(pendingIntent()) }
        catch (_: Exception) { /* Updates were never registered or Play services is gone. */ }
    }

    private fun pendingIntent(): PendingIntent {
        // Play services writes the result into the intent, so it must stay mutable on S+.
        val flags = if (Build.VERSION.SDK_INT >= 31)
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        else PendingIntent.FLAG_UPDATE_CURRENT
        return PendingIntent.getBroadcast(
            context, REQUEST_CODE,
            Intent(context, ActivityUpdatesReceiver::class.java).setAction(ACTION),
            flags
        )
    }

    companion object {
        const val ACTIVITY = "activity"
        const val ACTION = "com.example.healthdatacollector.ACTIVITY_UPDATE"
        private const val REQUEST_CODE = 3001
        private const val DETECTION_INTERVAL_MILLIS = 60_000L
        /** Confidence at or above which the most probable activity is treated as decided. */
        const val CONFIDENCE_THRESHOLD = 50

        fun name(type: Int): String = when (type) {
            DetectedActivity.STILL -> "still"
            DetectedActivity.WALKING -> "walking"
            DetectedActivity.RUNNING -> "running"
            DetectedActivity.ON_FOOT -> "on_foot"
            DetectedActivity.ON_BICYCLE -> "on_bicycle"
            DetectedActivity.IN_VEHICLE -> "in_vehicle"
            DetectedActivity.TILTING -> "tilting"
            else -> "unknown"
        }
    }
}

/**
 * Receives detected-activity broadcasts from Play services and forwards one observation per
 * result to the collector. Declared non-exported in the manifest; the PendingIntent is explicit.
 */
class ActivityUpdatesReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ActivitySource.ACTION) return
        if (!ActivityRecognitionResult.hasResult(intent)) return
        val result = ActivityRecognitionResult.extractResult(intent) ?: return
        val probable = result.mostProbableActivity
        val candidates = JSONArray()
        result.probableActivities.forEach {
            candidates.put(
                JSONObject()
                    .put("activity", ActivitySource.name(it.type))
                    .put("confidence", it.confidence)
            )
        }
        val decided = probable.confidence >= ActivitySource.CONFIDENCE_THRESHOLD
        val values = JSONObject()
            .put("mostProbableActivity", ActivitySource.name(probable.type))
            .put("confidence", probable.confidence)
            .put("stationary", decided && probable.type == DetectedActivity.STILL)
            .put("decided", decided)
            .put("candidates", candidates)
        val sample = StateSample(
            stream = ActivitySource.ACTIVITY,
            values = values,
            text = "${ActivitySource.name(probable.type)} (${probable.confidence}%)",
            unit = "category",
            eventTimeUtcMillis = result.time,
            monotonicTimeNanos = result.elapsedRealtimeMillis * 1_000_000L,
            source = "activity_recognition",
            quality = JSONObject().put("confidenceThreshold", ActivitySource.CONFIDENCE_THRESHOLD)
        )
        try {
            CollectionRuntime.get(context.applicationContext).acceptStateSample(sample)
        } catch (e: Exception) {
            android.util.Log.w("ActivityUpdates", "Dropped activity sample", e)
        }
    }
}
