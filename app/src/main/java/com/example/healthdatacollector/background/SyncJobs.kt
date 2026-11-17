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
    fun resume(c: Context) { block(c).delete(); UploadGate.clear(c); request(c) }
    fun install(c: Context) {
        val s = SessionGate.read(c) ?: return
        if (!SessionGate.canExport(c, s)) return
        val periodic = PeriodicWorkRequestBuilder<UploadWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints()).setInputData(data(s)).addTag("health-export")
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        WorkManager.getInstance(c).enqueueUniquePeriodicWork("health-export-recovery", ExistingPeriodicWorkPolicy.UPDATE, periodic)
        request(c)
    }
    fun request(c: Context) {
        val s = SessionGate.read(c) ?: return
        if (!SessionGate.canExport(c, s) || blocked(c, s) || UploadGate.deferred(c)) return
        val work = OneTimeWorkRequestBuilder<UploadWorker>().setConstraints(constraints())
            .setInputData(data(s)).addTag("health-export")
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        WorkManager.getInstance(c).enqueueUniqueWork("health-export-${s.epoch}", ExistingWorkPolicy.KEEP, work)
    }
    fun cancel(c: Context) { WorkManager.getInstance(c).cancelAllWorkByTag("health-export") }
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
            if (complete) Result.success() else Result.retry()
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
