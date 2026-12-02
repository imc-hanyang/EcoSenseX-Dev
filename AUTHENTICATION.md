# Authentication and Enrollment

Participants sign in with email and password (Firebase Authentication). Signing in establishes identity only; enrollment, consent, permissions and Start are separate steps.

## 1. Flow

```text
AuthScreen (email + password)
  ├─ Sign in         → FirebaseAuth.signInWithEmailAndPassword
  ├─ Create account  → FirebaseAuth.createUserWithEmailAndPassword (password ≥ 8 characters, confirmed)
  └─ Forgot password → FirebaseAuth.sendPasswordResetEmail
        ↓
MainActivity AuthStateListener → enrollment (participant ID) → setup gate → dashboard
```

- **Enrollment.** A Firestore transaction assigns the next participant ID (`pid`, the study code). It uses `enrollmentCounters/participants`, `participantEnrollments/{uid}` and `participants/{pid}`. One account maps to one participant ID; a new account gets a new one.
- **Sessions.** The Firebase SDK keeps users signed in. On launch, `MainActivity` restores the enrollment from `SessionGate`.
- **Logout.** Stops collection, cancels workers, clears the enrollment, switches streams off and signs out.

## 2. Policies

- **Email and password only.** There is no social sign-in.
- **No email verification** before enrollment (study decision). A mistyped address cannot receive password resets, so the participant would need a new account.
- **Study staff** sign in like participants. Data access for researchers is through the Firebase console or the Admin SDK, not the app.
- **Re-enrollment.** A participant who creates a new account on the same phone gets a new participant ID. The analysis tools can compare both IDs as one phone (`compare_agent.py --pid-before / --pid-after`).

## 3. Firebase console setup

1. Authentication → Sign-in method: enable **Email/Password** and leave "Email link" off.
2. Keep **email enumeration protection** on. Wrong email and wrong password then return the same error, and the app shows one message for both.
3. Optionally set a password policy. The app enforces at least 8 characters and shows Firebase's reason when a policy rejects a password.
4. Customise the password-reset email template (Templates → Password reset) with the study name (ANCHORDataCollector) and contact.
5. In Firestore, create `enrollmentCounters/participants` with `lastAssigned` set to the last ID already used (0 for a new study).

`app/google-services.json` identifies the Firebase app. SHA fingerprints are not needed for email sign-in.

## 4. Error messages

| Firebase exception | Message shown |
|---|---|
| `FirebaseAuthWeakPasswordException` | Firebase's reason, or "Choose a stronger password." |
| `FirebaseAuthUserCollisionException` | Account already exists; sign in instead |
| `FirebaseAuthInvalidUserException` | Email or password incorrect, or account disabled |
| `FirebaseAuthInvalidCredentialsException` | Sign-in: email or password incorrect. Sign-up: check the email |
| `FirebaseTooManyRequestsException` | Too many attempts; wait and try again |
| `FirebaseNetworkException` | No internet connection |

Password reset always replies "If an account exists…", so the form never reveals which addresses have accounts.

Diagnostics (log tag `EmailAuth`) record only the exception class, never emails, passwords or tokens. Passwords are excluded from saved instance state and cleared after success.

## 5. Ownership and account switching

- The Firebase UID owns all cloud data. Security rules allow writes only to the signed-in user's own participant documents.
- Sessions and batches are bound to their owner when created. Workers re-check the bound identity before every transfer, so queued data never uploads under another account.
- Signing in as a different account stops collection and clears the previous enrollment before the new one is restored.

## 6. Not yet supported

- Role-based staff access in the app (would use server-assigned custom claims enforced in security rules).
- In-app account deletion and data withdrawal. Withdrawal is handled by the study team, and help-desk questions about it are always handed to a person.
- Re-authentication before changing email or password.

## References

- https://firebase.google.com/docs/auth/android/password-auth
- https://firebase.google.com/docs/auth/android/manage-users
- https://cloud.google.com/identity-platform/docs/admin/email-enumeration-protection
