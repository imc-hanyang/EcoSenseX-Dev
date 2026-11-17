package com.example.healthdatacollector.background

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.*
import com.example.healthdatacollector.MainActivity
import com.example.healthdatacollector.agent.AgentRuntime
import com.example.healthdatacollector.settings.ConsentPreferences

class CollectionService: Service() {
    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var session: BoundSession? = null
    private var deadline = 0L
    private var lastRotation = 0L
    private var lastWake = 0L
    private var started = false
    private val collector get() = CollectionRuntime.get(this)
    private val tick = object: Runnable {
        override fun run() {
            try {
                val s = session
                if (s == null || !SessionGate.valid(this@CollectionService, s) ||
                    !ConsentPreferences(this@CollectionService).collectionAllowed(s.uid)) {
                    stopSelf(); return
                }
                val now = SystemClock.elapsedRealtime()
                if (!started) {
                    if (!collector.ready) {
                        if (now > deadline) { stopSelf(); return }
                    } else {
                        collector.start()
                        started = collector.running
                        if (!started) { stopSelf(); return }
                        AgentRuntime.attach(this@CollectionService, collector)
                        lastRotation = now
                    }
                } else if (!collector.running) { stopSelf(); return }
                if (started) { collector.heartbeat(); AgentRuntime.tick() }
                if (started && now - lastRotation >= 60_000L) {
                    collector.rotateForBackground()
                    lastRotation = now
                }
                if (started && now - lastWake >= 300_000L) {
                    wake?.acquire(600_000L)
                    lastWake = now
                }
                main.postDelayed(this, 5_000L)
            } catch (e: Exception) {
                android.util.Log.e("CollectionService", "Recording stopped", e)
                collector.stop("Background recording error; reopen the app to inspect and restart.")
                stopSelf()
            }
        }
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { stopSelf(); return START_NOT_STICKY }
        try {
            val s = SessionGate.read(this) ?: error("No enrolled session")
            check(SessionGate.valid(this, s) && ConsentPreferences(this).collectionAllowed(s.uid))
            check(collector.rows.any { it.enabled })
            val location = collector.rows.any { it.id == "location" && it.enabled }
            val motion = collector.hasSensorStreams()
            if (collector.needsActivityRecognition() && Build.VERSION.SDK_INT >= 29) {
                check(checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Active data collection", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val stop = PendingIntent.getService(this, 2, Intent(this, CollectionService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notification = Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_compass).setContentTitle("Health data collection active")
                .setContentText("Saving selected sensors locally; syncing when permitted and online.")
                .setContentIntent(open).setOngoing(true).addAction(android.R.drawable.ic_media_pause, "Stop", stop).build()
            if (Build.VERSION.SDK_INT >= 34) {
                var type = 0
                if (location) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                if (motion) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
                startForeground(NOTIFICATION, notification, type)
            } else startForeground(NOTIFICATION, notification)
            session = s
            deadline = SystemClock.elapsedRealtime() + 30_000L
            if (wake == null) {
                wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:collection").apply {
                        setReferenceCounted(false); acquire(600_000L)
                    }
                lastWake = SystemClock.elapsedRealtime()
            }
            main.removeCallbacks(tick)
            main.post(tick)
            SyncJobs.install(this)
        } catch (e: Exception) {
            android.util.Log.e("CollectionService", "Could not start foreground recording", e)
            collector.stop("Cannot start background recording. Check permissions and location settings.")
            stopSelf()
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        AgentRuntime.detach(collector)
        collector.stop("Collection stopped. Saved observations remain queued for permitted sync.")
        if (wake?.isHeld == true) wake?.release()
        wake = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    companion object {
        const val STOP = "com.example.healthdatacollector.STOP_COLLECTION"
        const val CHANNEL = "health-collection"
        const val NOTIFICATION = 1001
        fun start(c: Context) { c.startForegroundService(Intent(c, CollectionService::class.java)) }
        fun stop(c: Context) {
            CollectionRuntime.get(c).stop()
            c.stopService(Intent(c, CollectionService::class.java))
        }
    }
}
