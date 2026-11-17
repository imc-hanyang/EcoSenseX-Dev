package com.example.healthdatacollector.feature.dashboard

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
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
import com.example.healthdatacollector.watch.*
import com.google.android.gms.wearable.Wearable
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant

private fun Context.watchActivity():ComponentActivity?=when(this){is ComponentActivity->this;is ContextWrapper->baseContext.watchActivity();else->null}
@Composable
fun DirectWatchCard(uid:String){
    val context=LocalContext.current
    val activity=remember(context){context.watchActivity()}
    var resumed by remember{mutableStateOf(activity?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED)==true)}
    val store=remember(context){PhoneWatchStore(context.applicationContext)}
    var receive by remember(uid){mutableStateOf(store.receiving(uid))}
    var export by remember(uid){mutableStateOf(store.exporting(uid))}
    var acceptPassive by remember(uid){mutableStateOf(store.passiveReceiving(uid))}
    var reading by remember(uid){mutableStateOf("No direct watch sample received")}
    var status by remember(uid){mutableStateOf("Install Collector Watch on your watch, then find it below.")}
    var watches by remember{mutableStateOf(emptyList<Pair<String,String>>())}
    var error by remember{mutableStateOf<String?>(null)}
    DisposableEffect(store){onDispose{store.close()}}
    DisposableEffect(activity){
        val observer=LifecycleEventObserver{_,event->
            if(event==Lifecycle.Event.ON_RESUME)resumed=true
            if(event==Lifecycle.Event.ON_PAUSE)resumed=false
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose{activity?.lifecycle?.removeObserver(observer)}
    }
    LaunchedEffect(uid,resumed,receive){
        while(resumed){
            try{
                val snapshot=withContext(Dispatchers.IO){
                    listOf(
                        if(receive)store.get(uid,"latest") else null,
                        store.get(uid,"status")?:"No watch batches received yet",
                        store.get(uid,"cloud-status")?:"No watch cloud acknowledgement yet",
                        store.get(uid,"passive-status")?:"No background watch status received yet",
                        store.count(uid).toString()
                    )
                }
                val raw=snapshot[0]
                reading=if(raw==null)"No permitted direct watch sample to show"else{
                    val j=JSONObject(raw);val t=j.getLong("t");val received=j.getLong("phoneReceivedUtcMillis")
                    val age=(System.currentTimeMillis()-t)/1000
                    "%.1f bpm — %s\nMeasured: %s\nReceived by phone: %s\n%s".format(java.util.Locale.US,j.getJSONObject("d").getDouble("bpm"),
                        j.optString("watchModel"),Instant.ofEpochMilli(t),Instant.ofEpochMilli(received),
                        if(age<0)"Watch clock is ahead; check device time"else if(age<=15)"Recent measurement (${age}s old)"else"Last measurement (${age}s old); not live")
                }
                status="${snapshot[1]}\n${snapshot[2]}\nPhone watch batches pending: ${snapshot[4]}\n${snapshot[3]}"
            }catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(e:Exception){error="Cannot read watch status: ${e.javaClass.simpleName}"}
            delay(2_000)
        }
    }
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
        Text("Heart rate — direct Galaxy/Wear OS watch",style=MaterialTheme.typography.titleMedium)
        Row(verticalAlignment=Alignment.CenterVertically){
            Checkbox(checked=receive,onCheckedChange={v->
                try{store.put(uid,"receive-v1",if(v)"yes"else"no");receive=v;if(!v)com.example.healthdatacollector.watch.PhoneWatchPrivacy.stopForBoundAccount(context)
                    if(v)DirectWatchJobs.install(context)else DirectWatchJobs.cancel(context)
                }catch(e:Exception){error="Could not save receiving consent"}
            })
            Text("Receive and store direct watch heart-rate samples for my participant account.",style=MaterialTheme.typography.bodySmall)
        }
        Row(verticalAlignment=Alignment.CenterVertically){
            Checkbox(checked=export,enabled=receive,onCheckedChange={v->
                try{store.put(uid,"export-v1",if(v)"yes"else"no");export=v
                    if(v)DirectWatchJobs.install(context)else DirectWatchJobs.cancel(context)
                }catch(e:Exception){error="Could not save direct-watch export consent"}
            })
            Text("Export direct watch samples to Firebase when general automatic export is also enabled.",style=MaterialTheme.typography.bodySmall)
        }
        Row(verticalAlignment=Alignment.CenterVertically){
            Checkbox(checked=acceptPassive,enabled=receive,onCheckedChange={v->
                try {
                    store.put(uid,"receive-passive-v2",if(v)"yes" else "no")
                    acceptPassive=v
                    if(!v)com.example.healthdatacollector.watch.PhoneWatchPrivacy.stopForBoundAccount(context)
                }catch(e:Exception){error="Could not save background-watch consent"}
            })
            Text("Also accept background-collected watch heart rate for my account. Grant background permission and Enable on the watch separately.",style=MaterialTheme.typography.bodySmall)
        }
        Text(reading,style=MaterialTheme.typography.bodyLarge)
        Text(status,style=MaterialTheme.typography.bodySmall)
        error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
        Button(enabled=receive,onClick={
            Wearable.getNodeClient(context).connectedNodes.addOnSuccessListener{nodes->
                watches=nodes.map{it.id to it.displayName}
                if(nodes.isEmpty())error="No connected Wear OS node. Check Galaxy Wearable/Bluetooth and install both apps."
            }.addOnFailureListener{error="Watch discovery failed: ${it.javaClass.simpleName}"}
        }){Text("Find connected watch")}
        watches.forEach{(node,name)->
            OutlinedButton(onClick={
                try{
                    val s=SessionGate.read(context)?:kotlin.error("Restore sign-in first")
                    check(SessionGate.valid(context,s)&&receive)
                    val token=store.offer(s,node)
                    val body=JSONObject().put("token",token).put("label","${Build.MODEL} · participant ${s.pid}").toString()
                    Wearable.getMessageClient(context).sendMessage(node,"/hdc/watch/v1/offer",body.toByteArray())
                        .addOnSuccessListener{status="Offer sent. Open Collector Watch and press Accept phone link & consent."}
                        .addOnFailureListener{error="Offer not delivered. Install/open Collector Watch on the chosen device."}
                }catch(e:Exception){error=e.message?:"Link failed"}
            }){Text("Link / resume $name")}
        }
        TextButton(enabled=receive&&export,onClick={DirectWatchJobs.request(context)}){Text("Sync saved watch batches")}
        Text("Choose live spot OR passive background monitoring on the watch. Leaving the watch screen stops spot measurements but does not disable background monitoring. Passive updates can be delayed. Disabling receiving requests a remote passive stop, but an offline watch must be stopped locally. Previously submitted writes may finish.",style=MaterialTheme.typography.bodySmall)
    }
}
