package com.example.healthdatacollector.background

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.work.*
import com.example.healthdatacollector.agent.UploadGate
import com.example.healthdatacollector.export.FirestoreSync
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestoreException
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object SyncStatus {
    private val main = Handler(Looper.getMainLooper())
    var message by mutableStateOf("Automatic sync idle"); private set
    fun set(text: String) { main.post { message = text } }
}
object SyncJobs {
    private fun constraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    private fun data(s: BoundSession) = workDataOf("uid" to s.uid, "pid" to s.pid, "epoch" to s.epoch)
    private fun block(c: Context) = File(c.noBackupFilesDir, "cloud-sync-blocked.json")
    fun blocked(c: Context, s: BoundSession): Boolean = try { block(c).readText() == s.uid } catch (_: Exception) { false }
    fun markBlocked(c: Context, s: BoundSession) { block(c).writeText(s.uid) }
    /** User "Sync now": clears an agent deferral too. User control wins over the agent. */
    fun resume(c: Context) { block(c).delete(); UploadGate.clear(c); request(c, manual = true) }
    fun install(c: Context) {
        val s = SessionGate.read(c) ?: return
        if (!SessionGate.canExport(c, s)) return
        val periodic = PeriodicWorkRequestBuilder<UploadWorker>(FALLBACK_INTERVAL_MINUTES, TimeUnit.MINUTES)
            .setConstraints(constraints()).setInputData(data(s)).addTag("health-export")
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        WorkManager.getInstance(c).enqueueUniquePeriodicWork("health-export-recovery", ExistingPeriodicWorkPolicy.UPDATE, periodic)
        request(c)
    }
    /**
     * Automatic requests KEEP an existing job. A manual "Sync now" REPLACEs it, so a job waiting
     * in exponential back-off cannot swallow the participant's request, and it reports why
     * nothing can be sent instead of leaving the status unchanged.
     */
    fun request(c: Context, manual: Boolean = false) {
        val s = SessionGate.read(c)
        if (s == null) { if (manual) SyncStatus.set("Sync unavailable: no enrolled session. Sign out and sign in again."); return }
        val reason = when {
            !SessionGate.valid(c, s) -> "Sync unavailable: signed-in account does not match the enrolled session."
            !SessionGate.canExport(c, s) -> "Sync unavailable: automatic upload consent is missing. Open Permissions."
            blocked(c, s) -> "Sync blocked after a server error. Press Sync now to retry."
            UploadGate.deferred(c) -> "Upload deferred; it resumes automatically."
            else -> null
        }
        if (reason != null) { if (manual) SyncStatus.set(reason); return }
        if (manual) SyncStatus.set("Sync requested; waiting for a network connection…")
        val work = OneTimeWorkRequestBuilder<UploadWorker>().setConstraints(constraints())
            .setInputData(data(s)).addTag("health-export")
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        WorkManager.getInstance(c).enqueueUniqueWork("health-export-${s.epoch}",
            if (manual) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, work)
    }
    fun cancel(c: Context) { WorkManager.getInstance(c).cancelAllWorkByTag("health-export") }

    /**
     * While recording, CollectionService requests an upload every UPLOAD_INTERVAL_MINUTES and
     * again as soon as the phone reconnects. WorkManager's periodic minimum is 15 minutes, so the
     * periodic job is only a fallback for when the service is not running. Sealing a 60 s session
     * does not trigger an upload. "Sync now", Stop and re-giving upload consent upload immediately.
     */
    // AgentSense v2 (Controller rules, section 3): hourly uploads; low-battery mode waits for Wi-Fi or charging.
    const val UPLOAD_INTERVAL_MINUTES = 60L
    const val FALLBACK_INTERVAL_MINUTES = 15L
}
class UploadWorker(c: Context, p: WorkerParameters): Worker(c, p) {
    override fun doWork(): Result {
        val uid = inputData.getString("uid") ?: return Result.failure()
        val pid = inputData.getString("pid") ?: return Result.failure()
        val epoch = inputData.getString("epoch") ?: return Result.failure()
        val session = BoundSession(uid, pid, epoch)
        // Auth initialization can be asynchronous after process recreation.
        val auth = FirebaseAuth.getInstance()
        val ready = CountDownLatch(1)
        val listener = FirebaseAuth.AuthStateListener { ready.countDown() }
        auth.addAuthStateListener(listener)
        try { if (!ready.await(10, TimeUnit.SECONDS)) return Result.retry() }
        finally { auth.removeAuthStateListener(listener) }
        if (!SessionGate.canExport(applicationContext, session)) return Result.success()
        if (SyncJobs.blocked(applicationContext, session)) return Result.success()
        // AgentSense defer_uploads: skip this run; the periodic job re-checks in 15 minutes.
        if (UploadGate.deferred(applicationContext)) return Result.success()
        return try {
            val complete = synchronized(exportLock) {
                if (isStopped) return Result.retry()
                FirestoreSync(applicationContext).drain(session) { !isStopped }
            }
            if (complete) Result.success()
            else { SyncStatus.set("Upload paused by the system; it continues automatically."); Result.retry() }
        } catch (e: Exception) {
            val cause = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<FirebaseFirestoreException>().firstOrNull()
            android.util.Log.e("UploadWorker", "Sync interrupted; unacknowledged data retained", e)
            if (e is org.json.JSONException || e is IllegalStateException || cause?.code in setOf(FirebaseFirestoreException.Code.PERMISSION_DENIED,
                    FirebaseFirestoreException.Code.INVALID_ARGUMENT,
                    FirebaseFirestoreException.Code.FAILED_PRECONDITION,
                    FirebaseFirestoreException.Code.UNAUTHENTICATED)) {
                SyncJobs.markBlocked(applicationContext, session)
                SyncStatus.set("Sync needs attention: ${cause?.code}. Fix the issue, then press Sync now.")
                Result.failure()
            } else {
                SyncStatus.set("Sync interrupted; saved data queued for retry.")
                Result.retry()
            }
        }
    }
    companion object { private val exportLock = Any() }
}
