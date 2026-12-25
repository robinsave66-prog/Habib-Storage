package com.habib.storage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.material3.Icon
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import com.habib.storage.cloud.AndroidVaultImportServiceFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun FakeVaultSettingsSection(
    factory: AndroidVaultImportServiceFactory,
    originalPassphrase: CharArray?,
    enabled: Boolean,
    onBusyChange: (Boolean) -> Unit,
    onPasswordChanged: () -> Unit,
    onMessage: (String) -> Unit,
    onError: (String) -> Unit,
    screenOffSignal: () -> Int,
    onScreenOffDuringOperation: (Int) -> Boolean
) {
    val scope = rememberCoroutineScope()
    var showSettings by remember { mutableStateOf(false) }
    var showCreate by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf("change") }
    var showPasswordDialog by remember { mutableStateOf(false) }
    var currentFake by remember { mutableStateOf("") }
    var original by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var showOriginalPassword by remember { mutableStateOf(false) }
    var showCurrentFakePassword by remember { mutableStateOf(false) }
    var showNextPassword by remember { mutableStateOf(false) }
    var showConfirmationPassword by remember { mutableStateOf(false) }
    var dialogError by remember { mutableStateOf<String?>(null) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = androidx.compose.ui.graphics.Color(0xFF12264D)),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(androidx.compose.ui.graphics.Color(0xFF1D3A6E)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.VisibilityOff, contentDescription = null, tint = androidx.compose.ui.graphics.Color(0xFF7DD3FC), modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(10.dp))
                Text("Fake Vault Settings", fontWeight = FontWeight.Bold, color = androidx.compose.ui.graphics.Color.White)
            }
            Text(
                if (factory.hasFakeVault()) "Separate, private fake vault. Never uploaded."
                else "Create a separate Fake Vault with its own password.",
                fontSize = 11.sp,
                color = androidx.compose.ui.graphics.Color.White.copy(alpha = .75f)
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { showSettings = true },
                enabled = enabled,
                colors = ButtonDefaults.buttonColors(containerColor = androidx.compose.ui.graphics.Color(0xFF0B63E5), contentColor = androidx.compose.ui.graphics.Color.White),
                shape = RoundedCornerShape(50)
            ) { Text("Open Settings") }
        }
    }

    if (showSettings) {
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("Fake Vault Settings") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (factory.hasFakeVault()) {
                        Text("Fake Vault is isolated from Original Vault. Cloud uploads are disabled.")
                        Text(
                            if (factory.hasFakeVaultRecovery()) "Recovery is configured with your Original Vault password."
                            else "Recovery is not configured yet. Use Change Password once with the current Fake Vault password.",
                            fontSize = 11.sp
                        )
                        TextButton(onClick = {
                            mode = "change"
                            showSettings = false
                            showPasswordDialog = true
                        }, enabled = enabled) { Text("Change Fake Vault Password") }
                        TextButton(onClick = {
                            mode = "recover"
                            showSettings = false
                            showPasswordDialog = true
                        }, enabled = enabled) { Text("Forgot Fake Vault Password?") }
                    } else {
                        Text("No Fake Vault has been created.")
                        TextButton(onClick = {
                            dialogError = null
                            showSettings = false
                            showCreate = true
                        }, enabled = enabled) { Text("Create Fake Vault") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSettings = false }) { Text("Close") } }
        )
    }

    if (showCreate) {
        AlertDialog(
            onDismissRequest = { if (enabled) { showCreate = false; next = ""; confirmation = "" } },
            title = { Text("Create Fake Vault") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Set a different password. Files added to Fake Vault stay local and are never uploaded.")
                    dialogError?.let { Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                    OutlinedTextField(value = next, onValueChange = { next = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Fake Vault password") }, singleLine = true, visualTransformation = if (showNextPassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showNextPassword) { showNextPassword = it } })
                    OutlinedTextField(value = confirmation, onValueChange = { confirmation = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Confirm password") }, singleLine = true, visualTransformation = if (showConfirmationPassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showConfirmationPassword) { showConfirmationPassword = it } })
                }
            },
            confirmButton = {
                TextButton(enabled = enabled && next.length >= 6 && next == confirmation, onClick = {
                    val credential = originalPassphrase?.copyOf()
                    if (credential == null) { dialogError = "Unlock Original Vault before creating Fake Vault."; return@TextButton }
                    val fake = next.toCharArray()
                    val screenOffAtStart = screenOffSignal()
                    onBusyChange(true)
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                runCatching { factory.createFakeVault(credential, fake) }
                            }
                            if (onScreenOffDuringOperation(screenOffAtStart)) return@launch
                            result.onSuccess {
                            showCreate = false
                            next = ""; confirmation = ""
                            dialogError = null
                            onMessage("Fake Vault created. Recovery is configured with your Original Vault password.")
                            }.onFailure { dialogError = it.message ?: "Unable to create Fake Vault." }
                        } finally {
                            credential.fill('\u0000')
                            fake.fill('\u0000')
                            onScreenOffDuringOperation(screenOffAtStart)
                            onBusyChange(false)
                        }
                    }
                }) { Text("Create") }
            },
            dismissButton = { TextButton(enabled = enabled, onClick = { showCreate = false; next = ""; confirmation = "" }) { Text("Cancel") } }
        )
    }

    if (showPasswordDialog) {
        val isRecovery = mode == "recover"
        AlertDialog(
            onDismissRequest = { if (enabled) { showPasswordDialog = false; currentFake = ""; original = ""; next = ""; confirmation = "" } },
            title = { Text(if (isRecovery) "Recover Fake Vault" else "Change Fake Password") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (isRecovery) "Enter your Original Vault password to authenticate, then set a new Fake Vault password. Existing files will be re-encrypted."
                        else "Enter the current Fake Vault password. A recovery envelope will be configured using your Original Vault password."
                    )
                    if (isRecovery) {
                        OutlinedTextField(value = original, onValueChange = { original = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Original Vault password") }, singleLine = true, visualTransformation = if (showOriginalPassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showOriginalPassword) { showOriginalPassword = it } })
                    } else {
                        OutlinedTextField(value = currentFake, onValueChange = { currentFake = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Current Fake Vault password") }, singleLine = true, visualTransformation = if (showCurrentFakePassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showCurrentFakePassword) { showCurrentFakePassword = it } })
                    }
                    OutlinedTextField(value = next, onValueChange = { next = it }, modifier = Modifier.fillMaxWidth(), label = { Text("New Fake Vault password") }, singleLine = true, visualTransformation = if (showNextPassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showNextPassword) { showNextPassword = it } })
                    OutlinedTextField(value = confirmation, onValueChange = { confirmation = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Confirm new password") }, singleLine = true, visualTransformation = if (showConfirmationPassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showConfirmationPassword) { showConfirmationPassword = it } })
                    Text("At least 6 characters. Original and Fake Vault passwords must be different.", fontSize = 11.sp)
                    dialogError?.let { Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = enabled && next.length >= 6 && next == confirmation &&
                        (if (isRecovery) original.length >= 6 else currentFake.length >= 6),
                    onClick = {
                        val originalCredential = if (isRecovery) original.toCharArray()
                            else originalPassphrase?.copyOf() ?: return@TextButton
                        val oldFake = currentFake.toCharArray()
                        val newFake = next.toCharArray()
                        val screenOffAtStart = screenOffSignal()
                        onBusyChange(true)
                        scope.launch {
                            try {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        if (isRecovery) factory.recoverFakeVaultPassword(originalCredential, newFake)
                                        else factory.changeFakeVaultPassword(originalCredential, oldFake, newFake)
                                    }
                                }
                                if (onScreenOffDuringOperation(screenOffAtStart)) return@launch
                                result.onSuccess {
                                onPasswordChanged()
                                showPasswordDialog = false
                                currentFake = ""; original = ""; next = ""; confirmation = ""
                                dialogError = null
                                onMessage(if (isRecovery) "Fake Vault password recovered. The encrypted catalogue and all local files were re-encrypted and verified." else "Fake Vault password changed. Recovery is now configured.")
                                }.onFailure { dialogError = it.message ?: "Fake Vault password could not be changed." }
                            } finally {
                                originalCredential.fill('\u0000')
                                oldFake.fill('\u0000')
                                newFake.fill('\u0000')
                                onScreenOffDuringOperation(screenOffAtStart)
                                onBusyChange(false)
                            }
                        }
                    }
                ) { Text(if (isRecovery) "Recover" else "Change") }
            },
            dismissButton = {
                TextButton(enabled = enabled, onClick = { showPasswordDialog = false; currentFake = ""; original = ""; next = ""; confirmation = "" }) { Text("Cancel") }
            }
        )
    }
}
