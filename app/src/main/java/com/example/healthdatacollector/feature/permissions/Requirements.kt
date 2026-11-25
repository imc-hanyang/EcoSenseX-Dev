package com.example.healthdatacollector.feature.permissions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.PowerManager
import com.example.healthdatacollector.collection.DeviceStateSources
import com.example.healthdatacollector.collection.LocalCollector
import com.example.healthdatacollector.health.HealthImporter
import com.example.healthdatacollector.settings.ConsentPreferences

enum class Requirement {
    CONSENT, EXPORT_CONSENT, HEALTH_DATA, LOCATION, BACKGROUND_LOCATION, LOCATION_SERVICES, PHYSICAL_ACTIVITY, NOTIFICATIONS, USAGE_ACCESS, BATTERY
}

data class RequirementStatus(
    val requirement: Requirement,
    val title: String,
    val why: String,
    val granted: Boolean,
    /** Shown next to a granted item, e.g. "Precise". */
    val detail: String? = null,
    /** Another requirement that must be granted first (Android asks for "all the time" after "while in use"). */
    val after: Requirement? = null,
    /** Declining this permission means not collecting these streams. Empty: it cannot be declined. */
    val optOutStreams: Set<String> = emptySet(),
    val optOutLabel: String = ""
)

/** Study consent (ConsentPreferences.COLLECTION_VERSION). */
const val COLLECTION_CONSENT_TEXT =
    "I agree to collection of this phone's sensor streams, which are all switched on by default and which I can switch off individually on the dashboard, continuing after I leave or close the app and with the screen off, with an ongoing notification and a Stop control. Device context may include battery and charging state, screen and lock state, network type, ambient light, detected physical activity, which app is in the foreground recorded as a pseudonymous identifier rather than an app name, the phone's temperature state together with this app's own processor use and storage, and how the phone is running this app (power-saving states and which permissions are granted). I also agree to collection of the health records stored in Health Connect on this phone, from any app or watch that writes there (for example Samsung Health or a Galaxy Watch): activity, heart, sleep, body measurements, vitals, nutrition and exercise, from up to one year back and continuing during the study. Continuous sensing can substantially increase battery use."

/** Automatic export consent (ConsentPreferences.EXPORT_VERSION). */
const val EXPORT_CONSENT_TEXT =
    "I agree that my collected data and health records are uploaded automatically to the study's server (Google Firebase) over Wi-Fi or mobile data, under my participant ID. After the server confirms receipt, uploaded copies may be removed from this phone. Data saved while offline waits on the phone until it can be sent."

/**
 * Everything a participant must have in place before the dashboard opens. Stream permissions are
 * required only for streams the participant has not opted out of; declining one records an opt-out.
 */
object Requirements {
    private fun granted(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** [health] is null while Health Connect is still being checked; the item then counts as not done. */
    fun evaluate(
        c: Context, uid: String, collector: LocalCollector, prefs: ConsentPreferences, health: HealthImporter.Access?
    ): List<RequirementStatus> {
        val optedOut = prefs.optedOutStreams(uid)
        fun wanted(id: String) = id !in optedOut && collector.rows.any { it.id == id && it.available }
        val list = mutableListOf<RequirementStatus>()

        list += RequirementStatus(Requirement.CONSENT, "Study consent", "Agree to the data collection described here.",
            prefs.collectionAllowed(uid))
        list += RequirementStatus(Requirement.EXPORT_CONSENT, "Automatic upload", "Agree to automatic upload to the study server.",
            prefs.exportAllowed(uid))
        if (health == null || health.applicable) {
            list += RequirementStatus(Requirement.HEALTH_DATA, "Health data",
                "Reads all health records in Health Connect, including Samsung Health and watch data, also in the background.",
                health?.complete == true,
                detail = health?.takeIf { it.complete }?.let { "${it.typeCount} types" })
        }

        if (wanted("location")) {
            val fine = granted(c, Manifest.permission.ACCESS_FINE_LOCATION)
            val coarse = granted(c, Manifest.permission.ACCESS_COARSE_LOCATION)
            list += RequirementStatus(Requirement.LOCATION, "Location",
                "Records where the phone is, to study daily movement.",
                fine || coarse, detail = if (fine) "Precise" else if (coarse) "Approximate" else null,
                optOutStreams = setOf("location"), optOutLabel = "location")
            if (Build.VERSION.SDK_INT >= 29) {
                list += RequirementStatus(Requirement.BACKGROUND_LOCATION, "Location all the time",
                    "Keeps location recording when the app is closed and after the phone restarts.",
                    granted(c, Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                    after = if (fine || coarse) null else Requirement.LOCATION,
                    optOutStreams = setOf("location"), optOutLabel = "location")
            }
            val servicesOn = try { c.getSystemService(LocationManager::class.java)?.isLocationEnabled ?: true } catch (_: Exception) { true }
            list += RequirementStatus(Requirement.LOCATION_SERVICES, "Location services on",
                "The phone's own location setting must be switched on.", servicesOn,
                optOutStreams = setOf("location"), optOutLabel = "location")
        }
        if (Build.VERSION.SDK_INT >= 29 && (wanted("steps") || wanted("activity"))) {
            list += RequirementStatus(Requirement.PHYSICAL_ACTIVITY, "Physical activity",
                "Counts steps and detects whether you are still, walking or travelling.",
                granted(c, Manifest.permission.ACTIVITY_RECOGNITION),
                optOutStreams = setOf("steps", "activity").filter { wanted(it) }.toSet(),
                optOutLabel = "steps or activity")
        }
        if (Build.VERSION.SDK_INT >= 33) {
            list += RequirementStatus(Requirement.NOTIFICATIONS, "Notifications",
                "Shows the ongoing \"collection active\" notice with its Stop button.",
                granted(c, Manifest.permission.POST_NOTIFICATIONS))
        }
        if (wanted("app_visibility")) {
            list += RequirementStatus(Requirement.USAGE_ACCESS, "Usage access",
                "Records when apps are in use, as anonymous codes, never app names.",
                DeviceStateSources.usageAccessGranted(c),
                optOutStreams = setOf("app_visibility"), optOutLabel = "app use")
        }
        val unrestricted = try {
            (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(c.packageName)
        } catch (_: Exception) { false }
        list += RequirementStatus(Requirement.BATTERY, "Battery: unrestricted",
            "Stops the phone from pausing collection to save battery, and lets it restart after the system closes it.",
            unrestricted)
        return list
    }

    fun satisfied(c: Context, uid: String, collector: LocalCollector, prefs: ConsentPreferences, health: HealthImporter.Access?): Boolean =
        evaluate(c, uid, collector, prefs, health).all { it.granted }
}
