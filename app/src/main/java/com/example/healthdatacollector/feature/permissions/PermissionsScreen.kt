package com.example.healthdatacollector.feature.permissions

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.example.healthdatacollector.background.CollectionService
import com.example.healthdatacollector.collection.DeviceStateSources
import com.example.healthdatacollector.collection.LocalCollector
import com.example.healthdatacollector.feature.dashboard.DashboardScreen
import com.example.healthdatacollector.background.SessionGate
import com.example.healthdatacollector.health.HealthImporter
import com.example.healthdatacollector.health.HealthJobs
import com.example.healthdatacollector.settings.ConsentPreferences
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import kotlinx.coroutines.launch

private fun Context.findActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Calls [onResume] every time the activity comes back, e.g. from a Settings page. */
@Composable
private fun OnResume(onResume: () -> Unit) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val latest by rememberUpdatedState(onResume)
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) latest() }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }
}

/**
 * Signed-in, enrolled participant: the setup screen until every requirement is met, then the
 * dashboard. Re-checked on every resume, so a permission revoked in Settings brings setup back.
 */
@Composable
fun ParticipantHome(collector: LocalCollector, uid: String, onLogout: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val prefs = remember { ConsentPreferences(app) }
    // null until the first check (Health Connect is queried asynchronously) has finished.
    var showSetup by remember(uid) { mutableStateOf<Boolean?>(null) }
    var checks by remember { mutableStateOf(0) }
    OnResume { checks++ }
    LaunchedEffect(uid, checks) {
        val ok = Requirements.satisfied(app, uid, collector, prefs, HealthImporter.access(app))
        if (!ok) showSetup = true else if (showSetup == null) showSetup = false
    }
    when (showSetup) {
        null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        true -> PermissionsScreen(collector, uid, gating = true, onDone = { showSetup = false }, onLogout = onLogout)
        false -> DashboardScreen(collector, uid, onLogout)
    }
}

/**
 * Consent and permissions. [gating]: the setup screen shown before the dashboard; otherwise the
 * same checklist opened from the dashboard, plus the optional Samsung Health section.
 * A granted item shows a check and no button; a missing one shows exactly one way to fix it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PermissionsScreen(
    collector: LocalCollector,
    uid: String,
    gating: Boolean,
    onDone: () -> Unit,
    onLogout: () -> Unit
) {
    val context = LocalContext.current
    val app = context.applicationContext
    val activity = remember(context) { context.findActivity() }
    val prefs = remember { ConsentPreferences(app) }
    var refresh by remember { mutableStateOf(0) }
    var asked by remember { mutableStateOf(setOf<Requirement>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var health by remember { mutableStateOf<HealthImporter.Access?>(null) }
    var healthAsked by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    OnResume { refresh++ }
    LaunchedEffect(refresh) { health = HealthImporter.access(app) }

    val statuses = remember(refresh, uid, health) { Requirements.evaluate(app, uid, collector, prefs, health) }
    val consent = statuses.first { it.requirement == Requirement.CONSENT }.granted
    val exportConsent = statuses.first { it.requirement == Requirement.EXPORT_CONSENT }.granted
    val items = statuses.filter { it.requirement != Requirement.CONSENT && it.requirement != Requirement.EXPORT_CONSENT }
    val done = statuses.count { it.granted }
    val total = statuses.size
    val complete = done == total
    val allTimeLabel = remember {
        if (Build.VERSION.SDK_INT >= 30) app.packageManager.backgroundPermissionOptionLabel.toString() else "Allow all the time"
    }

    val multi = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh++ }
    val single = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh++ }

    /** Once health access is complete: schedule background import/export and import now. */
    fun startHealthImport() {
        HealthJobs.install(app)
        val s = SessionGate.read(app) ?: return
        scope.launch {
            try { HealthImporter.run(app, s) { true }; HealthJobs.requestExport(app) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { android.util.Log.w("Permissions", "First health import failed; workers will retry", e) }
        }
    }
    // One request for every health type, background reads and (if supported) history.
    val healthPermission = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
        refresh++
        if (health?.required?.let { granted.containsAll(it) } == true) startHealthImport()
    }

    fun openSettings(intent: Intent, fallback: Intent? = null) {
        try { settings.launch(intent) }
        catch (_: ActivityNotFoundException) {
            if (fallback != null) try { settings.launch(fallback) } catch (_: Exception) { error = "This settings page is not available on this phone." }
            else error = "This settings page is not available on this phone."
        }
    }
    fun appDetails() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}"))
    /** After a refusal Android stops showing the dialog; from then on only Settings can grant it. */
    fun blocked(r: Requirement, permission: String) =
        r in asked && activity?.shouldShowRequestPermissionRationale(permission) == false
    fun request(r: Requirement, permission: String) {
        if (blocked(r, permission)) openSettings(appDetails())
        else { asked = asked + r; single.launch(permission) }
    }

    fun market(pkg: String) = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg"))
    /** Health Connect stops showing its dialog after repeated refusals; then its settings page is the way. */
    fun healthBlocked() = healthAsked && health?.complete == false

    fun act(s: RequirementStatus) {
        error = null
        when (s.requirement) {
            Requirement.HEALTH_DATA -> {
                val h = health ?: return
                when {
                    h.updateRequired -> openSettings(market(HealthImporter.HEALTH_CONNECT_PACKAGE))
                    healthBlocked() -> openSettings(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS))
                    else -> { healthAsked = true; healthPermission.launch(h.requested) }
                }
            }
            Requirement.EXPORT_CONSENT -> Unit
            Requirement.LOCATION ->
                if (blocked(Requirement.LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)) openSettings(appDetails())
                else {
                    asked = asked + Requirement.LOCATION
                    multi.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                }
            // Android 10 shows a dialog; Android 11+ opens the app's location page directly.
            Requirement.BACKGROUND_LOCATION -> request(Requirement.BACKGROUND_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            Requirement.LOCATION_SERVICES -> openSettings(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            Requirement.PHYSICAL_ACTIVITY -> request(Requirement.PHYSICAL_ACTIVITY, Manifest.permission.ACTIVITY_RECOGNITION)
            Requirement.NOTIFICATIONS ->
                if (blocked(Requirement.NOTIFICATIONS, Manifest.permission.POST_NOTIFICATIONS))
                    openSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName))
                else { asked = asked + Requirement.NOTIFICATIONS; single.launch(Manifest.permission.POST_NOTIFICATIONS) }
            Requirement.USAGE_ACCESS -> openSettings(DeviceStateSources.usageAccessSettings())
            Requirement.BATTERY -> openSettings(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${app.packageName}")),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            )
            Requirement.CONSENT -> Unit
        }
    }

    fun actionLabel(s: RequirementStatus): String = when (s.requirement) {
        Requirement.HEALTH_DATA -> when {
            health == null -> "Checking…"
            health?.updateRequired == true -> "Update Health Connect"
            healthBlocked() -> "Open Health Connect"
            else -> "Allow all health data"
        }
        Requirement.EXPORT_CONSENT -> ""
        Requirement.LOCATION -> if (blocked(Requirement.LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)) "Open settings" else "Allow"
        Requirement.BACKGROUND_LOCATION ->
            if (Build.VERSION.SDK_INT >= 30 || blocked(Requirement.BACKGROUND_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)) "Open settings"
            else "Allow all the time"
        Requirement.LOCATION_SERVICES -> "Turn on"
        Requirement.PHYSICAL_ACTIVITY -> if (blocked(s.requirement, Manifest.permission.ACTIVITY_RECOGNITION)) "Open settings" else "Allow"
        Requirement.NOTIFICATIONS -> if (blocked(s.requirement, Manifest.permission.POST_NOTIFICATIONS)) "Open settings" else "Allow"
        Requirement.USAGE_ACCESS -> "Open settings"
        Requirement.BATTERY -> "Allow"
        Requirement.CONSENT -> ""
    }

    fun hint(s: RequirementStatus): String? = when (s.requirement) {
        Requirement.HEALTH_DATA -> when {
            health == null -> null
            health?.updateRequired == true -> "Health Connect needs an update before health data can be read."
            healthBlocked() -> "In Health Connect, open App permissions, choose Health Data Collector and select Allow all, including background access."
            else -> "One Health Connect screen lists every type. Choose \u201cAllow all\u201d."
        }
        Requirement.BACKGROUND_LOCATION ->
            if (s.after != null) "Allow location first."
            else "On the next screen, choose “$allTimeLabel”."
        Requirement.USAGE_ACCESS -> "Find Health Data Collector in the list and switch it on."
        Requirement.BATTERY -> "Choose Allow so the phone does not pause collection."
        Requirement.LOCATION, Requirement.PHYSICAL_ACTIVITY, Requirement.NOTIFICATIONS ->
            if (s.requirement in asked) "If no dialog appears, use Open settings and allow it there." else null
        else -> null
    }

    fun skip(s: RequirementStatus) {
        error = null
        try {
            prefs.saveOptedOutStreams(uid, prefs.optedOutStreams(uid) + s.optOutStreams)
            s.optOutStreams.forEach { collector.toggle(it, false) }
        } catch (e: Exception) { error = "Could not save your choice. Try again." }
        refresh++
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (gating) "Set up" else "Permissions") },
                actions = {
                    if (gating) TextButton(onClick = onLogout) { Text("Logout") }
                    else TextButton(onClick = onDone) { Text("Done") }
                }
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                if (gating) "Finish these steps to start taking part. Collection then runs in the background, also when the app is closed."
                else "What the app needs to keep collecting in the background.",
                style = MaterialTheme.typography.bodyMedium
            )
            LinearProgressIndicator(progress = { done.toFloat() / total.toFloat() }, modifier = Modifier.fillMaxWidth())
            Text("$done of $total done", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }

            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
                    Checkbox(checked = consent, onCheckedChange = { value ->
                        error = null
                        if (!value) CollectionService.stop(app)
                        try {
                            prefs.saveCollection(uid, value)
                            // Health import runs under study consent; withdrawal stops it at the next check.
                            if (value) HealthJobs.install(app) else HealthJobs.cancel(app)
                        } catch (e: Exception) { error = "Could not save consent. Try again." }
                        refresh++
                    })
                    Column(Modifier.padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Study consent", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                            if (consent) Done("Given")
                        }
                        Text(COLLECTION_CONSENT_TEXT, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
                    Checkbox(checked = exportConsent, enabled = consent, onCheckedChange = { value ->
                        error = null
                        try {
                            collector.cloud.updateConsent(value)
                            // Export workers re-check this consent before every upload.
                            HealthJobs.install(app)
                        } catch (e: Exception) { error = "Could not save upload consent. Try again." }
                        refresh++
                    })
                    Column(Modifier.padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Automatic upload", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                            if (exportConsent) Done("Given")
                        }
                        Text(EXPORT_CONSENT_TEXT, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (!consent) {
                Text("Give consent first. Permissions are only requested after that.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            items.forEach { s ->
                val prerequisiteMet = s.after == null || statuses.any { it.requirement == s.after && it.granted }
                RequirementCard(
                    status = s,
                    enabled = consent && prerequisiteMet && (s.requirement != Requirement.HEALTH_DATA || health != null),
                    actionLabel = actionLabel(s),
                    hint = hint(s),
                    onAct = { act(s) },
                    onSkip = { skip(s) },
                    // Approximate location counts as allowed; offer the upgrade without blocking.
                    onUpgrade = if (s.requirement == Requirement.LOCATION && s.granted && s.detail == "Approximate") {
                        { multi.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) }
                    } else null
                )
            }

            if (gating) {
                Button(
                    enabled = complete,
                    onClick = onDone,
                    modifier = Modifier.fillMaxWidth().height(52.dp)
                ) { Text(if (complete) "Continue" else "Complete the steps above") }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun Done(label: String) {
    Text("✓ $label", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun RequirementCard(
    status: RequirementStatus,
    enabled: Boolean,
    actionLabel: String,
    hint: String?,
    onAct: () -> Unit,
    onSkip: () -> Unit,
    onUpgrade: (() -> Unit)?
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(status.title, style = MaterialTheme.typography.titleSmall)
                    Text(status.why, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (status.granted) Done(status.detail ?: "Allowed")
            }
            if (status.granted) {
                onUpgrade?.let { TextButton(onClick = it, contentPadding = PaddingValues(0.dp)) { Text("Use precise location") } }
            } else {
                hint?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = onAct, enabled = enabled) { Text(actionLabel) }
                    if (status.optOutStreams.isNotEmpty()) {
                        TextButton(onClick = onSkip, enabled = enabled) { Text("Don't collect ${status.optOutLabel}") }
                    }
                }
            }
        }
    }
}
