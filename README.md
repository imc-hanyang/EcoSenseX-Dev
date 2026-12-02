# EcoSenseX

EcoSenseX is an Android app for consent-based passive sensing in longitudinal research studies. It records phone sensor and device-context data, imports health records through Health Connect, and uploads everything to Firebase under each participant's study code. Its on-device agent (also called EcoSenseX) keeps data flowing while protecting battery, temperature and data usage within a study contract. A help desk explains the agent's requests to participants and hands anything else to the study team.

| | |
|---|---|
| Current version | 2.2 (versionCode 8) |
| Platform | Android 9 (API 28) to Android 17 (API 37) |
| Backend | Firebase Authentication, Cloud Firestore, Cloud Functions (help desk) |
| Application ID | `com.example.healthdatacollector` |

## What it does

- **Collects 12 phone streams**: steps, location, accelerometer, gyroscope, physical activity, ambient light, battery, screen, network, foreground app (pseudonymised), device health (temperature, CPU, storage) and app runtime state (Doze, standby bucket, permissions).
- **Imports Health Connect records**: 35 record types from any source app, such as Samsung Health or Google Fit.
- **Stores locally first**: every record is saved on the phone before upload, so no network is needed to record. Uploads are hourly, with retries and server acknowledgement.
- **Runs the EcoSenseX agent**:
  - lowers sampling when the phone is still, asleep, low on battery or hot, never below the contract's data floors
  - restarts stalled sensing
  - asks the participant for help only within the contract's notification budget
- **Offers a help desk**:
  - an instant "Why am I seeing this?" for every agent request
  - Gemini answers drawn only from approved help documents
  - a KakaoTalk hand-off to the study team for everything else

## Repository

| Path | Contents |
|---|---|
| `app/` | Android app (Kotlin, Jetpack Compose) |
| `functions/` | Cloud Function `answerHelpQuestion` (Node 22) for help-desk answers |
| `tools/` | Python scripts for monitoring, comparison reports and data export |
| `firestore.rules`, `firebase.json`, `.firebaserc` | Firestore security rules and Firebase deploy configuration |

## Documentation

| Document | Covers |
|---|---|
| [ARCHITECTURE.md](ARCHITECTURE.md) | Runtime design, streams, storage, export, Health Connect, the EcoSenseX agent, the help desk, privacy |
| [PROJECT_CONFIGURATION.md](PROJECT_CONFIGURATION.md) | Toolchain, structure, build and test, runtime configuration, deployment, analysis tools |
| [AUTHENTICATION.md](AUTHENTICATION.md) | Email/password sign-in, enrollment, account switching, Firebase console setup |

## Quick start

```bash
# App
./gradlew :app:testDebugUnitTest      # unit tests
./gradlew :app:assembleRelease        # release APK

# Help-desk server
cd functions && npm install && npm test
firebase functions:secrets:set GEMINI_API_KEY
firebase deploy --only functions,firestore:rules

# Analysis tools
python3 -m venv ~/.venvs/hdc && source ~/.venvs/hdc/bin/activate && pip install firebase-admin reportlab
python tools/compare_agent.py --key <service-account.json> --all --pdf agent_report.pdf
```

Before the first build, complete the Firebase setup in AUTHENTICATION.md §3 and PROJECT_CONFIGURATION.md §7.

## Release history

| Version | Changes |
|---|---|
| 2.2 (8) | Renamed to EcoSenseX (app and agent). No data or configuration changes |
| 2.1 (7) | Renamed to ANCHORDataCollector / ANCHOR (formerly Health Data Collector / AgentSense) |
| 2.0 (6) | v2 agent (contract shield, rule pack, Full/Idle/Sleep modes, carry-forward, watchdog); help desk with Gemini answers; new sampling rates; hourly uploads |
| 1.x | Phone streams, Health Connect import, Firestore export, v1 agent |

## Data protection

The app handles personal research data. Never commit service-account keys, exported data (`data_export/`) or generated reports. Uploaded data is readable only by the study team (Firebase console or Admin SDK). A participant's app can write only that participant's data and can read back nothing except their own help-desk questions.
