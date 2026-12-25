package com.habib.storage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.material3.Icon
import androidx.compose.material.icons.filled.Lock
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
internal fun OriginalVaultPasswordSection(
    factory: AndroidVaultImportServiceFactory,
    currentPassphrase: CharArray?,
    enabled: Boolean,
    onBusyChange: (Boolean) -> Unit,
    onPasswordChanged: (CharArray) -> Unit,
    onMessage: (String) -> Unit,
    onError: (String) -> Unit,
    screenOffSignal: () -> Int,
    onScreenOffDuringOperation: (Int) -> Unit
) {
    val scope = rememberCoroutineScope()
    var showDialog by remember { mutableStateOf(false) }
    var currentPassword by remember { mutableStateOf("") }
    var showCurrentPassword by remember { mutableStateOf(false) }
    var next by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var showNextPassword by remember { mutableStateOf(false) }
    var showConfirmationPassword by remember { mutableStateOf(false) }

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
                    Icon(Icons.Default.Lock, contentDescription = null, tint = androidx.compose.ui.graphics.Color(0xFF7DD3FC), modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(10.dp))
                Text("Original Vault Password", fontWeight = FontWeight.Bold, color = androidx.compose.ui.graphics.Color.White)
            }
            Text("Re-encrypts and verifies on change. Blocked while cloud copies remain.", fontSize = 11.sp, color = androidx.compose.ui.graphics.Color.White.copy(alpha = .75f))
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { showDialog = true },
                enabled = enabled && currentPassphrase != null,
                colors = ButtonDefaults.buttonColors(containerColor = androidx.compose.ui.graphics.Color(0xFF0B63E5), contentColor = androidx.compose.ui.graphics.Color.White),
                shape = RoundedCornerShape(50)
            ) { Text("Change Vault Password") }
        }
    }

    if (showDialog) {
        AlertDialog(
            onDismissRequest = { if (enabled) { showDialog = false; currentPassword = ""; next = ""; confirmation = "" } },
            title = { Text("Change Vault Password") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Enter your current Vault password to authorize this change. Do not close the app while encrypted files are being migrated.")
                    OutlinedTextField(value = currentPassword, onValueChange = { currentPassword = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Current Vault password") }, singleLine = true, visualTransformation = if (showCurrentPassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showCurrentPassword) { showCurrentPassword = it } })
                    OutlinedTextField(value = next, onValueChange = { next = it }, modifier = Modifier.fillMaxWidth(), label = { Text("New Vault password") }, singleLine = true, visualTransformation = if (showNextPassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showNextPassword) { showNextPassword = it } })
                    OutlinedTextField(value = confirmation, onValueChange = { confirmation = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Confirm new password") }, singleLine = true, visualTransformation = if (showConfirmationPassword) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { PasswordVisibilityToggle(showConfirmationPassword) { showConfirmationPassword = it } })
                    Text("At least 6 characters. Fake Vault data stays separate; its Original-password recovery envelope is re-wrapped. Password change is refused if cloud replicas or pending uploads exist.", fontSize = 11.sp)
                }
            },
            confirmButton = {
                TextButton(enabled = enabled && currentPassword.length in 6..128 && next.length in 6..128 && next == confirmation && currentPassphrase != null,
                    onClick = {
                        val oldCredential = currentPassword.toCharArray()
                        val newCredentialForSession = next.toCharArray()
                        val newCredentialForMigration = next.toCharArray()
                        val screenOffAtStart = screenOffSignal()
                        onBusyChange(true)
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching { factory.changeOriginalVaultPassword(oldCredential, newCredentialForMigration) }
                            }
                            if (screenOffSignal() != screenOffAtStart) {
                                oldCredential.fill('\u0000')
                                newCredentialForSession.fill('\u0000')
                                onScreenOffDuringOperation(screenOffAtStart)
                                onBusyChange(false)
                                return@launch
                            }
                            onBusyChange(false)
                            result.onSuccess { backupWarning ->
                                onPasswordChanged(newCredentialForSession)
                                if (backupWarning == null) {
                                    onMessage("Original Vault password changed. The encrypted catalogue and local files were re-encrypted and verified. Local backup refresh has been queued. Fake Vault remains unchanged.")
                                } else {
                                    onMessage("Original Vault password changed. $backupWarning Fake Vault remains unchanged.")
                                }
                            }.onFailure {
                                newCredentialForSession.fill('\u0000')
                                onError(it.message ?: "Original Vault password could not be changed. Existing data was retained.")
                            }
                            showDialog = false
                            currentPassword = ""; next = ""; confirmation = ""
                        }
                    }) { Text("Change") }
            },
            dismissButton = {
                TextButton(enabled = enabled, onClick = { showDialog = false; currentPassword = ""; next = ""; confirmation = "" }) { Text("Cancel") }
            }
        )
    }
}
