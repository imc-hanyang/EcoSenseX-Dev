package com.example.healthdatacollector.feature.dashboard

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.healthdatacollector.background.CollectionService
import com.example.healthdatacollector.collection.DeviceStateSources
import com.example.healthdatacollector.collection.LocalCollector
import com.example.healthdatacollector.collection.StreamRow
import com.example.healthdatacollector.settings.ConsentPreferences
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private data class StreamGroup(val title: String, val caption: String, val ids: List<String>)

/** Grouping is presentational only; the collector still owns the single list of streams. */
private val STREAM_GROUPS = listOf(
    StreamGroup(
        "Phone sensors",
        "Measurements from this phone's own sensors.",
        listOf("steps", "location", "accelerometer", "gyroscope")
    ),
    StreamGroup(
        "Device context",
        "Low-rate signals describing the phone's state. They explain when sensing is interrupted; they are not health measurements.",
        listOf("activity", "light", "battery", "screen", "network", "app_visibility")
    )
)

private val STREAM_NOTES = mapOf(
    "steps" to "Cumulative counter with baseline and reset handling, not a daily total.",
    "location" to "Best permitted provider; reported accuracy is preserved.",
    "accelerometer" to "Decimated to at most five saved samples per second.",
    "gyroscope" to "Decimated to at most five saved samples per second.",
    "activity" to "Detected activity from Play services, about once a minute.",
    "light" to "Ambient illuminance in lux, at least once a minute.",
    "battery" to "Level, charging, power-save mode and battery temperature.",
    "screen" to "Screen on/off and lock state only. No screen contents are read.",
    "network" to "Connection type only. No addresses, network names or traffic.",
    "app_visibility" to "Pseudonymous identifier of the foreground app, never its name."
)

/** Distinguishes waiting, permission, unavailable and error states instead of styling them alike. */
@Composable
private fun statusColor(row: StreamRow): Color = when {
    !row.available -> MaterialTheme.colorScheme.onSurfaceVariant
    row.status.startsWith("Permission") || row.status.startsWith("Could not") ||
        row.status.startsWith("Source unavailable") -> MaterialTheme.colorScheme.error
    row.status.startsWith("Recording") -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun mib(value: Long): String = String.format(Locale.US, "%.1f MiB", value / 1_048_576.0)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(collector: LocalCollector, uid: String, onLogout: () -> Unit) {
    val context = LocalContext.current
    var showPermissionsHealth by remember(uid) { mutableStateOf(false) }
    if (showPermissionsHealth) {
        PermissionsHealthScreen(uid) { showPermissionsHealth = false }
        return
    }
    val preferences = remember { ConsentPreferences(context.applicationContext) }
    var consent by remember(uid) { mutableStateOf(preferences.collectionAllowed(uid)) }
    var error by remember(uid) { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<String?>(null) }
    var starting by remember { mutableStateOf(false) }
    var optedOut by remember(uid) { mutableStateOf(preferences.optedOutStreams(uid)) }
    // Ask for missing permissions once per visit, so a refusal is not answered with a loop of dialogs.
    var autoAsked by remember(uid) { mutableStateOf(false) }

    fun setOptOut(id: String, out: Boolean) {
        val next = if (out) optedOut + id else optedOut - id
        try { preferences.saveOptedOutStreams(uid, next); optedOut = next }
        catch (e: Exception) { error = "Could not save your stream choice. It applies until the app restarts." }
    }

    /** Streams the participant has not switched off and the device can provide. */
    fun wantedRows() = collector.rows.filter { it.available && it.id !in optedOut }

    fun startService() {
        try { CollectionService.start(context); error = null }
        catch (e: Exception) { error = "Could not start collection: ${e.javaClass.simpleName}" }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (pending == "AUTO") {
            // Switch on what is now permitted; show the rest as needing permission.
            wantedRows().filter { !it.enabled }.forEach { row ->
                if (consent && collector.permitted(row.id)) collector.toggle(row.id, true) else collector.denied(row.id)
            }
        } else if (pending == "START") {
            val recognition = collector.needsActivityRecognition()
            val healthAllowed = !recognition || Build.VERSION.SDK_INT < 29 ||
                context.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
            if (consent && healthAllowed) startService()
            else error = "Physical activity permission is required for step and activity collection."
            starting = false
        } else pending?.let { id ->
            if (consent && collector.permitted(id)) collector.toggle(id, true) else collector.denied(id)
        }
        pending = null
    }
    val usageAccess = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val id = pending
        pending = null
        if (id != null) {
            if (consent && collector.permitted(id)) collector.toggle(id, true) else collector.denied(id)
        }
    }

    /**
     * Default-on: once consent is given, switch on every available stream the participant has not
     * opted out of. Runtime permissions are requested together; usage access (foreground app) is
     * granted in Settings, so that row waits for the participant to tap it.
     */
    fun autoEnable() {
        if (!consent || !collector.ready || collector.running || pending != null) return
        val wanted = wantedRows()
        wanted.filter { !it.enabled && collector.permitted(it.id) }.forEach { collector.toggle(it.id, true) }
        wanted.filter { !it.enabled && collector.needsSpecialAccess(it.id) && !collector.permitted(it.id) }
            .forEach { collector.denied(it.id) }
        val missing = wanted.filter { !collector.permitted(it.id) && !collector.needsSpecialAccess(it.id) }
            .flatMap { collector.permissions(it.id).toList() }.toMutableSet()
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        if (missing.isNotEmpty() && !autoAsked) {
            autoAsked = true
            pending = "AUTO"
            permission.launch(missing.toTypedArray())
        }
    }
    LaunchedEffect(uid, consent, collector.ready, collector.running) { autoEnable() }

    fun time(t: Long?) = t?.let { DateFormat.getTimeInstance().format(Date(it)) } ?: "—"

    val enabledCount = collector.rows.count { it.enabled }
    val recordingCount = collector.rows.count { it.enabled && it.status.startsWith("Recording") }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Health Data Collector") },
                actions = { TextButton(onClick = onLogout) { Text("Logout") } }
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {

            // ---------------------------------------------------------- status
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        if (collector.running) "Recording" else "Stopped",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = if (collector.running) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        if (collector.running) "$recordingCount of $enabledCount selected stream(s) reporting"
                        else "$enabledCount stream(s) selected",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(collector.notice, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            error?.let {
                Card(
                    Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Text(it, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer)
                }
            }

            // --------------------------------------------------------- consent
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
                    Checkbox(checked = consent, onCheckedChange = { value ->
                        if (!value) CollectionService.stop(context)
                        try { preferences.saveCollection(uid, value); consent = value; error = null }
                        catch (e: Exception) {
                            consent = false; CollectionService.stop(context)
                            error = "Could not save consent. Retry before closing the app."
                        }
                    })
                    Column(Modifier.padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Collection consent", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "I agree to collection of the streams below, which are all switched on by default and which I can switch off individually at any time, continuing after I leave the app and with the screen off, with an ongoing notification and a Stop control. Device context may include battery and charging state, screen and lock state, network type, ambient light, detected physical activity, and which app is in the foreground recorded as a pseudonymous identifier rather than an app name. Continuous sensing can substantially increase battery use. Export requires separate consent.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // ----------------------------------------------------- primary action
            Button(
                enabled = collector.running ||
                    (consent && collector.ready && !starting && collector.rows.any { it.enabled }),
                onClick = {
                    if (collector.running) CollectionService.stop(context)
                    else {
                        val required = mutableListOf<String>()
                        if (Build.VERSION.SDK_INT >= 29 && collector.needsActivityRecognition() &&
                            context.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED)
                            required.add(Manifest.permission.ACTIVITY_RECOGNITION)
                        if (Build.VERSION.SDK_INT >= 33 &&
                            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                            required.add(Manifest.permission.POST_NOTIFICATIONS)
                        if (required.isEmpty()) startService()
                        else { starting = true; pending = "START"; permission.launch(required.toTypedArray()) }
                    }
                },
                modifier = Modifier.fillMaxWidth().height(52.dp)
            ) { Text(if (collector.running) "Stop collection" else "Start background collection") }

            OutlinedButton(onClick = { showPermissionsHealth = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Permissions & Samsung Health")
            }

            // --------------------------------------------------------- streams
            Text(
                if (collector.running) "Stop collection before changing the selected streams."
                else "All available streams are on by default. Switch off any you don't want; your choice is remembered.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            STREAM_GROUPS.forEach { group ->
                val rows = group.ids.mapNotNull { id -> collector.rows.firstOrNull { it.id == id } }
                if (rows.isEmpty()) return@forEach
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(vertical = 12.dp)) {
                        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(group.title, style = MaterialTheme.typography.titleMedium)
                            Text(group.caption, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.height(4.dp))
                        rows.forEachIndexed { index, row ->
                            if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                            StreamRowItem(
                                row = row,
                                note = STREAM_NOTES[row.id],
                                savedAt = time(row.savedAt),
                                statusTint = statusColor(row),
                                toggleEnabled = consent && row.available && !collector.running && pending == null,
                                onToggle = { value ->
                                    // Switching a stream back on withdraws the opt-out.
                                    if (value && row.id in optedOut) setOptOut(row.id, false)
                                    when {
                                        !value -> { setOptOut(row.id, true); collector.toggle(row.id, false) }
                                        collector.needsSpecialAccess(row.id) && !collector.permitted(row.id) -> {
                                            pending = row.id
                                            try { usageAccess.launch(DeviceStateSources.usageAccessSettings()) }
                                            catch (e: Exception) {
                                                pending = null
                                                error = "This device has no usage access settings screen, so foreground-app collection is unavailable."
                                            }
                                        }
                                        !collector.permitted(row.id) -> {
                                            pending = row.id
                                            permission.launch(collector.permissions(row.id))
                                        }
                                        else -> collector.toggle(row.id, value)
                                    }
                                }
                            )
                        }
                    }
                }
            }

            // ----------------------------------------------------------- agent
            AgentCard(collecting = collector.running)

            // --------------------------------------------------------- storage
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Local storage", style = MaterialTheme.typography.titleMedium)
                    val limit = LocalCollector.STORAGE_LIMIT_BYTES
                    val fraction = (collector.bytes.toFloat() / limit.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    Text("${mib(collector.bytes)} of ${mib(limit)} used",
                        style = MaterialTheme.typography.bodyMedium)
                    Text("Last local save: ${time(collector.lastSaved)}",
                        style = MaterialTheme.typography.bodySmall)
                    Text("Local save counter: ${collector.count}. This counts writes, not the pending upload queue.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("Collection stops safely if this limit is reached. Acknowledged automatic chunks are pruned.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            // ---------------------------------------------------------- export
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) { CloudUploadPanel(collector) }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) { HealthSensorRows(uid) }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) { DirectWatchCard(uid) }
            }

            Text(
                "Imported Samsung Health records are not live watch readings. Force-stop or reboot requires restarting phone collection from this screen. Development prototype.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun StreamRowItem(
    row: StreamRow,
    note: String?,
    savedAt: String,
    statusTint: Color,
    toggleEnabled: Boolean,
    onToggle: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(row.title, style = MaterialTheme.typography.titleSmall)
            Text(
                if (row.available) row.status else "Not available on this device",
                style = MaterialTheme.typography.bodySmall,
                color = statusTint
            )
            // Never render a synthetic value: the collector reports "no reading yet" itself.
            Text(row.reading, style = MaterialTheme.typography.bodyMedium)
            if (row.savedAt != null) {
                Text("Last saved $savedAt", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            note?.let {
                Text(it, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = row.enabled, enabled = toggleEnabled, onCheckedChange = onToggle)
    }
}
