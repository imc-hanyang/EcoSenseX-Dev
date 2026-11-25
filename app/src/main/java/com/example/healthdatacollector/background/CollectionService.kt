package com.example.healthdatacollector.background

import android.Manifest
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.*
import java.io.File
import com.example.healthdatacollector.MainActivity
import com.example.healthdatacollector.R
import com.example.healthdatacollector.agent.AgentRuntime
import com.example.healthdatacollector.settings.ConsentPreferences

/**
 * Foreground recording service. Started by the participant (Start), it keeps collecting after the
 * app is closed or swiped away. It resumes on its own only when the participant left collection
 * running and still consents: after a reboot or app update (ResumeReceiver) and after the system
 * kills the process (START_STICKY). Force-stop is never overridden; Android blocks that anyway.
 */
class CollectionService: Service() {
    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var session: BoundSession? = null
    private var deadline = 0L
    private var lastRotation = 0L
    private var lastWake = 0L
    private var started = false
    private var resuming = false
    private var lastUploadRequest = 0L
    // Connectivity, main thread only. offlineSince = 0 while online.
    private var offlineSince = 0L
    private var lastReconnectNotice = 0L
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val collector get() = CollectionRuntime.get(this)
    private val tick = object: Runnable {
        override fun run() {
            try {
                val now = SystemClock.elapsedRealtime()
                val s = session
                val valid = s != null && SessionGate.valid(this@CollectionService, s) &&
                    ConsentPreferences(this@CollectionService).collectionAllowed(s.uid)
                if (!valid) {
                    // After a reboot or system restart Firebase may still be restoring the user.
                    if (resuming && s != null && now < deadline) { main.postDelayed(this, 1_000L); return }
                    stopSelf(); return
                }
                if (!started) {
                    if (!collector.ready) {
                        if (now > deadline) { stopSelf(); return }
                    } else {
                        if (!collector.cloud.bound) collector.cloud.bindEnrollment(s!!.uid, s.pid)
                        collector.start()
                        started = collector.running
                        if (!started) { stopSelf(); return }
                        AgentRuntime.attach(this@CollectionService, collector)
                        lastRotation = now
                        lastUploadRequest = now
                    }
                } else if (!collector.running) { stopSelf(); return }
                if (started) { collector.heartbeat(); AgentRuntime.tick(this@CollectionService) }
                if (started && now - lastRotation >= 60_000L) {
                    collector.rotateForBackground()
                    lastRotation = now
                }
                if (started && now - lastUploadRequest >= SyncJobs.UPLOAD_INTERVAL_MINUTES * 60_000L) {
                    // Queued with a network constraint, so offline phones upload on reconnect.
                    SyncJobs.request(this@CollectionService)
                    lastUploadRequest = now
                }
                if (started && now - lastWake >= 300_000L) {
                    wake?.acquire(600_000L)
                    lastWake = now
                }
                main.postDelayed(this, if (started) 5_000L else 1_000L)
            } catch (e: Exception) {
                android.util.Log.e("CollectionService", "Recording stopped", e)
                collector.stop("Background recording error; reopen the app to inspect and restart.")
                stopSelf()
            }
        }
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { rememberIntent(this, false); stopSelf(); return START_NOT_STICKY }
        if (started) return START_STICKY
        // A null intent is the system restarting the service after killing the process.
        resuming = intent == null || intent.action == RESUME
        try {
            val s = SessionGate.read(this) ?: error("No enrolled session")
            val prefs = ConsentPreferences(this)
            check(prefs.collectionAllowed(s.uid)) { "No collection consent" }
            if (resuming) {
                check(prefs.collectionIntent(s.uid)) { "Collection was not left running" }
                collector.enableDefaults(prefs.optedOutStreams(s.uid), startedInBackground = true)
            } else check(SessionGate.valid(this, s)) { "Session not valid" }
            check(collector.rows.any { it.enabled }) { "No stream selected" }

            val location = collector.rows.any { it.id == "location" && it.enabled }
            val recognition = Build.VERSION.SDK_INT < 29 ||
                checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
            if (collector.needsActivityRecognition()) check(recognition) { "Physical activity permission missing" }
            // The health service type requires the physical activity permission on Android 14+.
            val health = collector.hasSensorStreams() && recognition
            check(location || health) { "Background collection needs physical activity or location permission" }

            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Active data collection", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val stop = PendingIntent.getService(this, 2, Intent(this, CollectionService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notification = Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_collection).setContentTitle("Health data collection active")
                .setContentText("Collecting in the background, also when the app is closed. Tap Stop to end.")
                .setContentIntent(open).setOngoing(true).addAction(android.R.drawable.ic_media_pause, "Stop", stop).build()
            if (Build.VERSION.SDK_INT >= 34) {
                var type = 0
                if (location) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                if (health) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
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
            watchConnectivity()
        } catch (e: Exception) {
            android.util.Log.e("CollectionService", "Could not start foreground recording (resume=$resuming)", e)
            collector.stop("Cannot start background recording. Check permissions and location settings.")
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }
    /**
     * Uploads as soon as the phone is back online (Wi-Fi or mobile data) and, after a longer
     * offline period with data waiting, tells the participant that saved data is being sent.
     */
    private fun watchConnectivity() {
        if (networkCallback != null) return
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return
        if (connectivity.activeNetwork == null) offlineSince = SystemClock.elapsedRealtime()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                main.post { if (connectivity.activeNetwork == null && offlineSince == 0L) offlineSince = SystemClock.elapsedRealtime() }
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return
                val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                main.post { reconnected(wifi) }
            }
        }
        try {
            connectivity.registerDefaultNetworkCallback(callback, main)
            networkCallback = callback
        } catch (e: Exception) {
            android.util.Log.w("CollectionService", "Connectivity watch unavailable", e)
        }
    }

    private fun reconnected(wifi: Boolean) {
        val since = offlineSince
        if (since == 0L || !started) return
        offlineSince = 0L
        val now = SystemClock.elapsedRealtime()
        SyncJobs.request(this)
        lastUploadRequest = now
        val waiting = try {
            File(noBackupFilesDir, "collection").listFiles()?.sumOf { it.length() } ?: 0L
        } catch (_: Exception) { 0L }
        if (now - since < RECONNECT_NOTICE_OFFLINE_MS || waiting <= 0L ||
            now - lastReconnectNotice < RECONNECT_NOTICE_GAP_MS) return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        lastReconnectNotice = now
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(SYNC_CHANNEL, "Upload status", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val mb = String.format(java.util.Locale.US, "%.1f MB", waiting / 1_048_576.0)
        manager.notify(SYNC_NOTIFICATION, Notification.Builder(this, SYNC_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_collection)
            .setContentTitle(if (wifi) "Back on Wi-Fi: uploading saved data" else "Back online: uploading saved data")
            .setContentText("$mb collected while offline is being uploaded automatically.")
            .setContentIntent(open).setAutoCancel(true).setTimeoutAfter(15 * 60_000L).build())
    }

    override fun onDestroy() {
        networkCallback?.let {
            try { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(it) } catch (_: Exception) { }
        }
        networkCallback = null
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
        const val RESUME = "com.example.healthdatacollector.RESUME_COLLECTION"
        const val CHANNEL = "health-collection"
        const val NOTIFICATION = 1001
        const val SYNC_CHANNEL = "upload-status"
        const val SYNC_NOTIFICATION = 1002
        /** Notify only after at least 10 minutes offline, and at most once every 3 hours. */
        private const val RECONNECT_NOTICE_OFFLINE_MS = 10 * 60_000L
        private const val RECONNECT_NOTICE_GAP_MS = 3 * 60 * 60_000L

        /** Participant pressed Start: remember it so collection survives reboot and app updates. */
        fun start(c: Context) {
            rememberIntent(c, true)
            c.startForegroundService(Intent(c, CollectionService::class.java))
        }

        /** Participant pressed Stop, withdrew consent or logged out: do not resume later. */
        fun stop(c: Context) {
            rememberIntent(c, false)
            CollectionRuntime.get(c).stop()
            c.stopService(Intent(c, CollectionService::class.java))
        }

        /** Reboot or app update: resume only if collection was left running and consent stands. */
        fun resume(c: Context) {
            try {
                val s = SessionGate.read(c) ?: return
                val prefs = ConsentPreferences(c)
                if (!prefs.collectionAllowed(s.uid) || !prefs.collectionIntent(s.uid)) return
                c.startForegroundService(Intent(c, CollectionService::class.java).setAction(RESUME))
            } catch (e: Exception) {
                android.util.Log.w("CollectionService", "Could not resume collection", e)
            }
        }

        private fun rememberIntent(c: Context, running: Boolean) {
            val uid = SessionGate.read(c)?.uid ?: return
            try { ConsentPreferences(c).saveCollectionIntent(uid, running) }
            catch (e: Exception) { android.util.Log.w("CollectionService", "Could not save collection intent", e) }
        }
    }
}

/** Boot and app-update hook. Both are Android-sanctioned exemptions for starting this service. */
class ResumeReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> CollectionService.resume(c.applicationContext)
        }
    }
}
