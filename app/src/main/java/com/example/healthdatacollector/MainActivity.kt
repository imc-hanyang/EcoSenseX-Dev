package com.example.healthdatacollector

import android.content.Intent
import android.os.Bundle
import com.example.healthdatacollector.assistant.HelpDesk
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.healthdatacollector.background.*
import com.example.healthdatacollector.feature.auth.AuthScreen
import com.example.healthdatacollector.feature.auth.ParticipantEnrollmentRepository
import com.example.healthdatacollector.feature.permissions.ParticipantHome
import com.google.firebase.auth.FirebaseAuth
import com.example.healthdatacollector.health.HealthJobs

class MainActivity: ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val collector = CollectionRuntime.get(applicationContext)
        intent?.getStringExtra(HelpDesk.EXTRA_HELP_ISSUE)?.let { HelpDesk.openRequest.value = it }
        // The direct-watch module was removed (2026-11-18): cancel its jobs left by earlier installs.
        androidx.work.WorkManager.getInstance(applicationContext).cancelAllWorkByTag("direct-watch-jobs")
        setContent {
            MaterialTheme {
                val auth = remember { FirebaseAuth.getInstance() }
                val enrollment = remember { ParticipantEnrollmentRepository() }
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
                    collector.cloud.clearEnrollment()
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
                                } catch (e: Exception) {
                                    android.util.Log.e("Session", "Binding participant $value failed", e)
                                    error = "Could not restore session (${e.javaClass.simpleName}: ${e.message ?: "no detail"}). Retry."
                                    return
                                }
                                // Health Connect jobs are not required to enter the app; a failure
                                // here must not block sign-in. They are installed again later.
                                try { HealthJobs.install(applicationContext) }
                                catch (e: Exception) { android.util.Log.w("Session", "Health jobs not installed", e) }
                                pid = value; boundUid = expected
                            }
                        }
                        val saved = SessionGate.read(applicationContext)
                        if (saved?.uid == expected) bind(saved.pid)
                        else enrollment.enroll(try { packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown" } catch (_: Exception) { "unknown" }).addOnSuccessListener { bind(it) }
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
                    collector.cloud.clearEnrollment()
                    HealthJobs.cancel(applicationContext)
                    collector.rows.forEach { collector.toggle(it.id, false) }
                    boundUid = null; pid = null
                    auth.signOut()
                }
                when {
                    ready && uid == null -> AuthScreen(onSignedIn = { })
                    ready && boundUid == uid && uid != null && pid != null -> ParticipantHome(collector, uid!!, logout)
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
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(HelpDesk.EXTRA_HELP_ISSUE)?.let { HelpDesk.openRequest.value = it }
    }
    // Sensor lifetime is owned by CollectionService, never Activity callbacks.
}
