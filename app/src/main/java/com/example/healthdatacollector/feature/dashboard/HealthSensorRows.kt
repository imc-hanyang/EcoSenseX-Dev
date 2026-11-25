package com.example.healthdatacollector.feature.dashboard

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.example.healthdatacollector.background.SessionGate
import com.example.healthdatacollector.health.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

private fun Context.healthRowsActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.healthRowsActivity()
    else -> null
}

/**
 * Health Connect records: part of the study, permissions handled on the setup screen. Shows the
 * newest imported record of every type that has data, plus import and export status.
 */
@Composable
fun HealthSensorRows(uid: String) {
    val context = LocalContext.current
    val app = context.applicationContext
    val activity = remember(context) { context.healthRowsActivity() }
    val scope = rememberCoroutineScope()
    var resumed by remember { mutableStateOf(activity?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true) }
    var latest by remember(uid) { mutableStateOf(emptyList<Triple<String, Long, String>>()) }
    var status by remember(uid) { mutableStateOf("Checking health import…") }
    var importing by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }

    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumed = true
            if (event == Lifecycle.Event.ON_PAUSE) resumed = false
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }
    LaunchedEffect(uid, resumed, refresh) {
        while (resumed) {
            try {
                val snapshot = withContext(Dispatchers.IO) {
                    HealthStore(app).use { store ->
                        store.latest(uid) to "${store.status(uid)}\nWaiting for upload: ${store.pendingCount(uid)} document(s)"
                    }
                }
                latest = snapshot.first; status = snapshot.second
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { status = "Cannot read health status: ${e.javaClass.simpleName}" }
            delay(10_000L)
        }
    }

    fun time(t: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(t))

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Health records", style = MaterialTheme.typography.titleMedium)
        Text("Imported from Health Connect (Samsung Health, watch and other apps). Records are synced, not live, and can arrive with a delay.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (latest.isEmpty()) {
            Text("No health records imported yet.", style = MaterialTheme.typography.bodyMedium)
        } else {
            latest.forEach { (type, at, summary) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(HealthTypes.label(type), style = MaterialTheme.typography.bodyMedium)
                        Text(time(at), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(summary, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(
            enabled = !importing,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val s = SessionGate.read(app) ?: return@OutlinedButton
                importing = true
                scope.launch {
                    try { HealthImporter.run(app, s) { resumed }; HealthJobs.requestExport(app) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { status = "Health import paused: ${e.message ?: e.javaClass.simpleName}" }
                    finally { importing = false; refresh++ }
                }
            }
        ) { Text(if (importing) "Importing health records…" else "Import health records now") }
    }
}
