package com.habib.storage

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class FacePhotoResult(
    val uri: Uri,
    val faceCount: Int? = null,
    val group: String = "",
    val error: String? = null
)

@Composable
internal fun FaceGroupingScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val detector = remember(context) { OnDeviceFaceDetection(context) }
    val groupStore = remember(context) { FaceGroupStore(context) }
    var photos by remember(groupStore) { mutableStateOf(groupStore.getSelectedUris().map { saved -> val uri = Uri.parse(saved); FacePhotoResult(uri = uri, faceCount = groupStore.getFaceCount(uri), group = groupStore.getGroup(uri), error = groupStore.getScanError(uri)) }) }
    var scanning by remember { mutableStateOf(false) }
    var scanStatus by remember { mutableStateOf<String?>(null) }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val selected = uris.distinct().map { uri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            FacePhotoResult(uri = uri, group = groupStore.getGroup(uri))
        }
        photos = (photos + selected).distinctBy { it.uri }
        groupStore.setSelectedUris(photos.map { it.uri.toString() })
        scanStatus = null
    }

    val groupedCount = photos.count { it.group.isNotBlank() }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Icon(Icons.Default.Face, contentDescription = null, tint = Color(0xFF0866E8))
                Spacer(Modifier.size(8.dp))
                Text("People & Faces", color = Color(0xFF17243A), fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
            Text(
                "Select photos to detect faces on this device, then assign your own people-group labels.",
                color = Color(0xFF5B6B82),
                fontSize = 12.sp
            )
            Spacer(Modifier.size(10.dp))
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFFEFF5FF)),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(
                    "Privacy note: face detection runs on-device. This version does not identify the same person automatically across different photos. Group labels are chosen by you and stay on this device.",
                    modifier = Modifier.padding(12.dp),
                    color = Color(0xFF33445F),
                    fontSize = 11.sp
                )
            }
            Spacer(Modifier.size(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { picker.launch(arrayOf("image/*")) },
                    enabled = !scanning,
                    modifier = Modifier.weight(1f)
                ) {
                    androidx.compose.material3.Icon(Icons.Default.PhotoLibrary, null)
                    Spacer(Modifier.size(6.dp))
                    Text("Select Photos")
                }
                Button(
                    onClick = {
                        if (photos.isNotEmpty() && !scanning) {
                            scanning = true
                            scanStatus = "Scanning selected photos on this device…"
                            scope.launch {
                                var completed = 0
                                photos.forEach { photo ->
                                    val result = runCatching {
                                        withContext(Dispatchers.IO) { detector.countFaces(photo.uri) }
                                    }
                                    photos = photos.map { current ->
                                        if (current.uri == photo.uri) {
                                            result.fold(
                                                onSuccess = {
                                                    groupStore.setScanResult(photo.uri, it)
                                                    current.copy(faceCount = it, error = null)
                                                },
                                                onFailure = {
                                                    val message = it.message ?: "Face detection failed."
                                                    groupStore.setScanResult(photo.uri, null, message)
                                                    current.copy(faceCount = null, error = message)
                                                }
                                            )
                                        } else current
                                    }
                                    completed++
                                    scanStatus = "Scanned $completed of ${photos.size} photos."
                                }
                                scanning = false
                                scanStatus = "Face detection finished. Add a group name to organize selected photos."
                            }
                        }
                    },
                    enabled = photos.isNotEmpty() && !scanning,
                    modifier = Modifier.weight(1f)
                ) {
                    if (scanning) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Text("Detect Faces")
                }
            }
            scanStatus?.let { Text(it, color = Color(0xFF5B6B82), fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp)) }
            Text(
                "Selected: ${photos.size} · Labelled into groups: $groupedCount",
                color = Color(0xFF17243A),
                fontWeight = FontWeight.SemiBold,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        }

        if (photos.isEmpty()) {
            Column(
                Modifier.fillMaxWidth().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                androidx.compose.material3.Icon(Icons.Default.Face, contentDescription = null, tint = Color(0xFF8AA7D2), modifier = Modifier.size(44.dp))
                Text("No photos selected", color = Color(0xFF17243A), fontWeight = FontWeight.SemiBold)
                Text("Choose photos to begin on-device face detection.", color = Color(0xFF5B6B82), fontSize = 12.sp)
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(photos, key = { it.uri.toString() }) { photo ->
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        colors = CardDefaults.cardColors(containerColor = Color.White),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AsyncImage(
                                model = photo.uri,
                                contentDescription = "Selected photo",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.size(66.dp).clip(RoundedCornerShape(10.dp))
                            )
                            Spacer(Modifier.size(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    photo.uri.lastPathSegment?.substringAfterLast('/')?.take(32) ?: "Selected photo",
                                    color = Color(0xFF17243A),
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    photo.error ?: photo.faceCount?.let { "$it face(s) detected" } ?: "Not scanned yet",
                                    color = Color(0xFF5B6B82),
                                    fontSize = 11.sp
                                )
                                OutlinedTextField(
                                    value = photo.group,
                                    onValueChange = { value ->
                                        val label = value.take(48)
                                        groupStore.setGroup(photo.uri, label)
                                        photos = photos.map { if (it.uri == photo.uri) it.copy(group = label) else it }
                                    },
                                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                    singleLine = true,
                                    label = { Text("People group (e.g. Family)") }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
