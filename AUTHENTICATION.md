# Authentication

Updated: 2026-11-18
Status: Email/password sign-in replaced Google sign-in on 2026-11-18. Implemented but **not yet built or run**. Google sign-in worked before the change (user-verified, 2026-11-14).

## 1. Flow

```text
AuthScreen (email + password)
  ├─ Sign in        → FirebaseAuth.signInWithEmailAndPassword
  ├─ Create account → FirebaseAuth.createUserWithEmailAndPassword (password ≥ 8, confirmed)
  └─ Forgot password→ FirebaseAuth.sendPasswordResetEmail
        ↓
MainActivity AuthStateListener → enrollment (participant ID) → Dashboard
```

- Signing in only establishes identity. Enrollment, collection consent, export consent, permissions and Start remain separate steps.
- Sessions persist through the Firebase SDK; MainActivity restores enrollment from `SessionGate` on launch.
- Logout stops collection, cancels workers, clears enrollment, switches streams off and calls `FirebaseAuth.signOut()`.

## 2. Decisions

- **Email only.** Google sign-in, Credential Manager and the `credentials`, `credentials-play-services-auth` and `googleid` dependencies were removed.
- **No email verification** before enrollment (study decision). A mistyped address cannot receive password resets; the participant would need a new account.
- **Developer login stub removed.** Developers sign in with email accounts like everyone else.
- **Existing Google accounts** keep their Firebase UID and participant ID, but can no longer sign in from the app. A participant who signs up by email gets a new UID and a new participant ID.

## 3. Firebase console

1. Authentication → Sign-in method → enable **Email/Password** (leave "Email link" off).
2. Optionally disable the Google provider.
3. Keep **email enumeration protection** on (default for new projects). Wrong email and wrong password then return the same error, and the app shows one message for both.
4. Optionally set a password policy; the app enforces at least 8 characters on sign-up and shows Firebase's reason if the policy rejects a password.
5. Customise the password reset email template (Templates → Password reset) with the study's name and contact.

`app/google-services.json` still identifies the Firebase app; SHA fingerprints are no longer needed for sign-in.

## 4. Error handling

| Firebase exception | Message shown |
|---|---|
| `FirebaseAuthWeakPasswordException` | Firebase's reason, or "Choose a stronger password." |
| `FirebaseAuthUserCollisionException` | Account already exists, sign in instead |
| `FirebaseAuthInvalidUserException` | Email or password incorrect, or account disabled |
| `FirebaseAuthInvalidCredentialsException` | Sign-in: email or password incorrect. Sign-up: check the email |
| `FirebaseTooManyRequestsException` | Too many attempts, wait |
| `FirebaseNetworkException` | No internet connection |

Password reset always shows "If an account exists…", so the form never reveals which addresses have accounts.

Logs (tag `EmailAuth`) record only the exception class. Never log emails, passwords or tokens. Passwords are kept out of saved instance state and cleared after success.

## 5. Ownership and account switching

Unchanged by the provider switch:
- Firebase UID owns cloud resources; enrollment maps UID → participant ID in a Firestore transaction.
- Sessions and batches bind to their owner at creation; workers re-check the bound identity before every transfer.
- Signing in as a different account stops collection and clears the previous enrollment before the new one is restored.

## 6. Still to do

- Developer roles: server-assigned custom claims, enforced in Security Rules, not UI routing.
- Account deletion and data withdrawal flow.
- Optional re-authentication before sensitive changes (email or password change).
- Validate: sign-up, sign-in, wrong password, existing email, weak password, reset email, offline, rotation during submit, logout during collection, account switching with queued uploads.

## References

- https://firebase.google.com/docs/auth/android/password-auth
- https://firebase.google.com/docs/auth/android/manage-users
- https://cloud.google.com/identity-platform/docs/admin/email-enumeration-protection
