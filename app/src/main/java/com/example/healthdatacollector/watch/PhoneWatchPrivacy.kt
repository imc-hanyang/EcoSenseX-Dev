package com.example.healthdatacollector.watch

import android.content.Context
import com.example.healthdatacollector.background.SessionGate
import com.google.android.gms.wearable.Wearable
import org.json.JSONObject

object PhoneWatchPrivacy {
    // A remote request is best-effort, not a substitute for Stop on an offline watch.
    fun stopForBoundAccount(c:Context) {
        val uid=SessionGate.read(c)?.uid?:return
        val peers=PhoneWatchStore(c).use{it.linkTargets(uid)}
        peers.forEach{(node,token)->
            Wearable.getMessageClient(c).sendMessage(node,"/hdc/watch/v1/stop-passive",
                JSONObject().put("token",token).toString().toByteArray())
        }
    }
}
