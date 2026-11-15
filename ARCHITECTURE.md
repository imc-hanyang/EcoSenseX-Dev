# Android Health Data Collection — Architecture and Current Status

Updated: 2026-11-14
Status: Development prototype with working collection reported by the user and Google authentication verified by the user. This is not a claim that every proposed subsystem is implemented or production-qualified.

## 1. Purpose

Build a minimal native Android application for consent-based phone sensor and available health-record collection. Persist locally first, operate independently of network connectivity, and add authenticated, owner-scoped Firebase export without coupling it to acquisition.

## 2. Evidence-based implementation status

| Area | Current evidence | Remaining uncertainty/work |
|---|---|---|
| Native UI | Kotlin/Compose Material 3 prototype provided; user tested app | Latest source not audited |
| Local collection | User reported the collection implementation works | Exact final collectors, persistence implementation, rates, and validation coverage unverified |
| Background recording | User requested continuation after closing dashboard; foreground-service design agreed | No updated service source or specific background acceptance results available |
| Health Connect | Integration requested for Galaxy Watch users | Exact adapters, permissions, and successful imports not independently confirmed |
| Google authentication | User confirmed sign-in works after adding SHA-1 | Dashboard routing and restored-session behavior need confirmation |
| Developer authentication | Original email/password dialog was a stub | Backend login and claim authorization not verified |
| Firebase setup | User reported configuration complete; runtime sign-in now works | Final Gradle/configuration files not audited |
| Cloud uploads and rules | Design agreed | Not yet verified implemented or deployed |

Do not use this document to infer that requested features were completed. The latest working source is the authority for implementation details.

## 3. Core constraints

- Continuous recording is best effort, not an uninterrupted 24/7 guarantee.
- Pressing Home, closing an activity, swiping Recents, force-stopping, rebooting, and an OS process kill are different lifecycle events.
- A paired watch or granted permission does not guarantee observations exist.
- Health Connect imports records; it is not a universal live wearable sensor feed.
- Collection consent, platform permissions, source capability, stream selection, authentication, and upload consent are separate states.
- No network request is required to persist a measurement.
- AI or remote policy cannot expand consent or bypass user stop controls.

## 4. Target architecture

```text
Compose dashboard -> ViewModel / application use cases
                       -> validated collection coordinator
                            -> foreground recording service
                                 -> phone sensors / location
                                 -> local observation repository
                       -> Health Connect synchronization
                            -> local observation repository

Local repository -> sealed batch builder -> persistent owner-scoped queue
                 -> WorkManager upload worker -> Cloud Storage objects
                                              -> Firestore manifests

Firebase Authentication -> identity / role state -> ownership and authorization
```

UI observes persisted/runtime state; composables do not own recording lifetime. Export reads persisted observations and does not perform sensor acquisition. Health imports and phone streams have distinct scheduling and freshness semantics.

## 5. Technology and logical modules

Target stack: Kotlin, Compose Material 3, Firebase Authentication, Room metadata/checkpoints/queue, app-private append-only segments for motion, SensorManager, Fused Location Provider where integrated, Health Connect, appropriate foreground service, WorkManager, Firestore metadata, and Firebase Storage compressed batches.

```text
core/model/
core/database/
core/security/
core/firebase/
feature/auth/
feature/consent/
feature/dashboard/
feature/developer/
collection/coordinator/
collection/service/
collection/sensors/
collection/location/
collection/healthconnect/
collection/policy/
export/batching/
export/policy/
export/upload/
agent/api/
```

These are logical boundaries, not proof that separate modules exist.

## 6. Minimal dashboard contract

Keep neutral surfaces, one primary accent, generous spacing, simple stream rows and compact storage status. No fabricated sensor values or decorative live charts.

Show:
- Explicit Start and Stop controls.
- Per-stream requested enablement and observed runtime status separately.
- Latest locally persisted observation, units, original measurement time and freshness.
- Waiting, permission required, unavailable, interrupted, stale, recording, stopped, and error states distinctly.
- Local record count, byte usage and latest successful write.
- Health source and latest successful import time.
- Cloud upload opt-in, pending batches and last successful upload once implemented.

Turning a stream off stops new acquisition, not deletion of existing records. Already accepted queued observations may finish persisting; make stop semantics explicit. No source callback means waiting, never a synthetic zero.

## 7. Phone acquisition and background lifecycle

Phone streams: step counter, location, accelerometer, gyroscope where supported.

- Preserve units, sensor/source identity, actual event timestamps and accuracy metadata.
- Step counter values require baseline/reset handling; do not label raw cumulative counters as today's steps.
- Approximate location must work when supported; preserve actual accuracy.
- Requested sampling intervals are not guarantees. Record observed timing and any deliberate decimation.
- Use a user-started foreground service with an ongoing notification and Stop action for continuous phone collection.
- Start from the visible app after required consent and permissions. Declare service types and permissions for the actual selected target SDK and workload.
- Do not stop service-owned recording merely because a composable is disposed or the dashboard pauses.
- Do not rely on WorkManager for continuous sensor acquisition.
- Persist collection intent independently of actual running state.
- Treat restart/reboot handling as platform constrained. Never promise recovery after force-stop.
- Record interruptions, permission changes, queue overflow and source failures.

Validate Home, screen lock, Recents dismissal, process termination, task-manager stop, force-stop and reboot separately on supported devices. No specific background behavior is considered verified just because foreground values display.

## 8. Health Connect and Galaxy Watch

Primary integration:

```text
Galaxy Watch -> Samsung Health on phone -> Health Connect -> local app storage
```

Samsung/source synchronization can delay records. Pairing a watch does not expose every raw sensor to the phone app, and Health Connect reads do not actively trigger all watch measurements. Direct live watch acquisition, if required, is a separate Wear OS companion/integration project.

Use an explicit registry of approved record adapters. Candidate categories include steps, exercise/activity, heart rate, sleep, oxygen saturation, respiratory rate and skin temperature, but implement/request only supported categories justified by the study and available SDK.

Per category distinguish:
1. Health Connect provider SDK availability.
2. Required platform feature support, when applicable.
3. Read permission.
4. Whether records exist within an explicitly defined lookback period.
5. Record origin, measurement time and freshness.

No records in a period does not establish hardware absence. Do not label historical imports live. Preserve temperature semantics; skin temperature is not core body temperature.

Implement incremental synchronization with persisted change tokens/checkpoints where supported, pagination, deduplication using source record identity/version, updates/deletions, and expired-token recovery. Preserve source intervals and avoid summing overlapping phone/watch steps.

Use background reads only when feature support and separate permission allow them. Otherwise expose that foreground synchronization is required. Periodic work is inexact, not a real-time schedule; feature support, history-access limits and background permission must be validated against the actual SDK.

## 9. Local persistence

Target: Room for configuration, consent, sessions, source checkpoints, events, manifests and upload queue; app-private segment files for high-volume observations. Low-volume records may use Room after performance testing.

The initially generated development slice used synced JSONL files, a bounded executor, a 50 MB stop limit and motion decimation to at most 5 saved observations/second/stream. These are historical prototype defaults, not confirmed final settings or validated research policy. That slice lacked production encryption and authenticated ownership.

Minimum target observation fields:

```json
{
  "schemaVersion": 1,
  "observationId": "stable-id",
  "ownerUid": "firebase-uid-or-explicitly-unowned-test-state",
  "participantId": "pseudonymous-study-id",
  "deviceId": "installation-id",
  "sessionId": "session-id",
  "stream": "accelerometer",
  "eventTimeUtc": "original-measurement-time",
  "receivedTimeUtc": "ingestion-time",
  "persistedTimeUtc": "local-write-time",
  "monotonicTimeNanos": 0,
  "clockContextId": "boot-or-clock-mapping-id",
  "source": {"type": "phone_sensor", "identifier": "source-id"},
  "values": {"x": 0.0, "y": 0.0, "z": 0.0},
  "units": "m/s2",
  "quality": {},
  "policyVersion": "policy-id",
  "consentVersion": "consent-id"
}
```

This is a target envelope, not necessarily the current on-disk schema. Design explicit migrations. Health records additionally need original record IDs/origin/version and start/end intervals. Monotonic times need clock/boot mapping. Persist stable IDs before export.

Define hard storage limits, backpressure, partial-write recovery, segment sealing, retention, deletion and database/file reconciliation. Never silently discard observations or claim crash-proof persistence without tests.

## 10. Identity and ownership

See AUTHENTICATION.md for current Google setup and known resolved failures.

- Firebase UID owns cloud resources; a research pseudonym is separate and not proof of anonymization.
- New sessions/batches bind to an owner at creation, never by whichever user happens to upload.
- Historical local-test files remain unowned and upload-ineligible until a reviewed, explicit migration decision.
- Logout must coordinate collection, workers and owner isolation.
- Developer roles are trusted-backend custom claims, not editable profile fields.
- Session restoration must not silently expand collection/upload consent.

## 11. Firebase organization and security boundary

Proposed Firestore paths:

```text
users/{uid}
users/{uid}/consents/{consentId}
users/{uid}/devices/{deviceId}
users/{uid}/policies/{policyId}
users/{uid}/batches/{batchId}
users/{uid}/collectionEvents/{eventId}
```

Proposed Storage path:

```text
participants/{uid}/{deviceId}/{date}/{batchId}.jsonl.gz
```

These are design paths, not verified deployed resources. Firestore holds metadata, not a document per high-frequency observation. Batch manifests need owner, immutable object path, streams, range, count, schema/policy/consent versions, checksum and lifecycle state.

Rules must deny by default, enforce owner identity, restrict writable fields and allowed transitions, prevent role escalation and restrict object paths/size/content attributes. A client-written manifest is not trusted evidence of server validation. Backend/Admin SDK operations must authorize independently. Test rules before enabling participant uploads. Keep development and production projects separate.

Cloud Storage requires the Blaze billing plan under current Firebase requirements. Confirm budget, region, retention and governance before enabling real uploads. No actual billing/project provisioning is claimed here.

## 12. Local-first upload pipeline — next implementation milestone

```text
Persist -> seal immutable batch -> durable manifest/queue entry
        -> upload Storage object -> reconcile Firestore metadata
        -> defined verification -> explicit retention decision
```

Requirements:
- Separate explicit cloud consent and a default-off upload control.
- Initially support an explicit upload request; automatic thresholds remain undecided.
- WorkManager constraints/retries with stable batch IDs and bounded batches.
- Persist owner UID in work/queue state; verify authenticated identity and consent before transfer.
- Distinguish retryable failures from permanent authorization/configuration problems.
- Use checksums and idempotent reconciliation; Storage and Firestore are not one transaction.
- Never mark uploaded/verified merely because work was enqueued.
- Never delete local data merely because transfer began.
- Define verification strength explicitly; transferred is not server-validated or downstream-processed.
- Resume interrupted batches without reassigning ownership or duplicating observations.

Suggested queue states:
PENDING -> BUILDING -> READY -> UPLOADING -> UPLOADED -> VERIFIED -> RETAINED/DELETED,
with RETRY_WAIT/FAILED and interruption recovery paths.

## 13. Privacy, consent and operational safeguards

Before participant use, define purpose/version/category consent, upload destinations, retention, withdrawal, deletion, backup policy and local encryption/key management. App-private/no-backup storage is not a complete encryption specification. Do not log credentials or measurement payloads. Minimize identity linkage. Restrict researcher access separately from developer access. Review external AI transfers separately.

AI remains an optional future policy proposer. Deterministic validation must bound rates/resources, supported sources, permission, consent, freshness and rollback. User Stop always wins.

## 14. Validation and delivery priorities

Immediate next work:
1. Confirm post-login routing and restored sessions in current source.
2. Bind new sessions to identity and define legacy-test-data handling.
3. Implement/test owner-only Firebase rules.
4. Add upload consent, immutable batch builder and durable queue.
5. Add Storage upload/Firestore reconciliation with retries and retention safeguards.

In parallel, audit the user-tested background and Health Connect implementations rather than assuming their existence.

Required device tests: extended screen-off collection, battery/thermal impact, actual sample timing, offline persistence, queue overflow, disk pressure/partial files, permission revocation, sensor absence, health-source absence, delayed/edited/deleted health records, overlapping steps, clock changes, lifecycle interruptions, logout/account switching, upload retries and rules authorization.

Establish measurable coverage and interruption thresholds. A working sign-in or visible reading does not qualify the entire system for research deployment.

## References

- AUTHENTICATION.md — current authentication status and troubleshooting.
- https://developer.android.com/develop/background-work/services/fgs
- https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
- https://developer.android.com/develop/background-work/services/fgs/service-types
- https://developer.android.com/health-and-fitness/health-connect
- https://developer.android.com/health-and-fitness/health-connect/features/availability
- https://developer.samsung.com/health/health-connect-faq.html
- https://firebase.google.com/docs/auth/android/google-signin
- https://firebase.google.com/docs/rules/rules-and-auth
- https://firebase.google.com/docs/storage/android/upload-files
- https://firebase.google.com/docs/storage/faqs-storage-changes-announced-sept-2024

Status evidence: user reports and development artifacts in the project conversation through 2026-11-14. Latest implementation has not been audited or built by the assistant.
