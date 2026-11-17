package com.example.healthdatacollector.watch

import com.example.healthdatacollector.background.SessionGate
import com.google.android.gms.wearable.*
import org.json.JSONObject

class PhoneWatchService:WearableListenerService(){
    override fun onMessageReceived(event:MessageEvent){
        if(event.data.size>60_000)return
        try{
            val s=SessionGate.read(this)?:return
            if(!SessionGate.valid(this,s))return
            val raw=String(event.data,Charsets.UTF_8);val j=JSONObject(raw)
            PhoneWatchStore(this).use{store->
                if(!store.receiving(s.uid))return
                when(event.path){
                    "/hdc/watch/v1/accepted"->store.accepted(s,event.sourceNodeId,j.getString("token"))
                    "/hdc/watch/v1/passive-status"->{
                        if(store.valid(s,event.sourceNodeId,j.getString("token")))store.put(s.uid,"passive-status",
                            "Requested: ${j.optBoolean("desired")}; last registration result: ${j.optBoolean("registered")}. ${j.optString("status").take(300)} (reported ${java.time.Instant.now()})")
                    }
                    "/hdc/watch/v1/samples"->{
                        val id=store.receive(s,event.sourceNodeId,raw)
                        // Only ACK after the phone's durable SQLite transaction commits.
                        Wearable.getMessageClient(this).sendMessage(event.sourceNodeId,"/hdc/watch/v1/ack",
                            JSONObject().put("token",j.getString("token")).put("id",id).toString().toByteArray())
                        DirectWatchJobs.request(this)
                    }
                }
            }
        }catch(e:Exception){android.util.Log.e("PhoneWatch","Watch message not acknowledged; sender retains it",e)}
    }
}
