package com.example.healthdatacollector

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import com.example.healthdatacollector.background.*
import com.example.healthdatacollector.feature.auth.AuthScreen
import com.example.healthdatacollector.feature.auth.ParticipantEnrollmentRepository
import com.example.healthdatacollector.feature.dashboard.DashboardScreen
import com.google.firebase.auth.FirebaseAuth
import com.example.healthdatacollector.watch.DirectWatchJobs
import com.example.healthdatacollector.health.HealthJobs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class MainActivity: ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val collector = CollectionRuntime.get(applicationContext)
        setContent {
            MaterialTheme {
                val auth = remember { FirebaseAuth.getInstance() }
                val enrollment = remember { ParticipantEnrollmentRepository() }
                val scope = rememberCoroutineScope()
                var ready by remember { mutableStateOf(false) }
                var uid by remember { mutableStateOf<String?>(null) }
                var boundUid by remember { mutableStateOf<String?>(null) }
                var pid by remember { mutableStateOf<String?>(null) }
                var error by remember { mutableStateOf<String?>(null) }
                var retry by remember { mutableStateOf(0) }
                DisposableEffect(auth) {
                    val listener = FirebaseAuth.AuthStateListener { a ->
                        val next = a.currentUser?.uid
                        if (!ready || uid != next) {
                            val prior = SessionGate.read(applicationContext)
                            if (prior != null && prior.uid != next) {
                                CollectionService.stop(this@MainActivity)
                                com.example.healthdatacollector.watch.PhoneWatchPrivacy.stopForBoundAccount(applicationContext)
                    collector.cloud.clearEnrollment()
                    DirectWatchJobs.cancel(applicationContext)
                    HealthJobs.cancel(applicationContext)
                                collector.rows.forEach { collector.toggle(it.id, false) }
                            }
                            uid = next; boundUid = null; pid = null; error = null
                        }
                        ready = true
                    }
                    auth.addAuthStateListener(listener)
                    onDispose { auth.removeAuthStateListener(listener) }
                }
                DisposableEffect(ready, uid, retry) {
                    var active = true
                    val expected = uid
                    if (ready && expected != null) {
                        boundUid = null; pid = null; error = null
                        fun bind(value: String) {
                            if (active && auth.currentUser?.uid == expected) {
                                try {
                                    collector.cloud.bindEnrollment(expected, value)
                                    DirectWatchJobs.install(applicationContext)
                                    HealthJobs.install(applicationContext)
                                    pid = value; boundUid = expected
                                } catch (e: Exception) { error = "Could not restore session. Retry." }
                            }
                        }
                        val saved = SessionGate.read(applicationContext)
                        if (saved?.uid == expected) bind(saved.pid)
                        else enrollment.enroll("1.0").addOnSuccessListener { bind(it) }
                            .addOnFailureListener { e ->
                                if (active && auth.currentUser?.uid == expected) {
                                    android.util.Log.e("Session", "Enrollment failed", e)
                                    error = "Signed in, but enrollment needs a connection. Retry."
                                }
                            }
                    }
                    onDispose { active = false }
                }
                val logout: () -> Unit = {
                    CollectionService.stop(this@MainActivity)
                    com.example.healthdatacollector.watch.PhoneWatchPrivacy.stopForBoundAccount(applicationContext)
                    collector.cloud.clearEnrollment()
                    DirectWatchJobs.cancel(applicationContext)
                    HealthJobs.cancel(applicationContext)
                    collector.rows.forEach { collector.toggle(it.id, false) }
                    boundUid = null; pid = null
                    auth.signOut()
                    scope.launch {
                        try { CredentialManager.create(this@MainActivity).clearCredentialState(ClearCredentialStateRequest()) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { android.util.Log.w("Session", "Provider cleanup failed; Firebase signed out", e) }
                    }
                }
                when {
                    ready && uid == null -> AuthScreen(this@MainActivity, onSignedIn = { })
                    ready && boundUid == uid && uid != null && pid != null -> DashboardScreen(collector, uid!!, logout)
                    else -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            if (error == null) CircularProgressIndicator()
                            Text(error ?: "Restoring account and participant…")
                            if (error != null) Button(onClick = { retry++ }) { Text("Retry") }
                            if (uid != null) TextButton(onClick = logout) { Text("Logout") }
                        }
                    }
                }
            }
        }
    }
    // Sensor lifetime is owned by CollectionService, never Activity callbacks.
}
