package com.habib.storage

import android.content.Intent
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import com.habib.storage.cloud.CloudDownloadLocationRepository

@Composable
internal fun CloudDownloadLocationScreen() {
    val context = LocalContext.current
    val repository = remember(context) { CloudDownloadLocationRepository(context) }
    var location by remember(context) { mutableStateOf(repository.getLocation()) }
    var error by remember { mutableStateOf<String?>(null) }
    var pickerScreenOffAtStart by remember {
        mutableIntStateOf((context as? MainActivity)?.vaultScreenOffSignal ?: 0)
    }
    var folderPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    fun reportDownloadExpiredNotice(report: String, token: String? = null): Boolean {
        val store = PendingExpiredNoticeStore(context)
        val already = store.hasReportedToken(
            PendingExpiredNoticeStore.KEY_DOWNLOAD_LOCATION, token
        )
        val saved = store.appendNoticeOnce(
            PendingExpiredNoticeStore.KEY_DOWNLOAD_LOCATION, token, report
        )
        if ((context as? MainActivity)?.isAppUnlockedLive != true && saved) {
            return saved
        }
        error = joinGalleryMessages(
            error, if (already) null else report,
            if (!saved) "This outcome could not be saved to show again later." else null
        )
        if (saved && !already) {
            store.removeNoticeForDisplay(
                PendingExpiredNoticeStore.KEY_DOWNLOAD_LOCATION, report
            )
        }
        return saved
    }
    DisposableEffect(Unit) {
        onDispose {
            val store = PendingExpiredNoticeStore(context)
            val activity = context as? MainActivity
            when {
                activity?.isChangingConfigurations == true -> Unit
                activity?.isAppUnlockedLive != true -> store.reappendShownOrWarn(
                    PendingExpiredNoticeStore.KEY_DOWNLOAD_LOCATION
                )
                else -> store.acknowledgeShownOrWarn(
                    PendingExpiredNoticeStore.KEY_DOWNLOAD_LOCATION
                )
            }
        }
    }
    LaunchedEffect(Unit) {
        val noticeStore = PendingExpiredNoticeStore(context)
        noticeStore.consumeNoticeForDisplay(PendingExpiredNoticeStore.KEY_DOWNLOAD_LOCATION)
            ?.let {
                error = joinGalleryMessages(
                    error, it,
                    if (noticeStore.read(
                            PendingExpiredNoticeStore.KEY_DOWNLOAD_LOCATION
                        ) != null
                    ) {
                        "This outcome could not be removed from the saved notices and may be shown again."
                    } else null
                )
            }
    }

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val activity = context as? MainActivity
        val callbackToken = folderPickerToken
            ?: activity?.currentExternalPickerToken("download-location-folder")
        if (activity == null ||
            !activity.isExternalPickerTokenCurrent(
                "download-location-folder", callbackToken
            )
        ) {
            reportDownloadExpiredNotice(
                "An expired download-folder result was discarded because it no longer matched the current request. The previous location was kept; choose again.",
                callbackToken
            )
            return@rememberLauncherForActivityResult
        }
        val processDeath = activity.externalPickerRestoredAfterProcessDeath(
            "download-location-folder", callbackToken
        )
        val pickerExpired = activity.peekExternalPickerExpiry(
            "download-location-folder", callbackToken
        ).expired
        val screenOffAtStart = PendingPickerLaunchEvidenceStore(context)
            .screenOffGeneration("download-location-folder", callbackToken)
            ?: pickerScreenOffAtStart
        val screenOff = activity.vaultScreenOffSignal != screenOffAtStart
        if (pickerExpired) {
            val noticeSaved = reportDownloadExpiredNotice(
                if (processDeath) {
                    "The app was restarted while choosing the download folder, so the selection was discarded. The previous location was kept; choose it again."
                } else {
                    externalPickerExpiryMessage(
                        itemDescription = "download folder",
                        screenOff = screenOff,
                        hasSelection = uri != null
                    ) + " The previous location was kept."
                },
                callbackToken
            )
            if (noticeSaved) {
                activity.commitFinishExternalPicker(
                    "download-location-folder", callbackToken
                )
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken("download-location-folder", callbackToken)
                folderPickerToken = null
            }
        } else if (uri == null) {
            activity.commitFinishExternalPicker(
                "download-location-folder", callbackToken
            )
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken("download-location-folder", callbackToken)
            folderPickerToken = null
        } else if (uri != null) {
            activity.commitFinishExternalPicker(
                "download-location-folder", callbackToken
            )
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken("download-location-folder", callbackToken)
            folderPickerToken = null
            try {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(uri, flags)
                val documentUri = DocumentsContract.buildDocumentUriUsingTree(
                    uri,
                    DocumentsContract.getTreeDocumentId(uri)
                )
                val folderName = context.contentResolver.query(
                    documentUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    val column = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    if (cursor.moveToFirst() && column >= 0) cursor.getString(column) else null
                }?.takeIf(String::isNotBlank) ?: "Selected folder"
                repository.saveLocation(uri, folderName)
                location = repository.getLocation()
                error = null
            } catch (failure: Exception) {
                error = failure.message ?: "Could not save access to this folder. Please choose it again."
            }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        DownloadPageHeader()
        Column(Modifier.padding(18.dp)) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text("Default download folder", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Folder, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(location?.displayName ?: "Not selected", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                if (location == null) "Choose a folder on your phone or an accessible document provider."
                                else "Folder access is saved for future explicit downloads.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.sp
                            )
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = {
                            val activity = context as? MainActivity
                            var launchedToken: String? = null
                            val failure = if (activity != null) {
                                activity.launchExternalPickerSafelyWithToken("download-location-folder") { token ->
                                    launchedToken = token
                                    pickerScreenOffAtStart = activity.vaultScreenOffSignal
                                    PendingPickerLaunchEvidenceStore(context).save(
                                        "download-location-folder",
                                        activity.vaultScreenOffSignal,
                                        android.os.SystemClock.elapsedRealtime(),
                                        token = token
                                    )
                                    folderPickerToken = token
                                    folderPicker.launch(location?.treeUri)
                                }
                            } else {
                                IllegalStateException("The download-folder picker needs the main app screen. Nothing was opened.")
                            }
                            if (failure != null) {
                                val noticeSaved = reportDownloadExpiredNotice(
                                    "Could not open the download-folder picker: ${failure.message ?: "Unknown error"}",
                                    launchedToken
                                )
                                if (launchedToken != null && noticeSaved) {
                                    activity?.commitFinishExternalPicker(
                                        "download-location-folder", launchedToken
                                    )
                                    PendingPickerLaunchEvidenceStore(context)
                                        .clearIfToken(
                                            "download-location-folder", launchedToken
                                        )
                                    if (folderPickerToken == launchedToken) {
                                        folderPickerToken = null
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(if (location == null) "Choose Download Folder" else "Change Folder")
                    }
                    if (location != null) {
                        TextButton(
                            onClick = {
                                runCatching {
                                    context.contentResolver.releasePersistableUriPermission(
                                        location!!.treeUri,
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                                    )
                                }
                                repository.clearLocation()
                                location = null
                                error = null
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Clear Saved Location", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                shape = RoundedCornerShape(14.dp)
            ) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
                    Icon(Icons.Default.Info, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "This folder is used when you choose Save to Phone for a verified Telegram Vault download. Files are decrypted on your device and saved here. The original Telegram message and other cloud copies are never changed.",
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontSize = 12.sp
                    )
                }
            }
            error?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            }
        }
    }
}


@Composable
private fun DownloadPageHeader() {
    Column(Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 20.dp, vertical = 18.dp)) {
        Text("Cloud Download Location", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
        Text("Choose where explicit cloud downloads are saved", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
    }
}
