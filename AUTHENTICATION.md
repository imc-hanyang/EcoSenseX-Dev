# Authentication — Current Integration and Remaining Work

Updated: 2026-11-14
Status: Google authentication works on the tested Android development installation. This document distinguishes user-verified behavior from proposed work; the latest source has not been inspected or built by the assistant.

## 1. Verified progress

- Firebase SDK configuration was added by the user and the application builds/runs after dependency adjustments.
- Credential Manager displays a Google account chooser.
- Google sign-in works after the user registered the debug signing certificate SHA-1 in the Firebase Android app.
- Successful dashboard navigation and persisted-session routing have not yet been confirmed separately.
- The original authentication screen has a participant Google button and a separate developer email/password dialog.

## 2. Google authentication flow

Use the explicit button flow:

```text
Continue with Google
 -> CredentialManager.getCredential(GetSignInWithGoogleOption)
 -> GoogleIdTokenCredential
 -> GoogleAuthProvider.getCredential(idToken, null)
 -> FirebaseAuth.signInWithCredential
 -> authenticated identity
 -> explicit navigation/session-state update
```

The button flow uses the web/server OAuth client ID, normally generated as R.string.default_web_client_id. Do not substitute an Android OAuth client ID. Credential retrieval is not itself Firebase authentication, and Firebase authentication does not automatically navigate the UI.

The earlier GetGoogleIdOption implementation returned NoCredentialException. It was replaced with GetSignInWithGoogleOption. The next failure was GetCredentialCancellationException: [16] Account reauth failed. Registering the missing SHA-1 resolved the reported sign-in problem. These are observations from this project, not universal diagnoses for those exceptions.

## 3. Firebase and OAuth configuration

- Register the exact build variant applicationId, including any applicationIdSuffix.
- Keep app/google-services.json aligned with that Firebase Android registration.
- Enable the Google provider in Firebase Authentication.
- Register the appropriate signing fingerprints for each installation channel: debug, release, and Play App Signing where applicable.
- Obtain local fingerprints with ./gradlew :app:signingReport.
- When configuration changes, download an updated configuration file and sync/rebuild.
- Do not delete app storage or uninstall as a first troubleshooting step; locally collected data may be lost.

## 4. Gradle dependency status

The project uses gradle/libs.versions.toml aliases. Uploaded configuration showed Kotlin 2.2.10; final current Gradle files have not been inspected.

Firebase BoM 35.2.0 was initially recommended. The subsequent build resolved firebase-auth 25.0.0 and failed because that artifact exposed Kotlin metadata 2.4.0 while the compiler expected 2.2.0. BoM 34.1.0 was recommended as a targeted workaround; its Authentication mapping is 24.0.1. The user subsequently reached runtime authentication, but the exact final resolved dependency graph is unverified.

Do not treat the recommended versions as a current lockfile. Confirm actual versions from the project and dependencyInsight before documenting or upgrading them. Keep Firebase module versions governed by one BoM unless a reviewed override is necessary. Keep Compose compiler/Kotlin and AGP compatibility in mind during toolchain upgrades.

## 5. Production auth state requirements

Use an AuthRepository and lifecycle-aware state holder. Model:
- Loading/restoring session.
- Signed out.
- Authenticating.
- Authenticated identity.
- Role resolution.
- Authorization denied and recoverable errors.

Restore Firebase SDK sessions explicitly in navigation state; do not depend solely on a one-time onSignedIn callback. Handle activity recreation and cancellation, avoid duplicate submissions, and do not start collection merely because an existing session is restored.

The temporary Open local sensor test entry existed during development. It is not an authenticated entry and must not access cloud uploads or developer tools. Remove it or restrict it to development builds before participant deployment.

## 6. Developer authentication — not verified implemented

The original developer dialog was a UI-only stub. Google sign-in success does not establish that developer login works.

Required implementation:
1. Provision email/password developer accounts outside public registration.
2. Authenticate with Firebase Email/Password.
3. Resolve a trusted, server-assigned developer=true custom claim.
4. Deny developer routing when the claim is absent.
5. Enforce authorization in Firebase Security Rules and privileged backend code, not just UI routing.

Developer status must not imply blanket access to participants. Never ship shared developer passwords, service-account keys, or client-writable role assignments.

## 7. Consent, ownership, and account switching

Authentication, collection consent, OS permission, and cloud-upload consent are independent states.

For future cloud integration:
- Bind each new session and batch to its owner UID at creation, not at upload time.
- Never automatically assign historical local-test files to whichever account signs in next.
- Keep historical unowned test data quarantined from upload until an explicit migration decision.
- On logout, coordinate collection shutdown, cancel/detach owner-scoped upload work, and clear provider credential state where appropriate.
- A worker must verify current identity matches the persisted batch owner before starting an upload and again at important completion boundaries.
- Retain pending data according to an explicit owner-scoped retention policy; do not silently delete or reassign it.

## 8. Diagnostics

Use a dedicated GoogleSignIn tag. Development checkpoints may record chooser launch, credential return, Firebase request start, and completion outcome. Log exception classes and safe messages, not tokens, passwords, credentials, coordinates, health payloads, or unnecessary identifying data.

Useful Logcat filter:

```text
package:mine tag:GoogleSignIn
```

Handle provider cancellation separately from coroutine cancellation. Propagate CancellationException. An Account reauth failed cancellation is not proof of deliberate user cancellation. Keep participant-facing errors concise and detailed diagnostics development-only.

## 9. Acceptance checklist

Verified by user: chooser appears and sign-in works after SHA-1 registration.

Still validate:
- Successful navigation and session restoration.
- Cancel, offline, provider failure, duplicate taps, and activity recreation.
- Debug/release/Play installation channels.
- Sign-out and account switching during collection and queued uploads.
- Developer claim enforcement.
- No cloud access from local-test bypass.
- Explicit collection/upload opt-in.

## References

- ARCHITECTURE.md — companion design and implementation status.
- https://firebase.google.com/docs/auth/android/google-signin
- https://developer.android.com/identity/sign-in/credential-manager-siwg-implementation
- https://developer.android.com/identity/sign-in/credential-manager-troubleshooting-guide
- https://firebase.google.com/docs/auth/admin/custom-claims
- https://firebase.google.com/docs/android/setup
- https://firebase.google.com/support/release-notes/android

Implementation status is based on the project conversation through 2026-11-14, not a fresh code audit.
