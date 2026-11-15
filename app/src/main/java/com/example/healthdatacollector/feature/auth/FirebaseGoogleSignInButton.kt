package com.example.healthdatacollector.feature.auth

import android.app.Activity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import com.example.healthdatacollector.R
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun FirebaseGoogleSignInButton(
    activity: Activity,
    onSignedIn: (uid: String) -> Unit,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val credentialManager = remember(activity) {
        CredentialManager.create(activity)
    }
    val auth = remember { FirebaseAuth.getInstance() }

    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Column(modifier = modifier) {
        Button(
            enabled = !loading,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp),
            onClick = {
                loading = true
                error = null

                scope.launch {
                    try {
                        val googleOption = GetSignInWithGoogleOption.Builder(
                            serverClientId = activity.getString(
                                R.string.default_web_client_id
                            )
                        ).build()

                        val request = GetCredentialRequest.Builder()
                            .addCredentialOption(googleOption)
                            .build()

                        android.util.Log.d(
                            "GoogleSignIn",
                            "1: Opening Google account chooser"
                        )

                        val result = credentialManager.getCredential(
                            context = activity,
                            request = request
                        )

                        android.util.Log.d(
                            "GoogleSignIn",
                            "2: Google credential returned"
                        )

                        val credential = result.credential

                        if (
                            credential !is CustomCredential ||
                            credential.type !=
                            GoogleIdTokenCredential
                                .TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
                        ) {
                            error = "Unsupported sign-in response."
                            loading = false
                            return@launch
                        }

                        val googleToken =
                            GoogleIdTokenCredential.createFrom(
                                credential.data
                            )

                        val firebaseCredential =
                            GoogleAuthProvider.getCredential(
                                googleToken.idToken,
                                null
                            )

                        android.util.Log.d(
                            "GoogleSignIn",
                            "3: Starting Firebase sign-in"
                        )

                        auth.signInWithCredential(firebaseCredential)
                            .addOnCompleteListener { task ->
                                loading = false

                                if (task.isSuccessful) {
                                    val user = task.result?.user

                                    if (user != null) {
                                        android.util.Log.d(
                                            "GoogleSignIn",
                                            "Firebase sign-in succeeded; calling onSignedIn"
                                        )

                                        onSignedIn(user.uid)
                                    } else {
                                        error = "Sign-in completed without a user session."
                                    }
                                } else {
                                    android.util.Log.e(
                                        "GoogleSignIn",
                                        "Firebase sign-in failed",
                                        task.exception
                                    )

                                    error = "Firebase sign-in failed. Check Logcat."
                                }
                            }

                    } catch (e: GetCredentialCancellationException) {
                        loading = false
                        android.util.Log.d(
                            "GoogleSignIn",
                            "Credential request was cancelled",
                            e
                        )
                    } catch (cancelled: CancellationException) {
                        loading = false
                        throw cancelled
                    } catch (e: GetCredentialException) {
                        loading = false

                        android.util.Log.e(
                            "GoogleSignIn",
                            "Credential request failed: ${e.type}",
                            e
                        )

                        error = "Google sign-in failed: ${e.javaClass.simpleName}"
                    } catch (e: Exception) {
                        loading = false

                        android.util.Log.e(
                            "GoogleSignIn",
                            "Unexpected sign-in failure",
                            e
                        )

                        error = "Unable to sign in. Check Logcat."
                    }
                }
            }
        ) {
            Text(
                if (loading) "Signing in…" else "Continue with Google"
            )
        }

        error?.let { message ->
            Text(
                text = message,
                modifier = Modifier.padding(top = 12.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
