package com.example.healthdatacollector.feature.debug

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.healthdatacollector.agent.AgentPrefs
import com.example.healthdatacollector.agent.AgentRuntime
import com.example.healthdatacollector.agent.Settings

/**
 * Testbed debug screen (Test plan, sections 1 to 4): pick the setting (0 to 5) and device tier,
 * check contract/rule/model versions, tap "Mark" right before a pickup or alarm (wake-up delay),
 * run the 1,000-call forecaster timing loop, and force a contract report.
 */
@Composable
fun DebugDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    var setting by remember { mutableIntStateOf(AgentPrefs.setting(context)) }
    var tier by remember { mutableStateOf(AgentPrefs.tier(context)) }
    var timing by remember { mutableStateOf("") }
    val ui = AgentRuntime.ui
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth(0.95f).fillMaxHeight(0.9f), shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("AgentSense testbed", style = MaterialTheme.typography.titleLarge)
                Text(ui.versions.ifEmpty { "Agent not running (start collection)." }, style = MaterialTheme.typography.bodySmall)
                Text("Setting", style = MaterialTheme.typography.titleSmall)
                (0..5).forEach { s ->
                    Row { RadioButton(selected = setting == s, onClick = { setting = s; AgentRuntime.setSetting(context, s) })
                        Text(Settings.label(s), Modifier.padding(top = 12.dp)) }
                }
                if (setting == Settings.BASELINE) Text("Baseline: sensors stay off; only battery is logged every 15 min.",
                    style = MaterialTheme.typography.bodySmall)
                Text("Device tier", style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("top", "mid", "low").forEach { t ->
                        FilterChip(selected = tier == t, onClick = { tier = t; AgentRuntime.setTier(context, t) }, label = { Text(t) })
                    }
                }
                HorizontalDivider()
                Text("Mode ${ui.mode} · low battery ${ui.lowBattery} · thermal ${ui.thermal}", style = MaterialTheme.typography.bodySmall)
                Text("Carrying: ${ui.carrying.ifEmpty { listOf("none") }.joinToString()} · night ${ui.nightWindow}", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { AgentRuntime.mark("pickup") }) { Text("Mark pickup") }
                    OutlinedButton(onClick = { AgentRuntime.mark("alarm") }) { Text("Mark alarm") }
                }
                OutlinedButton(onClick = { timing = AgentRuntime.timingLoop() }) { Text("Run 1,000-call timing loop") }
                if (timing.isNotEmpty()) Text(timing, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { AgentRuntime.reportNow() }) { Text("Write contract report now") }
                HorizontalDivider()
                Text("Recent agent events", style = MaterialTheme.typography.titleSmall)
                AgentRuntime.recent.forEach { Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
                TextButton(onClick = onClose) { Text("Close") }
            }
        }
    }
}
