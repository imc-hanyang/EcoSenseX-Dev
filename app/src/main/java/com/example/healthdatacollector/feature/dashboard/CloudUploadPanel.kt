package com.example.healthdatacollector.feature.dashboard

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.example.healthdatacollector.collection.LocalCollector

@Composable
fun CloudUploadPanel(collector: LocalCollector) {
    val cloud = collector.cloud
    Column {
        Text("Automatic export", style = MaterialTheme.typography.titleSmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = cloud.consent, onCheckedChange = { cloud.updateConsent(it) })
            Text("Automatically upload my saved and newly collected account-owned observations to this Firebase project over Wi-Fi or mobile data. After server acknowledgement, new automatic chunks may be removed from this phone.", style = MaterialTheme.typography.bodySmall)
        }
        Text(cloud.status, style = MaterialTheme.typography.bodySmall)
        Button(enabled = cloud.consent, onClick = { cloud.uploadCompleted() }, modifier = Modifier.fillMaxWidth()) {
            Text("Sync now / retry after fixing errors")
        }
        Text("Offline data stays queued. Already submitted writes may still finish after export is switched off.", style = MaterialTheme.typography.bodySmall)
    }
}
