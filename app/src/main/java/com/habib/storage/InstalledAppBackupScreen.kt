package com.habib.storage

import android.content.Context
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
private fun queryLauncherVisibleInstalledApps(context: Context): List<ExportableInstalledApp> {
    val packageManager = context.packageManager
    val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return packageManager.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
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
                ExportableInstalledApp(info.packageName, packageManager.getApplicationLabel(info).toString(), info, packageInfo)
            }.getOrNull()
        }.sortedBy { it.label.lowercase() }
}

/** Shared archive writer for both user-selected export and direct Vault import. */
private fun writeInstalledAppArchive(selected: List<ExportableInstalledApp>, destination: File) {
    ZipOutputStream(destination.outputStream().buffered()).use { zip ->
        val metadata = JSONArray()
        selected.forEach { app ->
            val versionCode = if (Build.VERSION.SDK_INT >= 28) app.packageInfo.longVersionCode else {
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
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                throw IllegalStateException("Failed to read the base APK for ${app.label}.", failure)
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
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    throw IllegalStateException("Failed to read split APK ${splitApk.name} for ${app.label}.", failure)
                }
                zip.closeEntry()
            }
        }
        zip.putNextEntry(ZipEntry("metadata.json"))
        zip.write(metadata.toString(2).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }
}
@Composable
internal fun InstalledAppBackupScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val packageManager = context.packageManager
    val apps = remember(context) { queryLauncherVisibleInstalledApps(context) }
    var selectedPackages by remember { mutableStateOf<Set<String>>(emptySet()) }
    var exporting by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Text("Select installed apps to add directly to Vault $targetFolder.", fontWeight = FontWeight.SemiBold, color = Color(0xFF17243A))
        Text("Only apps visible through Android launcher queries are listed. APKs, split APKs and version metadata are included; private app data, accounts and credentials are not accessible.", fontSize = 12.sp, color = Color(0xFF667085), modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("${selectedPackages.size} of ${apps.size} selected", modifier = Modifier.weight(1f), color = Color(0xFF667085))
            TextButton(enabled = !exporting, onClick = { selectedPackages = if (selectedPackages.size == apps.size) emptySet() else apps.map { it.packageName }.toSet() }) { Text(if (selectedPackages.size == apps.size) "Clear all" else "Select all") }
        }
        if (apps.isEmpty()) {
            Text("No launcher-visible installed apps were found.", color = Color(0xFF667085), modifier = Modifier.padding(vertical = 16.dp))
        } else {
            LazyColumn(Modifier.weight(1f)) {
                items(apps, key = { it.packageName }) { app ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !exporting) { selectedPackages = if (app.packageName in selectedPackages) selectedPackages - app.packageName else selectedPackages + app.packageName }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = app.packageName in selectedPackages, enabled = !exporting, onCheckedChange = { checked -> selectedPackages = if (checked) selectedPackages + app.packageName else selectedPackages - app.packageName })
                        Column(Modifier.weight(1f)) {
                            Text(app.label, color = Color(0xFF17243A), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(app.packageName, color = Color(0xFF667085), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        status?.let { Text(it, color = Color(0xFFB42318), fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp)) }
        Button(
            enabled = selectedPackages.isNotEmpty() && !exporting,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val selected = apps.filter { it.packageName in selectedPackages }
                exporting = true
                status = null
                scope.launch {
                    val result = runCatching {
                        withContext(Dispatchers.IO) {
                            val archive = File.createTempFile("habib-vault-apps-", ".zip", context.cacheDir)
                            try {
                                writeInstalledAppArchive(selected, archive)
                                check(archive.isFile && archive.length() > 0L) { "The app backup archive is empty." }
                                archive
                            } catch (failure: Exception) {
                                archive.delete()
                                throw failure
                            }
                        }
                    }
                    exporting = false
                    result.onSuccess { archive -> onSelected(listOf(Uri.fromFile(archive))) }
                        .onFailure { status = it.message ?: "Could not prepare the selected app backup." }
                }
            }
        ) {
            if (exporting) CircularProgressIndicator(Modifier.size(18.dp)) else Text("Encrypt and add ${selectedPackages.size} app(s) to Vault")
        }
    }
}
