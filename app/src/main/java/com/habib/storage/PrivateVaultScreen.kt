package com.habib.storage

import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.view.ViewGroup
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.viewinterop.AndroidView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.habib.storage.cloud.AndroidVaultImportServiceFactory
import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val VaultBlue = Color(0xFF0866E8)
private val VaultInk = Color(0xFF17243A)
private val VaultMuted = Color(0xFF718096)

// Avoid several large encrypted images being decrypted at once while the user scrolls.
private val vaultThumbnailSemaphore = Semaphore(permits = 2)

@Composable
fun VaultScreen() {
    val context = LocalContext.current
    val factory = remember(context) { AndroidVaultImportServiceFactory(context) }
    val scope = rememberCoroutineScope()
    var catalog by remember { mutableStateOf<VaultCatalog?>(null) }
    var vaultCategory by remember { mutableStateOf("All") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var showPasswordDialog by remember { mutableStateOf(false) }
    var previewFile by remember { mutableStateOf<VaultCatalogFile?>(null) }
    var previewPassword by remember { mutableStateOf("") }
    var showPreviewPassword by remember { mutableStateOf(false) }
    var previewing by remember { mutableStateOf(false) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var previewContentFile by remember { mutableStateOf<java.io.File?>(null) }
    // The Vault credential exists only in memory for the current unlocked session.
    var sessionPassphrase by remember { mutableStateOf<CharArray?>(null) }
    // Keep decrypted thumbnail files for the whole unlocked Vault screen session.
    // LazyColumn may dispose off-screen rows; this cache prevents decrypting them again on return.
    val thumbnailCache = remember { mutableStateMapOf<String, java.io.File>() }

    fun clearVaultThumbnails() {
        thumbnailCache.values.toList().forEach(factory::releasePreviewFile)
        thumbnailCache.clear()
    }

    DisposableEffect(Unit) {
        onDispose { clearVaultThumbnails() }
    }

    fun openVaultAndImport(passphrase: CharArray, imports: List<Uri>) {
        busy = true
        error = null
        message = null
        scope.launch {
            try {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val opened = factory.openCatalog(passphrase.copyOf())
                    var importedCount = 0
                    val failures = mutableListOf<String>()
                    if (imports.isNotEmpty()) {
                        val service = factory.create()
                        imports.forEach { uri ->
                            try {
                                val resolver = context.contentResolver
                                val metadata = resolver.query(
                                    uri,
                                    arrayOf(OpenableColumns.DISPLAY_NAME),
                                    null, null, null
                                )?.use { cursor ->
                                    if (cursor.moveToFirst()) {
                                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                        if (nameIndex >= 0) cursor.getString(nameIndex) else null
                                    } else null
                                }
                                val displayName = metadata?.takeIf { it.isNotBlank() } ?: "Imported file"
                                val mime = resolver.getType(uri)
                                val input = resolver.openInputStream(uri) ?: throw IllegalStateException("Cannot open $displayName")
                                service.import(
                                    source = input,
                                    displayName = displayName,
                                    mimeType = mime,
                                    vaultPassphrase = passphrase.copyOf()
                                )
                                importedCount++
                            } catch (failure: Exception) {
                                failures += failure.message ?: "Import failed"
                            }
                        }
                    }
                    val latest = if (imports.isNotEmpty() && importedCount > 0) {
                        factory.openCatalog(passphrase.copyOf())
                    } else opened
                    Triple(latest, importedCount, failures)
                }
            }
            result.onSuccess { (latest, count, failures) ->
                if (sessionPassphrase == null) clearVaultThumbnails()
                catalog = latest
                sessionPassphrase?.fill('\u0000')
                sessionPassphrase = passphrase.copyOf()
                pendingUris = emptyList()
                message = if (count > 0) "$count file(s) encrypted and added to Private Vault."
                    else if (latest.files.isEmpty()) "Private Vault is ready. Choose files to add."
                    else "Vault unlocked."
                if (failures.isNotEmpty()) error = failures.joinToString("\n")
                val pendingCount = factory.pendingImportCount()
                if (pendingCount > 0) {
                    error = "$pendingCount encrypted transfer(s) are still waiting to import. They remain protected and will retry the next time you unlock Vault."
                }
            }.onFailure {
                error = it.message ?: "Unable to open Private Vault. Check your password."
            }
            } finally {
                // Clear the UI-owned password buffer even if the coroutine is cancelled.
                passphrase.fill('\u0000')
                busy = false
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        (context as? MainActivity)?.finishExternalPicker()
        if (uris.isNotEmpty()) {
            pendingUris = uris
            val activePassphrase = sessionPassphrase
            if (activePassphrase != null) {
                // Continue importing with the existing unlocked session.
                openVaultAndImport(activePassphrase.copyOf(), uris)
            } else {
                showPasswordDialog = true
            }
        } else {
            pendingUris = emptyList()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            sessionPassphrase?.fill('\u0000')
            sessionPassphrase = null
        }
    }

    DisposableEffect(previewContentFile) {
        val activePreview = previewContentFile
        onDispose { activePreview?.let(factory::releasePreviewFile) }
    }

    LaunchedEffect(previewFile, sessionPassphrase) {
        val selected = previewFile
        val activePassphrase = sessionPassphrase
        if (selected != null && previewContentFile == null && !previewing) {
            val isImage = selected.encryptedMimeType?.startsWith("image/") == true
            val isVideo = selected.encryptedMimeType?.startsWith("video/") == true
            val isPdf = selected.encryptedMimeType?.equals("application/pdf", ignoreCase = true) == true
            if (!isImage && !isVideo && !isPdf) {
                previewError = "Preview is available for image, video, and PDF files."
            } else if (selected.localEncryptedObjectId == null) {
                previewError = "This file has no local encrypted copy."
            } else if (activePassphrase == null) {
                previewError = "Unlock the Vault to preview this file."
            } else {
                previewing = true
                previewError = null
                val entered = activePassphrase.copyOf()
                try {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            when {
                                isPdf -> factory.decryptPdfPreview(selected.localEncryptedObjectId, entered.copyOf())
                                isVideo -> factory.decryptVideoPreview(
                                    selected.localEncryptedObjectId,
                                    previewVideoExtensionForMime(selected.encryptedMimeType),
                                    entered.copyOf()
                                )
                                else -> factory.decryptImagePreview(
                                    selected.localEncryptedObjectId,
                                    previewExtensionForMime(selected.encryptedMimeType),
                                    entered.copyOf()
                                )
                            }
                        }
                    }
                    result.onSuccess { previewContentFile = it }
                        .onFailure { previewError = it.message ?: "Unable to decrypt this file preview." }
                } finally {
                    entered.fill('\u0000')
                    previewing = false
                }
            }
        }
    }

    if (previewFile != null && previewContentFile == null) {
        AlertDialog(
            onDismissRequest = { if (!previewing) { previewFile = null; previewError = null } },
            title = { Text("Secure Preview") },
            text = {
                Column {
                    Text(
                        previewError ?: "Opening your encrypted file securely…",
                        color = if (previewError == null) VaultMuted else MaterialTheme.colorScheme.error,
                        fontSize = 12.sp
                    )
                    if (previewing) {
                        Spacer(Modifier.height(12.dp))
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !previewing,
                    onClick = { previewFile = null; previewError = null }
                ) { Text("Close") }
            }
        )
    }

    if (previewContentFile != null && previewFile != null) {
        SharedMediaPreviewDialog(
            source = PreviewMediaSource.FileSource(previewContentFile!!),
            displayName = previewFile!!.encryptedName,
            onDismiss = {
                previewContentFile = null
                previewFile = null
                previewPassword = ""
            },
            footerText = "Temporary decrypted preview — stored only in app-private cache."
        )
    }

    if (showPasswordDialog) {
        AlertDialog(
            onDismissRequest = { if (!busy) { showPasswordDialog = false; pendingUris = emptyList() } },
            title = { Text(if (factory.hasVault()) "Unlock Private Vault" else "Create Private Vault") },
            text = {
                Column {
                    Text(
                        if (factory.hasVault()) "Enter your existing Vault password to import selected files."
                        else "Create a Vault password. You will need this same password to recover your Vault on another phone.",
                        fontSize = 13.sp, color = VaultMuted
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Vault password") },
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showPassword = !showPassword }) {
                                Icon(if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (showPassword) "Hide password" else "Show password")
                            }
                        },
                        enabled = !busy
                    )
                    if (!factory.hasVault()) {
                        Text("Use at least 6 characters. Keep it safe; it is not stored by the app.", fontSize = 11.sp, color = VaultMuted)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && password.length >= 6,
                    onClick = {
                        val entered = password.toCharArray()
                        password = ""
                        showPasswordDialog = false
                        openVaultAndImport(entered, pendingUris)
                    }
                ) { Text(if (factory.hasVault()) "Unlock & Import" else "Create & Import") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = {
                    showPasswordDialog = false
                    pendingUris = emptyList()
                    password = ""
                }) { Text("Cancel") }
            }
        )
    }

    Column(
        Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(Color(0xFF09295F), Color(0xFF03163B)))
        ).padding(18.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Lock, contentDescription = null, tint = Color.White, modifier = Modifier.size(30.dp))
            Spacer(Modifier.width(10.dp))
            Column {
                Text("Private Vault", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text("Encrypted files stored privately on this phone", color = Color.White.copy(alpha = .75f), fontSize = 11.sp)
            }
        }
        Spacer(Modifier.height(18.dp))

        if (catalog == null) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                shape = RoundedCornerShape(18.dp)
            ) {
                Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.Lock, null, tint = VaultBlue, modifier = Modifier.size(44.dp))
                    Spacer(Modifier.height(10.dp))
                    Text(if (factory.hasVault()) "Vault Locked" else "Create Your Private Vault", color = VaultInk, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Text(
                        if (factory.hasVault()) "Unlock with your existing Vault password to see your private files."
                        else "Your files will be encrypted before being saved inside app-private storage.",
                        color = VaultMuted, textAlign = TextAlign.Center, fontSize = 12.sp
                    )
                    Spacer(Modifier.height(14.dp))
                    Button(onClick = { pendingUris = emptyList(); showPasswordDialog = true }, enabled = !busy) {
                        Text(if (factory.hasVault()) "Unlock Vault" else "Create Vault")
                    }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${catalog!!.files.size} private file(s)", color = Color.White, fontWeight = FontWeight.Bold)
                    Text("Only encrypted copies are stored locally.", color = Color.White.copy(alpha = .7f), fontSize = 11.sp)
                }
                Button(onClick = {
                    (context as? MainActivity)?.beginExternalPicker()
                    picker.launch(arrayOf("*/*"))
                }, enabled = !busy) {
                    Icon(Icons.Default.Add, null)
                    Spacer(Modifier.width(5.dp))
                    Text("Import")
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                listOf("All", "Photos", "Videos").forEach { category ->
                    TextButton(onClick = { vaultCategory = category }) {
                        Text(category, color = if (vaultCategory == category) Color(0xFFFFC928) else Color.White,
                            fontWeight = if (vaultCategory == category) FontWeight.Bold else FontWeight.Normal)
                    }
                }
            }
            val visibleVaultFiles = catalog!!.files.filter { file ->
                vaultCategory == "All" ||
                    (vaultCategory == "Photos" && file.encryptedFolder == "Photos") ||
                    (vaultCategory == "Videos" && file.encryptedFolder == "Videos")
            }
            if (visibleVaultFiles.isEmpty()) {
                Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.FolderOpen, null, tint = VaultBlue, modifier = Modifier.size(38.dp))
                        Text(if (catalog!!.files.isEmpty()) "Your Vault is empty" else "No files in $vaultCategory",
                            color = VaultInk, fontWeight = FontWeight.SemiBold)
                        Text("Imported photos and videos appear in their matching Vault section.", color = VaultMuted,
                            fontSize = 12.sp, textAlign = TextAlign.Center)
                    }
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(visibleVaultFiles, key = { it.fileId }) { file ->
                        VaultFileRow(
                            file = file,
                            factory = factory,
                            sessionPassphrase = sessionPassphrase,
                            cachedThumbnail = thumbnailCache[file.fileId],
                            onThumbnailReady = { thumbnail ->
                                if (thumbnailCache.containsKey(file.fileId)) factory.releasePreviewFile(thumbnail)
                                else thumbnailCache[file.fileId] = thumbnail
                            },
                            onPreview = { previewFile = file; previewError = null; previewContentFile = null }
                        )
                    }
                }
            }
            TextButton(onClick = {
                clearVaultThumbnails()
                sessionPassphrase?.fill('\u0000')
                sessionPassphrase = null
                catalog = null
                message = null
                error = null
            }) {
                Text("Lock Vault", color = Color.White)
            }
        }

        if (busy) {
            Spacer(Modifier.height(12.dp))
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = Color(0xFFFFC928))
            Text("Encrypting and saving privately…", color = Color.White, fontSize = 12.sp)
        }
        message?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, color = Color(0xFFB7F7D0), fontSize = 12.sp)
        }
        error?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, color = Color(0xFFFFB4AB), fontSize = 12.sp)
        }
    }
}


@Composable
private fun VaultFileRow(
    file: VaultCatalogFile,
    factory: AndroidVaultImportServiceFactory,
    sessionPassphrase: CharArray?,
    cachedThumbnail: java.io.File?,
    onThumbnailReady: (java.io.File) -> Unit,
    onPreview: () -> Unit
) {
    var thumbnailFile by remember(file.fileId) { mutableStateOf(cachedThumbnail) }
    LaunchedEffect(file.fileId, sessionPassphrase, cachedThumbnail) {
        thumbnailFile = cachedThumbnail
        val isImage = file.encryptedMimeType?.startsWith("image/") == true
        val activePassphrase = sessionPassphrase
        val objectId = file.localEncryptedObjectId
        if (isImage && activePassphrase != null && objectId != null) {
            val credential = activePassphrase.copyOf()
            try {
                val result = vaultThumbnailSemaphore.withPermit {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            factory.decryptImagePreview(
                                objectId,
                                previewExtensionForMime(file.encryptedMimeType),
                                credential.copyOf()
                            )
                        }
                    }
                }
                result.onSuccess {
                    thumbnailFile = it
                    onThumbnailReady(it)
                }
            } finally {
                credential.fill('\u0000')
            }
        }
    }
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onPreview),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(14.dp)
    ) {
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (thumbnailFile != null) {
                AsyncImage(
                    model = ImageRequest.Builder(LocalContext.current)
                        .data(thumbnailFile)
                        // Decode a thumbnail-sized bitmap instead of the original full-resolution photo.
                        .size(256, 256)
                        .crossfade(false)
                        .build(),
                    contentDescription = file.encryptedName,
                    modifier = Modifier.size(76.dp).clip(RoundedCornerShape(10.dp)),
                    contentScale = ContentScale.Crop
                )
            } else {
                Icon(Icons.Default.Photo, null, tint = VaultBlue, modifier = Modifier.size(56.dp).padding(12.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(file.encryptedName, color = VaultInk, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text("${file.encryptedMimeType ?: "File"} • ${formatVaultSize(file.originalSizeBytes)}", color = VaultMuted, fontSize = 11.sp)
                Text(file.encryptedFolder ?: "Other files", color = VaultBlue, fontSize = 10.sp)
                Text(
                    if (file.localEncryptedObjectId != null) "Encrypted on this phone"
                    else "Local copy released • remote copy required",
                    color = VaultMuted, fontSize = 10.sp
                )
            }
        }
    }
}

private fun formatVaultSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var index = -1
    do { value /= 1024.0; index++ } while (value >= 1024.0 && index < units.lastIndex)
    return String.format(java.util.Locale.US, "%.1f %s", value, units[index])
}

private fun previewVideoExtensionForMime(mimeType: String?): String = when (mimeType?.lowercase()) {
    "video/mp4" -> "mp4"
    "video/x-m4v" -> "m4v"
    "video/3gpp" -> "3gp"
    "video/webm" -> "webm"
    "video/x-matroska" -> "mkv"
    "video/quicktime" -> "mov"
    else -> "mp4"
}

private fun previewExtensionForMime(mimeType: String?): String = when (mimeType?.lowercase()) {
    "image/jpeg" -> "jpg"
    "image/png" -> "png"
    "image/webp" -> "webp"
    "image/gif" -> "gif"
    else -> "img"
}
