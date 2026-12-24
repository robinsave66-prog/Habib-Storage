package com.habib.storage

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.habib.storage.security.AppLockRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SecuritySettingsScreen(onAppLockDisabled: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val repository = remember(context) { AppLockRepository(context) }
    val activity = context as? FragmentActivity
    val scope = rememberCoroutineScope()
    var appLockEnabled by remember { mutableStateOf(repository.isConfigured()) }
    var biometricEnabled by remember { mutableStateOf(repository.isBiometricEnabled()) }
    var showChangeDialog by remember { mutableStateOf(false) }
    var showDisableDialog by remember { mutableStateOf(false) }
    var showEnableDialog by remember { mutableStateOf(false) }
    var recoveryCode by remember { mutableStateOf<String?>(null) }
    var recoveryCodeCopied by remember { mutableStateOf(false) }
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var dialogError by remember { mutableStateOf<String?>(null) }
    var showCurrentPassword by remember { mutableStateOf(false) }
    var showNextPassword by remember { mutableStateOf(false) }
    var showConfirmationPassword by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth().padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Security & Privacy", fontWeight = FontWeight.Bold, fontSize = 21.sp)
        Text("App Lock protects entry to Habib Storage. Private Vault uses a separate password and never uses fingerprint unlock.", fontSize = 12.sp)
        Card(colors = CardDefaults.cardColors(containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.fillMaxWidth().padding(14.dp)) {
                Text("App Lock", fontWeight = FontWeight.Bold)
                Text(if (appLockEnabled) "Password protection is enabled." else "App Lock is currently disabled.", fontSize = 12.sp)
                if (appLockEnabled) {
                    TextButton(enabled = !busy, onClick = { dialogError = null; showChangeDialog = true }) { Text("Change App Password") }
                    TextButton(enabled = !busy, onClick = { dialogError = null; showDisableDialog = true }) { Text("Turn Off App Lock") }
                    Row(Modifier.fillMaxWidth().toggleable(value = biometricEnabled, enabled = !busy, role = Role.Switch) { enable ->
                            if (!enable) {
                                runCatching { repository.setBiometricEnabled(false) }
                                    .onSuccess { biometricEnabled = false; message = "Fingerprint unlock disabled." }
                                    .onFailure { message = it.message ?: "Could not update fingerprint setting." }
                            } else {
                                val manager = BiometricManager.from(context)
                                val status = manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                                if (status != BiometricManager.BIOMETRIC_SUCCESS) {
                                    message = when (status) {
                                        BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> "Enroll a fingerprint in your phone settings first."
                                        BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> "This phone does not have supported biometric hardware."
                                        BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> "Fingerprint hardware is temporarily unavailable."
                                        else -> "Strong biometric authentication is not available on this phone."
                                    }
                                } else if (activity == null) {
                                    message = "Fingerprint authentication is unavailable in this screen."
                                } else {
                                    val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(context),
                                        object : BiometricPrompt.AuthenticationCallback() {
                                            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                                                runCatching { repository.setBiometricEnabled(true) }
                                                    .onSuccess { biometricEnabled = true; message = "Fingerprint unlock enabled for app entry only." }
                                                    .onFailure { message = it.message ?: "Could not save fingerprint setting." }
                                            }
                                            override fun onAuthenticationError(code: Int, errString: CharSequence) {
                                                message = errString.toString()
                                            }
                                        })
                                    val info = BiometricPrompt.PromptInfo.Builder()
                                        .setTitle("Enable Fingerprint Unlock")
                                        .setSubtitle("Confirm your identity to enable App Lock fingerprint access")
                                        .setNegativeButtonText("Cancel")
                                        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                                        .build()
                                    prompt.authenticate(info)
                                }
                            }
                        
                        }, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Fingerprint Unlock", fontWeight = FontWeight.Medium)
                            Text("For app entry only. Never used by Private Vault.", fontSize = 11.sp)
                        }
                        Switch(checked = biometricEnabled, enabled = !busy, onCheckedChange = null)
                    }
                } else {
                    Text("App Lock is off. You can enable it again with a new password.", fontSize = 11.sp)
                    TextButton(enabled = !busy, onClick = { dialogError = null; showEnableDialog = true }) { Text("Enable App Lock") }
                }
            }
        }
        Card(colors = CardDefaults.cardColors(containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.fillMaxWidth().padding(14.dp)) {
                Text("Private Vault", fontWeight = FontWeight.Bold)
                Text("Vault passwords are separate from App Lock. Fingerprint and face authentication are not used to open either Original or Fake Vault.", fontSize = 12.sp)
                Text("Change the Original Vault password from inside the unlocked Original Vault. Fake Vault password has its own separate settings.", fontSize = 11.sp)
            }
        }
        message?.let { Text(it, fontSize = 12.sp, maxLines = 4, overflow = TextOverflow.Ellipsis) }
    }

    if (showChangeDialog) {
        AlertDialog(onDismissRequest = { if (!busy) { showChangeDialog = false; current = ""; next = ""; confirmation = "" } },
            title = { Text("Change Password") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(current, { current = it; dialogError = null }, modifier = Modifier.fillMaxWidth(), label = { Text("Current App password") }, singleLine = true, visualTransformation = if (showCurrentPassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showCurrentPassword) { showCurrentPassword = it } })
                    OutlinedTextField(next, { next = it; dialogError = null }, modifier = Modifier.fillMaxWidth(), label = { Text("New App password") }, singleLine = true, visualTransformation = if (showNextPassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showNextPassword) { showNextPassword = it } })
                    OutlinedTextField(confirmation, { confirmation = it; dialogError = null }, modifier = Modifier.fillMaxWidth(), label = { Text("Confirm new password") }, singleLine = true, visualTransformation = if (showConfirmationPassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showConfirmationPassword) { showConfirmationPassword = it } })
                    dialogError?.let { Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && current.isNotEmpty() && next.length >= 6 && next == confirmation, onClick = {
                    busy = true
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching { repository.changePassword(current.toCharArray(), next.toCharArray(), confirmation.toCharArray()) }
                        }
                        busy = false
                        if (result.isSuccess) {
                            message = "App password changed. Private Vault passwords were not changed."
                            showChangeDialog = false; current = ""; next = ""; confirmation = ""
                        } else dialogError = result.exceptionOrNull()?.message ?: "Password change failed."
                    }
                }) { Text("Change") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { showChangeDialog = false; current = ""; next = ""; confirmation = "" }) { Text("Cancel") } }
        )
    }

    if (showEnableDialog) {
        AlertDialog(onDismissRequest = { if (!busy) { showEnableDialog = false; next = ""; confirmation = "" } },
            title = { Text("Enable App Lock") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Create a new App Lock password. A one-time recovery code will be shown after setup.")
                    OutlinedTextField(next, { next = it; dialogError = null }, modifier = Modifier.fillMaxWidth(), label = { Text("New App password") }, singleLine = true, visualTransformation = if (showNextPassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showNextPassword) { showNextPassword = it } })
                    OutlinedTextField(confirmation, { confirmation = it; dialogError = null }, modifier = Modifier.fillMaxWidth(), label = { Text("Confirm password") }, singleLine = true, visualTransformation = if (showConfirmationPassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showConfirmationPassword) { showConfirmationPassword = it } })
                    dialogError?.let { Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && next.length >= 6 && next == confirmation, onClick = {
                    busy = true
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching { repository.setup(next.toCharArray(), confirmation.toCharArray()) }
                        }
                        busy = false
                        result.onSuccess {
                            appLockEnabled = true
                            recoveryCode = it
                            recoveryCodeCopied = false
                            showEnableDialog = false
                            next = ""; confirmation = ""
                            onAppLockDisabled()
                        }.onFailure { dialogError = it.message ?: "App Lock could not be enabled." }
                    }
                }) { Text("Enable") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { showEnableDialog = false; next = ""; confirmation = "" }) { Text("Cancel") } }
        )
    }

    if (recoveryCode != null) {
        AlertDialog(
            onDismissRequest = { },
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            title = { Text("Save App Lock Recovery Code") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Keep this code somewhere private. It can recover App Lock only and cannot open Private Vault.")
                    Text(recoveryCode!!.chunked(4).joinToString(" "), fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(recoveryCode!!))
                        recoveryCodeCopied = true
                    }) { Text(if (recoveryCodeCopied) "Copied" else "Copy Code") }
                    TextButton(onClick = { recoveryCode = null; recoveryCodeCopied = false }) { Text("I saved it") }
                }
            }
        )
    }

    if (showDisableDialog) {
        AlertDialog(onDismissRequest = { if (!busy) { showDisableDialog = false; current = "" } },
            title = { Text("Turn Off App Lock?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Enter the current App Lock password to disable app-entry protection. This does not change or unlock Private Vault.")
                    OutlinedTextField(current, { current = it; dialogError = null }, modifier = Modifier.fillMaxWidth(), label = { Text("Current App password") }, singleLine = true, visualTransformation = if (showCurrentPassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showCurrentPassword) { showCurrentPassword = it } })
                    dialogError?.let { Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && current.isNotEmpty(), onClick = {
                    busy = true
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { runCatching { repository.disable(current.toCharArray()) } }
                        busy = false
                        result.onSuccess {
                            appLockEnabled = false
                            biometricEnabled = false
                            showDisableDialog = false
                            current = ""
                            message = "App Lock disabled. Private Vault remains password-protected."
                            onAppLockDisabled()
                        }.onFailure { dialogError = it.message ?: "App Lock could not be disabled." }
                    }
                }) { Text("Turn Off") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { showDisableDialog = false; current = "" }) { Text("Cancel") } }
        )
    }
}


@Composable
internal fun PasswordVisibilityToggle(visible: Boolean, onToggle: (Boolean) -> Unit) {
    IconButton(onClick = { onToggle(!visible) }) {
        Icon(imageVector = if (visible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
            contentDescription = if (visible) "Hide password" else "Show password")
    }
}
