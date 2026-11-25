package com.example.healthdatacollector.feature.auth

import android.util.Patterns
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.healthdatacollector.ui.AppLogo
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.FirebaseTooManyRequestsException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseAuthInvalidUserException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseAuthWeakPasswordException

private enum class AuthMode { SIGN_IN, SIGN_UP }

private const val MIN_PASSWORD_LENGTH = 8
private const val TAG = "EmailAuth"

/**
 * Email/password sign-in and sign-up through Firebase Authentication.
 * Signing in only establishes identity; MainActivity restores enrollment, and collection still
 * needs separate consent and an explicit Start. Passwords are never logged or saved to state.
 */
@Composable
fun AuthScreen(onSignedIn: (String) -> Unit) {
    val auth = remember { FirebaseAuth.getInstance() }
    val focus = LocalFocusManager.current

    var mode by rememberSaveable { mutableStateOf(AuthMode.SIGN_IN) }
    var email by rememberSaveable { mutableStateOf("") }
    // Deliberately not rememberSaveable: passwords must not land in the saved instance state.
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    val address = email.trim()
    val emailValid = Patterns.EMAIL_ADDRESS.matcher(address).matches()
    val signUp = mode == AuthMode.SIGN_UP
    val passwordValid = if (signUp) password.length >= MIN_PASSWORD_LENGTH else password.isNotEmpty()
    val confirmValid = !signUp || confirm == password
    val canSubmit = !loading && emailValid && passwordValid && confirmValid

    fun switchMode(next: AuthMode) {
        mode = next; error = null; notice = null; confirm = ""
    }

    fun submit() {
        if (!canSubmit) return
        loading = true; error = null; notice = null
        focus.clearFocus()
        val requestMode = mode
        val task = if (requestMode == AuthMode.SIGN_UP) auth.createUserWithEmailAndPassword(address, password)
        else auth.signInWithEmailAndPassword(address, password)
        task.addOnCompleteListener { result ->
            loading = false
            if (result.isSuccessful) {
                password = ""; confirm = ""
                val user = result.result?.user
                if (user != null) onSignedIn(user.uid) else error = "Signed in without a user session. Try again."
            } else {
                android.util.Log.w(TAG, "${requestMode.name} failed: ${result.exception?.javaClass?.simpleName}")
                error = authMessage(result.exception, requestMode)
            }
        }
    }

    fun resetPassword() {
        if (!emailValid) { error = "Enter your email address first."; notice = null; return }
        loading = true; error = null; notice = null
        auth.sendPasswordResetEmail(address).addOnCompleteListener { result ->
            loading = false
            // Same message whether or not the account exists, so the form does not reveal accounts.
            if (result.isSuccessful) notice = "If an account exists for $address, a password reset email is on its way."
            else error = authMessage(result.exception, AuthMode.SIGN_IN)
        }
    }

    Scaffold { innerPadding ->
        Box(
            Modifier.fillMaxSize().padding(innerPadding).padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                Modifier.widthIn(max = 420.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                AppLogo()
                Text("Health Data Collector", style = MaterialTheme.typography.headlineMedium,
                    textAlign = TextAlign.Center)
                Text(
                    if (signUp) "Create an account to take part." else "Sign in to manage your participation.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(12.dp))

                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it; error = null },
                    label = { Text("Email") },
                    singleLine = true,
                    enabled = !loading,
                    isError = email.isNotBlank() && !emailValid,
                    supportingText = if (email.isNotBlank() && !emailValid) {
                        { Text("Enter a valid email address") }
                    } else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it; error = null },
                    label = { Text("Password") },
                    singleLine = true,
                    enabled = !loading,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showPassword = !showPassword }) {
                            Text(if (showPassword) "Hide" else "Show")
                        }
                    },
                    isError = signUp && password.isNotEmpty() && password.length < MIN_PASSWORD_LENGTH,
                    supportingText = if (signUp) {
                        { Text("At least $MIN_PASSWORD_LENGTH characters") }
                    } else null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = if (signUp) ImeAction.Next else ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier.fillMaxWidth()
                )

                if (signUp) {
                    OutlinedTextField(
                        value = confirm,
                        onValueChange = { confirm = it; error = null },
                        label = { Text("Confirm password") },
                        singleLine = true,
                        enabled = !loading,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        isError = confirm.isNotEmpty() && confirm != password,
                        supportingText = if (confirm.isNotEmpty() && confirm != password) {
                            { Text("Passwords do not match") }
                        } else null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                }
                notice?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                }

                Button(
                    onClick = { submit() },
                    enabled = canSubmit,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                ) {
                    Text(when {
                        loading && signUp -> "Creating account…"
                        loading -> "Signing in…"
                        signUp -> "Create account"
                        else -> "Sign in"
                    })
                }

                if (!signUp) {
                    TextButton(onClick = { resetPassword() }, enabled = !loading) { Text("Forgot password?") }
                }
                TextButton(
                    onClick = { switchMode(if (signUp) AuthMode.SIGN_IN else AuthMode.SIGN_UP) },
                    enabled = !loading
                ) {
                    Text(if (signUp) "Already have an account? Sign in" else "New participant? Create an account")
                }

                Spacer(Modifier.height(20.dp))
                Text(
                    "Signing in does not start data collection. Consent and permissions are requested separately.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/** Participant-facing messages. With email enumeration protection, wrong email and wrong password look the same. */
private fun authMessage(e: Exception?, mode: AuthMode): String = when (e) {
    is FirebaseAuthWeakPasswordException -> e.reason ?: "Choose a stronger password."
    is FirebaseAuthUserCollisionException -> "An account with this email already exists. Sign in instead."
    is FirebaseAuthInvalidUserException -> "Email or password is incorrect, or this account is disabled."
    is FirebaseAuthInvalidCredentialsException ->
        if (mode == AuthMode.SIGN_UP) "Check the email address and try again." else "Email or password is incorrect."
    is FirebaseTooManyRequestsException -> "Too many attempts. Wait a few minutes and try again."
    is FirebaseNetworkException -> "No internet connection. Check your connection and try again."
    else -> "Could not complete the request. Try again."
}
