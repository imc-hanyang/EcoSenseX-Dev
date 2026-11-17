package com.example.healthdatacollector.wear

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.*
import android.view.WindowManager
import android.widget.*
import androidx.health.services.client.*
import androidx.health.services.client.data.*
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.*

class WatchActivity:Activity(){
    private lateinit var text:TextView
    private val main=Handler(Looper.getMainLooper())
    private val writer=ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,ArrayBlockingQueue<Runnable>(256),ThreadPoolExecutor.AbortPolicy())
    private val sender=Executors.newSingleThreadScheduledExecutor()
    private var network:ScheduledFuture<*>?=null
    private var measuring=false
    private var registering=false
    private var session=UUID.randomUUID().toString()
    private val clockId=UUID.randomUUID().toString()
    private var last="No heart-rate sample yet"
    private var liveBinding:WatchBinding?=null
    private var startedAt=0L
    private val client by lazy{HealthServices.getClient(this).measureClient}
    private fun permission()=if(Build.VERSION.SDK_INT>=36)"android.permission.health.READ_HEART_RATE" else Manifest.permission.BODY_SENSORS
    private val callback=object:MeasureCallback{
        override fun onRegistered(){runOnUiThread{last="Sensor registered; waiting for a valid sample";render()}}
        override fun onRegistrationFailed(throwable:Throwable){runOnUiThread{stopLive();last="Sensor registration failed: ${throwable.message}";render()}}
        override fun onAvailabilityChanged(dataType:DeltaDataType<*,*>,availability:Availability){runOnUiThread{last="Sensor availability: $availability";render()}}
        override fun onDataReceived(data:DataPointContainer){
            val b=liveBinding?:return
            if(!measuring)return
            for(point in data.getData(DataType.HEART_RATE_BPM)){
                val bpm=point.value
                if(!bpm.isFinite()||bpm<=0.0)continue
                val boot=point.timeDurationFromBoot.toNanos()
                val utc=System.currentTimeMillis()-(SystemClock.elapsedRealtimeNanos()-boot)/1_000_000L
                val id=UUID.randomUUID().toString();val sid=session
                val record=JSONObject().put("id",id).put("t",utc).put("bootNanos",boot).put("bpm",bpm)
                    .put("clockId",clockId).put("model",Build.MODEL)
                try{writer.execute{
                    try{WatchStore(this@WatchActivity).use{it.save(b,sid,record)}
                        runOnUiThread{last="Measured %.1f bpm".format(java.util.Locale.US,bpm);render()}
                    }catch(e:Exception){runOnUiThread{stopLive();last="Local save failed: ${e.message}";render()}}
                }}catch(_:RejectedExecutionException){runOnUiThread{stopLive();last="Writer queue full; recording stopped";render()}}
            }
        }
    }
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(28,28,28,28)}
        text=TextView(this);layout.addView(text)
        fun button(label:String,action:()->Unit){layout.addView(Button(this).apply{this.text=label;setOnClickListener{action()}})}
        button("Accept phone link & consent"){
            try{WatchStore(this).use{it.accept()};PassiveControl.recover(this);WatchTransport.schedule(this);last="Accepted. Grant permission and Start."}
            catch(e:Exception){last=e.message?:"Link failed"};render()
        }
        button("Grant heart-rate permission"){
            requestPermissions(arrayOf(permission()),71)
        }
        button("Grant background HR access") {
            if(checkSelfPermission(PassiveControl.foregroundPermission())!=PackageManager.PERMISSION_GRANTED) {
                last="Grant heart-rate permission FIRST, then request background access separately."
            } else {
                val p=PassiveControl.backgroundPermission()
                if(p==null)last="This OS does not require a separate background-sensor permission."
                else requestPermissions(arrayOf(p),72)
            }
            render()
        }
        button("Watch permission settings") {
            startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:$packageName")))
        }
        button("Enable background HR monitoring") {
            stopLive()
            if(!PassiveControl.permitted(this)) {
                last="Grant heart rate, then BACKGROUND access separately. On older watches use sensor permission settings: All the time."
                render()
            } else {
                AlertDialog.Builder(this).setTitle("Enable background heart rate?")
                    .setMessage("Allow heart-rate measurements after leaving this app and with screen off, including registration recovery after reboot? Health Services controls sampling and may deliver delayed batches. Samples stay locally queued for the accepted phone/participant; export follows phone consent. Stop via Disable background monitoring. This is not every-second medical monitoring.")
                    .setPositiveButton("Enable") {_,_->
                        try{PassiveControl.enable(this);last="Background monitoring requested; watch registration status below."}
                        catch(e:Exception){last=e.message?:"Could not enable background monitoring"}
                        render()
                    }.setNegativeButton("Cancel",null).show()
            }
        }
        button("Disable background monitoring") {
            try{PassiveControl.disable(this);last="Background stop requested. Already queued samples can still transfer."}
            catch(e:Exception){last="Cannot save stop state: ${e.message}"}
            render()
        }
        button("Stop ALL HR collection") {
            stopLive()
            try{PassiveControl.disable(this);last="All acquisition stop requested; pending saved transfer is separate."}
            catch(e:Exception){last="Background stop failed: ${e.message}"}
            render()
        }
        button("Start live HR — up to 2 min") {startLive()}
        button("Stop live measurement") {stopLive();last="Stopped. Saved samples can still transfer.";render()}
        button("Retry saved transfer") {WatchTransport.schedule(this);last="Saved transfer scheduled";render()}
        button("Discard unsent data & unlink"){
            AlertDialog.Builder(this).setMessage("Delete all unacknowledged watch samples and forget this link? This cannot be undone.")
                .setPositiveButton("Discard"){_,_->stopLive();PassiveControl.disable(this,"Unlink/discard requested");WatchStore(this).use{it.forget()};last="Unlinked; unsent local samples discarded";render()}
                .setNegativeButton("Cancel",null).show()
        }
        layout.addView(TextView(this).apply{text="Prototype: rapid spot sessions OR separately consented passive background monitoring. Passive updates can be delayed/batched; no every-second guarantee. Stop background monitoring explicitly. Samples are locally stored/transferred to the accepted phone account. Firebase export is controlled on the phone. Not medical monitoring; unlinking does not erase transferred data."})
        setContentView(ScrollView(this).apply{addView(layout)})
        render()
    }
    private fun startLive(){
        if(measuring||registering)return
        if(PassiveControl.desired(this)) {last="Disable background monitoring before a rapid live spot session.";render();return}
        if(checkSelfPermission(permission())!=PackageManager.PERMISSION_GRANTED){last="Grant heart-rate permission first";render();return}
        val b=WatchStore(this).use{it.binding()}
        if(b==null){last="Send a link offer from the phone, then Accept here";render();return}
        registering=true
        val future=client.getCapabilitiesAsync()
        future.addListener({
            registering=false
            try{
                check(!isFinishing&&hasWindowFocus()){ "Return to the watch screen and tap Start" }
                check(DataType.HEART_RATE_BPM in future.get().supportedDataTypesMeasure){"Heart-rate measurement not supported"}
                liveBinding=b;session=UUID.randomUUID().toString();startedAt=SystemClock.elapsedRealtime();measuring=true
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                client.registerMeasureCallback(DataType.HEART_RATE_BPM,callback)
                last="Waiting for sensor. Wear the watch snugly.";render()
            }catch(e:Exception){stopLive();last="Could not measure: ${e.cause?.message?:e.message}";render()}
        },mainExecutor)
    }
    private fun stopLive(){
        measuring=false;liveBinding=null
        if(!isFinishing)window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try{client.unregisterMeasureCallbackAsync(DataType.HEART_RATE_BPM,callback)}catch(_:Exception){}
    }
    private fun render(){
        if(!::text.isInitialized)return
        WatchStore(this).use{store->
            val passiveInfo="Background requested: ${store.get("passive.desired")=="yes"}; registered (last result): ${store.get("passive.registered")=="yes"}\n${store.get("passive.status")?:"Background monitoring off"}\nLast delivery: ${store.get("passive.lastDelivery")?.toLongOrNull()?.let{java.time.Instant.ofEpochMilli(it)}?:"none"}\nLast measured: ${store.get("passive.lastMeasurement")?.toLongOrNull()?.let{java.time.Instant.ofEpochMilli(it)}?:"none"}"
            val offer=try{JSONObject(store.get("offer")?:"{}").optString("label")}catch(_:Exception){""}
            text.text="Collector Watch\n${if(measuring)"MEASURING" else "STOPPED"}\n$last\n${passiveInfo}\nLinked phone: ${store.binding()?.label?:"none"}\nOffer: $offer\nUnacknowledged samples: ${store.count()}\nTransfer: ${store.get("transfer")?:"waiting"}"
        }
    }
    private val tick=object:Runnable{override fun run(){
        if(measuring&&SystemClock.elapsedRealtime()-startedAt>=120_000){stopLive();last="Two-minute spot session ended. Start another when needed."}
        render();main.postDelayed(this,1_000)
    }}
    override fun onResume(){
        super.onResume();main.post(tick)
        if(PassiveControl.desired(this))PassiveControl.recover(this)
        network=sender.scheduleWithFixedDelay({try{WatchTransport.flush(this)}catch(e:Exception){try{WatchStore(this).use{it.put("transfer","Retry pending: ${e.javaClass.simpleName}")}}catch(_:Exception){}}},0,2,TimeUnit.SECONDS)
    }
    override fun onPause(){stopLive();main.removeCallbacks(tick);network?.cancel(false);network=null;WatchTransport.schedule(this);super.onPause()}
    override fun onDestroy(){main.removeCallbacksAndMessages(null);writer.shutdown();sender.shutdown();super.onDestroy()}
}
