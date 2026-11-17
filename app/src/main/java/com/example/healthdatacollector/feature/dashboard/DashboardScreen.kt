package com.example.healthdatacollector.feature.dashboard

import android.Manifest
import android.os.Build
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.example.healthdatacollector.collection.LocalCollector
import com.example.healthdatacollector.background.CollectionService
import com.example.healthdatacollector.settings.ConsentPreferences
import java.text.DateFormat
import java.util.Date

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
    fun startService() {
        try { CollectionService.start(context); error = null }
        catch (e: Exception) { error = "Could not start collection: ${e.javaClass.simpleName}" }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (pending == "START") {
            val motion = collector.rows.any { it.enabled && it.id != "location" }
            val healthAllowed = !motion || Build.VERSION.SDK_INT < 29 ||
                context.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
            if (consent && healthAllowed) startService()
            else error = "Physical activity permission is required for background activity-sensor collection."
            starting = false
        } else pending?.let { id ->
            if (consent && collector.permitted(id)) collector.toggle(id, true) else collector.denied(id)
        }
        pending = null
    }
    fun time(t: Long?) = t?.let { DateFormat.getTimeInstance().format(Date(it)) } ?: "—"
    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            TextButton(onClick = onLogout) { Text("Logout") }
            Text("Background data collection", style = MaterialTheme.typography.headlineMedium)
            Button(onClick = { showPermissionsHealth = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Permissions & Samsung Health")
            }
            Text(if (collector.running) "Recording in foreground service" else "Collection stopped")
            Text(collector.notice)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = consent, onCheckedChange = { value ->
                    if (!value) CollectionService.stop(context)
                    try { preferences.saveCollection(uid, value); consent = value; error = null }
                    catch (e: Exception) {
                        consent = false; CollectionService.stop(context)
                        error = "Could not save consent. Retry before closing the app."
                    }
                })
                Text("I agree to selected phone sensor and location collection after leaving the app and with the screen off, with a collection notification and Stop control. Continuous sensing can substantially increase battery use. Export requires separate consent.", style = MaterialTheme.typography.bodySmall)
            }
            Button(enabled = collector.running || (consent && collector.ready && !starting && collector.rows.any { it.enabled }),
                onClick = {
                    if (collector.running) CollectionService.stop(context)
                    else {
                        val required = mutableListOf<String>()
                        if (Build.VERSION.SDK_INT >= 29 && collector.rows.any { it.enabled && it.id != "location" } &&
                            context.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED)
                            required.add(Manifest.permission.ACTIVITY_RECOGNITION)
                        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                            required.add(Manifest.permission.POST_NOTIFICATIONS)
                        if (required.isEmpty()) startService()
                        else { starting = true; pending = "START"; permission.launch(required.toTypedArray()) }
                    }
                }, modifier = Modifier.fillMaxWidth()) {
                Text(if (collector.running) "Stop collection" else "Start background collection")
            }
            Text("Select streams before starting. Stop collection before changing streams.")
            collector.rows.forEach { row ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text(row.title); Text(row.status); Text(row.reading) }
                    Switch(checked = row.enabled, enabled = consent && row.available && !collector.running && pending == null,
                        onCheckedChange = { value ->
                            if (value && !collector.permitted(row.id)) { pending = row.id; permission.launch(collector.permissions(row.id)) }
                            else collector.toggle(row.id, value)
                        })
                }
            }
            HealthSensorRows(uid)
            Text("Last local save: ${time(collector.lastSaved)}")
            Text("Local save counter: ${collector.count} (not pending-queue count)")
            Text("Storage is capped at 50 MiB; collection stops safely if the queue fills. Acknowledged automatic chunks are pruned.")
            CloudUploadPanel(collector)
            Text("Samsung Health imports and permissions are available in Permissions & Samsung Health above. Imported records are not live watch readings. Force-stop/reboot requires restarting phone collection. Prototype only.", style = MaterialTheme.typography.bodySmall)
        }
    }
}
