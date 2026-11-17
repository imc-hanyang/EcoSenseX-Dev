# Android Health Data Collection — Architecture and Current Status

Updated: 2026-11-17
Status: Development prototype. Phone collection with ten streams, background recording, Google sign-in, Health Connect import, direct Wear OS heart rate and Firestore export are implemented; the user built and ran the app on 2026-11-17 after the device-context collectors were added. The AgentSense agent and default-on streams were added afterwards and have **not yet been built or run**. Nothing here is qualified for participant deployment.

## 1. Purpose

A native Android app for consent-based passive sensing in longitudinal studies: phone sensors and device context, Samsung Health records via Health Connect, and heart rate from a paired Wear OS watch. Data is persisted locally first, exported to Firebase under the participant's identity, and an on-device agent (AgentSense) works to keep data flowing without breaching the study contract.

## 2. Implementation status

| Area | Status | Remaining work |
|---|---|---|
| Compose UI | Dashboard rebuilt 2026-11-17: grouped stream cards, status card, consent, storage, export, health, watch and agent cards | Built before the agent card; rebuild needed |
| Phone collection | 10 streams (§6). Built and run by the user | Field test of timing, battery and lifecycle cases |
| Default-on streams | Implemented: available streams switch on after consent; per-account opt-out | Not yet built |
| Background recording | Foreground service (health + location types), 5 s tick, wake lock renewal | Lifecycle matrix (§15) |
| Google authentication + enrollment | Working (see AUTHENTICATION.md) | Developer login is still a UI stub |
| Health Connect import | Heart rate, steps, sleep, exercise from Samsung Health; change tokens; separate consent | Background read support varies by device |
| Direct watch heart rate | `:wear` module: live (MeasureClient) and passive (PassiveMonitoringClient) | Other passive data types not yet added |
| Export | Firestore batch documents with acknowledgements and pruning | Rules review; Storage-based batches not used |
| AgentSense agent | Implemented 2026-11-17 (§13), default mode FULL | Not yet built; contract is DRAFT |
| Unit tests | Predictor (18 published cases) and feature builder | Not yet run |

The latest source is the authority. This document describes it as of the date above.

## 3. Core constraints

- Continuous recording is best effort, not a 24/7 guarantee. Home, screen lock, Recents swipe, force-stop, reboot and OS process death are different events.
- A granted permission or paired watch does not guarantee observations exist. No callback means "waiting", never a synthetic zero.
- Health Connect imports records; it is not a live sensor feed.
- Collection consent, export consent, health import/export consent, platform permissions, stream selection and agent mode are separate states.
- No network request is required to persist a measurement.
- The agent and any remote policy cannot expand consent or override the participant's Stop, stream opt-outs or "Sync now".

## 4. Runtime architecture

```text
MainActivity (auth, enrollment, routing)
  └─ DashboardScreen ── consent, stream switches (default-on), Start/Stop, cards
        │
        ▼
CollectionService (foreground, 5 s tick) ──► LocalCollector (single writer)
        │                                     ├─ SensorManager: steps, accelerometer, gyroscope
        │                                     ├─ LocationManager: location
        │                                     ├─ ActivitySource: Play services activity recognition
        │                                     └─ DeviceStateSources: battery, screen, network, light, app visibility
        │                                              │
        │                       persist() ─► collection/{session}.jsonl (append, fsync)
        │                                  └─► observer hook (stream id; values for battery/screen/network only)
        │                                              │
        └─ AgentRuntime ──► SensingAgent (15-min windows, predictor, rules, contract, learning)
                               ├─ actions → LocalCollector / UploadGate / participant notifications
                               └─ decision records → persisted as stream "agent"

Session sealed ─► SyncJobs / UploadWorker (WorkManager) ─► Firestore participants/{pid}/batches/{id}
HealthImporter / HealthJobs ─► samsung-health-import.sqlite ─► participants/{pid}/healthRecords/{key}
:wear app ─► Wearable MessageClient ─► PhoneWatchService ─► direct-watch.sqlite ─► participants/{pid}/batches/watch_{id}
```

UI observes runtime and persisted state; composables never own recording lifetime. Export reads persisted data only.

## 5. Packages (`:app`)

| Package | Responsibility |
|---|---|
| `feature/auth` | Google sign-in (Credential Manager → Firebase Auth), participant enrollment transaction, developer-login stub |
| `feature/dashboard` | Dashboard, stream rows, storage, export, Health Connect, watch and AgentSense cards, permissions screen |
| `background` | `CollectionService`, `CollectionRuntime` (singleton collector), `SessionGate` (bound uid/pid/epoch), `SyncJobs` + `UploadWorker` |
| `collection` | `LocalCollector` (stream registry, single writer, sampling policy), `DeviceStateSources`, `ActivitySource` |
| `export` | `FirestoreSync`: session ownership markers, sealing, batch drain, export adapter registry |
| `health` | Health Connect import (`HealthImporter`), SQLite queue (`HealthStore`), import/export workers |
| `watch` | Phone side of direct watch heart rate: message service, SQLite queue, export worker |
| `agent` | AgentSense: package parsing and predictor, windows and features, state, decision loop, Android runtime |
| `settings` | `ConsentPreferences`: per-account collection/export consent and stream opt-outs |

Directory layout and build configuration: PROJECT_CONFIGURATION.md.

## 6. Phone streams

| Stream | Source | Rate | Permission | Values recorded |
|---|---|---|---|---|
| steps | Step counter | On change | Physical activity | Raw counter, steps since baseline, reset flag |
| location | Network/GPS providers | 5 s (60 s when reduced) | Location | Latitude, longitude, accuracy |
| accelerometer | SensorManager | ≤ 5 saved/s (1/s when reduced) | — | x, y, z |
| gyroscope | SensorManager | ≤ 5 saved/s (1/s when reduced) | — | x, y, z |
| activity | Play services activity recognition | ~60 s | Physical activity | Most probable activity, confidence, candidates, `stationary` |
| light | Light sensor | ≥ 1/min, or on ≥ 10 lx change | — | Illuminance (lx) |
| battery | Battery/power broadcasts + 2 min heartbeat | Event + heartbeat | — | Level, charging, plug type, battery saver, temperature |
| screen | Screen on/off, user present + heartbeat | Event + heartbeat | — | Screen on, keyguard locked, in use |
| network | Default network callback + heartbeat | Event + heartbeat | — | Transport, wifi/mobile/offline, validated, metered |
| app_visibility | UsageStatsManager events | Polled every 60 s | Usage access (Settings) | Salted SHA-256 of foreground package, app category, collector-app flag |

- **Default-on with opt-out.** After collection consent, every available stream is switched on; missing runtime permissions are requested together once per dashboard visit. A stream the participant switches off is stored per account (`ConsentPreferences.streamOptOut`) and stays off. Usage access must be granted in Settings, so that row waits for the participant.
- **Two sampling paths for device state.** Event callbacks capture transitions; the heartbeat takes a direct read so every 15-minute window holds at least one sample even when Doze defers broadcasts.
- **App visibility is pseudonymised** with a per-install salt; raw package names require `RECORD_RAW_PACKAGE_NAMES = true` and protocol approval.
- **Consent version** `background-phone-collection-v3` (new categories invalidated v2). The consent text now states streams are on by default; the version was not bumped for that wording change.
- Recording starts only from the visible app (Start); it is never started automatically.

## 7. Local persistence (app-private, no-backup storage)

| Path | Content |
|---|---|
| `collection/{sessionId}.jsonl` | Observations, one JSON object per line, appended and fsynced |
| `cloud-state/{sid}.owner.json`, `.sealed`, `{chunk}.ack` | Session ownership, seal markers, per-chunk server acknowledgements |
| `consent-settings/{sha256(project:uid)}.json` | Collection/export consent and versions, stream opt-outs |
| `background-active-session.json` | Bound uid/pid/epoch (`SessionGate`) |
| `samsung-health-import.sqlite` | Health records queue, change tokens, previews |
| `direct-watch.sqlite` | Watch links, batches, status |
| `agentsense/state.json`, `agentsense/upload-gate.txt` | Agent learning/budget state; upload deferral |
| `app-visibility-salt.bin` | Pseudonymisation salt |

Observation envelope (`schemaVersion` 1): `observationId`, `sessionId`, `clockContextId`, `clockAnchor`, `stream`, `eventTimeUtcMillis`, `receivedTimeUtcMillis`, `savedTimeUtcMillis`, `monotonicTimeNanos`, `source`, `values`, `units`, `quality`, `policyVersion` (`background-phone-v3`), `consentVersion`. Ownership is bound per session by the owner marker, not per observation.

- Sessions rotate every 60 s while recording; each rotation registers a new owner marker and seals the previous session.
- Storage cap 50 MiB: the writer keeps a running total (rescan every 500 writes or above 80 % of the cap) and stops collection safely at the cap.
- Turning a stream off stops acquisition; it never deletes saved data.

## 8. Identity and ownership

See AUTHENTICATION.md.

- Firebase UID owns cloud resources; the participant ID (`pid`, zero-padded counter) comes from an enrollment transaction (`participantEnrollments/{uid}`, `enrollmentCounters/participants`, `participants/{pid}`).
- `SessionGate` binds uid, pid and an epoch; workers carry them and re-check before every transfer.
- Logout or account change stops collection, cancels workers, clears enrollment and switches streams off (not recorded as opt-outs).

## 9. Export

```text
Seal session → UploadWorker (WorkManager, network required)
  → read JSONL → adapter per stream → chunks ≤ 100 samples / 128 KB
  → Firestore participants/{pid}/batches/{sid}_{chunk} → .ack file
  → after every chunk is acknowledged: delete source, markers and acks (auto-managed sessions only)
```

- **Adapter registry** (`FirestoreSync.ADAPTERS`): every stream the collector can persist must have an entry, including `agent` → `agent_decision`. A missing adapter is a permanent failure that blocks export.
- Up to 8 batches per worker run; permanent errors (permission denied, invalid argument, unauthenticated, malformed data) block export until "Sync now".
- `UploadGate`: an AgentSense deferral makes `SyncJobs.request` and `UploadWorker` skip; "Sync now" clears it.
- Health records and watch batches export through their own workers and require their own consents plus general export consent.
- Cloud Storage was in the original design; the implementation stores batches as Firestore documents.

## 10. Health Connect and Samsung Health

```text
Galaxy Watch → Samsung Health (phone) → Health Connect → HealthStore → Firestore healthRecords
```

- Types: heart rate, steps, sleep sessions, exercise sessions; origin filter `com.sec.android.app.shealth`.
- First import: 7-day snapshot with the change token taken before the snapshot; then incremental changes, deletions mirrored, token stored after rows are durable; expired token is an error, never a silent reset.
- Background reads only when the feature is available and its permission granted.
- These records are delayed by Samsung's own sync and cannot be made live.

## 11. Direct Wear OS heart rate (`:wear`)

- Live: `MeasureClient` while the watch activity is visible. Passive: `PassiveMonitoringClient` for `HEART_RATE_BPM`, re-registered after boot.
- Phone and watch link with a token offered by the phone and accepted on the watch; samples travel over the Wearable Data Layer (`/hdc/watch/v1/*`) and are acknowledged only after the phone's SQLite transaction commits.
- Separate phone-side consents for receiving, passive data and export.
- Extension path: more passive data types (steps, calories, distance) on the same transport. Raw sensors (PPG, inter-beat interval, 25 Hz accelerometer) would need the Samsung Health Sensor SDK, which requires Samsung Partner Program approval for distribution.

## 12. Dashboard contract

Neutral surfaces, one accent, no fabricated values. Shows recording state and reporting count, collection consent, Start/Stop, grouped stream cards (Phone sensors, Device context) with per-stream status coloured by severity and the last saved reading, the AgentSense card, local storage against the cap, export, Samsung Health records and direct watch heart rate.

## 13. AgentSense agent

**Package.** `assets/agentsense/{predictor,rules_pack,contract}.json` v1.0.0, used unchanged. New versions replace the files without code changes. The contract is **DRAFT**.

**Lifecycle.** Attached by `CollectionService` after collection starts, ticked every 5 s, detached on stop. It never outlives the foreground service and never revives a killed process. Any agent exception pauses the agent for that run; collection continues.

**Consent boundary.** The collector passes the agent each observation's stream id; values only for battery, screen and network. Sensor values are never visible to the agent (contract: "timestamps only").

**Each 15-minute window** (local clock):
1. Close the window; backfill windows missed while not running (after a clean Stop they are "off", otherwise silent).
2. Verify the previous decision (did the target streams report?), update Beta posterior and marginal costs.
3. Compute the 17 features, gap risk and high-risk flag (threshold 0.005939); match rules.
4. Derive situations; take candidate actions from the action map; drop those without contract consent, excluded by mode, demoted, redundant or over budget.
5. Utility `U = p·v·D − Σ price·cost`, with p drawn by Thompson sampling; act if best U > 0; 10 % holdback when the top two are within 0.05 h; data-floor exception takes the most likely fix.
6. Log the full decision as an `agent` record.

**Modes.** SHADOW (decide and log only), SAFE (agent-consented actions), FULL (also participant requests). Default FULL; switchable on the dashboard; SHADOW undoes active effects.

**Actions.** `restart_sensing`, `lower_sampling` / `restore_sampling`, `reduce_gps_rate`, `defer_uploads` (≤ 6 h; cleared on charging, expiry or reconnection), `flush_uploads`, `buffer_locally` (no-op, local-first already). Participant requests — battery optimization, location on, missing permission — are optional notifications that only open the relevant Settings page, delivered through the attention gate: 09:00–21:00, phone in use, ≤ 3 per day, ≥ 2 h apart, queued up to 2 h.

**Known package issues, handled in code.**
- `stationary` needs activity values, which the contract forbids, so `reduce_gps_rate` is never proposed.
- `run_heavy_jobs`, `defer_heavy_jobs` and `defer_uploads_until_wifi` are in the action map but not in the contract; they are dropped.
- With the DRAFT prices, participant requests (price 2.0) never win on utility and only occur through the data-floor exception; `flush_uploads` fires every window while charging on Wi-Fi.

Design choices where the spec is silent are recorded in the project note `agentsense-integration.md`.

## 14. Privacy and safeguards

Before participant use: approved purpose/version/category consent, upload destinations, retention, withdrawal and deletion, backup policy, local encryption and key management (none beyond app-private storage today), researcher vs developer access, and IRB review of the agent's participant requests. Do not log credentials or measurement payloads. User Stop, opt-outs and "Sync now" always win over the agent.

## 15. Open decisions and validation

| Item | Detail |
|---|---|
| Contract | Confirm the DRAFT contract; resolve `stationary`, unauthorised actions, "remaining gap time" and holdback margin |
| Threshold | Recalibrate 0.005939 on this app's windows (start in SHADOW) |
| Session rotation | 60 s rotation creates ~1,440 sessions and batches per device per day; 15 min would match the agent window |
| Foreground service type | `health` is declared even for selections with only device-context streams |
| Consent wording | Default-on text changed without a consent-version bump |
| Developer login | UI stub only |
| Firebase rules | Owner-only rules for batches, healthRecords and enrollment need review and tests |

Device tests still required: extended screen-off collection, battery and thermal cost, actual sample timing, offline persistence, storage cap, permission revocation, sensor and source absence, delayed/edited/deleted health records, clock changes, Home / lock / Recents / process death / force-stop / reboot, logout and account switching, upload retries and blocking, rules authorisation, and the agent's decisions and participant requests in each mode.

## References

- AUTHENTICATION.md, PROJECT_CONFIGURATION.md
- https://developer.android.com/develop/background-work/services/fgs
- https://developer.android.com/health-and-fitness/health-connect
- https://developer.android.com/health-and-fitness/health-services
- https://developer.samsung.com/health/sensor/faq.html
- https://firebase.google.com/docs/rules/rules-and-auth
