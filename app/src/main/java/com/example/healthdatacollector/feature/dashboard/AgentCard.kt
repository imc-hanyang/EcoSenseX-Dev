package com.example.healthdatacollector.feature.dashboard

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.example.healthdatacollector.agent.AgentMode
import com.example.healthdatacollector.agent.AgentRuntime
import java.util.Locale

private val MODE_TEXT = linkedMapOf(
    AgentMode.SHADOW to ("Shadow" to "Predicts and logs every decision, but never acts."),
    AgentMode.SAFE to ("Safe actions" to "May restart silent streams, adjust sampling and defer or flush uploads."),
    AgentMode.FULL to ("Full" to "Also sends optional requests to the participant: at most the contract's daily limit, during the day, only while the phone is in use.")
)

@Composable
fun AgentCard(collecting: Boolean) {
    val context = LocalContext.current
    LaunchedEffect(collecting) { if (!collecting) AgentRuntime.prime(context) }
    val ui = AgentRuntime.ui

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("AgentSense", style = MaterialTheme.typography.titleMedium)
            Text(
                "Every 15 minutes the agent estimates the risk that all streams go silent, and decides whether to act within the study contract. It sees timestamps for sensor streams and values only for battery, screen and network state.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (ui.contractStatus.isNotBlank()) {
                Text("Contract: ${ui.contractStatus}", style = MaterialTheme.typography.labelMedium,
                    color = if (ui.contractStatus.contains("DRAFT", ignoreCase = true)) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            AgentRuntime.problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }

            Text("Mode", style = MaterialTheme.typography.titleSmall)
            MODE_TEXT.forEach { (mode, text) ->
                Row(
                    Modifier.fillMaxWidth()
                        .selectable(selected = ui.mode == mode, role = Role.RadioButton,
                            onClick = { AgentRuntime.setMode(context, mode) })
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    RadioButton(selected = ui.mode == mode, onClick = null)
                    Column(Modifier.padding(start = 8.dp)) {
                        Text(text.first, style = MaterialTheme.typography.bodyMedium)
                        Text(text.second, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            HorizontalDivider()
            if (!collecting || !AgentRuntime.running) {
                Text("The agent runs only while collection is recording.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text(ui.windowLabel, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                ui.risk?.let { r ->
                    Text(
                        String.format(Locale.US, "Gap risk %.3f%%%s", r * 100, if (ui.highRisk) " · high risk" else ""),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (ui.highRisk) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                    )
                }
                Text("Decision: ${ui.decision}", style = MaterialTheme.typography.bodyMedium)
                Text(ui.reason, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (ui.matchedRules.isNotEmpty()) {
                    Text("Strongest matched rules: ${ui.matchedRules.joinToString()}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("In effect: ${ui.effects}", style = MaterialTheme.typography.bodySmall)
            }
            Text(
                "Today: ${ui.decisionsToday} decisions · ${ui.actionsToday} actions · ${ui.holdbacksToday} holdbacks · ${ui.requestsToday}/${ui.requestsMax} participant requests",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
