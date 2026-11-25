# Project Configuration and Structure

Updated: 2026-11-17
Architecture: ARCHITECTURE.md. Authentication and Firebase setup: AUTHENTICATION.md.

## 1. Identity

| Item | Value |
|---|---|
| Project | HealthDataCollector (Gradle root) |
| Modules | `:app` (phone). The `:wear` companion was removed on 2026-11-18 (last in commit `2b7ad5e`) |
| Application ID | `com.example.healthdatacollector` |
| Namespace | `com.example.healthdatacollector` |

`com.example` is a development placeholder. Changing it later means re-registering the Firebase app and reinstalling.

## 2. Toolchain (from the build files)

| Item | Value |
|---|---|
| Android Gradle Plugin | 9.5.1 |
| Gradle wrapper | 9.6.0 |
| Gradle daemon JVM | toolchain 25 (`gradle/gradle-daemon-jvm.properties`, foojay resolver) |
| Kotlin / Compose compiler plugin | 2.2.10 |
| Compose BOM | 2026.02.01 |
| Firebase BoM | 34.1.0 (`google-services` plugin 4.6.0) |
| Java source/target compatibility | 11 |
| compileSdk / targetSdk | 37 / 37 |
| minSdk | 28 |
| Android Studio version, test devices | Not recorded |

## 3. Project structure

```text
HealthDataCollector/
├── ARCHITECTURE.md · AUTHENTICATION.md · PROJECT_CONFIGURATION.md
├── settings.gradle.kts            includes :app
├── build.gradle.kts               plugin aliases only
├── gradle/libs.versions.toml      version catalog
└── app/
    ├── build.gradle.kts
    ├── google-services.json       Firebase client config (tracked in git)
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml
        │   ├── res/                          adaptive app icon (vector layers + monochrome), ic_stat_collection, brand colours
        │   ├── assets/agentsense/            AgentSense package
        │   │   ├── gap_forecaster.json       6-hour gap forecaster (EBM + rule start, v20261123)
        │   │   ├── rules.json                v2 rule pack: 33 rules, 12 actions, power model
        │   │   └── contract.json             v2 testbed contract: safety, floors, budgets, consent, prices
        │   └── java/com/example/healthdatacollector/
        │       ├── MainActivity.kt           auth state, enrollment, routing, logout
        │       ├── agent/
        │       │   ├── Contract.kt           contract parsing + validation
        │       │   ├── RulePack.kt           rules, actions, cost vectors, power model
        │       │   ├── Arbiter.kt            fused posteriors, Thompson sampling, utility, holdback
        │       │   ├── Controller.kt         Full/Idle/Sleep, low battery, thermal, night window
        │       │   ├── CarryForward.kt       carried samples, expiry, wrong-skip counting
        │       │   ├── AgentCore.kt          loop, shield, probes, budgets, settings 0–5, logging
        │       │   ├── forecast/             FeatureBuilder, GapForecaster, ForecastLoop (bins count real + carried)
        │       │   └── AgentRuntime.kt       Android glue, UploadGate, participant requests, contract fetch
        │       ├── background/
        │       │   ├── CollectionService.kt  foreground recording service, 5 s tick
        │       │   ├── CollectionRuntime.kt  application-scoped LocalCollector
        │       │   ├── SessionGate.kt        bound uid / pid / epoch
        │       │   ├── WatchdogWorker.kt     15-min silent service restart (setting 5)
        │       │   └── SyncJobs.kt           UploadWorker scheduling, sync status
        │       ├── collection/
        │       │   ├── LocalCollector.kt     stream registry, single writer, applyPolicy, agent observer
        │       │   ├── SamplingPolicy.kt     Full / Low / gated / Minimal presets
        │       │   ├── DeviceStateSources.kt battery, screen, network, light, app visibility
        │       │   └── ActivitySource.kt     activity recognition + receiver
        │       ├── export/FirestoreSync.kt   ownership markers, sealing, batch drain, adapters
        │       ├── feature/
        │       │   ├── auth/                 AuthScreen (email sign-in / sign-up / reset), enrollment
        │       │   ├── dashboard/            DashboardScreen, AgentCard, CloudUploadPanel,
        │       │                             HealthSensorRows,
                │       │   └── permissions/          Requirements, PermissionsScreen, ParticipantHome
        │       ├── health/                   HealthImporter, HealthRecordEncoder (types + generic encoder), HealthStore, HealthJobs, HealthPrivacyActivity
        │       ├── settings/ConsentPreferences.kt   consents and stream opt-outs per account
        │       └── ui/                       AppLogo; theme/ (Color, Theme, Type)
        ├── test/
        │   ├── java/.../agent/AgentV2Test.kt          contract, controller, carry-forward, arbiter, night window, simulated night
        │   ├── java/.../agent/forecast/               Kotlin = Python: probabilities, features, online updates; bin grid + restart
        │   ├── java/.../health/HealthRecordEncoderTest.kt units, summaries, series splitting, registry
        │   └── resources/                test_vectors.csv, feature_check.json, online_check.json
        └── androidTest/                      template instrumented test
```

## 4. Dependencies

| Module | Dependency | Purpose |
|---|---|---|
| app | Compose BOM, material3, activity-compose, lifecycle-runtime-ktx, core-ktx | UI |
| app | firebase-auth, firebase-firestore, firebase-storage | Email/password identity, export (Storage not currently used) |
| app | work-runtime-ktx 2.11.1 | Export, health import/export |
| app | connect-client 1.1.0 | Health Connect |
| app | play-services-location 21.3.0 | Activity recognition stream |
| app (test) | junit 4.13.2, org.json 20240303 | JVM unit tests (real org.json; android.jar only has stubs) |

## 5. Manifest declarations (`:app`)

| Declaration | Why |
|---|---|
| `ACTIVITY_RECOGNITION`; GMS `ACTIVITY_RECOGNITION` (maxSdk 28) | Steps and activity streams |
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `ACCESS_BACKGROUND_LOCATION` | Location stream, including after background restarts ("Allow all the time") |
| `RECEIVE_BOOT_COMPLETED`, `ResumeReceiver` (boot, app update) | Resume collection the participant left running |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Direct "unrestricted battery" prompt (restricted on Google Play) |
| `PACKAGE_USAGE_STATS` (appop, granted in Settings) | Foreground-app stream |
| `INTERNET`, `ACCESS_NETWORK_STATE` | Export, network stream |
| `FOREGROUND_SERVICE`, `_HEALTH`, `_LOCATION`, `WAKE_LOCK`, `POST_NOTIFICATIONS` | Recording service, its notification, agent participant requests |
| 33 `health.READ_*` permissions, `READ_HEALTH_DATA_IN_BACKGROUND`, `READ_HEALTH_DATA_HISTORY` | Health Connect import of every collected type (names taken from connect-client 1.1.0) |
| `CollectionService` (`health|location`, `stopWithTask=false`, `START_STICKY`) | Background recording, survives closing the app |
| `ActivityUpdatesReceiver` (not exported) | Activity recognition results |
| `HealthPrivacyActivity` + permission-usage alias | Health Connect rationale |
| `<queries>` Health Connect, Samsung Health | Availability checks and links |


## 6. Build, run, test

```bash
./gradlew :app:assembleDebug          # phone APK
./gradlew :app:testDebugUnitTest      # agent v2, forecaster and health unit tests (32 pass, 2026-11-25)
```

- Enable the Email/Password provider in Firebase Authentication (AUTHENTICATION.md). SHA fingerprints are no longer needed for sign-in.
- Health Connect, activity recognition and usage access must be checked on real devices; emulators do not provide realistic sensors or Samsung Health.

## 7. Runtime configuration

- **AgentSense package:** `contract.json`, `rules.json`, `gap_forecaster.json` in `app/src/main/assets/agentsense/`. A newer contract can be pushed without a build: Firestore `contracts/agentsense-testbed`, field `json` (string). Power-model coefficients in `rules.json` are placeholders until calibrated.
- **Agent test setting:** hidden debug screen (tap the AgentSense logo 7×), 0–5, default 5; stored per device in `AgentPrefs`.
- **Consent versions:** `ConsentPreferences.COLLECTION_VERSION` (`background-phone-collection-v6`), `EXPORT_VERSION` (`automatic-firestore-export-v3`); bumping a version requires all participants to re-consent.
- **Health types:** `HealthTypes` in `health/HealthRecordEncoder.kt`; `INCLUDE_REPRODUCTIVE_HEALTH` (default `false`) also requires adding those READ_ permissions to the manifest.
- **Raw package names:** `DeviceStateSources.RECORD_RAW_PACKAGE_NAMES` (default `false`).
- **Export adapters:** add every new stream to `FirestoreSync.ADAPTERS`.

## 8. Version control

- Keep `local.properties`, build outputs and IDE caches out of git (already in `.gitignore`).
- Committed through `2b7ad5e` (AgentSense). Not yet committed: email sign-in, default-on streams, the watch removal and these document updates.
- `patch.zip` and `local_sensor_dashboard.zip` in the root are leftovers; remove them or add them to `.gitignore` before committing.
- `google-services.json` is tracked. It is not a secret, but use separate development and production Firebase projects.

## 9. Checklist

- [x] Phone app builds and runs with the ten streams (user, 2026-11-17)
- [ ] Build and run AgentSense v2 (versionCode 6, "2.0") on a test phone
- [ ] Publish Firestore rules with `contracts/{studyId}` read
- [x] `:app:assembleDebug` and `:app:testDebugUnitTest` (12 tests) pass in a clean Linux build (2026-11-18)
- [ ] Record Android Studio version and test devices in §2
- [ ] Commit the current work tree
- [ ] Review Firestore rules for `participants/{pid}/batches` and `healthRecords`
- [ ] Confirm the AgentSense contract with the study team
