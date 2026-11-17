# Project Configuration and Structure

Updated: 2026-11-17
Architecture: ARCHITECTURE.md. Authentication and Firebase setup: AUTHENTICATION.md.

## 1. Identity

| Item | Value |
|---|---|
| Project | HealthDataCollector (Gradle root) |
| Modules | `:app` (phone), `:wear` (Wear OS companion "Collector Watch") |
| Application ID | `com.example.healthdatacollector` for both modules (the Wearable Data Layer requires matching IDs and signing keys) |
| Namespaces | `com.example.healthdatacollector`, `com.example.healthdatacollector.wear` |

`com.example` is a development placeholder. Changing it later means re-registering the Firebase app and its SHA fingerprints and reinstalling on both phone and watch.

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
| compileSdk / targetSdk | 37 / 37 (both modules) |
| minSdk | 28 phone, 30 watch |
| Android Studio version, test devices | Not recorded |

## 3. Project structure

```text
HealthDataCollector/
├── ARCHITECTURE.md · AUTHENTICATION.md · PROJECT_CONFIGURATION.md
├── settings.gradle.kts            includes :app and :wear
├── build.gradle.kts               plugin aliases only
├── gradle/libs.versions.toml      version catalog
├── app/
│   ├── build.gradle.kts
│   ├── google-services.json       Firebase client config (tracked in git)
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── assets/agentsense/            AgentSense package v1.0.0
│       │   │   ├── predictor.json            gap predictor (intercept, weights, threshold)
│       │   │   ├── rules_pack.json           30 population + expert rules, action map
│       │   │   └── contract.json             floors, budgets, consent, prices (DRAFT)
│       │   └── java/com/example/healthdatacollector/
│       │       ├── MainActivity.kt           auth state, enrollment, routing, logout
│       │       ├── agent/
│       │       │   ├── AgentPackage.kt       package parsing, GapPredictor, Contract
│       │       │   ├── WindowTracker.kt      15-min windows, device snapshot, 17 features
│       │       │   ├── AgentState.kt         posteriors, costs, trials, budgets, effects (persisted)
│       │       │   ├── SensingAgent.kt       decision + learning loop, Thompson sampling, attention gate
│       │       │   └── AgentRuntime.kt       Android glue, UploadGate, participant notifications
│       │       ├── background/
│       │       │   ├── CollectionService.kt  foreground recording service, 5 s tick
│       │       │   ├── CollectionRuntime.kt  application-scoped LocalCollector
│       │       │   ├── SessionGate.kt        bound uid / pid / epoch
│       │       │   └── SyncJobs.kt           UploadWorker scheduling, sync status
│       │       ├── collection/
│       │       │   ├── LocalCollector.kt     stream registry, single writer, sampling policy, agent hook
│       │       │   ├── DeviceStateSources.kt battery, screen, network, light, app visibility
│       │       │   └── ActivitySource.kt     activity recognition + receiver
│       │       ├── export/FirestoreSync.kt   ownership markers, sealing, batch drain, adapters
│       │       ├── feature/
│       │       │   ├── auth/                 sign-in screen, Google button, enrollment, developer stub
│       │       │   └── dashboard/            DashboardScreen, AgentCard, CloudUploadPanel,
│       │       │                             HealthSensorRows, DirectWatchCard,
│       │       │                             PermissionsHealthScreen / Panel
│       │       ├── health/                   HealthImporter, HealthStore, HealthJobs, HealthPrivacyActivity
│       │       ├── settings/ConsentPreferences.kt   consents and stream opt-outs per account
│       │       ├── watch/                    PhoneWatchService, PhoneWatchStore, DirectWatchJobs, PhoneWatchPrivacy
│       │       └── ui/theme/                 Color, Theme, Type
│       ├── test/
│       │   ├── java/.../agent/GapPredictorTest.kt     18 published cases within 1e-6
│       │   ├── java/.../agent/FeatureBuilderTest.kt   time, gap and history features
│       │   └── resources/agentsense/test_cases.json
│       └── androidTest/                      template instrumented test
└── wear/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        └── java/com/example/healthdatacollector/wear/
            ├── WatchActivity.kt       live heart rate (MeasureClient), link UI
            ├── PassiveControl.kt      passive registration, boot recovery worker
            ├── PassiveHeartService.kt passive heart-rate listener
            ├── WatchStore.kt          watch-side SQLite queue
            └── WatchTransport.kt      Data Layer send/ack, link service
```

## 4. Dependencies

| Module | Dependency | Purpose |
|---|---|---|
| app | Compose BOM, material3, activity-compose, lifecycle-runtime-ktx, core-ktx | UI |
| app | firebase-auth, firebase-firestore, firebase-storage | Identity, export (Storage not currently used) |
| app | credentials 1.3.0, credentials-play-services-auth 1.3.0, googleid 1.1.1 | Google sign-in |
| app | work-runtime-ktx 2.11.1 | Export, health import/export, watch export |
| app | connect-client 1.1.0 | Health Connect |
| app | play-services-wearable 20.0.1 | Direct watch link |
| app | play-services-location 21.3.0 | Activity recognition stream |
| app (test) | junit 4.13.2, org.json 20240303 | JVM unit tests (real org.json; android.jar only has stubs) |
| wear | health-services-client 1.1.0, play-services-wearable 20.0.1, work-runtime-ktx 2.11.1 | Watch sensing and transport |

## 5. Manifest declarations (`:app`)

| Declaration | Why |
|---|---|
| `ACTIVITY_RECOGNITION`; GMS `ACTIVITY_RECOGNITION` (maxSdk 28) | Steps and activity streams |
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` | Location stream |
| `PACKAGE_USAGE_STATS` (appop, granted in Settings) | Foreground-app stream |
| `INTERNET`, `ACCESS_NETWORK_STATE` | Export, network stream |
| `FOREGROUND_SERVICE`, `_HEALTH`, `_LOCATION`, `WAKE_LOCK`, `POST_NOTIFICATIONS` | Recording service, its notification, agent participant requests |
| `health.READ_HEART_RATE/STEPS/SLEEP/EXERCISE`, `READ_HEALTH_DATA_IN_BACKGROUND` | Health Connect import |
| `CollectionService` (`health|location`, `stopWithTask=false`) | Background recording |
| `ActivityUpdatesReceiver` (not exported) | Activity recognition results |
| `PhoneWatchService` (Data Layer listener) | Watch messages |
| `HealthPrivacyActivity` + permission-usage alias | Health Connect rationale |
| `<queries>` Health Connect, Samsung Health | Availability checks and links |

The watch manifest declares body-sensor / heart-rate permissions (foreground and background), `READ_HEALTH_DATA_IN_BACKGROUND`, `RECEIVE_BOOT_COMPLETED`, the passive listener service and the link service.

## 6. Build, run, test

```bash
./gradlew :app:assembleDebug          # phone APK
./gradlew :wear:assembleDebug         # watch APK (install on the paired watch)
./gradlew :app:testDebugUnitTest      # predictor + feature unit tests
```

- Firebase sign-in needs the debug and release SHA-1/SHA-256 registered (AUTHENTICATION.md).
- Health Connect, activity recognition and usage access must be checked on real devices; emulators do not provide realistic sensors or Samsung Health.
- Phone and watch builds must use the same signing key for the Data Layer link.

## 7. Runtime configuration

- **AgentSense package:** replace the three files in `app/src/main/assets/agentsense/` to ship a new package version; add the new `test_cases.json` to `app/src/test/resources/agentsense/`. The contract is DRAFT and must be confirmed before participant use.
- **Agent mode:** dashboard (Shadow / Safe actions / Full); persisted in `agentsense/state.json`. Default Full.
- **Consent versions:** `ConsentPreferences.COLLECTION_VERSION` (`background-phone-collection-v3`), `EXPORT_VERSION`; bumping a version requires all participants to re-consent.
- **Raw package names:** `DeviceStateSources.RECORD_RAW_PACKAGE_NAMES` (default `false`).
- **Export adapters:** add every new stream to `FirestoreSync.ADAPTERS`.

## 8. Version control

- Keep `local.properties`, build outputs and IDE caches out of git (already in `.gitignore`).
- Not yet committed: `wear/`, `agent/`, `assets/`, the new collectors, `AgentCard.kt`, `DirectWatchCard.kt`, `watch/`, unit tests and the modified files listed by `git status`.
- `patch.zip` and `local_sensor_dashboard.zip` in the root are leftovers; remove them or add them to `.gitignore` before committing.
- `google-services.json` is tracked. It is not a secret, but use separate development and production Firebase projects.

## 9. Checklist

- [x] Phone app builds and runs with the ten streams (user, 2026-11-17)
- [ ] Build and run with the AgentSense agent and default-on streams
- [ ] `:app:testDebugUnitTest` passes
- [ ] Record Android Studio version and test devices in §2
- [ ] Commit the current work tree
- [ ] Review Firestore rules for `participants/{pid}/batches` and `healthRecords`
- [ ] Confirm the AgentSense contract with the study team
