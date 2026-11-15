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
import com.example.healthdatacollector.collection.LocalCollector
import com.example.healthdatacollector.feature.auth.AuthScreen
import com.example.healthdatacollector.feature.dashboard.DashboardScreen

class MainActivity : ComponentActivity() {
    private lateinit var collector: LocalCollector
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        collector = LocalCollector(applicationContext)
        setContent {
            MaterialTheme {
                var dashboard by remember { mutableStateOf(false) }
                if (dashboard) DashboardScreen(collector) { dashboard = false }
                else Box(Modifier.fillMaxSize()) {
                    AuthScreen(
                        activity = this@MainActivity,
                        onSignedIn = { uid ->
                            dashboard = true
                            // Update your existing navigation state to show the dashboard.
                            // Keep uid as the authenticated owner for NEW collection sessions.
                        }
                    )

                    TextButton(onClick = { dashboard = true }, modifier = Modifier
                        .align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 12.dp)) {
                        Text("Open local sensor test · no sign-in")
                    }
                }
            }
        }
    }
    override fun onPause() {
        if (::collector.isInitialized) collector.stop("App paused. Tap Start collection to resume.")
        super.onPause()
    }
    override fun onDestroy() {
        if (::collector.isInitialized) collector.close()
        super.onDestroy()
    }
}
