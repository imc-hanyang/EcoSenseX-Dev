package com.example.healthdatacollector.health

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class HealthPrivacyActivity:ComponentActivity() {
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {MaterialTheme {Column(Modifier.fillMaxSize().systemBarsPadding().padding(24.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(16.dp)) {
            Text("Health-data permission explanation",style=MaterialTheme.typography.headlineSmall)
            Text("Prototype disclosure — not an approved research privacy policy.")
            Text("With your separate agreement, this app reads the Samsung Health records you select from Health Connect: heart rate, steps, sleep stages and exercise-session summaries. Initial import covers the preceding seven days; later updates and source deletions are synchronized while access remains valid. Device metadata may identify a phone or watch; Samsung Health is the source app, not proof every record originated on the watch.")
            Text("Health records are queued in app-private local storage. Only when both health export and general cloud-export consent are on may they be sent to this app's configured Firebase project under your participant identity. Local payloads are cleared after server acknowledgement; identifier/checkpoint metadata remains. Source deletions remove mirrored cloud parts when import/export access remains permitted. Permission revocation does not itself erase previously uploaded records.")
            Text("You can disable importing/exporting here or revoke permissions in Health Connect. Logout stops future session work. Already submitted requests may finish. Local storage has no extra app-level encryption. Uninstalling does not delete Firebase records. Before participant research, the project operator must publish its identity, contact, purpose, retention, access controls and deletion process, and replace this draft disclosure with the approved policy also supplied to the app store.")
            Button(onClick={finish()}){Text("Back")}
        }}}
    }
}
