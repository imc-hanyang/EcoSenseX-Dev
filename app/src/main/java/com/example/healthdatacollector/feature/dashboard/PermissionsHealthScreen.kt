package com.example.healthdatacollector.feature.dashboard

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun PermissionsHealthScreen(uid: String, onBack: () -> Unit) {
    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            TextButton(onClick = onBack) { Text("Back to collection") }
            Text("Permissions and Samsung Health", style = MaterialTheme.typography.headlineSmall)
            Text("Imported records are not a live watch sensor feed. Check each measurement timestamp.",
                style = MaterialTheme.typography.bodySmall)
            PermissionsHealthPanel(uid)
        }
    }
}
