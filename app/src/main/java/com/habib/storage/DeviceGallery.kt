package com.habib.storage

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.ImageLoader
import coil.decode.VideoFrameDecoder
import coil.request.ImageRequest
import coil.request.videoFrameMillis
import androidx.core.content.ContextCompat
import android.widget.MediaController
import android.widget.VideoView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class DeviceMediaItem(
    val id: Long,
    val uri: Uri,
    val name: String,
    val album: String,
    val sizeBytes: Long,
    val dateAdded: Long,
    val isVideo: Boolean
)

@Composable
internal fun DeviceGalleryScreen(startInAlbums: Boolean = false, onBrowseStorage: (() -> Unit)? = null) {
    val context = LocalContext.current
    val videoImageLoader = remember(context) {
        ImageLoader.Builder(context)
            .components { add(VideoFrameDecoder.Factory()) }
            .build()
    }
    var selectedTab by remember { mutableStateOf(if (startInAlbums) "Albums" else "Photos") }
    var selectedAlbum by remember { mutableStateOf<String?>(null) }
    var previewItem by remember { mutableStateOf<DeviceMediaItem?>(null) }
    var previewItems by remember { mutableStateOf<List<DeviceMediaItem>>(emptyList()) }
    var selectionMode by remember { mutableStateOf(false) }
    var selectedMediaKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showUploadNotice by remember { mutableStateOf(false) }
    var showDeleteUnavailable by remember { mutableStateOf(false) }
    var pendingFolderItem by remember { mutableStateOf<DeviceMediaItem?>(null) }
    var pendingFolderAction by remember { mutableStateOf<String?>(null) }
    var galleryActionMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val vaultImportFactory = remember(context) { com.habib.storage.cloud.AndroidVaultImportServiceFactory(context) }
    var sortOrder by remember { mutableStateOf("Newest") }
    var searchQuery by remember { mutableStateOf("") }
    var dateFilter by remember { mutableStateOf("All time") }
    var refreshKey by remember { mutableIntStateOf(0) }
    val permissions = remember { galleryPermissions() }
    val hasAccess = remember(refreshKey) { hasGalleryAccess(context) }
    val hasFullAccess = remember(refreshKey) { hasFullGalleryAccess(context) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refreshKey++ }
    val deleteLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            refreshKey++
            selectedMediaKeys = emptySet()
            previewItem = null
        }
    }
    val requestDelete: (List<DeviceMediaItem>) -> Unit = { targets ->
        if (targets.isNotEmpty()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val pending = MediaStore.createDeleteRequest(context.contentResolver, targets.map { it.uri })
                deleteLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
            } else {
                showDeleteUnavailable = true
            }
        }
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        val item = pendingFolderItem
        val action = pendingFolderAction
        pendingFolderItem = null
        pendingFolderAction = null
        if (treeUri != null && item != null && action != null) {
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching { copyGalleryItemToFolder(context, item, treeUri) }
                }
                result.onSuccess {
                    refreshKey++
                    galleryActionMessage = if (action == "Move") {
                        "Copy completed. Android will now ask permission to remove the original."
                    } else "File copied successfully."
                    if (action == "Move") requestDelete(listOf(item))
                }.onFailure {
                    galleryActionMessage = "Could not ${action.lowercase()} this file: ${it.message ?: "Unknown error"}"
                }
            }
        }
    }

    val media by produceState(
        initialValue = emptyList<DeviceMediaItem>(),
        key1 = refreshKey,
        key2 = hasAccess
    ) {
        value = if (hasAccess) withContext(Dispatchers.IO) {
            queryDeviceMedia(context)
        } else emptyList()
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(if (startInAlbums) "Folders" else "Gallery", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Color(0xFF17243A))
                Text(if (startInAlbums) "Browse folders on this device" else "Photos and videos on this device", color = Color(0xFF718096), fontSize = 10.sp)
            }
            IconButton(onClick = { refreshKey++ }) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh gallery", tint = Color(0xFF0866E8))
            }
            if (startInAlbums && onBrowseStorage != null) {
                TextButton(onClick = onBrowseStorage) {
                    Text("Browse storage", fontSize = 11.sp, color = Color(0xFF0866E8), fontWeight = FontWeight.SemiBold)
                }
            } else if (!startInAlbums) {
                TextButton(onClick = {
                    selectionMode = !selectionMode
                    if (!selectionMode) selectedMediaKeys = emptySet()
                }) {
                    Text(if (selectionMode) "Cancel" else "Select", fontSize = 12.sp, color = Color(0xFF0866E8), fontWeight = FontWeight.SemiBold)
                }
            }
        }
        if (!startInAlbums) {
            Row(
                Modifier.fillMaxWidth().background(Color.White),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                listOf("Photos", "Videos", "Albums").forEach { tab ->
                    TextButton(onClick = { selectedTab = tab }) {
                        Text(tab, fontSize = 12.sp, color = if (selectedTab == tab) Color(0xFF0866E8) else Color(0xFF718096), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp).height(48.dp),
            singleLine = true,
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = Color(0xFF17243A)),
            placeholder = { Text(if (startInAlbums) "Search folders" else "Search photos, videos and albums", fontSize = 12.sp) }
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            listOf("All time", "24 hours", "7 days", "30 days").forEach { range ->
                TextButton(onClick = { dateFilter = range }) {
                    Text(
                        range,
                        color = if (dateFilter == range) Color(0xFF0866E8) else Color(0xFF718096),
                        fontWeight = if (dateFilter == range) FontWeight.Bold else FontWeight.Normal,
                        fontSize = 11.sp
                    )
                }
            }
        }

        if (!hasAccess) {
            Column(
                Modifier.fillMaxSize().padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(Icons.Default.Image, null, tint = Color(0xFF0866E8), modifier = Modifier.height(54.dp))
                Text("Allow access to device media", color = Color(0xFF17243A), fontWeight = FontWeight.SemiBold)
                Text(
                    "Habib Storage needs photo and video permission to show your local Gallery. Your files are not uploaded.",
                    color = Color(0xFF718096), fontSize = 12.sp
                )
                Spacer(Modifier.height(12.dp))
                Button(onClick = { permissionLauncher.launch(permissions) }) {
                    Text("Grant Media Access")
                }
            }
        } else {
            if (!hasFullAccess) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Limited media access: some photos or videos may be hidden.",
                        modifier = Modifier.weight(1f),
                        color = Color(0xFF8A5A00),
                        fontSize = 11.sp
                    )
                    TextButton(onClick = { permissionLauncher.launch(permissions) }) {
                        Text("Allow all", color = Color(0xFF0866E8), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            val cutoffSeconds = when (dateFilter) {
                "24 hours" -> System.currentTimeMillis() / 1000L - 24L * 60L * 60L
                "7 days" -> System.currentTimeMillis() / 1000L - 7L * 24L * 60L * 60L
                "30 days" -> System.currentTimeMillis() / 1000L - 30L * 24L * 60L * 60L
                else -> 0L
            }
            val filteredMedia = media.filter { item ->
                (dateFilter == "All time" || item.dateAdded >= cutoffSeconds) &&
                    (item.name.contains(searchQuery.trim(), ignoreCase = true) || item.album.contains(searchQuery.trim(), ignoreCase = true))
            }
            val visibleMedia = when (selectedTab) {
                "Photos" -> filteredMedia.filterNot { it.isVideo }
                "Videos" -> filteredMedia.filter { it.isVideo }
                else -> emptyList()
            }
            val sortedVisibleMedia = when (sortOrder) {
                "Oldest" -> visibleMedia.sortedBy { it.dateAdded }
                "Name" -> visibleMedia.sortedBy { it.name.lowercase() }
                else -> visibleMedia.sortedByDescending { it.dateAdded }
            }
            val selectionCandidates = if (selectedTab == "Albums" && selectedAlbum != null) {
                filteredMedia.filter { it.album == selectedAlbum }
            } else sortedVisibleMedia
            if (selectionMode && (selectedTab != "Albums" || selectedAlbum != null)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Text("${selectedMediaKeys.size} selected", color = Color(0xFF17243A), fontWeight = FontWeight.SemiBold)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = {
                            val keys = selectionCandidates.map { "${it.isVideo}-${it.id}" }.toSet()
                            selectedMediaKeys = if (keys.all { it in selectedMediaKeys }) selectedMediaKeys - keys else selectedMediaKeys + keys
                        }) { Text("Select all", color = Color(0xFF0866E8), maxLines = 1) }
                        TextButton(onClick = {
                            requestDelete(media.filter { "${it.isVideo}-${it.id}" in selectedMediaKeys })
                        }, enabled = selectedMediaKeys.isNotEmpty()) { Text("Delete", color = Color(0xFFB42318), maxLines = 1) }
                        Button(
                            onClick = { showUploadNotice = true },
                            enabled = selectedMediaKeys.isNotEmpty(),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Text("Upload (${selectedMediaKeys.size})", maxLines = 1, softWrap = false, fontSize = 12.sp)
                        }
                    }
                }
            }
            if (selectedTab != "Albums") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(
                        onClick = {
                            sortOrder = when (sortOrder) {
                                "Newest" -> "Oldest"
                                "Oldest" -> "Name"
                                else -> "Newest"
                            }
                        }
                    ) {
                        Text("Sort: $sortOrder", color = Color(0xFF0866E8), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            when (selectedTab) {
                "Photos", "Videos" -> {
                    if (sortedVisibleMedia.isEmpty()) {
                        GalleryEmptyState(if (selectedTab == "Photos") "No photos found on this device" else "No videos found on this device")
                    } else {
                        DeviceMediaGrid(
                            media = sortedVisibleMedia,
                            videoImageLoader = videoImageLoader,
                            selectionMode = selectionMode,
                            selectedKeys = selectedMediaKeys,
                            onItemClick = { item ->
                                val key = "${item.isVideo}-${item.id}"
                                if (selectionMode) selectedMediaKeys = if (key in selectedMediaKeys) selectedMediaKeys - key else selectedMediaKeys + key
                                else { previewItems = sortedVisibleMedia; previewItem = item }
                            }
                        )
                    }
                }
                "Albums" -> {
                    val albums = filteredMedia.groupBy { it.album }.toList().sortedBy { it.first.lowercase() }
                    if (selectedAlbum != null) {
                        val albumMedia = filteredMedia.filter { it.album == selectedAlbum }
                        val sortedAlbumMedia = when (sortOrder) {
                            "Oldest" -> albumMedia.sortedBy { it.dateAdded }
                            "Name" -> albumMedia.sortedBy { it.name.lowercase() }
                            else -> albumMedia.sortedByDescending { it.dateAdded }
                        }
                        Column(Modifier.fillMaxSize()) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(onClick = { selectedAlbum = null }) {
                                    Text("Back to Albums")
                                }
                                Text(
                                    selectedAlbum.orEmpty(),
                                    modifier = Modifier.weight(1f),
                                    color = Color(0xFF17243A),
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                TextButton(
                                    onClick = {
                                        sortOrder = when (sortOrder) {
                                            "Newest" -> "Oldest"
                                            "Oldest" -> "Name"
                                            else -> "Newest"
                                        }
                                    }
                                ) {
                                    Text("Sort: $sortOrder", color = Color(0xFF0866E8), fontSize = 11.sp)
                                }
                            }
                            if (sortedAlbumMedia.isEmpty()) {
                                GalleryEmptyState("This album has no accessible media")
                            } else {
                                DeviceMediaGrid(
                                    media = sortedAlbumMedia,
                                    videoImageLoader = videoImageLoader,
                                    selectionMode = selectionMode,
                                    selectedKeys = selectedMediaKeys,
                                    onItemClick = { item ->
                                        val key = "${item.isVideo}-${item.id}"
                                        if (selectionMode) selectedMediaKeys = if (key in selectedMediaKeys) selectedMediaKeys - key else selectedMediaKeys + key
                                        else { previewItems = sortedAlbumMedia; previewItem = item }
                                    }
                                )
                            }
                        }
                    } else if (albums.isEmpty()) {
                        GalleryEmptyState("No albums found on this device")
                    } else {
                        // MediaStore album groups are the folders this app can enumerate without broad storage access.
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(2),
                            modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(9.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            gridItems(albums, key = { it.first }) { albumEntry ->
                                val albumName = albumEntry.first
                                val albumItems = albumEntry.second
                                Card(
                                    modifier = Modifier.fillMaxWidth().clickable { selectedAlbum = albumName },
                                    shape = RoundedCornerShape(14.dp),
                                    colors = CardDefaults.cardColors(containerColor = Color.White),
                                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                                ) {
                                    Column(Modifier.fillMaxWidth().padding(8.dp)) {
                                        AsyncImage(
                                            model = albumItems.firstOrNull()?.uri,
                                            contentDescription = albumName,
                                            modifier = Modifier.fillMaxWidth().height(94.dp).clip(RoundedCornerShape(10.dp)),
                                            contentScale = ContentScale.Crop
                                        )
                                        Spacer(Modifier.height(7.dp))
                                        Text(albumName, color = Color(0xFF17243A), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            "${albumItems.size} items • ${formatGallerySize(albumItems.sumOf { it.sizeBytes })}",
                                            color = Color(0xFF718096), fontSize = 10.sp, maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    galleryActionMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { galleryActionMessage = null },
            title = { Text("Gallery") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { galleryActionMessage = null }) { Text("OK") } }
        )
    }
    if (showDeleteUnavailable) {
        AlertDialog(
            onDismissRequest = { showDeleteUnavailable = false },
            title = { Text("Delete not supported on this Android version") },
            text = { Text("System-confirmed gallery deletion is currently supported on Android 11 and newer. Your files have not been deleted.") },
            confirmButton = { TextButton(onClick = { showDeleteUnavailable = false }) { Text("OK") } }
        )
    }
    if (showUploadNotice) {
        AlertDialog(
            onDismissRequest = { showUploadNotice = false },
            title = { Text("Selected files are ready") },
            text = { Text("You selected ${selectedMediaKeys.size} file(s). Secure encrypted cloud upload is not connected yet, so nothing has been uploaded. Your files remain on this device.") },
            confirmButton = { TextButton(onClick = { showUploadNotice = false }) { Text("OK") } }
        )
    }
    previewItem?.let { item ->
        SharedMediaPreviewDialog(
            source = PreviewMediaSource.UriSource(item.uri),
            displayName = item.name,
            onDismiss = { previewItem = null },
            onDelete = { requestDelete(listOf(item)) },
            onSwipeNext = {
                val index = previewItems.indexOfFirst { it.isVideo == item.isVideo && it.id == item.id }
                previewItems.getOrNull(index + 1)?.let { previewItem = it }
            },
            onSwipePrevious = {
                val index = previewItems.indexOfFirst { it.isVideo == item.isVideo && it.id == item.id }
                previewItems.getOrNull(index - 1)?.let { previewItem = it }
            },
            onShare = {
                runCatching {
                    val mime = context.contentResolver.getType(item.uri) ?: if (item.isVideo) "video/*" else "image/*"
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, item.uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(send, "Share ${item.name}"))
                }.onFailure { galleryActionMessage = "Unable to share this file: ${it.message}" }
            },
            onFavorite = {
                val prefs = context.getSharedPreferences("gallery_favorites", Context.MODE_PRIVATE)
                val key = item.uri.toString()
                val favorite = !prefs.getBoolean(key, false)
                prefs.edit().putBoolean(key, favorite).apply()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching {
                        val values = ContentValues().apply {
                            put(MediaStore.MediaColumns.IS_FAVORITE, if (favorite) 1 else 0)
                        }
                        context.contentResolver.update(item.uri, values, null, null)
                    }
                }
                galleryActionMessage = if (favorite) "Added to Favorites." else "Removed from Favorites."
            },
            onEdit = {
                runCatching {
                    val mime = context.contentResolver.getType(item.uri) ?: if (item.isVideo) "video/*" else "image/*"
                    val edit = Intent(Intent.ACTION_EDIT).apply {
                        setDataAndType(item.uri, mime)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(edit, "Edit ${item.name}"))
                }.onFailure { galleryActionMessage = "No compatible editor was found: ${it.message}" }
            },
            onCopy = {
                pendingFolderItem = item
                pendingFolderAction = "Copy"
                folderPicker.launch(null)
            },
            onMove = {
                pendingFolderItem = item
                pendingFolderAction = "Move"
                folderPicker.launch(null)
            },
            onHide = {
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            val input = context.contentResolver.openInputStream(item.uri)
                                ?: throw IllegalStateException("Cannot read the selected media.")
                            vaultImportFactory.enqueueLockedImport(
                                source = input,
                                displayName = item.name,
                                mimeType = context.contentResolver.getType(item.uri),
                                isVideo = item.isVideo
                            )
                        }
                    }
                    result.onSuccess {
                        refreshKey++
                        galleryActionMessage = "Encrypted transfer saved. It will be added to Vault/Photos or Vault/Videos when you next unlock Private Vault. The original remains in Gallery until you verify the Vault copy."
                    }.onFailure {
                        galleryActionMessage = "Vault transfer failed. The original file has not been deleted. ${it.message ?: ""}"
                    }
                }
            },
            onWallpaper = {
                runCatching {
                    val wallpaper = Intent(Intent.ACTION_ATTACH_DATA).apply {
                        setDataAndType(item.uri, "image/*")
                        putExtra("mimeType", "image/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(wallpaper, "Set as wallpaper"))
                }.onFailure { galleryActionMessage = "Unable to open wallpaper selection: ${it.message}" }
            }
        )
    }
    }

@Composable
private fun DeviceMediaGrid(
    media: List<DeviceMediaItem>,
    videoImageLoader: ImageLoader,
    selectionMode: Boolean,
    selectedKeys: Set<String>,
    onItemClick: (DeviceMediaItem) -> Unit
) {
    val context = LocalContext.current
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 112.dp),
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        gridItems(media, key = { "${it.isVideo}-${it.id}" }) { item ->
            val key = "${item.isVideo}-${item.id}"
            val selected = key in selectedKeys
            Card(
                modifier = Modifier.fillMaxWidth().clickable { onItemClick(item) },
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White)
            ) {
                Column {
                    Box(Modifier.fillMaxWidth().height(126.dp).background(Color(0xFFE8EEF7)), contentAlignment = Alignment.Center) {
                        if (item.isVideo) {
                            AsyncImage(
                                model = ImageRequest.Builder(context).data(item.uri).videoFrameMillis(1_000).crossfade(true).build(),
                                imageLoader = videoImageLoader,
                                contentDescription = item.name,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop
                            )
                            Icon(Icons.Default.VideoLibrary, "Video", tint = Color.White,
                                modifier = Modifier.align(Alignment.BottomStart).padding(7.dp)
                                    .background(Color(0x99000000), RoundedCornerShape(20.dp)).padding(4.dp))
                        } else {
                            AsyncImage(model = item.uri, contentDescription = item.name,
                                modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        }
                        if (selectionMode) {
                            Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(25.dp).clip(RoundedCornerShape(50))
                                .background(if (selected) Color(0xFF0866E8) else Color(0x99000000)),
                                contentAlignment = Alignment.Center) {
                                Text(
                                    if (selected) "✓" else "○",
                                    color = Color.White,
                                    fontSize = 17.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 7.dp)) {
                        Text(item.name, color = Color(0xFF17243A), fontWeight = FontWeight.SemiBold,
                            fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(item.album, color = Color(0xFF718096), fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun GalleryEmptyState(message: String) {
    Column(
        Modifier.fillMaxSize().padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(Icons.Default.Collections, null, tint = Color(0xFF0866E8), modifier = Modifier.height(54.dp))
        Text(message, color = Color(0xFF17243A), fontWeight = FontWeight.SemiBold)
        Text("Media on your device will appear here.", color = Color(0xFF718096), fontSize = 12.sp)
    }
}

private fun galleryPermissions(): Array<String> = when {
    Build.VERSION.SDK_INT >= 34 -> arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
    )
    Build.VERSION.SDK_INT >= 33 -> arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO
    )
    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
}

private fun hasGalleryAccess(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= 34) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
    }
    if (Build.VERSION.SDK_INT >= 33) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
    }
    return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
}

private fun hasFullGalleryAccess(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= 33) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
    }
    return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
}

private fun queryDeviceMedia(context: Context): List<DeviceMediaItem> {
    val resolver = context.contentResolver
    val result = mutableListOf<DeviceMediaItem>()
    val columns = arrayOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.DATE_ADDED,
        MediaStore.Images.Media.BUCKET_DISPLAY_NAME
    )

    fun readCollection(collection: Uri, isVideo: Boolean) {
        try {
            resolver.query(
                collection,
                columns,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                if (idIndex < 0) return@use
                val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val dateIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val albumIndex = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIndex)
                    result += DeviceMediaItem(
                        id = id,
                        uri = Uri.withAppendedPath(collection, id.toString()),
                        name = if (nameIndex >= 0) cursor.getString(nameIndex) ?: "Untitled" else "Untitled",
                        album = if (albumIndex >= 0) cursor.getString(albumIndex) ?: "Unknown album" else "Unknown album",
                        sizeBytes = if (sizeIndex >= 0) cursor.getLong(sizeIndex) else 0L,
                        dateAdded = if (dateIndex >= 0) cursor.getLong(dateIndex) else 0L,
                        isVideo = isVideo
                    )
                }
            }
        } catch (_: SecurityException) {
            // Keep results from the other media type if only one permission is granted.
        } catch (_: IllegalArgumentException) {
            // A provider-specific unsupported column must not hide the other collection.
        }
    }

    // The synthetic external volume includes all attached external storage volumes.
    val images = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
    } else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    val videos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
    } else MediaStore.Video.Media.EXTERNAL_CONTENT_URI

    readCollection(images, false)
    readCollection(videos, true)
    return result.distinctBy { it.uri }.sortedByDescending { it.dateAdded }
}

private fun formatGallerySize(bytes: Long): String {
    if (bytes <= 0L) return ""
    if (bytes < 1024L) return "${bytes} B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var index = -1
    do {
        value /= 1024.0
        index++
    } while (value >= 1024.0 && index < units.lastIndex)
    return String.format(java.util.Locale.US, "%.1f %s", value, units[index])
}

private fun copyGalleryItemToFolder(
    context: Context,
    item: DeviceMediaItem,
    treeUri: Uri
): Uri {
    val resolver = context.contentResolver
    val treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
    val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocumentId)
    val mime = resolver.getType(item.uri) ?: if (item.isVideo) "video/*" else "image/*"
    val target = DocumentsContract.createDocument(resolver, parentUri, mime, item.name)
        ?: throw IllegalStateException("The selected folder did not create a destination file.")
    try {
        val input = resolver.openInputStream(item.uri)
            ?: throw IllegalStateException("Cannot read the original media.")
        val output = resolver.openOutputStream(target, "w")
            ?: throw IllegalStateException("Cannot write to the selected folder.")
        val copied = input.use { source -> output.use { destination -> source.copyTo(destination) } }
        if (item.sizeBytes > 0L && copied != item.sizeBytes) {
            throw IllegalStateException("The copied file size did not match the original.")
        }
        return target
    } catch (failure: Exception) {
        runCatching { DocumentsContract.deleteDocument(resolver, target) }
        throw failure
    }
}
