package com.example.healthdatacollector.feature.dashboard

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import com.example.healthdatacollector.background.SessionGate
import com.example.healthdatacollector.health.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

private fun Context.activity():ComponentActivity? = when(this){is ComponentActivity->this;is ContextWrapper->baseContext.activity();else->null}
@Composable
fun PermissionsHealthPanel(uid:String) {
    val context=LocalContext.current
    val activity=remember(context){context.activity()} ?: return
    val scope=rememberCoroutineScope()
    val store=remember(context){HealthStore(context.applicationContext)}
    var resumed by remember{mutableStateOf(activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))}
    var refresh by remember{mutableStateOf(0)}
    var enabled by remember(uid){mutableStateOf(store.enabled(uid))}
    var export by remember(uid){mutableStateOf(store.export(uid))}
    var selected by remember(uid){mutableStateOf(store.selected(uid))}
    var granted by remember{mutableStateOf(emptySet<String>())}
    var bgSupported by remember{mutableStateOf(false)}
    var available by remember{mutableStateOf(false)}
    var status by remember(uid){mutableStateOf(store.status(uid))}
    var error by remember{mutableStateOf<String?>(null)}
    var importing by remember{mutableStateOf(false)}
    var preview by remember(uid){mutableStateOf(emptyList<String>())}
    fun open(intent:Intent) {
        try{context.startActivity(intent)}catch(e:Exception){error="This settings page is unavailable. Open Android Settings manually."}
    }
    fun appSettings(){open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:${context.packageName}")))}
    fun grantedAndroid(p:String)=context.checkSelfPermission(p)==PackageManager.PERMISSION_GRANTED
    fun importNow(){
        val s=SessionGate.read(context) ?: return
        if(!enabled||!resumed||importing)return
        importing=true
        scope.launch {
            try{HealthImporter.run(context.applicationContext,s){resumed};HealthJobs.install(context);HealthJobs.requestExport(context)}
            catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(e:Exception){error=e.message ?: "Health import failed"}
            finally{importing=false;status=withContext(Dispatchers.IO){store.status(uid)}}
        }
    }
    val androidPermission=rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()){refresh++}
    val healthPermission=rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()){
        refresh++;HealthJobs.install(context)
    }
    DisposableEffect(activity,uid){
        val observer=LifecycleEventObserver{_,event->
            if(event==Lifecycle.Event.ON_RESUME){resumed=true;refresh++}
            if(event==Lifecycle.Event.ON_PAUSE)resumed=false
        }
        activity.lifecycle.addObserver(observer)
        onDispose{activity.lifecycle.removeObserver(observer);store.close()}
    }
    LaunchedEffect(uid,refresh,resumed){
        if(resumed){
            val client=HealthImporter.client(context)
            available=client!=null
            if(client!=null){
                try{granted=client.permissionController.getGrantedPermissions();bgSupported=HealthImporter.background(client)}
                catch(e:Exception){error="Cannot query Health Connect permissions"}
            }
            status=withContext(Dispatchers.IO){store.status(uid)}
            if(enabled && available && selected.any{HealthImporter.permission(it) in granted})importNow()
        }
    }
    LaunchedEffect(uid,resumed,enabled,selected) {
        while(resumed) {
            try {
                val client=HealthImporter.client(context)
                val currentGrants=client?.permissionController?.getGrantedPermissions() ?: emptySet()
                granted=currentGrants
                val permitted=selected.filter { HealthImporter.permission(it) in currentGrants }.toSet()
                preview=if(enabled) withContext(Dispatchers.IO){store.previewLines(uid,permitted)} else emptyList()
                status=withContext(Dispatchers.IO){store.status(uid)}
            } catch(e:kotlinx.coroutines.CancellationException) {throw e}
            catch(e:Exception) {error="Cannot refresh health status: ${e.javaClass.simpleName}"}
            kotlinx.coroutines.delay(5_000L)
        }
    }
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
        Text("Permissions & health",style=MaterialTheme.typography.titleLarge)
        error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
        Text("Location: ${if(grantedAndroid(Manifest.permission.ACCESS_FINE_LOCATION))"precise allowed" else if(grantedAndroid(Manifest.permission.ACCESS_COARSE_LOCATION))"approximate allowed" else "not allowed"}")
        Text("Device location: ${if(context.getSystemService(LocationManager::class.java).isLocationEnabled)"on" else "off"}")
        Button(onClick={androidPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION))}){Text("Request location access")}
        Text("Start collection while this app is open. Its location foreground service can continue after Home/screen-off. All-the-time location is not required for this flow. Force-stop/reboot does not guarantee continued recording.",style=MaterialTheme.typography.bodySmall)
        TextButton(onClick={open(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))}){Text("Location settings")}
        if(Build.VERSION.SDK_INT>=29){
            Text("Physical activity: ${if(grantedAndroid(Manifest.permission.ACTIVITY_RECOGNITION))"allowed" else "not allowed"}")
            TextButton(onClick={androidPermission.launch(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION))}){Text("Request physical activity permission")}
        }
        if(Build.VERSION.SDK_INT>=33){
            Text("Notifications: ${if(grantedAndroid(Manifest.permission.POST_NOTIFICATIONS))"allowed" else "not allowed"}")
            TextButton(onClick={androidPermission.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))}){Text("Request notification permission")}
        }
        TextButton(onClick={open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,context.packageName))}){Text("Notification settings")}
        TextButton(onClick={appSettings()}){Text("App permissions / denied permissions")}
        TextButton(onClick={open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))}){Text("Review battery optimization (optional)")}
        Text("No automatic battery exemption is requested. Settings cannot override force-stop.",style=MaterialTheme.typography.bodySmall)
        HorizontalDivider()
        Text("Samsung Health via Health Connect",style=MaterialTheme.typography.titleMedium)
        Text(if(available)"Health Connect available" else "Health Connect unavailable or needs installation/update")
        Row(verticalAlignment=Alignment.CenterVertically){
            Checkbox(checked=enabled,onCheckedChange={v->
                try{store.save(uid,"import-consent-v1",if(v)"yes" else "no");enabled=v
                    if(v)HealthJobs.install(context) else HealthJobs.cancel(context)
                    refresh++
                }catch(e:Exception){error="Could not save health consent"}
            })
            Text("Import my selected Samsung Health records, including the preceding seven days, and later changes. Health Connect permissions are separate.",style=MaterialTheme.typography.bodySmall)
        }
        HealthImporter.types.keys.forEach{type->
            Row(verticalAlignment=Alignment.CenterVertically){
                Checkbox(checked=type in selected,enabled=enabled&&!importing,onCheckedChange={v->
                    val next=if(v)selected+type else selected-type
                    try{store.choose(uid,next);selected=next;refresh++}catch(e:Exception){error="Could not save selection"}
                })
                Text("$type: ${if(HealthImporter.permission(type) in granted)"permission allowed" else "permission not allowed"}")
            }
        }
        Button(enabled=enabled&&available&&selected.isNotEmpty(),onClick={healthPermission.launch(selected.map{HealthImporter.permission(it)}.toSet())}){Text("Request selected health permissions")}
        Text("Background health read: ${if(!bgSupported)"unsupported on this provider/device" else if(HealthImporter.BACKGROUND in granted)"allowed" else "not allowed"}")
        Button(enabled=enabled&&available&&bgSupported&&selected.any{HealthImporter.permission(it) in granted},onClick={healthPermission.launch(setOf(HealthImporter.BACKGROUND))}){Text("Request background health reads")}
        Row(verticalAlignment=Alignment.CenterVertically){
            Checkbox(checked=export,enabled=enabled,onCheckedChange={v->
                try{store.save(uid,"health-export-consent-v1",if(v)"yes" else "no");export=v;HealthJobs.install(context)}
                catch(e:Exception){error="Could not save health export consent"}
            })
            Text("Also export these health records to this Firebase project. General automatic-export consent must also be enabled.",style=MaterialTheme.typography.bodySmall)
        }
        Button(enabled=enabled&&available&&!importing,onClick={importNow()}){Text(if(importing)"Importing health records…" else "Import health records now")}
        Text(status)
        Text("Latest imported Samsung Health records",style=MaterialTheme.typography.titleMedium)
        Text("Measurement timestamps below are UTC. These are synchronized records, not live watch samples.",style=MaterialTheme.typography.bodySmall)
        if(!enabled) Text("Enable health import consent, select types, then request their permissions.")
        else if(preview.isEmpty()) Text("No permitted selected type to display. Select a type and grant its read permission.")
        preview.forEach { Text(it) }
        TextButton(onClick={refresh++}){Text("Refresh health status / import available changes")}
        TextButton(onClick={open(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS))}){Text("Health Connect permissions & data sources")}
        TextButton(onClick={
            val intent=context.packageManager.getLaunchIntentForPackage(HealthImporter.SAMSUNG)
            if(intent!=null)open(intent)else open(Intent(Intent.ACTION_VIEW,Uri.parse("market://details?id=${HealthImporter.SAMSUNG}")))
        }){Text("Open / install Samsung Health")}
        if(!available)TextButton(onClick={open(Intent(Intent.ACTION_VIEW,Uri.parse("market://details?id=com.google.android.apps.healthdata")))}){Text("Install / update Health Connect")}
        Text("In Samsung Health, open Settings → Health Connect and allow sharing the selected types. We cannot grant another app's permissions for you. Samsung Health data may be delayed and may include phone/manual records; watch origin is not assumed.",style=MaterialTheme.typography.bodySmall)
        TextButton(onClick={open(Intent(context,HealthPrivacyActivity::class.java))}){Text("Health-data use and privacy explanation")}
    }
}
