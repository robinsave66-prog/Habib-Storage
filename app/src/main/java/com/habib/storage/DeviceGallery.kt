package com.habib.storage

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
internal fun DeviceGalleryScreen() {
    val context = LocalContext.current
    val videoImageLoader = remember(context) {
        ImageLoader.Builder(context)
            .components { add(VideoFrameDecoder.Factory()) }
            .build()
    }
    var selectedTab by remember { mutableStateOf("Photos") }
    var selectedAlbum by remember { mutableStateOf<String?>(null) }
    var previewItem by remember { mutableStateOf<DeviceMediaItem?>(null) }
    var sortOrder by remember { mutableStateOf("Newest") }
    var searchQuery by remember { mutableStateOf("") }
    var dateFilter by remember { mutableStateOf("All time") }
    var refreshKey by remember { mutableIntStateOf(0) }
    val permissions = remember { galleryPermissions() }
    val hasAccess = remember(refreshKey) { hasGalleryAccess(context) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refreshKey++ }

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
            Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 20.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Gallery", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color(0xFF17243A))
                Text("Browse photos and videos stored on this device", color = Color(0xFF718096), fontSize = 12.sp)
            }
            IconButton(onClick = { refreshKey++ }) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh gallery", tint = Color(0xFF0866E8))
            }
        }
        Row(
            Modifier.fillMaxWidth().background(Color.White),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            listOf("Photos", "Videos", "Albums").forEach { tab ->
                TextButton(onClick = { selectedTab = tab }) {
                    Text(tab, color = if (selectedTab == tab) Color(0xFF0866E8) else Color(0xFF718096), fontWeight = FontWeight.Bold)
                }
            }
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            singleLine = true,
            placeholder = { Text("Search photos, videos and albums") }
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
                                LazyColumn(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 4.dp)) {
                                    items(sortedAlbumMedia, key = { "${it.isVideo}-${it.id}" }) { item ->
                                        Card(
                                            Modifier.fillMaxWidth().padding(bottom = 8.dp).clickable {
                                                previewItem = item
                                            },
                                            colors = CardDefaults.cardColors(containerColor = Color.White),
                                            shape = RoundedCornerShape(14.dp)
                                        ) {
                                            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                                if (item.isVideo) {
                                                    var thumbnailFailed by remember(item.uri) { mutableStateOf(false) }
                                                    Box(
                                                        Modifier.size(64.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFFE8EEF7)),
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        AsyncImage(
                                                            model = ImageRequest.Builder(context)
                                                                .data(item.uri)
                                                                .videoFrameMillis(1_000)
                                                                .crossfade(true)
                                                                .build(),
                                                            imageLoader = videoImageLoader,
                                                            contentDescription = item.name,
                                                            modifier = Modifier.fillMaxSize(),
                                                            contentScale = ContentScale.Crop,
                                                            onError = { thumbnailFailed = true }
                                                        )
                                                        if (thumbnailFailed) {
                                                            Icon(
                                                                Icons.Default.VideoLibrary,
                                                                contentDescription = "Video thumbnail unavailable",
                                                                tint = Color(0xFF0866E8),
                                                                modifier = Modifier.size(30.dp)
                                                            )
                                                        }
                                                    }
                                                } else {
                                                    AsyncImage(
                                                        model = item.uri,
                                                        contentDescription = item.name,
                                                        modifier = Modifier.size(64.dp).clip(RoundedCornerShape(10.dp)),
                                                        contentScale = ContentScale.Crop
                                                    )
                                                }
                                                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                                    Text(item.name, color = Color(0xFF17243A), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    Text(item.album, color = Color(0xFF718096), fontSize = 11.sp)
                                                }
                                                Text(formatGallerySize(item.sizeBytes), color = Color(0xFF718096), fontSize = 10.sp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else if (albums.isEmpty()) {
                        GalleryEmptyState("No albums found on this device")
                    } else {
                        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 8.dp)) {
                            items(albums, key = { it.first }) { (album, entries) ->
                                Card(
                                    Modifier.fillMaxWidth().padding(bottom = 8.dp).clickable { selectedAlbum = album },
                                    colors = CardDefaults.cardColors(containerColor = Color.White),
                                    shape = RoundedCornerShape(14.dp)
                                ) {
                                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                        val albumCover = entries.firstOrNull { !it.isVideo }
                                        if (albumCover != null) {
                                            AsyncImage(
                                                model = albumCover.uri,
                                                contentDescription = "$album album cover",
                                                modifier = Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)),
                                                contentScale = ContentScale.Crop
                                            )
                                        } else {
                                            Box(
                                                Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFFE8EEF7)),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(Icons.Default.Collections, null, tint = Color(0xFF0866E8))
                                            }
                                        }
                                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                            Text(album, color = Color(0xFF17243A), fontWeight = FontWeight.SemiBold)
                                            Text("${entries.size} items", color = Color(0xFF718096), fontSize = 11.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                else -> {
                    if (visibleMedia.isEmpty()) {
                        GalleryEmptyState(if (selectedTab == "Videos") "No videos found on this device" else "No photos found on this device")
                    } else {
                        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 8.dp)) {
                            items(sortedVisibleMedia, key = { "${it.isVideo}-${it.id}" }) { item ->
                                Card(
                                    Modifier.fillMaxWidth().padding(bottom = 8.dp).clickable {
                                        previewItem = item
                                    },
                                    colors = CardDefaults.cardColors(containerColor = Color.White),
                                    shape = RoundedCornerShape(14.dp)
                                ) {
                                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                        if (item.isVideo) {
                                                    var thumbnailFailed by remember(item.uri) { mutableStateOf(false) }
                                                    Box(
                                                        Modifier.size(64.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFFE8EEF7)),
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        AsyncImage(
                                                            model = ImageRequest.Builder(context)
                                                                .data(item.uri)
                                                                .videoFrameMillis(1_000)
                                                                .crossfade(true)
                                                                .build(),
                                                            imageLoader = videoImageLoader,
                                                            contentDescription = item.name,
                                                            modifier = Modifier.fillMaxSize(),
                                                            contentScale = ContentScale.Crop,
                                                            onError = { thumbnailFailed = true }
                                                        )
                                                        if (thumbnailFailed) {
                                                            Icon(
                                                                Icons.Default.VideoLibrary,
                                                                contentDescription = "Video thumbnail unavailable",
                                                                tint = Color(0xFF0866E8),
                                                                modifier = Modifier.size(30.dp)
                                                            )
                                                        }
                                                    }
                                                } else {
                                            AsyncImage(
                                                model = item.uri,
                                                contentDescription = item.name,
                                                modifier = Modifier.size(64.dp).clip(RoundedCornerShape(10.dp)),
                                                contentScale = ContentScale.Crop
                                            )
                                        }
                                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                            Text(item.name, color = Color(0xFF17243A), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(item.album, color = Color(0xFF718096), fontSize = 11.sp)
                                        }
                                        Text(formatGallerySize(item.sizeBytes), color = Color(0xFF718096), fontSize = 10.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    previewItem?.let { item ->
        Dialog(
            onDismissRequest = { previewItem = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                Modifier.fillMaxSize().background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                if (item.isVideo) {
                    var activeVideoView by remember(item.uri) { mutableStateOf<VideoView?>(null) }
                    var seekFeedback by remember(item.uri) { mutableStateOf<String?>(null) }
                    var seekFeedbackOnLeft by remember(item.uri) { mutableStateOf(false) }
                    var seekFeedbackKey by remember(item.uri) { mutableIntStateOf(0) }
                    LaunchedEffect(seekFeedbackKey) {
                        if (seekFeedback != null) {
                            kotlinx.coroutines.delay(700)
                            seekFeedback = null
                        }
                    }
                    Box(
                        Modifier.fillMaxSize().pointerInput(activeVideoView) {
                            detectTapGestures(
                                onDoubleTap = { tap ->
                                    val player = activeVideoView
                                    if (player != null && player.duration > 0) {
                                        val onLeft = tap.x < size.width / 2f
                                        val jumpMillis = if (onLeft) -5_000 else 5_000
                                        val target = (player.currentPosition + jumpMillis)
                                            .coerceIn(0, player.duration)
                                        player.seekTo(target)
                                        seekFeedbackOnLeft = onLeft
                                        seekFeedback = if (onLeft) "−5 seconds" else "+5 seconds"
                                        seekFeedbackKey++
                                    }
                                }
                            )
                        },
                        contentAlignment = Alignment.Center
                    ) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { viewContext ->
                                VideoView(viewContext).apply {
                                    activeVideoView = this
                                    val controller = MediaController(viewContext)
                                    controller.setAnchorView(this)
                                    setMediaController(controller)
                                    setVideoURI(item.uri)
                                    setOnPreparedListener { player ->
                                        player.isLooping = false
                                        start()
                                    }
                                }
                            },
                            onRelease = {
                                it.stopPlayback()
                                activeVideoView = null
                            }
                        )
                        seekFeedback?.let { feedback ->
                            Text(
                                feedback,
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 18.sp,
                                modifier = Modifier
                                    .align(if (seekFeedbackOnLeft) Alignment.CenterStart else Alignment.CenterEnd)
                                    .padding(horizontal = 28.dp, vertical = 14.dp)
                                    .background(Color(0x99000000), RoundedCornerShape(24.dp))
                                    .padding(horizontal = 16.dp, vertical = 10.dp)
                            )
                        }
                    }
                } else {
                    AsyncImage(
                        model = item.uri,
                        contentDescription = item.name,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit
                    )
                }
                IconButton(
                    onClick = { previewItem = null },
                    modifier = Modifier.align(Alignment.TopEnd).padding(8.dp)
                ) {
                    Icon(Icons.Default.Close, contentDescription = "Close preview", tint = Color.White)
                }
                Text(
                    item.name,
                    color = Color.White,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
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
                val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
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
            // Partial media access on newer Android versions may limit visible rows.
        } catch (_: IllegalArgumentException) {
            // A media provider may not expose a column on a particular device.
        }
    }

    readCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false)
    readCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
    return result.sortedByDescending { it.dateAdded }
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
