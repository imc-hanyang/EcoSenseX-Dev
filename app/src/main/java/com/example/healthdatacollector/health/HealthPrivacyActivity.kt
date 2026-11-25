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
            Text("Health records are part of this study. With your study consent, the app reads the health records stored in Health Connect on this phone, from any app or watch that writes there (for example Samsung Health or a Galaxy Watch): activity, heart, sleep, body measurements, vitals, nutrition and exercise. The first import covers up to one year back; later additions, changes and deletions are synchronised for the rest of the study, also in the background. Cycle-tracking and sexual-activity records are not read.")
            Text("Records are queued in app-private storage on the phone. With your automatic-upload consent they are sent to the study's Firebase project under your participant ID, and the local copy of each record's content is cleared after the server confirms receipt. Deleting a record at its source also deletes the uploaded copy while access remains in place.")
            Text("You can withdraw consent or revoke access in Health Connect at any time; the app then stops reading. Revoking access does not delete records already uploaded. Before participant research, the project operator must publish its identity, contact, purpose, retention, access controls and deletion process, and replace this draft disclosure with the approved policy.")
            Button(onClick={finish()}){Text("Back")}
        }}}
    }
}
