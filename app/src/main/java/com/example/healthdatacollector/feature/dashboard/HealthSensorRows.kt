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
import com.example.healthdatacollector.health.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private fun Context.healthRowsActivity(): ComponentActivity? = when(this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.healthRowsActivity()
    else -> null
}
private data class ImportedHealthRow(val id:String,val title:String,val selected:Boolean=false,
    val canToggle:Boolean=false,val status:String="Checking permissions…",val reading:String="No imported record yet")

@Composable
fun HealthSensorRows(uid:String) {
    val context=LocalContext.current
    val activity=remember(context){context.healthRowsActivity()}
    var resumed by remember{mutableStateOf(activity?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED)==true)}
    var refresh by remember{mutableStateOf(0)}
    val titles=remember{linkedMapOf("heart_rate" to "Heart rate", "steps" to "Steps — Samsung Health",
        "sleep" to "Sleep", "exercise" to "Exercise")}
    var rows by remember(uid){mutableStateOf(titles.map{ImportedHealthRow(it.key,it.value)})}
    var overall by remember(uid){mutableStateOf("Checking health import status…")}
    var error by remember(uid){mutableStateOf<String?>(null)}
    DisposableEffect(activity) {
        val observer=LifecycleEventObserver{_,event->
            if(event==Lifecycle.Event.ON_RESUME){resumed=true;refresh++}
            if(event==Lifecycle.Event.ON_PAUSE)resumed=false
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose{activity?.lifecycle?.removeObserver(observer)}
    }
    LaunchedEffect(uid,resumed,refresh) {
        while(resumed) {
            try {
                val client=HealthImporter.client(context)
                val grants=client?.permissionController?.getGrantedPermissions() ?: emptySet()
                val snapshot=withContext(Dispatchers.IO) {
                    HealthStore(context.applicationContext).use { store ->
                        val consent=store.enabled(uid)
                        val selected=store.selected(uid)
                        val result=titles.map { (id,title)->
                            val permitted=HealthImporter.permission(id) in grants
                            val active=id in selected
                            val preview=if(consent&&active&&permitted)store.previewLines(uid,setOf(id)).firstOrNull() else null
                            val status=when {
                                !consent -> "Health import consent off"
                                !active -> "Not selected for import"
                                client==null -> "Health Connect unavailable"
                                !permitted -> "Read permission needed"
                                else -> "Enabled for record import — not a live sensor stream"
                            }
                            ImportedHealthRow(id,title,active,consent&&(permitted||active),status,
                                preview?.removePrefix("$id: ") ?: "No permitted imported measurement to show")
                        }
                        result to "${store.status(uid)}\nHealth documents pending export: ${store.pendingCount(uid)}"
                    }
                }
                rows=snapshot.first;overall=snapshot.second;error=null
            } catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(e:Exception){error="Cannot refresh health rows: ${e.javaClass.simpleName}"}
            delay(5_000L)
        }
    }
    Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
        HorizontalDivider()
        Text("Samsung Health records",style=MaterialTheme.typography.titleMedium)
        Text("Latest imported values; measurement timestamps are UTC. Phone steps and Samsung Health steps are separate sources—do not add them together.",style=MaterialTheme.typography.bodySmall)
        error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
        rows.forEach { row ->
            Row(verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(row.title,style=MaterialTheme.typography.titleMedium)
                    Text(row.status,style=MaterialTheme.typography.bodySmall)
                    Text(row.reading,style=MaterialTheme.typography.bodyMedium)
                }
                Switch(checked=row.selected,enabled=row.canToggle,onCheckedChange={value->
                    try {
                        HealthStore(context.applicationContext).use { store ->
                            val current=store.selected(uid)
                            store.choose(uid,if(value)current+row.id else current-row.id)
                        }
                        HealthJobs.install(context.applicationContext)
                        refresh++
                    }catch(e:Exception){error="Could not save health selection"}
                })
            }
        }
        Text(overall,style=MaterialTheme.typography.bodySmall)
        Text("Use Permissions & Samsung Health above to grant access, enable import/export consent or import now. The switches here select record types; they do not start a live watch sensor.",style=MaterialTheme.typography.bodySmall)
    }
}
