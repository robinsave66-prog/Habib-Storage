package com.habib.storage

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.habib.storage.cloud.CloudAccount
import com.habib.storage.cloud.CloudConnectionState
import com.habib.storage.cloud.CloudProvider
import com.habib.storage.cloud.SharedPreferencesCloudAccountRepository
import com.habib.storage.cloud.TelegramCloudFileUploadService
import com.habib.storage.cloud.TelegramCloudUploadResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class TelegramUploadSelection(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long?
)

@Composable
internal fun TelegramCloudUploadScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accountRepository = remember(context) { SharedPreferencesCloudAccountRepository(context) }
    val uploadService = remember(context) { TelegramCloudFileUploadService(context) }
    var accounts by remember { mutableStateOf(accountRepository.getAccounts()) }
    var selectedAccountIds by remember { mutableStateOf(emptySet<String>()) }
    var selectedFiles by remember { mutableStateOf(emptyList<TelegramUploadSelection>()) }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var uploading by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf(emptyList<TelegramCloudUploadResult>()) }

    val availableAccounts = accounts.filter {
        it.provider == CloudProvider.TELEGRAM &&
            it.enabled &&
            it.connectionState == CloudConnectionState.CONNECTED
    }
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val newlySelected = uris.map { uri ->
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
                // A provider may grant only a temporary read permission.
            }
            val (name, size) = queryUploadFileMetadata(context, uri)
            TelegramUploadSelection(uri, name, size)
        }
        selectedFiles = (selectedFiles + newlySelected).distinctBy { it.uri }
        message = null
        results = emptyList()
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        UploadPageHeader("Upload Manager", "Encrypt and upload copies to your Telegram accounts")
        Column(Modifier.padding(16.dp)) {
            Card(
                colors = CardDefaults.cardColors(containerColor = UploadPale),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.CloudUpload, contentDescription = null, tint = UploadBlue)
                        Spacer(Modifier.size(8.dp))
                        Text("Encrypted Cloud Upload", color = UploadInk, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.size(6.dp))
                    Text(
                        "The selected source files are read-only. Habib Storage encrypts temporary copies with your separate Cloud Storage password before sending them. Your original files are never moved or deleted.",
                        color = UploadMuted,
                        fontSize = 12.sp
                    )
                }
            }

            Spacer(Modifier.size(16.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Telegram Destinations", color = UploadInk, fontWeight = FontWeight.Bold)
                TextButton(
                    onClick = {
                        accounts = accountRepository.getAccounts()
                        selectedAccountIds = selectedAccountIds.intersect(
                            accountRepository.getAccounts().filter {
                                it.provider == CloudProvider.TELEGRAM && it.enabled &&
                                    it.connectionState == CloudConnectionState.CONNECTED
                            }.map { it.id }.toSet()
                        )
                    },
                    enabled = !uploading
                ) {
                    Icon(Icons.Default.Refresh, null, modifier = Modifier.size(16.dp))
                    Text("Refresh")
                }
            }
            if (availableAccounts.isEmpty()) {
                Text(
                    "No enabled, connected Telegram accounts. Connect an account in Cloud Accounts first.",
                    color = UploadMuted,
                    fontSize = 12.sp
                )
            } else {
                availableAccounts.forEach { account ->
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = !uploading) {
                            selectedAccountIds = if (account.id in selectedAccountIds) {
                                selectedAccountIds - account.id
                            } else {
                                selectedAccountIds + account.id
                            }
                        }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = account.id in selectedAccountIds,
                            onCheckedChange = { checked ->
                                selectedAccountIds = if (checked) selectedAccountIds + account.id
                                else selectedAccountIds - account.id
                            },
                            enabled = !uploading
                        )
                        Column {
                            Text(account.displayName, color = UploadInk, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text("Connected Telegram account", color = UploadMuted, fontSize = 10.sp)
                        }
                    }
                }
            }

            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            Text("Files", color = UploadInk, fontWeight = FontWeight.Bold)
            Button(
                onClick = { filePicker.launch(arrayOf("*/*")) },
                enabled = !uploading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Add, null)
                Spacer(Modifier.size(8.dp))
                Text(if (selectedFiles.isEmpty()) "Choose Files" else "Add More Files")
            }
            if (selectedFiles.isEmpty()) {
                Text("No files selected yet.", color = UploadMuted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 12.dp))
            } else {
                selectedFiles.forEachIndexed { index, file ->
                    Card(
                        Modifier.fillMaxWidth().padding(top = 7.dp),
                        colors = CardDefaults.cardColors(containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.InsertDriveFile, null, tint = UploadBlue)
                            Spacer(Modifier.size(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(file.name, color = UploadInk, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                Text(file.sizeBytes?.let(::formatUploadFileSize) ?: "Size unavailable", color = UploadMuted, fontSize = 10.sp)
                            }
                            IconButton(
                                onClick = { selectedFiles = selectedFiles.filterIndexed { i, _ -> i != index } },
                                enabled = !uploading
                            ) {
                                Icon(Icons.Default.DeleteOutline, "Remove file", tint = UploadMuted)
                            }
                        }
                    }
                }
            }

            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            Text("Cloud Storage Password", color = UploadInk, fontWeight = FontWeight.Bold)
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                enabled = !uploading,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Encrypt with your separate Cloud Storage password") },
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showPassword = !showPassword }, enabled = !uploading) {
                        Text(if (showPassword) "Hide" else "Show")
                    }
                }
            )
            Text(
                "This password is separate from your Private Vault password. Keep it safe; you will need the same Cloud Storage password to decrypt these files later.",
                color = UploadMuted,
                fontSize = 11.sp
            )
            Spacer(Modifier.size(12.dp))
            Button(
                onClick = {
                    uploading = true
                    progress = "Preparing encrypted uploads…"
                    message = null
                    results = emptyList()
                    val filesToUpload = selectedFiles.toList()
                    val destinations = selectedAccountIds.toSet()
                    val credential = password
                    scope.launch {
                        val collected = mutableListOf<TelegramCloudUploadResult>()
                        var failure: String? = null
                        try {
                            for ((index, file) in filesToUpload.withIndex()) {
                                progress = "Encrypting and uploading file ${index + 1} of ${filesToUpload.size}…"
                                try {
                                    val fileResults = uploadService.upload(
                                        sourceUri = file.uri,
                                        selectedAccountIds = destinations,
                                        password = credential.toCharArray(),
                                        onProgress = { update ->
                                            scope.launch(Dispatchers.Main) { progress = update }
                                        }
                                    )
                                    collected += fileResults
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    failure = error.message ?: "Upload could not be completed."
                                    break
                                }
                            }
                        } finally {
                            // Do not retain the entered Cloud Storage password after an upload attempt.
                            password = ""
                            progress = null
                            uploading = false
                        }
                        results = collected
                        message = failure ?: if (collected.isNotEmpty() && collected.all { it.success }) {
                            "All selected files were uploaded and verified."
                        } else if (collected.isEmpty()) {
                            "No files were uploaded."
                        } else {
                            "Upload finished with one or more destination errors."
                        }
                    }
                },
                enabled = !uploading && selectedFiles.isNotEmpty() &&
                    selectedAccountIds.isNotEmpty() && password.length >= 6,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (uploading) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                    Text("Uploading…")
                } else {
                    Icon(Icons.Default.CloudUpload, null)
                    Spacer(Modifier.size(8.dp))
                    Text("Encrypt & Upload")
                }
            }

            progress?.let {
                Spacer(Modifier.size(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                    Text(it, color = UploadMuted, fontSize = 11.sp)
                }
            }
            message?.let {
                Spacer(Modifier.size(10.dp))
                Text(it, color = if (results.isNotEmpty() && results.all { item -> item.success }) UploadGreen else UploadInk, fontSize = 12.sp)
            }
            results.forEach { result ->
                Card(
                    Modifier.fillMaxWidth().padding(top = 7.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (result.success) androidx.compose.material3.MaterialTheme.colorScheme.surface
                        else androidx.compose.material3.MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Column(Modifier.padding(10.dp)) {
                        Text(result.accountName, color = UploadInk, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        Text(result.message, color = UploadMuted, fontSize = 11.sp)
                    }
                }
            }

            Spacer(Modifier.size(10.dp))
            Text(
                "Cloud Uploads are stored in a separate private Telegram channel and do not appear inside Private Vault recovery. The selected source files remain unchanged on this phone.",
                color = UploadMuted,
                fontSize = 11.sp
            )
        }
    }
}

private fun queryUploadFileMetadata(context: Context, uri: Uri): Pair<String, Long?> {
    var name = "Selected file"
    var size: Long? = null
    context.contentResolver.query(
        uri,
        arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
        null,
        null,
        null
    )?.use { cursor ->
        if (cursor.moveToFirst()) {
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (nameIndex >= 0) name = cursor.getString(nameIndex) ?: name
            if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
        }
    }
    return name to size
}

private fun formatUploadFileSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var index = -1
    do {
        value /= 1024.0
        index++
    } while (value >= 1024.0 && index < units.lastIndex)
    return String.format(java.util.Locale.US, "%.1f %s", value, units[index])
}


private val UploadBlue = Color(0xFF0866E8)
private val UploadInk = Color(0xFF17243A)
private val UploadMuted = Color(0xFF718096)
private val UploadPale = Color(0xFFF3F7FF)
private val UploadGreen = Color(0xFF13B981)

@Composable
private fun UploadPageHeader(title: String, subtitle: String) {
    Column(
        Modifier.fillMaxWidth().background(UploadPale).padding(horizontal = 20.dp, vertical = 18.dp)
    ) {
        Text(title, color = UploadInk, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.size(4.dp))
        Text(subtitle, color = UploadMuted, fontSize = 12.sp)
    }
}
