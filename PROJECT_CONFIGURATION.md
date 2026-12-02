# Project Configuration

ANCHORDataCollector 2.1 (versionCode 7). Design: ARCHITECTURE.md. Sign-in and Firebase Authentication: AUTHENTICATION.md.

## 1. Identity

| Item | Value |
|---|---|
| Product name | ANCHORDataCollector (agent: ANCHOR) |
| Gradle root project | `ANCHORDataCollector` (repository folder: `HealthDataCollector`) |
| Modules | `:app` |
| Application ID / namespace | `com.example.healthdatacollector` |
| Firebase project | `datacollectorapp-d01b3` (`.firebaserc`, `app/google-services.json`) |
| Study ID | `agentsense-testbed` (contract and help-desk settings in Firestore) |

The application ID is kept from earlier versions so updates install in place. Changing it means registering a new Android app in Firebase, a new `google-services.json`, and reinstalling and re-enrolling every participant.

## 2. Toolchain

| Item | Version |
|---|---|
| Android Gradle Plugin | 9.5.1 |
| Gradle wrapper | 9.6.0 (daemon JVM toolchain 25) |
| Kotlin / Compose compiler plugin | 2.2.10 |
| Compose BOM | 2026.02.01 |
| Firebase BoM / google-services plugin | 34.1.0 / 4.6.0 |
| Java compatibility | 11 |
| compileSdk / targetSdk / minSdk | 37 / 37 / 28 |
| Cloud Functions runtime | Node.js 22; firebase-functions 7, firebase-admin 14, @google/genai 3 |
| Analysis tools | Python 3.10+; firebase-admin, reportlab (PDF reports only) |

## 3. Repository structure

```text
HealthDataCollector/
├── README.md · ARCHITECTURE.md · AUTHENTICATION.md · PROJECT_CONFIGURATION.md
├── settings.gradle.kts · build.gradle.kts · gradle/libs.versions.toml
├── firebase.json · .firebaserc · firestore.rules
├── tools/                             analysis scripts (§9)
├── functions/                         help-desk Cloud Function
│   ├── index.js                       Firestore trigger answerHelpQuestion
│   ├── decide.js                      checks 1–6 and answer checks
│   ├── rules.js                       always-a-person topics, scrubbing, retrieval (mirrors HelpTriage.kt)
│   ├── model.js                       model interface: Gemini API or Vertex AI
│   ├── approved_docs.json             approved help documents (copy of the app's asset)
│   └── test/assistant.test.js
└── app/
    ├── build.gradle.kts
    ├── google-services.json
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml
        │   ├── assets/agentsense/     contract.json, rules.json, gap_forecaster.json
        │   ├── assets/assistant/      approved_docs.json
        │   ├── res/                   icons, colours, strings (app_name)
        │   └── java/com/example/healthdatacollector/
        │       ├── MainActivity.kt                sign-in state, enrollment, routing
        │       ├── agent/                         Contract, RulePack, Arbiter, Controller, CarryForward,
        │       │   └── forecast/                  AgentCore, AgentRuntime; FeatureBuilder, GapForecaster, ForecastLoop
        │       ├── assistant/                     HelpDesk, HelpTriage, WhyTemplates, HelpTrampolineActivity
        │       ├── background/                    CollectionService, CollectionRuntime, SessionGate, SyncJobs,
        │       │                                  WatchdogWorker, ResumeReceiver
        │       ├── collection/                    LocalCollector, SamplingPolicy, DeviceStateSources, ActivitySource
        │       ├── export/FirestoreSync.kt        sessions, sealing, batch upload, stream adapters
        │       ├── feature/auth/                  AuthScreen, enrollment
        │       ├── feature/dashboard/             DashboardScreen, AgentCard, CloudUploadPanel, HealthSensorRows
        │       ├── feature/debug/                 DebugDialog (hidden study-team screen)
        │       ├── feature/help/                  HelpScreen, HelpOfferBanner
        │       ├── feature/permissions/           Requirements, PermissionsScreen, ParticipantHome
        │       ├── health/                        HealthImporter, HealthRecordEncoder, HealthStore, HealthJobs
        │       ├── settings/ConsentPreferences.kt
        │       └── ui/                            AppLogo, theme
        └── test/
            ├── java/.../agent/AgentV2Test.kt              contract, controller, carry-forward, arbiter, night window, simulated night
            ├── java/.../agent/forecast/                   forecaster = Python reference; bin grid; restart
            ├── java/.../assistant/HelpTriageTest.kt       help-desk test set (Korean + English)
            ├── java/.../health/HealthRecordEncoderTest.kt units, series splitting, registry
            └── resources/                                 test_vectors.csv, feature_check.json, online_check.json
```

## 4. Dependencies (`:app`)

| Dependency | Purpose |
|---|---|
| Compose BOM, material3, activity-compose, lifecycle-runtime-ktx, core-ktx | UI |
| firebase-auth, firebase-firestore (firebase-storage declared, unused) | Identity, upload, help questions, remote configuration |
| work-runtime-ktx 2.11.1 | Upload, health import/export, watchdog |
| connect-client 1.1.0 | Health Connect |
| play-services-location 21.3.0 | Fused location, activity recognition and transitions |
| junit 4.13.2, org.json 20240303 (tests) | JVM unit tests |

## 5. Manifest

| Declaration | Purpose |
|---|---|
| `ACTIVITY_RECOGNITION` (+ GMS permission on API 28) | Steps and activity |
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `ACCESS_BACKGROUND_LOCATION` | Location, including after background restarts |
| `PACKAGE_USAGE_STATS` (granted in Settings) | Foreground-app stream |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | "Unrestricted battery" prompt |
| `RECEIVE_BOOT_COMPLETED` + `ResumeReceiver` | Resume collection after reboot and app update |
| `FOREGROUND_SERVICE`, `_HEALTH`, `_LOCATION`, `WAKE_LOCK`, `POST_NOTIFICATIONS` | Recording service, its notification, participant requests |
| `INTERNET`, `ACCESS_NETWORK_STATE` | Upload, network stream |
| 33 `health.READ_*`, `READ_HEALTH_DATA_IN_BACKGROUND`, `READ_HEALTH_DATA_HISTORY` | Health Connect import |
| `CollectionService` (`health|location`, `stopWithTask=false`) | Background recording |
| `ActivityUpdatesReceiver` (not exported) | Activity results and transitions |
| `HelpTrampolineActivity` (not exported, no UI) | Records that a request's settings page was opened, then opens it |
| `HealthPrivacyActivity` + permission-usage alias | Health Connect rationale |
| `<queries>` Health Connect, Samsung Health | Availability checks and links |

## 6. Build and test

```bash
./gradlew :app:testDebugUnitTest     # 38 JVM tests
./gradlew :app:assembleRelease       # release APK (app/build/outputs/apk/release/)
cd functions && npm install && npm test   # 6 server tests
```

- Bump `versionCode` and `versionName` in `app/build.gradle.kts` for every release. Analysis tools use the version to find when a phone switched builds.
- Sign every release with the same key so updates install over the previous version. A debug build cannot update a release build, and the reverse is also true.
- Sensors, Health Connect, usage access and background behaviour must be tested on real phones.

## 7. Firebase setup and deployment

**Authentication.** Enable the Email/Password provider (AUTHENTICATION.md §3).

**Firestore rules.** Deploy with `firebase deploy --only firestore:rules`. They cover:

| Path | Access from the app |
|---|---|
| `enrollmentCounters/participants`, `participantEnrollments/{uid}`, `participants/{pid}` | Enrollment only |
| `participants/{pid}/batches/{id}` | Owner creates/updates; no reads |
| `participants/{pid}/healthRecords/{key}` | Owner creates/updates/deletes; no reads |
| `participants/{pid}/helpQuestions/{id}` | Owner creates (`pending` or `escalated`, no answer) and reads; may add only `feedback` to an answered question |
| `contracts/{studyId}`, `studyConfig/{studyId}` | Signed-in users read |
| `assistantLogs`, everything else | Closed (Admin SDK only) |

**Help-desk function.**

```bash
firebase functions:secrets:set GEMINI_API_KEY      # Gemini API key on a paid tier
firebase deploy --only functions
```

- The region is set by `ASSISTANT_REGION` in `functions/.env.<project-id>` (currently `asia-northeast3`).
- The function is triggered by the Firestore database (location `nam5`). Cross-region triggers work but add a little latency.
- The first deploy in a project may need a few minutes for Eventarc permissions to propagate.
- Logs: `firebase functions:log --only answerHelpQuestion`. A failed model call also stores its error in the question's `server.error` field.

**Firestore documents created by hand.**

| Document | Fields |
|---|---|
| `enrollmentCounters/participants` | `lastAssigned` (int) |
| `studyConfig/agentsense-testbed` | `assistantMode` (`api` default, `shadow`, `off`), `kakaoChannelUrl`, `answerTimeoutSec` (20), optional `modelBackend` (`gemini_api` / `vertex`), `geminiModel` (default `gemini-3.5-flash-lite`), `minConfidence` (0.6), `modelTimeoutSec` (12) |
| `contracts/agentsense-testbed` (optional) | `json`: a full contract as text; a higher `version` than the app's asset replaces it |

**TTL policies** (Firestore → TTL): `helpQuestions.expireAt` (30 days) and `assistantLogs.expireAt` (90 days).

## 8. Configuration in code

| Setting | Location | Current |
|---|---|---|
| Sampling presets | `collection/SamplingPolicy.kt` | Full, Low, gated (Idle/Sleep), Minimal |
| Upload interval | `SyncJobs.UPLOAD_INTERVAL_MINUTES` | 60 (fallback periodic job 15) |
| Local storage cap | `LocalCollector.STORAGE_LIMIT_BYTES` | 1 GiB |
| Consent versions | `ConsentPreferences.COLLECTION_VERSION` / `EXPORT_VERSION` | `background-phone-collection-v6` / `automatic-firestore-export-v3`; a bump asks every participant to consent again |
| Health types | `health/HealthRecordEncoder.kt` (`HealthTypes`) | 35 types; `INCLUDE_REPRODUCTIVE_HEALTH = false` (enabling also needs the manifest permissions) |
| Raw package names | `DeviceStateSources.RECORD_RAW_PACKAGE_NAMES` | `false` |
| Stream adapters | `FirestoreSync.ADAPTERS` | Every persisted stream needs an entry |
| Agent test setting | Hidden screen (tap the ANCHOR logo 7×), stored per phone | 5 |
| Help documents | `app/src/main/assets/assistant/approved_docs.json` and `functions/approved_docs.json` | Keep both identical; redeploy the function after changes |
| Help-desk rules | `assistant/HelpTriage.kt` and `functions/rules.js` | Keep both identical; tests in both |

## 9. Analysis tools (`tools/`)

Setup once: `python3 -m venv ~/.venvs/hdc && source ~/.venvs/hdc/bin/activate && pip install firebase-admin reportlab`. Each script needs a service-account key (Firebase console → Project settings → Service accounts). Store the key outside the repository.

| Script | Purpose | Example |
|---|---|---|
| `check_device_health.py` | Latest device-health samples (temperature, CPU, storage) | `--pid 10 --hours 6` |
| `check_agent.py` | ANCHOR event timeline and summary | `--pid 10 --hours 24 --actions-only` |
| `compare_agent.py` | Before vs after ANCHOR (battery, CPU, data usage; `--full` for all groups) for one participant, a re-enrolled phone, or all participants with a Markdown/PDF/CSV report | `--all --pairs 24:25,13:26 --pdf agent_report.pdf` |
| `export_data.py` | Full download of participants' data (JSONL per stream, optional CSV, manifest); resumable | `--pids 10,19,22 --csv` |

Generated reports and `data_export/` contain participant data. Keep them out of git.

## 10. Version control

- Ignored: `local.properties`, build outputs, IDE caches, `functions/node_modules/`, release outputs (`app/release/`, APK/AAB), zip files, `data_export*`, `agent_report*`, `_to_delete/`.
- `google-services.json` is tracked. It is not a secret; still, keep separate Firebase projects for development and production.
- Never commit service-account keys, `functions/.secret.local` or generated reports.

## 11. Release checklist

- [ ] Bump `versionCode` / `versionName`; build `assembleRelease` with the release key
- [ ] `testDebugUnitTest` and `functions` tests pass
- [ ] Firestore rules and function deployed if changed; `studyConfig` and contract documents current
- [ ] Help documents and participant-facing texts reviewed by the study team
- [ ] Participant guides (kept outside the repository) match the release: name, screens, steps
- [ ] Install on a test phone: sign-in, setup gate, Start, uploads, Help (instant answer, Gemini answer, KakaoTalk hand-off)
- [ ] After a day: `check_agent.py` shows decisions and modes; `compare_agent.py` shows no regressions
