package com.example.healthdatacollector.feature.dashboard

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.healthdatacollector.agent.AgentRuntime
import com.example.healthdatacollector.agent.Settings
import com.example.healthdatacollector.feature.debug.DebugDialog
import com.example.healthdatacollector.ui.AppLogo
import java.util.Locale

/**
 * Read-only view of the EcoSenseX v2 agent. Tapping the logo 7 times opens the testbed debug
 * screen (setting 0-5, device tier, mark button, timing loop); participants never need it.
 */
@Composable
fun AgentCard(collecting: Boolean) {
    val ui = AgentRuntime.ui
    var taps by remember { mutableIntStateOf(0) }
    var lastTap by remember { mutableLongStateOf(0L) }
    var debug by remember { mutableStateOf(false) }
    if (debug) DebugDialog(onClose = { debug = false })

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AppLogo(size = 28.dp, modifier = Modifier.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                    val now = System.currentTimeMillis()
                    taps = if (now - lastTap < 1500) taps + 1 else 1
                    lastTap = now
                    if (taps >= 7) { taps = 0; debug = true }
                })
                Text("EcoSenseX agent", style = MaterialTheme.typography.titleMedium)
            }
            Text("Saves battery while your phone rests and keeps collection running: it slows sensors when the phone is still, " +
                "pauses heavy sensors if the phone gets hot, and fixes stopped sensors. Occasionally it may ask you to check a setting.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            AgentRuntime.problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            HorizontalDivider()
            if (!collecting || !AgentRuntime.running) {
                Text("The agent runs only while collection is recording.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                val mode = when (ui.mode) { "idle" -> "Resting (sensors slowed)"; "sleep" -> "Night (sensors slowed)"; else -> "Active (normal rates)" }
                Text(mode + (if (ui.lowBattery) " · battery saving" else "") + (if (ui.thermal != "normal") " · cooling down" else ""),
                    style = MaterialTheme.typography.bodyLarge)
                Text(ui.forecast, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                ui.risk?.let { r ->
                    Text(String.format(Locale.US, "Gap risk %.1f%%%s", r * 100, if (ui.alert) " · alert" else ""),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (ui.alert) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                }
                if (ui.reasons.isNotEmpty()) Text("Why: ${ui.reasons.joinToString(" ")}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Last decision: ${ui.decision}", style = MaterialTheme.typography.bodyMedium)
                if (ui.reason.isNotEmpty()) Text(ui.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text("Today: ${ui.actionsToday} actions · ${ui.notificationsToday} requests" +
                if (ui.setting != Settings.FULL_AGENT) " · test setting ${ui.setting}" else "",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
