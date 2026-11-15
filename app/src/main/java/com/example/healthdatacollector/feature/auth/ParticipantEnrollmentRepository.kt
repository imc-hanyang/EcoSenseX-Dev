package com.example.healthdatacollector.feature.auth

import android.os.Build
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import java.util.Locale

class ParticipantEnrollmentRepository(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance()
) {
    /** Online transaction. No collection or upload is started here. */
    fun enroll(appVersion: String): Task<String> {
        val uid = auth.currentUser?.uid
            ?: return Tasks.forException(IllegalStateException("Sign in first."))
        val mappingRef = firestore.collection("participantEnrollments").document(uid)
        val counterRef = firestore.collection("enrollmentCounters").document("participants")

        return firestore.runTransaction { transaction ->
            // Read-only return path makes retries/reinstallation idempotent.
            val mapping = transaction.get(mappingRef)
            if (mapping.exists()) {
                check(mapping.getString("uid") == uid) { "Enrollment ownership mismatch." }
                return@runTransaction mapping.getString("pid")
                    ?: error("Enrollment mapping has no participant ID.")
            }
            val counter = transaction.get(counterRef)
            val last = counter.getLong("lastAssigned")
                ?: error("Enrollment counter is not initialized.")
            check(last >= 0 && last < Long.MAX_VALUE) { "Invalid enrollment counter." }
            val next = last + 1
            val pid = String.format(Locale.US, "%02d", next)
            val participantRef = firestore.collection("participants").document(pid)

            // All reads precede writes. Rules require the participant to be new,
            // so this cannot overwrite an existing participant on collision.
            transaction.update(counterRef, "lastAssigned", next)
            transaction.set(mappingRef, mapOf(
                "uid" to uid, "pid" to pid, "number" to next,
                "enrolledAt" to FieldValue.serverTimestamp()
            ))
            transaction.set(participantRef, mapOf(
                "pid" to pid, "uid" to uid,
                "enrolledAt" to FieldValue.serverTimestamp(),
                "schemaVersion" to 1,
                "device" to mapOf(
                    "app" to appVersion,
                    "manufacturer" to Build.MANUFACTURER,
                    "model" to Build.MODEL,
                    "release" to Build.VERSION.RELEASE,
                    "sdk" to Build.VERSION.SDK_INT
                )
            ))
            pid
        }.continueWith { task ->
            if (!task.isSuccessful) {
                throw (task.exception ?: IllegalStateException("Enrollment failed."))
            }
            check(auth.currentUser?.uid == uid) {
                "Account changed during enrollment. Sign in again to restore its assignment."
            }
            task.result ?: error("Enrollment returned no participant ID.")
        }
    }
}
