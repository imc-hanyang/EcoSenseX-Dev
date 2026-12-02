# Architecture

EcoSenseX 2.2 (versionCode 8). The source code is the authority; this document describes it.

**Naming.** The app and its agent are both called EcoSenseX (formerly ANCHORDataCollector / ANCHOR, and before that Health Data Collector / AgentSense). Some technical identifiers keep the old names so that updates install over earlier versions and existing data stays compatible:

- the application ID and package `com.example.healthdatacollector`
- the Firestore study ID `agentsense-testbed`
- the asset folder `assets/agentsense/`
- the agent's private files, notification channel IDs and stream names

## 1. Purpose and scope

The app supports consent-based passive sensing in longitudinal studies. It:

- records phone sensors and device context
- imports health records from Health Connect
- keeps everything on the phone until the server acknowledges it
- uploads under the participant's study code

The EcoSenseX agent keeps collection running within a study contract. A help desk supports participants.

## 2. Design principles

- **Best effort, honestly reported.** Continuous recording is not guaranteed. Home, screen lock, swiping the app away, force-stop, reboot and the system killing the process are different events. Missing data stays missing; the app never fabricates a value ("waiting" is not zero).
- **Local first.** Recording never needs the network. Data is appended to local files and deleted only after the server acknowledges it.
- **Separate states.** Collection consent, upload consent, platform permissions and stream selection are tracked independently.
- **The participant always wins.** Stop, stream opt-outs and "Sync now" override the agent and any remote configuration. Nothing can widen consent.
- **Least data out.** The agent and the help desk see only what they need. Foreground apps are pseudonymised, and nothing logs credentials or sensor values in diagnostics.

## 3. Runtime overview

```text
MainActivity (sign-in, enrollment, routing)
  └─ ParticipantHome ── setup gate (consent + permissions) ─► DashboardScreen
                                                               ├─ streams, Start/Stop, storage, upload, health, agent card
                                                               └─ Help (assistant)
CollectionService (foreground service, 5 s tick)
  ├─► LocalCollector (single writer)
  │     ├─ SensorManager: steps, accelerometer (1-min summaries), gyroscope
  │     ├─ FusedLocationProvider: location
  │     ├─ ActivitySource: activity recognition + activity transitions
  │     └─ DeviceStateSources: light, battery, screen, network, foreground app, device health, app runtime
  │            persist() ─► collection/{session}.jsonl (append, fsync) ─► observer ─► the agent
  ├─► AgentRuntime ─► AgentCore (contract shield, rules, arbiter, controller, carry-forward, 6-hour forecaster)
  │                    ├─ SamplingPolicy ─► LocalCollector.applyPolicy
  │                    ├─ UploadGate, participant requests (notifications)
  │                    └─ events ─► stream "agent"
  └─► SyncJobs: hourly upload request + on reconnect
WatchdogWorker (every 15 min) ─► silent service restart if the heartbeat is older than 45 min
UploadWorker (WorkManager) ─► Firestore participants/{pid}/batches/{sessionId}_{chunk}
HealthJobs ─► HealthImporter ─► local SQLite queue ─► participants/{pid}/healthRecords/{key}
Help screen ─► participants/{pid}/helpQuestions/{id} ─► Cloud Function answerHelpQuestion ─► Gemini
```

The UI observes runtime and persisted state; composables never own the recording lifetime. Uploads read persisted data only.

## 4. Packages (`:app`)

| Package | Responsibility |
|---|---|
| `feature/auth` | Email/password sign-in, sign-up, password reset; enrollment transaction |
| `feature/permissions` | Requirements, setup gate and permissions page, `ParticipantHome` |
| `feature/dashboard` | Dashboard, stream rows with purpose ("?") dialogs, storage, upload panel, Health Connect panel, agent card |
| `feature/help` | Help screen and "still stuck?" banner |
| `feature/debug` | Hidden study-team screen (test setting, device tier, marks, timing loop) |
| `assistant` | Help-desk logic: instant explanations, on-phone checks, question records, KakaoTalk hand-off |
| `agent` | EcoSenseX agent: contract, rule pack, arbiter, controller, carry-forward, core loop, Android runtime; `agent/forecast` 6-hour gap forecaster |
| `background` | `CollectionService`, `CollectionRuntime`, `SessionGate`, `SyncJobs` + `UploadWorker`, `WatchdogWorker` |
| `collection` | `LocalCollector`, `SamplingPolicy`, `DeviceStateSources`, `ActivitySource` |
| `export` | `FirestoreSync`: session ownership, sealing, batch upload, stream adapters |
| `health` | Health Connect import, SQLite queue, import/export workers, record encoder |
| `settings` | `ConsentPreferences`: per-account consents and stream opt-outs |

## 5. Phone streams

Rates are for Full mode. The agent slows streams in its Idle, Sleep and low-battery modes (§11), never below the contract's floors.

| Stream (Firestore name) | Source | Rate | Permission | Values |
|---|---|---|---|---|
| steps (`phone_steps`) | Step counter | Latest value, at most every 3 min | Physical activity | Raw counter, steps since baseline, reset flag |
| location (`location`) | Fused location provider, balanced power | Every 5 min | Location ("all the time" for background restarts) | Latitude, longitude, accuracy |
| accelerometer (`accelerometer_summary`) | Accelerometer at 5 Hz | One summary per minute | — | Mean x/y/z, magnitude mean and SD, sample count, window |
| gyroscope (`gyroscope_raw`) | Gyroscope | 1 per second | — | x, y, z |
| activity (`activity_recognition`) | Play services activity recognition | Every 5 min + transitions | Physical activity | Most probable activity, confidence, candidates; transitions (still, walking, running, cycling, vehicle: enter/exit) |
| light (`ambient_light`) | Light sensor | Screen on only, at most every 3 min | — | Illuminance (lx) |
| battery (`battery_state`) | Power broadcasts + heartbeat | Changes + every 10 min | — | Level, charging, plug type, battery saver, low battery, temperature |
| screen (`screen_state`) | Screen and unlock broadcasts + heartbeat | Changes + every 10 min | — | Screen on, locked, in use |
| network (`network_state`) | Default network callback + heartbeat | Changes + every 10 min | — | Transport, Wi-Fi / mobile / offline, validated, metered |
| app_visibility (`app_visibility`) | UsageStatsManager | Every 10 min | Usage access | Salted SHA-256 of the foreground package, app category, own-app flag |
| device_health (`device_health`) | Thermal API, process CPU time, storage stats | Thermal changes + every 10 min; storage every 15 min | — | Thermal status and headroom, battery temperature, overheating flag, this app's CPU %, app and unsent-data size, phone free/total storage |
| app_runtime (`app_runtime`) | PowerManager, UsageStatsManager, permission checks, exit info | Changes (checked every 5 s) + every 10 min | — | Doze, battery saver, optimisation exemption, standby bucket, each permission, location services; first sample per process: start, uptime, previous exit reason (Android 11+) |
| agent (`agent_decision`) | Agent | Events (§11) | — | Decisions, actions, modes, forecasts, budgets, help-desk events |

- **Setup gate.** After sign-in, only the setup screen is shown until every requirement is met: study consent, upload consent, health data, location (precise, all the time, services on), physical activity, notifications, usage access, unrestricted battery. Consents are given and withdrawn only here. A stream permission can be declined by opting out of that stream. Revoking a permission in Settings brings the setup screen back.
- **Default-on.** Every available stream the participant has not opted out of is on. Opt-outs are stored per account.
- **Purpose dialogs.** Each stream row has a "?" button that explains in plain language why the stream is collected.
- **Pseudonymised foreground app.** The package name is hashed with a per-install salt. Raw names require `RECORD_RAW_PACKAGE_NAMES = true` and protocol approval.
- **Background recording.** Start is always the participant's action and is remembered. While it stands and consent holds, collection continues when the app is closed, resumes after reboot and app updates, and restarts after the system kills the process. Location after a background restart requires "all the time" (Android 14+). Stop, logout and consent withdrawal end it. Force-stop is never overridden.

## 6. Local storage (app-private, excluded from backup)

| Path | Content |
|---|---|
| `collection/{sessionId}.jsonl` | Observations, one JSON object per line, appended and fsynced |
| `cloud-state/{sid}.owner.json`, `.sealed`, `{chunk}.ack` | Session ownership, seal markers, server acknowledgements |
| `consent-settings/{sha256(project:uid)}.json` | Consents, consent versions, stream opt-outs |
| `background-active-session.json` | Bound uid / pid / epoch (`SessionGate`) |
| `samsung-health-import.sqlite` | Health record queue, change tokens |
| `agentsense/state-v2.json`, `heartbeat`, `pending.jsonl`, `upload-gate.txt`, `contract.json` | Agent state, service heartbeat, events written outside the service, upload deferral, downloaded contract |
| `app-visibility-salt.bin` | Pseudonymisation salt |

**Observation envelope** (`schemaVersion` 1): `observationId`, `sessionId`, `clockContextId`, `clockAnchor`, `stream`, `eventTimeUtcMillis`, `receivedTimeUtcMillis`, `savedTimeUtcMillis`, `monotonicTimeNanos`, `source`, `values`, `units`, `quality`, `policyVersion`, `consentVersion`.

- Sessions rotate every 60 s while recording. Each rotation seals the previous session.
- Storage cap: 1 GiB of unsent data. At the cap, collection stops safely and saved data is kept.
- Turning a stream off stops acquisition; it never deletes saved data.

## 7. Identity and ownership

See AUTHENTICATION.md. The Firebase UID owns cloud data. The participant ID (`pid`, the study code) comes from an enrollment transaction. `SessionGate` binds uid, pid and an epoch; workers re-check them before every transfer. Logout or an account change stops collection, cancels workers and clears the enrollment.

## 8. Upload

```text
Session sealed (every 60 s)
  → CollectionService requests an upload every 60 min and when the phone reconnects
    (fallback: periodic WorkManager job every 15 min when the service is not running;
     "Sync now", Stop and re-consent upload immediately)
  → UploadWorker (network required): JSONL → stream adapter → chunks ≤ 100 samples / 128 KB
  → participants/{pid}/batches/{sessionId}_{chunk} → .ack
  → all chunks acknowledged → local files deleted
```

- **Batch metadata.** `uploadedAt` (server time), `clientUploadTimeUtcMillis`, and `device` (app version name/code, manufacturer, model, Android release/SDK, security patch). Upload delay = `uploadedAt` − `savedTimeUtcMillis`.
- **Adapters.** Every persisted stream must have an entry in `FirestoreSync.ADAPTERS`. A missing adapter is a permanent failure.
- **Errors.** Transient errors retry with exponential back-off. Permanent errors (permission denied, invalid argument, unauthenticated, malformed data) block automatic upload until "Sync now".
- **Wi-Fi / charging gate.** In low-battery mode, or once the contract's daily upload budget (20 MB) is used, the agent defers uploads until Wi-Fi or charging. "Sync now" overrides the gate.
- **Reconnect notice.** After ≥ 10 min offline with data waiting, a quiet "Back online: uploading saved data" notification appears, at most once every 3 hours.
- Health records upload through their own worker (up to 50 documents per run) under the same consent.

## 9. Health Connect

```text
Any app or watch → Health Connect → HealthImporter → SQLite queue → participants/{pid}/healthRecords/{key}
```

- **Required part of the study.** Imported under study consent, uploaded under upload consent.
- **Types.** All 41 types in connect-client 1.1.0 except cycle tracking and sexual activity: 35 types. `HealthTypes.INCLUDE_REPRODUCTIVE_HEALTH = false`.
- **Sources.** All apps (Samsung Health, Google Fit, Fitbit, …); the origin package is stored on each record.
- **Permissions.** One request for all read permissions plus background reads (required) and history (requested).
- **Encoding (schema v2).** A generic encoder reads each record's public getters. Values are stored as `{value, unit}` in canonical units, times as epoch ms. Series above 250 KB are split without losing samples.
- **Import.** A first snapshot of up to 365 days (30 days without history access), then incremental changes with deletions mirrored. One failing type does not stop the others.
- Records arrive when the source app syncs. Exercise routes are not read.

## 10. Dashboard

The dashboard shows:

- recording state and Start/Stop
- stream cards (phone sensors, device context) with status, last value and a purpose dialog
- the agent card (mode, battery saving, cooling, forecast, last decision)
- local storage against the cap
- upload status with "Sync now"
- Health Connect records
- a "Help" button

Values are never invented; streams without data say so.

## 11. EcoSenseX agent

**Package.** `assets/agentsense/`:

- `contract.json`: study contract `agentsense-testbed`, version 1
- `rules.json`: 33 rules and 12 actions with priors, probes, cooldowns and a power model
- `gap_forecaster.json`: 6-hour gap forecaster, EBM with a rule start

A newer contract can be published in Firestore (`contracts/{study_id}`, field `json`). The app checks once a day on Wi-Fi or while charging. Valid newer versions apply at the next 6-hour boundary; invalid ones are rejected and logged.

**Contract (testbed).**

| Part | Values |
|---|---|
| Safety | Pause sensing at thermal status SEVERE or 42 °C; resume below 38 °C; back-off 5 / 10 / 20 min |
| Data floors | Location, accelerometer, gyroscope and activity: at least one real sample per 10 min, gating and carry-forward allowed. App usage: no gating |
| Budgets | 5 % battery/day for the app; 10 % alert share; 2 participant requests/day, ≥ 2 h apart, 09:00–21:00 only; 20 MB upload/day |
| Consent | Which actions may change sampling, gate sensors, defer uploads or send requests |

**Decision loop.** Every 15 minutes, and on triggers (screen, charger, movement, activity change):

1. Rules propose candidate actions for current issues (silent stream, missing permission, battery, heat, forecast risk).
2. The **shield** filters candidates in order: safety, then consent, then data floors, then budgets. Blocks are logged.
3. The **arbiter** scores each remaining candidate by Thompson sampling from fused Beta posteriors per action and context class. Utility = p · v · D − Σ λ·c; 10 % holdback; demotion below 0.2 after 5 trials.
4. The chosen action is executed and verified later (`action_outcome`); posteriors and cost estimates are updated.

**Controller modes.**

| Mode | Entered when | Sampling |
|---|---|---|
| Full | Default; any trigger returns here | §5 rates |
| Idle | Phone still and screen off for 10 min | Gated streams: 1 real sample per 10 min, minutes between carried forward |
| Sleep | Inside the learned night window (default 00:00–05:00) for 20 min | As Idle |
| Low battery (flag) | ≤ 20 %, or ≤ 40 % with a forecast alert, or battery budget used; clears when charging or > 30 % | Slower rates, low-power location, batching, uploads on Wi-Fi/charging |
| Thermal pause | Safety limit reached | Sensors paused; resumed one at a time (accelerometer first, location last) |

**Carry-forward.** In Idle and Sleep, location, accelerometer, gyroscope and activity are marked as carried. The mark expires after 10 min without a real sample. Carried minutes count as data in the forecaster's bins. A real sample that differs ends the carry and is logged as a wrong skip: more than 150 m for location, accelerometer SD above 0.15, or gyroscope above 0.1 rad/s.

**Learning.** The night window, idle timer and charging habits are learned per phone. Action success rates and costs are learned per context.

**Health actions.** Restart the service, re-register a sensor, request the battery-optimisation exemption, request a missing permission, or remind the participant to open the app. Requests are notifications with a "Why?" button (§12). A `WatchdogWorker` restarts the service silently if its heartbeat is older than 45 min, at most 3 times an hour, then shows a notification.

**Test settings** (hidden screen: tap the agent logo 7 times). Participants stay on 5.

| Setting | Runs |
|---|---|
| 0 | Minimal baseline (battery only) |
| 1 | Thermal safety only |
| 2 | 1 + low-battery adaptation |
| 3 | 1 + Idle/Sleep modes and carry-forward |
| 4 | 2 + 3 |
| 5 | Everything, including health actions, watchdog and participant requests (default) |

**Logs** (stream `agent` → `agent_decision`).

- Every event carries `ts`, `device_model`, `device_tier`, `app_version`, `model_version`, `contract_version`, `setting` and `rule_pack_version`.
- Event types: `decision`, `action`, `action_outcome`, `mode_change`, `carry_start`/`carry_end`, `bin_summary`, `forecast`, `forecast_label`, `battery`, `thermal`, `low_battery`, `shield_block`, `holdback`, `posterior_update`, `cost_update`, `learned_param`, `night_window`, `contract_check` (daily), `contract_report` (weekly), `mark`, `perf`, `help`.
- `decision` and `battery` events are written every 15 minutes.

**Consent boundary.** The agent receives stream IDs and timestamps. It sees values only for battery, screen and network, and for the on-device carry-forward change tests; those values are never logged.

## 12. Help desk

| Tier | What | Where |
|---|---|---|
| 1. Instant explanation | "Why am I seeing this?" for every agent request, in Korean or English by phone language, with a "Fix it" button that opens the right settings page | On the phone, offline |
| 2. Assistant | Free-form setup questions answered by Gemini from approved documents only | Cloud Function `answerHelpQuestion` |
| 3. Study team | KakaoTalk channel, with a summary copied to the clipboard | Study team |

**Question flow.**

1. The phone checks the question first, offline:
   - always-a-person topics (withdrawal and data deletion, payment, health, complaints, privacy, asking for a person, prompt injection) are handed off at once
   - so is anything over the daily limit of 10
   - in "off" mode everything is handed off
2. Otherwise the cleaned question (emails, numbers and links removed) is written as `pending` to `participants/{pid}/helpQuestions` with language, phone model, Android version and issue code.
3. The Cloud Function claims the question once and repeats the checks. It retrieves matching approved documents (English words, Korean character bigrams) and asks Gemini with only those passages and fields.
4. The function rejects answers with confidence below 0.6, empty answers, "needs a person", or answers that claim to have changed a setting. It writes `answered` or `escalated`; only the server can write answers.
5. The app waits at most `answerTimeoutSec` (20 s), then shows the answer or the hand-off. Participants can mark an answer "This helped" or "Still need help" (the latter opens KakaoTalk).

**Other behaviour.**

- **"Looks stuck" offer.** If a request was ignored twice, or settings were opened and the problem remains after 2 min, help is offered once per issue per day.
- **The assistant only talks.** It never changes settings or triggers actions.
- **Logging.** The server logs outcomes to `assistantLogs` without text; the app logs help events to the agent log without text. Questions expire after 30 days and server logs after 90 days, through Firestore TTL policies on `expireAt`.
- **Modes** (`studyConfig/agentsense-testbed.assistantMode`): `api` (default), `shadow` (phone-only checks, always hand-off) and `off`.

## 13. Privacy and safeguards

- Participant data is readable only by the study team (Firebase console / Admin SDK). Security rules let a participant's app create only its own data and read back only its own help questions.
- Uploads require both collection consent and upload consent. Changing a consent version requires re-consent.
- Foreground apps are pseudonymised. Help questions are scrubbed of contact details before leaving the phone. Gemini receives no identifiers, sensor values or location.
- Diagnostics never log credentials, questions or measurement values.
- Before participant deployment, the study protocol must cover:
  - purpose, data categories and destinations
  - retention, withdrawal and deletion
  - encryption at rest (app-private storage only today)
  - researcher access
  - wording of agent requests and help-desk texts
  - the Gemini paid tier (no training on study data)

## 14. Known limitations

| Area | Limitation |
|---|---|
| Power model | `rules.json` power coefficients are placeholders until calibrated from setting 0 vs 5 runs |
| Data usage | No per-app network byte counters; data usage is estimated from uploaded batch size |
| Session rotation | 60 s sessions create many small batches; longer sessions would reduce upload count |
| Foreground service type | `health` is declared even when only device-context streams are selected |
| Email verification | Not required at sign-up; a mistyped address cannot receive password resets |
| Developer roles | Not implemented; study staff use the console or Admin SDK |
| Google Play | Background location, battery-optimisation requests and Health Connect reads need Play declarations; the app is distributed directly to participants |
| Approved documents | The help-desk documents are drafts until reviewed by the study team |

## References

- https://developer.android.com/develop/background-work/services/fgs
- https://developer.android.com/health-and-fitness/health-connect
- https://firebase.google.com/docs/rules/rules-and-auth
- https://ai.google.dev/gemini-api/docs
