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
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.viewinterop.AndroidView
import coil.compose.AsyncImage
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

@Composable
fun VaultScreen() {
    val context = LocalContext.current
    val factory = remember(context) { AndroidVaultImportServiceFactory(context) }
    val scope = rememberCoroutineScope()
    var catalog by remember { mutableStateOf<VaultCatalog?>(null) }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var showPasswordDialog by remember { mutableStateOf(false) }
    var previewFile by remember { mutableStateOf<VaultCatalogFile?>(null) }
    var previewPassword by remember { mutableStateOf("") }
    var previewing by remember { mutableStateOf(false) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var previewContentFile by remember { mutableStateOf<java.io.File?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            pendingUris = uris
            showPasswordDialog = true
        }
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
                catalog = latest
                pendingUris = emptyList()
                message = if (count > 0) "$count file(s) encrypted and added to Private Vault."
                    else if (latest.files.isEmpty()) "Private Vault is ready. Choose files to add."
                    else "Vault unlocked."
                if (failures.isNotEmpty()) error = failures.joinToString("\n")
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

    DisposableEffect(previewContentFile) {
        val activePreview = previewContentFile
        onDispose { activePreview?.delete() }
    }

    if (previewFile != null && previewContentFile == null) {
        val selected = previewFile!!
        val isImage = selected.encryptedMimeType?.startsWith("image/") == true
        val isVideo = selected.encryptedMimeType?.startsWith("video/") == true
        val isPdf = selected.encryptedMimeType?.equals("application/pdf", ignoreCase = true) == true
        AlertDialog(
            onDismissRequest = { if (!previewing) { previewFile = null; previewPassword = ""; previewError = null } },
            title = { Text("Secure Preview") },
            text = {
                Column {
                    Text(
                        when {
                            !isImage && !isVideo && !isPdf -> "In-app preview is currently available for image, video, and PDF files. Other file types will be added in a later step."
                            selected.localEncryptedObjectId == null -> "This file has no local encrypted copy. Reconnect the storage provider before previewing it."
                            else -> "Enter your Vault password. The " + (if (isPdf) "PDF" else if (isVideo) "video" else "image") + " will be decrypted only into temporary app-private cache and removed when you close the preview."
                        },
                        color = VaultMuted,
                        fontSize = 12.sp
                    )
                    if ((isImage || isVideo || isPdf) && selected.localEncryptedObjectId != null) {
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = previewPassword,
                            onValueChange = { previewPassword = it; previewError = null },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("Vault password") },
                            visualTransformation = PasswordVisualTransformation(),
                            enabled = !previewing
                        )
                    }
                    previewError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                    if (previewing) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                if ((isImage || isVideo || isPdf) && selected.localEncryptedObjectId != null) {
                    TextButton(
                        enabled = !previewing && previewPassword.length >= 12,
                        onClick = {
                            val entered = previewPassword.toCharArray()
                            previewPassword = ""
                            previewing = true
                            scope.launch {
                                try {
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching {
                                            if (isPdf) {
                                                factory.decryptPdfPreview(
                                                    selected.localEncryptedObjectId!!,
                                                    entered.copyOf()
                                                )
                                            } else if (isVideo) {
                                                factory.decryptVideoPreview(
                                                    selected.localEncryptedObjectId!!,
                                                    previewVideoExtensionForMime(selected.encryptedMimeType),
                                                    entered.copyOf()
                                                )
                                            } else {
                                                factory.decryptImagePreview(
                                                    selected.localEncryptedObjectId!!,
                                                    previewExtensionForMime(selected.encryptedMimeType),
                                                    entered.copyOf()
                                                )
                                            }
                                        }
                                    }
                                    result.onSuccess { previewContentFile = it }
                                        .onFailure { previewError = it.message ?: "Unable to decrypt this image." }
                                } finally {
                                    entered.fill('\u0000')
                                    previewing = false
                                }
                            }
                        }
                    ) { Text("Preview") }
                }
            },
            dismissButton = {
                TextButton(enabled = !previewing, onClick = {
                    previewFile = null
                    previewPassword = ""
                    previewError = null
                }) { Text("Close") }
            }
        )
    }

    if (previewContentFile != null && previewFile != null) {
        Dialog(onDismissRequest = {
            previewContentFile?.delete()
            previewContentFile = null
            previewFile = null
            previewPassword = ""
        }) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = Color(0xFF101827)
            ) {
                Column(Modifier.fillMaxWidth().padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            previewFile!!.encryptedName,
                            modifier = Modifier.weight(1f),
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                        TextButton(onClick = {
                            previewContentFile?.delete()
                            previewContentFile = null
                            previewFile = null
                            previewPassword = ""
                        }) { Text("Close", color = Color.White) }
                    }
                    if (previewFile!!.encryptedMimeType?.equals("application/pdf", ignoreCase = true) == true) {
                        AndroidView(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 420.dp, max = 620.dp),
                            factory = { viewContext -> PrivatePdfPreviewView(viewContext, previewContentFile!!) },
                            onRelease = { pdfView -> pdfView.close() }
                        )
                    } else if (previewFile!!.encryptedMimeType?.startsWith("video/") == true) {
                        AndroidView(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp, max = 560.dp),
                            factory = { viewContext ->
                                VideoView(viewContext).apply {
                                    setMediaController(MediaController(viewContext).also { it.setAnchorView(this) })
                                    setVideoPath(previewContentFile!!.absolutePath)
                                    setOnPreparedListener { player ->
                                        player.isLooping = false
                                        start()
                                    }
                                }
                            },
                            onRelease = { videoView -> videoView.stopPlayback() }
                        )
                    } else {
                        AsyncImage(
                            model = previewContentFile,
                            contentDescription = "Private image preview",
                            modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp),
                            contentScale = ContentScale.Fit
                        )
                    }
                    Text(
                        "Temporary decrypted preview — stored only in app-private cache.",
                        color = Color.White.copy(alpha = .7f),
                        fontSize = 10.sp
                    )
                }
            }
        }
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
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = !busy
                    )
                    if (!factory.hasVault()) {
                        Text("Use at least 12 characters. Keep it safe; it is not stored by the app.", fontSize = 11.sp, color = VaultMuted)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && password.length >= 12,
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
                Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy) {
                    Icon(Icons.Default.Add, null)
                    Spacer(Modifier.width(5.dp))
                    Text("Import")
                }
            }
            Spacer(Modifier.height(12.dp))
            if (catalog!!.files.isEmpty()) {
                Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.FolderOpen, null, tint = VaultBlue, modifier = Modifier.size(38.dp))
                        Text("Your Vault is empty", color = VaultInk, fontWeight = FontWeight.SemiBold)
                        Text("Import photos, videos, and documents to encrypt them.", color = VaultMuted, fontSize = 12.sp, textAlign = TextAlign.Center)
                    }
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(catalog!!.files, key = { it.fileId }) { file -> VaultFileRow(file) { previewFile = file; previewPassword = ""; previewError = null } }
                }
            }
            TextButton(onClick = { catalog = null; message = null; error = null }) {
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


/** Small in-app PDF reader; owns and closes its PdfRenderer and file descriptor. */
private class PrivatePdfPreviewView(
    context: android.content.Context,
    file: java.io.File
) : LinearLayout(context) {
    private val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = PdfRenderer(descriptor)
    private val pageImage = ImageView(context)
    private val pageLabel = TextView(context)
    private var pageIndex = 0
    private var closed = false

    init {
        orientation = VERTICAL
        setBackgroundColor(android.graphics.Color.WHITE)
        pageImage.adjustViewBounds = true
        pageImage.scaleType = ImageView.ScaleType.FIT_CENTER
        addView(pageImage, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        val controls = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(8, 8, 8, 8)
        }
        val previous = android.widget.Button(context).apply {
            text = "Previous"
            setOnClickListener { showPage(pageIndex - 1) }
        }
        val next = android.widget.Button(context).apply {
            text = "Next"
            setOnClickListener { showPage(pageIndex + 1) }
        }
        pageLabel.setTextColor(android.graphics.Color.DKGRAY)
        controls.addView(previous)
        controls.addView(pageLabel, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        controls.addView(next)
        addView(controls, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        showPage(0)
    }

    private fun showPage(index: Int) {
        if (closed || index !in 0 until renderer.pageCount) return
        pageIndex = index
        val page = renderer.openPage(index)
        val bitmap = Bitmap.createBitmap(page.width * 2, page.height * 2, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.WHITE)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        page.close()
        pageImage.setImageBitmap(bitmap)
        pageLabel.text = "Page ${index + 1} / ${renderer.pageCount}"
    }

    fun close() {
        if (closed) return
        closed = true
        pageImage.setImageDrawable(null)
        renderer.close()
        descriptor.close()
    }
}


@Composable
private fun VaultFileRow(file: VaultCatalogFile, onPreview: () -> Unit) {
    Card(modifier = Modifier.clickable(onClick = onPreview), colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(14.dp)) {
        Row(Modifier.fillMaxWidth().padding(13.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Photo, null, tint = VaultBlue, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(file.encryptedName, color = VaultInk, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text("${file.encryptedMimeType ?: "File"} • ${formatVaultSize(file.originalSizeBytes)}", color = VaultMuted, fontSize = 11.sp)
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
