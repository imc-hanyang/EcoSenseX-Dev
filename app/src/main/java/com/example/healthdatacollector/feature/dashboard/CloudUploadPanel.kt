package com.example.healthdatacollector.feature.dashboard

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.healthdatacollector.collection.LocalCollector

/** Upload status. Consent to automatic upload is given and withdrawn on the Permissions page. */
@Composable
fun CloudUploadPanel(collector: LocalCollector) {
    val cloud = collector.cloud
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Automatic upload", style = MaterialTheme.typography.titleMedium)
        Text(if (cloud.consent) "On" else "Off — change it on the Permissions page",
            style = MaterialTheme.typography.bodyMedium)
        Text(cloud.status, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(enabled = cloud.consent, onClick = { cloud.uploadCompleted() }, modifier = Modifier.fillMaxWidth()) {
            Text("Sync now")
        }
        Text("Data is uploaded about once an hour and when the phone is back online; on low battery it waits for Wi-Fi or charging. Offline data stays queued on the phone and is sent when a connection is available.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
