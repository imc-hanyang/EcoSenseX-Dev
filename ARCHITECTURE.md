# Android Health Data Collection — Architecture and Current Status

Updated: 2026-11-17
Status: Development prototype. Phone collection with twelve streams (device_health and app_runtime added 2026-11-18), background recording, Health Connect import and Firestore export are implemented; the user built and ran the app on 2026-11-17 after the device-context collectors were added. The AgentSense agent, default-on streams and email/password sign-in (replacing Google sign-in, 2026-11-18) were added afterwards and have **not yet been built or run**. The direct Wear OS watch link was removed on 2026-11-18 (§11). Nothing here is qualified for participant deployment.

## 1. Purpose

A native Android app for consent-based passive sensing in longitudinal studies: phone sensors and device context, and Samsung Health records via Health Connect. Data is persisted locally first, exported to Firebase under the participant's identity, and an on-device agent (AgentSense) works to keep data flowing without breaching the study contract.

## 2. Implementation status

| Area | Status | Remaining work |
|---|---|---|
| Compose UI | Setup screen gates the dashboard until consent and permissions are complete (2026-11-18); dashboard with grouped stream cards, status, consent, storage, export, health and agent cards | Setup screen not yet built |
| Phone collection | 12 streams (§6). Sampling (2026-11-18): accelerometer/gyroscope 1 Hz, all others every 3 min plus instant state changes. Built and run by the user | Field test of timing, battery and lifecycle cases |
| Default-on streams | Implemented: available streams switch on after consent; per-account opt-out | Not yet built |
| Background recording | Foreground service (health + location types), 5 s tick, wake lock renewal; resumes after reboot, app update and system kill when left running (2026-11-18) | Resume paths not yet built; lifecycle matrix (§15) |
| Email/password authentication + enrollment | Implemented 2026-11-18, replacing Google sign-in (see AUTHENTICATION.md) | Not yet built; Email/Password provider must be enabled in Firebase; developer roles not implemented |
| Health Connect import | Required part of the study (2026-11-18): all 35 non-reproductive record types the phone supports, every source app, up to a year back, one-button permission on the setup screen | Device test of the full import and its export volume |
| Export | Firestore batch documents with acknowledgements and pruning | Rules review; Storage-based batches not used |
| AgentSense agent | v2 implemented 2026-11-25 (§13): contract shield, rule pack, arbiter, Full/Idle/Sleep controller, carry-forward, watchdog, test settings 0–5 | v2 build not yet run on a device; power-model coefficients are placeholders |
| Build and unit tests | `assembleRelease` and 17 JVM unit tests (forecaster vs Python, bin grid, package, features, health encoder) pass in a clean Linux build (2026-11-23) | Run on a device |

The latest source is the authority. This document describes it as of the date above.

## 3. Core constraints

- Continuous recording is best effort, not a 24/7 guarantee. Home, screen lock, Recents swipe, force-stop, reboot and OS process death are different events.
- A granted permission or paired watch does not guarantee observations exist. No callback means "waiting", never a synthetic zero.
- Health Connect imports records; it is not a live sensor feed.
- Collection consent, export consent, health import/export consent, platform permissions and stream selection are separate states. The agent mode is a study setting fixed in code, not a participant choice.
- No network request is required to persist a measurement.
- The agent and any remote policy cannot expand consent or override the participant's Stop, stream opt-outs or "Sync now".

## 4. Runtime architecture

```text
MainActivity (auth, enrollment, routing)
  └─ DashboardScreen ── consent, stream switches (default-on), Start/Stop, cards
        │
        ▼
CollectionService (foreground, 5 s tick) ──► LocalCollector (single writer)
        │                                     ├─ SensorManager: steps, accelerometer (1-min summary), gyroscope
        │                                     ├─ FusedLocationProvider: location
        │                                     ├─ ActivitySource: Play services activity recognition
        │                                     └─ DeviceStateSources: battery, screen, network, light, app visibility
        │                                              │
        │                       persist() ─► collection/{session}.jsonl (append, fsync)
        │                                  └─► observer hook (stream id; values for battery/screen/network only)
        │                                              │
        └─ AgentRuntime ──► AgentCore (contract shield, rules, arbiter, controller, carry-forward, 6-h forecaster)
                               ├─ SamplingPolicy → LocalCollector.applyPolicy / UploadGate / participant requests
                               └─ events (decision, action, mode_change, carry_*, bin_summary, …) → stream "agent"
WatchdogWorker (15 min) ─► silent service restart if heartbeat > 45 min (setting 5)

Session sealed ─► SyncJobs / UploadWorker (WorkManager) ─► Firestore participants/{pid}/batches/{id}
HealthImporter / HealthJobs ─► samsung-health-import.sqlite ─► participants/{pid}/healthRecords/{key}
```

UI observes runtime and persisted state; composables never own recording lifetime. Export reads persisted data only.

## 5. Packages (`:app`)

| Package | Responsibility |
|---|---|
| `feature/auth` | Email/password sign-in, sign-up and password reset (Firebase Auth), participant enrollment transaction |
| `feature/permissions` | `Requirements` (what must be granted), `PermissionsScreen` (setup gate and permissions page), `ParticipantHome` (gate → dashboard) |
| `feature/dashboard` | Dashboard, stream rows, storage, export, Samsung Health panel and AgentSense card |
| `background` | `CollectionService`, `CollectionRuntime` (singleton collector), `SessionGate` (bound uid/pid/epoch), `SyncJobs` + `UploadWorker` |
| `collection` | `LocalCollector` (stream registry, single writer, sampling policy), `DeviceStateSources`, `ActivitySource` |
| `export` | `FirestoreSync`: session ownership markers, sealing, batch drain, export adapter registry |
| `health` | Health Connect import (`HealthImporter`), SQLite queue (`HealthStore`), import/export workers |
| `agent` | AgentSense: package parsing, 6-hour gap forecaster (`agent/forecast`), 15-min windows and situations, state, decision loop, Android runtime |
| `settings` | `ConsentPreferences`: per-account collection/export consent and stream opt-outs |

Directory layout and build configuration: PROJECT_CONFIGURATION.md.

## 6. Phone streams

| Stream | Source | Rate | Permission | Values recorded |
|---|---|---|---|---|
| steps | Step counter | Latest value saved at most every 3 min | Physical activity | Raw counter, steps since baseline, reset flag |
| location | Network/GPS providers | Every 3 min (5 min when reduced) | Location | Latitude, longitude, accuracy |
| accelerometer | SensorManager | 1 per second | — | x, y, z |
| gyroscope | SensorManager | 1 per second | — | x, y, z |
| activity | Play services activity recognition | ~3 min | Physical activity | Most probable activity, confidence, candidates, `stationary` |
| light | Light sensor | Every 3 min (last value repeated when unchanged) | — | Illuminance (lx) |
| battery | Power broadcasts + 3 min heartbeat | 3 min + plug/unplug/battery-saver changes | — | Level, charging, plug type, battery saver, temperature |
| screen | Screen on/off, user present + heartbeat | 3 min + every on/off/unlock | — | Screen on, keyguard locked, in use |
| network | Default network callback + heartbeat | 3 min + every real state change | — | Transport, wifi/mobile/offline, validated, metered |
| app_visibility | UsageStatsManager events | Polled every 3 min | Usage access (Settings) | Salted SHA-256 of foreground package, app category, collector-app flag |
| device_health | PowerManager thermal status/headroom, Process CPU time, StorageStatsManager, StatFs | Thermal change + 3 min heartbeat; storage every 15 min | — | Thermal status (normal…shutdown), headroom, battery temperature, `overheating` (status ≥ severe; battery ≥ 45 °C on Android 9), this app's CPU % since last sample, app code/data/cache bytes, unsent collection bytes, phone free/total space. Phone-wide CPU and CPU/skin temperatures are not available to ordinary apps. Not read by the agent. |
| app_runtime | PowerManager, UsageStatsManager, permission checks, ApplicationExitInfo | 3 min + immediately on any change (checked every 5 s tick and on Doze/battery-saver broadcasts) | — | Doze deep/light, battery saver, battery-optimization exemption, standby bucket, every permission (location precise/approx/all-the-time, activity, notifications, usage access, location services), `changed` field list; first sample per process has `processStart`, uptime and the previous process's exit reason (Android 11+). Health Connect grants not included. |

- **Setup gate.** After sign-in the participant sees only the setup screen until consent and every requirement is met: study consent, automatic-upload consent, health data (one "Allow all health data" button for every Health Connect type plus background and history access), location (precise preferred), location "all the time", location services on, physical activity, notifications, usage access and battery "unrestricted". Consents are given and withdrawn only here; the dashboard has none. Stream permissions can be declined only by not collecting that stream (recorded as an opt-out), so nobody is stuck. Granted items show a check and no button; missing ones show one action. Re-checked on every resume: revoking a permission in Settings brings the setup screen back.
- **Default-on with opt-out.** Every available stream the participant has not opted out of is switched on. Opt-outs are stored per account (`ConsentPreferences.streamOptOut`).
- **Two sampling paths for device state.** Event callbacks capture transitions; the heartbeat takes a direct read so every 15-minute window holds at least one sample even when Doze defers broadcasts.
- **App visibility is pseudonymised** with a per-install salt; raw package names require `RECORD_RAW_PACKAGE_NAMES = true` and protocol approval.
- **Consent versions** `background-phone-collection-v6` (v4 Health Connect records, v5 device health, v6 app runtime) and `automatic-firestore-export-v3` (now covers health records). Each bump requires re-consent; the setup screen asks again automatically.
- **Background and restarts.** Start is always the participant's action; it is remembered (`collectionRunning`). While it stands and consent holds, collection keeps running when the app is closed or swiped away, and resumes after a reboot or app update (`ResumeReceiver`, both Android-sanctioned exemptions) and after the system kills the process (`START_STICKY`, allowed because battery optimization is off). After a background restart, location is used only with "all the time" (Android 14+ refuses otherwise). Stop, logout and consent withdrawal clear it. Force-stop is never overridden.

## 7. Local persistence (app-private, no-backup storage)

| Path | Content |
|---|---|
| `collection/{sessionId}.jsonl` | Observations, one JSON object per line, appended and fsynced |
| `cloud-state/{sid}.owner.json`, `.sealed`, `{chunk}.ack` | Session ownership, seal markers, per-chunk server acknowledgements |
| `consent-settings/{sha256(project:uid)}.json` | Collection/export consent and versions, stream opt-outs |
| `background-active-session.json` | Bound uid/pid/epoch (`SessionGate`) |
| `samsung-health-import.sqlite` | Health records queue, change tokens, previews |
| `agentsense/state-v2.json`, `heartbeat`, `pending.jsonl`, `upload-gate.txt` | Agent v2 state (posteriors, costs, carry, learned params, budgets); service heartbeat; watchdog events; upload deferral |
| `app-visibility-salt.bin` | Pseudonymisation salt |

Observation envelope (`schemaVersion` 1): `observationId`, `sessionId`, `clockContextId`, `clockAnchor`, `stream`, `eventTimeUtcMillis`, `receivedTimeUtcMillis`, `savedTimeUtcMillis`, `monotonicTimeNanos`, `source`, `values`, `units`, `quality`, `policyVersion` (`background-phone-v3`), `consentVersion`. Ownership is bound per session by the owner marker, not per observation.

- Sessions rotate every 60 s while recording; each rotation registers a new owner marker and seals the previous session.
- Storage cap 1 GiB (raised from 50 MiB, 2026-11-18): the writer keeps a running total (rescan every 500 writes or above 80 % of the cap) and stops collection safely at the cap.
- Turning a stream off stops acquisition; it never deletes saved data.

## 8. Identity and ownership

See AUTHENTICATION.md.

- Firebase UID owns cloud resources; the participant ID (`pid`, zero-padded counter) comes from an enrollment transaction (`participantEnrollments/{uid}`, `enrollmentCounters/participants`, `participants/{pid}`).
- `SessionGate` binds uid, pid and an epoch; workers carry them and re-check before every transfer.
- Logout or account change stops collection, cancels workers, clears enrollment and switches streams off (not recorded as opt-outs).

## 9. Export

```text
Seal session (every 60 s) → queued → CollectionService requests an upload every 10 min (`SyncJobs.UPLOAD_INTERVAL_MINUTES`) and immediately when the phone reconnects (default-network callback); UploadWorker (WorkManager, network required) runs it. Periodic WorkManager job every 15 min is the fallback when the service is not running. "Sync now", Stop and re-consent upload immediately. After ≥ 10 min offline with data waiting, a quiet "Back online: uploading saved data" notification is shown (at most once per 3 h)
  → read JSONL → adapter per stream → chunks ≤ 100 samples / 128 KB
  → Firestore participants/{pid}/batches/{sid}_{chunk} → .ack file
  → after every chunk is acknowledged: delete source, markers and acks (auto-managed sessions only)
```

- **Batch metadata** (2026-11-18): every batch carries `uploadedAt` (server timestamp), `clientUploadTimeUtcMillis` and `device` {appVersionName, appVersionCode, manufacturer, model, androidRelease, androidSdk, securityPatch}. Upload delay = `uploadedAt` − sample `savedTimeUtcMillis`.
- **Adapter registry** (`FirestoreSync.ADAPTERS`): every stream the collector can persist must have an entry, including `agent` → `agent_decision`. A missing adapter is a permanent failure that blocks export.
- Up to 8 batches per worker run; permanent errors (permission denied, invalid argument, unauthenticated, malformed data) block export until "Sync now".
- `UploadGate`: an AgentSense deferral makes `SyncJobs.request` and `UploadWorker` skip; "Sync now" clears it.
- Health records export through their own worker (up to 50 documents per run) under the same automatic-upload consent.
- Cloud Storage was in the original design; the implementation stores batches as Firestore documents.

## 10. Health Connect records

```text
Any app or watch → Health Connect → HealthImporter → samsung-health-import.sqlite → Firestore participants/{pid}/healthRecords/{key}
```

- **Required, not optional.** Imported under study consent, exported under automatic-upload consent; no separate health consents or per-type selection.
- **Types:** every record type in connect-client 1.1.0 (41), minus cycle tracking and sexual activity (`HealthTypes.INCLUDE_REPRODUCTIVE_HEALTH = false`), so 35. Skin temperature, planned exercise and mindfulness are used only where the phone's Health Connect supports those features.
- **Sources:** all apps (Samsung Health, Google Fit, Fitbit, …); the origin package is stored on each record.
- **Permissions:** one request for every read permission plus background reads (required) and history (asked for, not required). Health Connect may stop showing its dialog after refusals; the button then opens Health Connect's settings.
- **Encoding (schema v2):** `HealthRecordEncoder` reads each record's public getters, so every type is exported without per-type code; units become `{value, unit}` in one canonical unit, instants epoch ms, offsets seconds. Series above 250 KB are split into parts without losing samples.
- **Import:** first a snapshot of up to 365 days (Health Connect limits it to 30 days before the first grant without history access), change token taken before it; then incremental changes, deletions mirrored, token stored after rows are durable. One failing type no longer stops the others.
- Records arrive when the source app syncs; they cannot be made live. Exercise routes need a separate per-session consent in Health Connect and are not read.

## 11. Direct Wear OS link (removed)

The `:wear` module, the phone-side `watch` package and the dashboard watch card were removed on 2026-11-18. The last version with them is commit `2b7ad5e`. On upgrade the app cancels leftover `direct-watch-jobs` work; an existing `direct-watch.sqlite` stays on the phone, unused. Uninstall "Collector Watch" from test watches to end its passive heart-rate registration.

Re-adding live watch data later: Wear OS Health Services (live while the watch app is open, passive in the background) over the Wearable Data Layer; raw sensors (PPG, inter-beat interval, 25 Hz accelerometer) would need the Samsung Health Sensor SDK, which requires Samsung Partner Program approval for distribution.

## 12. Dashboard contract

Neutral surfaces, one accent, no fabricated values. The permissions page (setup gate or from the dashboard) lists only actionable items; the dashboard version adds the optional Samsung Health panel with buttons shown only when they apply. The dashboard shows recording state and reporting count, collection consent, Start/Stop, grouped stream cards (Phone sensors, Device context) with per-stream status coloured by severity and the last saved reading, the AgentSense card, local storage against the cap, export and Samsung Health records.

## 13. AgentSense agent (v2, 2026-11-25)

**Package.** `assets/agentsense/{contract,rules,gap_forecaster}.json`. `contract.json` = v2 testbed contract (`agentsense-testbed` v1); `rules.json` = 33 rules + 12 actions with priors, probes, cooldowns and power-model parameters. At start the app also reads `contracts/{study_id}` (field `json`) from Firestore; a valid newer contract replaces the asset, an invalid one is rejected and logged (`contract_check` with `invalid_field`).

**Code** (`agent/`): `Contract` (parse + range validation), `RulePack`, `Arbiter` (fused Beta posteriors per action × 4-bit context class, Thompson sampling, U = p·v·D − Σλ·c, floor override, 10 % holdback, demotion < 0.2 after 5 trials, cost learning η = 0.1), `Controller` (Full/Idle/Sleep, low-battery flag, thermal pause, night window), `CarryForward`, `AgentCore` (loop, probes, budgets, logging), `AgentRuntime` (Android glue), `forecast/` (6-h gap forecaster, bins count real + carried samples). `background/WatchdogWorker`, `collection/SamplingPolicy`, `feature/debug/DebugDialog`.

**Shield order.** Safety > consent > floors > budgets. Every candidate action passes the shield before scoring; blocks are logged (`shield_block`).

**Sampling (Full).** Location 5 min balanced, accelerometer 1-min summary, gyroscope raw 1 Hz, activity 5 min + transitions, app usage 10 min, uploads hourly (Wi-Fi or charging unless "Sync now"). Low-battery and Idle/Sleep presets slow streams to 10 min, never below contract floors.

**Modes.** Idle: still + screen off 10 min. Sleep: inside the learned night window (default 00:00–05:00) for 20 min. Any trigger (screen on, motion, activity change, charger) returns to Full. Low battery: ≤ 20 %, or ≤ 40 % with alert, or battery budget used; clears when charging or > 30 %. Thermal: SEVERE or ≥ 42 °C pauses sensors; resume < 38 °C one stream at a time (accelerometer first, location last); backoff 5/10/20 min.

**Carry-forward.** In Idle/Sleep, location/accelerometer/gyroscope/activity are marked carried (expire 10 min without a real sample). Bins count carried slots as data (`count_carried`); a changed real sample (> 150 m, accel std > 0.15, gyro > 0.1 rad/s) ends carry and is logged as a wrong skip.

**Learning.** PER-NIGHT (night window), PER-IDLE-TIMER, PER-CHARGE; posterior and cost updates after each verified action (`action_outcome`).

**Test settings (hidden debug screen: tap the AgentSense logo 7×).** 0 minimal/baseline, 1 safety only, 2 + low-battery adaptation, 3 + modes and carry-forward, 4 = 2 + 3, 5 everything incl. health actions and participant notifications (default). Also: device tier, mark pickup/alarm, 1,000-call timing loop, report now. The setting is logged on every event.

**Logs.** Stream `agent` → `agent_decision`. Every event carries ts, device_model, device_tier, app_version, model_version, contract_version, setting, rule_pack_version. Types: decision (every 15 min), action, action_outcome, mode_change, carry_start/end, bin_summary, forecast, forecast_label, battery (every 15 min), thermal, low_battery, shield_block, holdback, posterior_update, cost_update, learned_param, night_window, contract_check (daily), contract_report (weekly), mark, perf. Read with `tools/check_agent.py`.

**Consent boundary.** The agent sees stream ids, timestamps and values only for battery, screen, network and the carry-forward change tests (computed on device, never logged). User Stop, opt-outs and "Sync now" always win.

Design choices where the spec is silent are recorded in the project note `agentsense-integration.md`.

## 14. Privacy and safeguards

Before participant use: approved purpose/version/category consent, upload destinations, retention, withdrawal and deletion, backup policy, local encryption and key management (none beyond app-private storage today), researcher vs developer access, and IRB review of the agent's participant requests. Do not log credentials or measurement payloads. User Stop, opt-outs and "Sync now" always win over the agent.

## 15. Open decisions and validation

| Item | Detail |
|---|---|
| Contract | Confirm the DRAFT contract; resolve `stationary`, unauthorised actions, "remaining gap time" and holdback margin |
| Forecaster | Review shadow `forecast` logs: alert share (~10 %), calibration, and the effect of counts above the training range |
| Active mode | FULL since 2026-11-23 while the contract is still DRAFT: confirm the contract, prices and participant-request wording with the study team / IRB |
| Session rotation | 60 s rotation creates ~1,440 sessions and batches per device per day; 15 min would match the agent window |
| Foreground service type | `health` is declared even for selections with only device-context streams |
| Consent wording | Default-on text changed without a consent-version bump |
| Developer access | Stub removed; developers use email accounts, roles via server-set custom claims still to build |
| Play policy | `ACCESS_BACKGROUND_LOCATION` and `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` need declarations or are restricted on Google Play; fine for direct study distribution |
| Contract wording | App-level restarts (boot, update, sticky) are not agent actions, but the contract's "no diehard techniques" clause should state that they are acceptable |
| Required items | Notifications, unrestricted battery, upload consent and all health data cannot be declined; confirm this with the study team / IRB |
| Reproductive health | Cycle-tracking and sexual-activity records are excluded by default; including them needs protocol approval, the flag and their manifest permissions |
| Health Connect on Play | Each READ_ health permission needs a declared purpose in the Play Console if distributed there |
| Email verification | Not required at sign-up (study decision); typos cannot be recovered by password reset |
| Firebase rules | Owner-only rules for batches, healthRecords and enrollment need review and tests |

Device tests still required: extended screen-off collection, battery and thermal cost, actual sample timing, offline persistence, storage cap, permission revocation, sensor and source absence, delayed/edited/deleted health records, clock changes, Home / lock / Recents / process death / force-stop / reboot, logout and account switching, upload retries and blocking, rules authorisation, and the agent's v2 decisions, modes, carry-forward and logs.

## References

- AUTHENTICATION.md, PROJECT_CONFIGURATION.md
- https://developer.android.com/develop/background-work/services/fgs
- https://developer.android.com/health-and-fitness/health-connect
- https://developer.android.com/health-and-fitness/health-services
- https://developer.samsung.com/health/sensor/faq.html
- https://firebase.google.com/docs/rules/rules-and-auth
