package com.example.healthdatacollector.feature.dashboard

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.healthdatacollector.collection.LocalCollector
import java.text.DateFormat
import java.util.Date

@Composable
fun DashboardScreen(collector: LocalCollector, onBack: () -> Unit) {
    var consent by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<String?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        pending?.let { id ->
            if (collector.permitted(id)) collector.toggle(id, true) else collector.denied(id)
        }
        pending = null
    }
    fun time(value: Long?): String = value?.let { DateFormat.getTimeInstance().format(Date(it)) } ?: "—"
    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            TextButton(onClick = { collector.stop(); onBack() }) { Text("Back to sign in") }
            Text("Data collection", style = MaterialTheme.typography.headlineMedium)
            Text("Local device test", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceVariant) {
                Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (collector.running) "Collection active" else "Collection stopped", style = MaterialTheme.typography.titleMedium)
                    Text(collector.notice, style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { if (collector.running) collector.stop() else collector.start() },
                        enabled = collector.running || (consent && collector.ready && collector.rows.any { it.enabled }),
                        modifier = Modifier.fillMaxWidth()) {
                        Text(if (collector.running) "Stop collection" else "Start collection")
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = consent, onCheckedChange = {
                    consent = it
                    if (!it) collector.stop("Local test consent withdrawn. Collection stopped.")
                })
                Text("I agree to save selected sensor data on this device for this local test. Collection stops when I leave the app.", style = MaterialTheme.typography.bodySmall)
            }
            Text("Phone sensors", style = MaterialTheme.typography.titleSmall)
            collector.rows.forEach { row ->
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(row.title, style = MaterialTheme.typography.titleMedium)
                            Text(if (row.available) row.status else "Sensor unavailable", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = row.enabled, enabled = consent && row.available && pending == null,
                            onCheckedChange = { enabled ->
                                if (enabled && !collector.permitted(row.id)) {
                                    pending = row.id; permission.launch(collector.permissions(row.id))
                                } else collector.toggle(row.id, enabled)
                            })
                    }
                    Text(row.reading, style = MaterialTheme.typography.bodyMedium)
                    row.savedAt?.let { Text("Saved ${time(it)}", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    HorizontalDivider(Modifier.padding(top = 12.dp))
                }
            }
            Text("Health records", style = MaterialTheme.typography.titleSmall)
            Text("Heart rate and skin temperature: not connected. No Health Connect records are read in this version.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Local storage", style = MaterialTheme.typography.titleSmall)
            StorageLine("Saved records", collector.count.toString())
            StorageLine("Storage used", String.format(java.util.Locale.US, "%.1f KB / 50 MB", collector.bytes / 1024.0))
            StorageLine("Last saved", time(collector.lastSaved))
            Text("No cloud upload. App-private storage without additional app-level encryption. Do not use for participant research yet.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun StorageLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
