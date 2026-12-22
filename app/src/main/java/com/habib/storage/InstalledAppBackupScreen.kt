package com.habib.storage

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private data class ExportableInstalledApp(
    val packageName: String,
    val label: String,
    val applicationInfo: ApplicationInfo,
    val packageInfo: PackageInfo
)

@Composable
internal fun InstalledAppBackupScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val packageManager = context.packageManager
    val apps = remember(context) {
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        packageManager.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
            .mapNotNull { it.activityInfo?.applicationInfo }
            .distinctBy { it.packageName }
            .mapNotNull { info ->
                runCatching {
                    val packageInfo = if (Build.VERSION.SDK_INT >= 33) {
                        packageManager.getPackageInfo(info.packageName, PackageManager.PackageInfoFlags.of(0))
                    } else {
                        @Suppress("DEPRECATION")
                        packageManager.getPackageInfo(info.packageName, 0)
                    }
                    ExportableInstalledApp(
                        packageName = info.packageName,
                        label = packageManager.getApplicationLabel(info).toString(),
                        applicationInfo = info,
                        packageInfo = packageInfo
                    )
                }.getOrNull()
            }
            .sortedBy { it.label.lowercase() }
    }
    val pendingStore = remember(context) { InstalledAppExportPendingStore(context) }
    var selectedPackages by remember { mutableStateOf(pendingStore.readSelection()) }
    var exportPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    fun updateSelection(next: Set<String>) {
        selectedPackages = next
        runCatching { pendingStore.saveSelection(next) }.onFailure {
            status = "The app selection could not be preserved on this device."
        }
    }
    var exporting by remember { mutableStateOf(false) }
    var pickerScreenOffAtStart by remember {
        mutableStateOf((context as? MainActivity)?.vaultScreenOffSignal ?: 0)
    }
    // Reconcile an export interrupted by process death. A record whose
    // picker slot is still current is left to its callback.
    LaunchedEffect(Unit) {
        if (pendingStore.hasCorruptRecord()) {
            if (pendingStore.clearCorruptRecord()) {
                status = "A previous app export could not be verified and was discarded. The selected destination may contain an incomplete ZIP; check it before relying on it."
            }
            return@LaunchedEffect
        }
        val orphan = pendingStore.readAnyPending() ?: return@LaunchedEffect
        val activity = context as? MainActivity
        if (InstalledExportActiveTokens.isActive(orphan.token)) {
            return@LaunchedEffect
        }
        val slotCurrent = activity != null &&
            activity.isExternalPickerTokenCurrent("installed-app-export", orphan.token)
        val expired = activity?.externalPickerRestoredAfterProcessDeath(
            "installed-app-export", orphan.token
        ) == true || VaultSessionSecurityPolicy.shouldRejectPickerResult(
            orphan.startedAtElapsedRealtime,
            android.os.SystemClock.elapsedRealtime(),
            orphan.screenOffGeneration,
            activity?.vaultScreenOffSignal ?: orphan.screenOffGeneration
        )
        if (slotCurrent && !expired &&
            orphan.phase == InstalledAppExportPendingOperation.PHASE_AWAITING_CALLBACK
        ) {
            return@LaunchedEffect
        }
        if (slotCurrent) activity?.finishExternalPicker("installed-app-export", orphan.token)
        pendingStore.clearPending(orphan.token)
        status = if (orphan.phase == InstalledAppExportPendingOperation.PHASE_EXECUTING) {
            "A previous app export was interrupted while writing. The selected destination may contain an incomplete ZIP; check it before relying on it. No success was confirmed."
        } else {
            "A previous app export was interrupted before a destination was confirmed. No archive was saved; export again."
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? ->
        val activity = context as? MainActivity
        val callbackToken = exportPickerToken
            ?: activity?.currentExternalPickerToken("installed-app-export")
        val pending = pendingStore.readPending(callbackToken)
        val tokenIsCurrent = callbackToken != null && activity != null &&
            activity.isExternalPickerTokenCurrent("installed-app-export", callbackToken)
        if (!tokenIsCurrent) {
            // Stale callback: complete no-op, never overwrite a newer status.
            return@rememberLauncherForActivityResult
        }
        if (pending == null) {
            pendingStore.clearCorruptRecord()
            activity?.finishExternalPicker("installed-app-export", callbackToken)
            exportPickerToken = null
            status = "The app-export result had no matching saved operation. No archive was created."
            return@rememberLauncherForActivityResult
        }
        val processDeath = activity?.externalPickerRestoredAfterProcessDeath(
            "installed-app-export", callbackToken
        ) == true
        val pickerExpired = activity?.finishExternalPicker("installed-app-export", callbackToken) != false ||
            VaultSessionSecurityPolicy.shouldRejectPickerResult(
                pending.startedAtElapsedRealtime,
                android.os.SystemClock.elapsedRealtime(),
                pending.screenOffGeneration,
                activity?.vaultScreenOffSignal ?: pending.screenOffGeneration
            )
        exportPickerToken = null
        val screenOff = (activity?.vaultScreenOffSignal ?: pending.screenOffGeneration) != pending.screenOffGeneration
        if (pickerExpired) {
            pendingStore.clearPending(callbackToken)
            status = if (processDeath) {
                "The app was restarted while the export-location picker was open, so the selection was discarded. No archive was saved; export again."
            } else {
                externalPickerExpiryMessage(
                    itemDescription = "export location",
                    screenOff = screenOff,
                    hasSelection = uri != null
                ) + " No archive was saved."
            }
        } else if (uri == null) {
            pendingStore.clearPending(callbackToken)
            status = "Export cancelled. No app files were changed."
        } else {
            val selected = apps.filter { it.packageName in pending.selectedPackages }
            if (selected.size != pending.selectedPackages.size) {
                pendingStore.clearPending(callbackToken)
                status = "One or more selected apps are no longer available for export. No incomplete archive was saved."
                return@rememberLauncherForActivityResult
            }
            // Keep the record through execution so process death mid-write
            // is reported instead of leaving a silent partial archive.
            if (!pendingStore.markExecuting(callbackToken, uri.toString())) {
                pendingStore.clearPending(callbackToken)
                status = "The export could not be preserved safely, so writing was not started. No archive was saved."
                return@rememberLauncherForActivityResult
            }
            InstalledExportActiveTokens.mark(callbackToken)
            exporting = true
            scope.launch {
                val result = runCatching {
                    // Build and close the complete archive in app-private temporary storage first.
                    // The user-selected document is touched only after ZIP creation succeeds.
                    val tempZip = withContext(Dispatchers.IO) {
                        File.createTempFile("habib-app-backup-", ".zip", context.cacheDir)
                    }
                    try {
                        withContext(Dispatchers.IO) {
                            ZipOutputStream(tempZip.outputStream().buffered()).use { zip ->
                                val metadata = JSONArray()
                                selected.forEach { app ->
                                    val versionCode = if (Build.VERSION.SDK_INT >= 28) {
                                        app.packageInfo.longVersionCode
                                    } else {
                                        @Suppress("DEPRECATION")
                                        app.packageInfo.versionCode.toLong()
                                    }
                                    metadata.put(JSONObject().apply {
                                        put("label", app.label)
                                        put("packageName", app.packageName)
                                        put("versionName", app.packageInfo.versionName ?: "")
                                        put("versionCode", versionCode)
                                    })
                                    val baseApk = File(app.applicationInfo.sourceDir)
                                    check(baseApk.isFile && baseApk.canRead()) {
                                        "The base APK for ${app.label} is not readable on this Android device."
                                    }
                                    zip.putNextEntry(ZipEntry("apps/${app.packageName}/base.apk"))
                                    try {
                                        baseApk.inputStream().use { it.copyTo(zip) }
                                    } catch (failure: Exception) {
                                        throw IllegalStateException(
                                            "Failed to read the base APK for ${app.label}.",
                                            failure
                                        )
                                    }
                                    zip.closeEntry()

                                    app.applicationInfo.splitSourceDirs.orEmpty().forEachIndexed { index, splitPath ->
                                        val splitApk = File(splitPath)
                                        check(splitApk.isFile && splitApk.canRead()) {
                                            "Split APK ${splitApk.name} for ${app.label} is missing or unreadable."
                                        }
                                        zip.putNextEntry(ZipEntry("apps/${app.packageName}/split-$index.apk"))
                                        try {
                                            splitApk.inputStream().use { it.copyTo(zip) }
                                        } catch (failure: Exception) {
                                            throw IllegalStateException(
                                                "Failed to read split APK ${splitApk.name} for ${app.label}.",
                                                failure
                                            )
                                        }
                                        zip.closeEntry()
                                    }
                                }
                                zip.putNextEntry(ZipEntry("metadata.json"))
                                zip.write(metadata.toString(2).toByteArray(Charsets.UTF_8))
                                zip.closeEntry()
                            }
                        }

                        // Publish the finished archive only after every APK and metadata entry
                        // has been written successfully.
                        withContext(Dispatchers.IO) {
                            val output = context.contentResolver.openOutputStream(uri, "w")
                                ?: error("Android could not open the selected export destination.")
                            val copied = output.use { destination ->
                                tempZip.inputStream().buffered().use { source -> source.copyTo(destination) }
                            }
                            check(copied == tempZip.length()) {
                                "The export destination did not receive the complete archive."
                            }
                            // Reopen and verify the destination size before
                            // claiming success.
                            val destinationSize = runCatching {
                                context.contentResolver.query(
                                    uri,
                                    arrayOf(android.provider.OpenableColumns.SIZE),
                                    null, null, null
                                )?.use { cursor ->
                                    val sizeIndex = cursor.getColumnIndex(
                                        android.provider.OpenableColumns.SIZE
                                    )
                                    if (cursor.moveToFirst() && sizeIndex >= 0 &&
                                        !cursor.isNull(sizeIndex)
                                    ) cursor.getLong(sizeIndex) else null
                                }
                            }.getOrNull()
                            check(destinationSize != null && destinationSize == tempZip.length()) {
                                "The exported archive could not be verified at the destination."
                            }
                        }
                    } finally {
                        withContext(Dispatchers.IO) { tempZip.delete() }
                    }
                }
                exporting = false
                InstalledExportActiveTokens.unmark(callbackToken)
                if (result.exceptionOrNull() is kotlinx.coroutines.CancellationException) {
                    // Keep the executing record for orphan reconciliation.
                    throw result.exceptionOrNull() as kotlinx.coroutines.CancellationException
                }
                pendingStore.clearPending(callbackToken)
                status = result.fold(
                    onSuccess = { "App APKs and metadata exported and verified. Add this ZIP to the Vault Apps folder." },
                    onFailure = {
                        if (it is kotlinx.coroutines.CancellationException) {
                            "App export was interrupted. The selected destination may contain an incomplete ZIP; check it before relying on it."
                        } else {
                            "${it.message ?: "App export failed."} The selected destination may contain an incomplete ZIP; check it before relying on it."
                        }
                    }
                )
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Icon(Icons.Default.Apps, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.size(8.dp))
                Text("Installed App Backup", color = Color(0xFF17243A), fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
            Text(
                "Select installed apps to export their APK package(s) and version metadata. Save the ZIP, then import it into the Vault Apps folder.",
                color = Color(0xFF5B6B82),
                fontSize = 12.sp
            )
            Spacer(Modifier.size(8.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF5E8))) {
                Text(
                    "Android blocks ordinary apps from reading another app's private database, credentials, or sandbox. This export does not include private app data. Use each app's own Export/Backup feature and add those exported files to the Vault Apps folder separately.",
                    modifier = Modifier.padding(12.dp),
                    color = Color(0xFF76502B),
                    fontSize = 11.sp
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("${selectedPackages.size} of ${apps.size} selected", color = Color(0xFF17243A), fontWeight = FontWeight.SemiBold)
                TextButton(onClick = {
                    updateSelection(if (selectedPackages.size == apps.size) emptySet() else apps.map { it.packageName }.toSet())
                }, enabled = !exporting) {
                    Text(if (selectedPackages.size == apps.size) "Clear all" else "Select all")
                }
            }
            Button(
                onClick = {
                    if (pendingStore.hasCorruptRecord()) {
                        status = if (pendingStore.clearCorruptRecord()) {
                            "A previous app export could not be verified and was discarded. The selected destination may contain an incomplete ZIP; check it before relying on it. Export again when ready."
                        } else {
                            "A previous app export could not be verified or discarded. Restart the app, then export again."
                        }
                        return@Button
                    }
                    if (pendingStore.readAnyPending() != null) {
                        status = "A previous app export is still pending. Wait for its result before starting another export."
                        return@Button
                    }
                    val activity = context as? MainActivity
                    val startedAt = android.os.SystemClock.elapsedRealtime()
                    val screenOffGeneration = activity?.vaultScreenOffSignal ?: 0
                    val selectedAtLaunch = selectedPackages.toSet()
                    var launchedToken: String? = null
                    val failure = if (activity != null) {
                        activity.launchExternalPickerSafelyWithToken("installed-app-export") { token ->
                            launchedToken = token
                            pendingStore.savePending(InstalledAppExportPendingOperation(
                                token = token,
                                startedAtElapsedRealtime = startedAt,
                                screenOffGeneration = screenOffGeneration,
                                selectedPackages = selectedAtLaunch
                            ))
                            exportPickerToken = token
                            exportLauncher.launch("Habib_Storage_Apps_Backup.zip")
                        }
                    } else {
                        IllegalStateException("The app-export picker needs the main app screen. Nothing was opened.")
                    }
                    if (failure != null) {
                        // Only this attempt's pending operation may be cleared;
                        // a failed begin leaves the previous operation intact.
                        launchedToken?.let { token ->
                            pendingStore.clearPending(token)
                            if (exportPickerToken == token) exportPickerToken = null
                        }
                        status = "Could not open the app-export location picker: ${failure.message ?: "Unknown error"}"
                    }
                },
                enabled = selectedPackages.isNotEmpty() && !exporting,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (exporting) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                else Text("Export Selected Apps")
            }
            status?.let { Text(it, color = Color(0xFF5B6B82), fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp)) }
        }
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(apps, key = { it.packageName }) { app ->
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = !exporting) {
                        updateSelection(if (app.packageName in selectedPackages) selectedPackages - app.packageName
                        else selectedPackages + app.packageName)
                    }.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = app.packageName in selectedPackages,
                        onCheckedChange = { checked ->
                            updateSelection(if (checked) selectedPackages + app.packageName else selectedPackages - app.packageName)
                        },
                        enabled = !exporting
                    )
                    Column(Modifier.weight(1f)) {
                        Text(app.label, color = Color(0xFF17243A), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(app.packageName, color = Color(0xFF5B6B82), fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("Version ${app.packageInfo.versionName ?: "Unknown"}", color = Color(0xFF5B6B82), fontSize = 10.sp)
                    }
                }
            }
        }
    }
}
