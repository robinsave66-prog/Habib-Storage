package com.habib.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DriveFileMove
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Wallpaper
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Lock
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.clickable
import kotlinx.coroutines.launch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Slider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface PreviewMediaSource {
    data class UriSource(val uri: Uri) : PreviewMediaSource
    data class FileSource(val file: java.io.File) : PreviewMediaSource
}

@Composable
fun SharedMediaPreviewDialog(
    source: PreviewMediaSource,
    displayName: String,
    previousSource: PreviewMediaSource? = null,
    nextSource: PreviewMediaSource? = null,
    onDismiss: () -> Unit,
    onDelete: (() -> Unit)? = null,
    onRename: (() -> Unit)? = null,
    isInRecycleBin: Boolean = false,
    onRestore: (() -> Unit)? = null,
    onSwipeNext: (() -> Unit)? = null,
    onSwipePrevious: (() -> Unit)? = null,
    footerText: String? = null,
    onShare: (() -> Unit)? = null,
    onFavorite: (() -> Unit)? = null,
    isFavorite: Boolean = false,
    onEdit: (() -> Unit)? = null,
    onCopy: (() -> Unit)? = null,
    onCopyToGallery: (() -> Unit)? = null,
    onMove: (() -> Unit)? = null,
    onHide: (() -> Unit)? = null,
    onWallpaper: (() -> Unit)? = null,
    onRecycleBin: (() -> Unit)? = null,
    isHideInProgress: Boolean = false,
    sourceMimeType: String? = null,
    imageCacheKey: String? = null,
    cachedImageBitmap: Bitmap? = null,
    cachedImageBitmapIsThumbnail: Boolean = false,
    onImageBitmapReady: ((Bitmap) -> Unit)? = null,
    cachedVideoPoster: Bitmap? = null,
    cachedVideoPosterIsThumbnail: Boolean = false,
    onVideoPosterReady: ((Bitmap) -> Unit)? = null,
    onSaveToPhone: (() -> Unit)? = null,
    saveInProgress: Boolean = false,
    saveStatusText: String? = null,
    onSaveToVault: (() -> Unit)? = null,
    saveToVaultInProgress: Boolean = false,
    saveToVaultStatusText: String? = null
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val latestOnSwipeNext by rememberUpdatedState(onSwipeNext)
    val latestOnSwipePrevious by rememberUpdatedState(onSwipePrevious)
    var controlsVisible by remember(source) { mutableStateOf(true) }
    var moreExpanded by remember(source) { mutableStateOf(false) }
    var confirmVaultTransfer by remember(source) { mutableStateOf(false) }
    var showFileInfo by remember(source) { mutableStateOf(false) }
    val extension = if (source is PreviewMediaSource.FileSource) source.file.extension.lowercase()
        else displayName.substringAfterLast('.', "").lowercase()
    val mimeType = remember(source, sourceMimeType) {
        when (source) {
            is PreviewMediaSource.UriSource -> runCatching {
                context.contentResolver.getType(source.uri)?.lowercase()
            }.getOrNull()
            is PreviewMediaSource.FileSource -> sourceMimeType?.substringBefore(';')?.trim()?.lowercase()
        }
    }
    val isPdf = mimeType == "application/pdf" || extension == "pdf"
    val isVideo = mimeType?.startsWith("video/") == true ||
        extension in setOf("mp4", "m4v", "3gp", "webm", "mkv", "mov")
    val isImage = mimeType?.startsWith("image/") == true ||
        extension in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
    val isAudio = mimeType?.startsWith("audio/") == true ||
        extension in setOf("mp3", "m4a", "aac", "wav", "ogg", "flac", "opus", "amr")
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            when {
                isPdf -> {
                    androidx.compose.runtime.key(previewMediaSourceKey(source)) {
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 420.dp, max = 680.dp).padding(8.dp),
                        factory = { context ->
                            runCatching {
                                when (source) {
                                    is PreviewMediaSource.FileSource -> SharedPdfPreviewView(context, source.file)
                                    is PreviewMediaSource.UriSource -> {
                                        val descriptor = context.contentResolver.openFileDescriptor(source.uri, "r")
                                            ?: throw IllegalStateException("The file provider did not return a readable PDF.")
                                        try {
                                            SharedPdfPreviewView(context, descriptor)
                                        } catch (failure: Exception) {
                                            descriptor.close()
                                            throw failure
                                        }
                                    }
                                }
                            }.getOrElse { failure ->
                                TextView(context).apply {
                                    text = failure.message?.takeIf { it.isNotBlank() }
                                        ?: "This PDF cannot be opened by the selected file provider."
                                    setTextColor(android.graphics.Color.WHITE)
                                    gravity = Gravity.CENTER
                                    setPadding(24, 24, 24, 24)
                                }
                            }
                        },
                        onRelease = { view -> (view as? SharedPdfPreviewView)?.close() }
                    )
                    }
                }
                isVideo -> {
                    var player by remember(source) { mutableStateOf<VideoView?>(null) }
                    var mediaPlayer by remember(source) { mutableStateOf<android.media.MediaPlayer?>(null) }
                    var durationMs by remember(source) { mutableIntStateOf(0) }
                    var positionMs by remember(source) { mutableIntStateOf(0) }
                    var isPlaying by remember(source) { mutableStateOf(false) }
                    var isMuted by remember(source) { mutableStateOf(false) }
                    var isLooping by remember(source) { mutableStateOf(false) }
                    var playbackSpeed by remember(source) { mutableFloatStateOf(1f) }
                    var videoZoom by remember(source) { mutableFloatStateOf(1f) }
                    var videoRotation by remember(source) { mutableFloatStateOf(0f) }
                    var isFullscreen by remember(source) { mutableStateOf(false) }
                    var playbackError by remember(source) { mutableStateOf<String?>(null) }
                    var videoPrepared by remember(source) { mutableStateOf(false) }
                    var videoPoster by remember(source, cachedVideoPoster) { mutableStateOf(cachedVideoPoster) }
                    var speedMenuExpanded by remember(source) { mutableStateOf(false) }
                    var seekText by remember(source) { mutableStateOf<String?>(null) }
                    var seekLeft by remember(source) { mutableStateOf(false) }
                    var seekKey by remember(source) { mutableIntStateOf(0) }

                    // VideoView may remain at its end position after completion.
                    // Always rewind before starting again so replay works consistently.
                    val playVideo: () -> Unit = {
                        player?.let { view ->
                            if (durationMs > 0 && view.currentPosition >= durationMs - 500) {
                                view.seekTo(0)
                                positionMs = 0
                            }
                            view.start()
                            isPlaying = true
                        }
                    }

                    LaunchedEffect(source, imageCacheKey, cachedVideoPosterIsThumbnail) {
                        if (telegramCloudGalleryShouldDecodeFullSizeVideoPoster(
                                hasCachedPoster = videoPoster != null,
                                cachedPosterIsThumbnail = cachedVideoPosterIsThumbnail
                            ) && imageCacheKey != null && source is PreviewMediaSource.FileSource
                        ) {
                            val poster = withContext(Dispatchers.IO) {
                                val retriever = MediaMetadataRetriever()
                                try {
                                    retriever.setDataSource(source.file.absolutePath)
                                    retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                                } catch (_: Exception) {
                                    null
                                } finally {
                                    runCatching { retriever.release() }
                                }
                            }
                            if (poster != null) {
                                videoPoster = poster
                                onVideoPosterReady?.invoke(poster)
                            }
                        }
                    }
                    LaunchedEffect(player) {
                        while (player != null) {
                            player?.let { view ->
                                runCatching {
                                    if (view.duration > 0) durationMs = view.duration
                                    positionMs = view.currentPosition.coerceAtLeast(0)
                                    isPlaying = view.isPlaying
                                }
                            }
                            kotlinx.coroutines.delay(400)
                        }
                    }
                    LaunchedEffect(seekKey) {
                        if (seekText != null) {
                            kotlinx.coroutines.delay(800)
                            seekText = null
                        }
                    }
                    Box(Modifier.fillMaxSize().pointerInput(player) {
                        detectTapGestures(
                            onTap = { controlsVisible = !controlsVisible },
                            onDoubleTap = { tap ->
                                val current = player
                                if (current != null && durationMs > 0) {
                                    val left = tap.x < size.width / 2f
                                    val target = videoSeekTarget(
                                        currentPositionMs = current.currentPosition,
                                        durationMs = durationMs,
                                        seekBackward = left
                                    )
                                    current.seekTo(target)
                                    positionMs = target
                                    seekLeft = left
                                    seekText = if (left) "−5 seconds" else "+5 seconds"
                                    seekKey++
                                }
                            }
                        )
                    }, contentAlignment = Alignment.Center) {
                        androidx.compose.runtime.key(previewMediaSourceKey(source)) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize().graphicsLayer {
                                scaleX = videoZoom
                                scaleY = videoZoom
                                rotationZ = videoRotation
                            },
                            factory = { viewContext ->
                                VideoView(viewContext).apply {
                                    player = this
                                    setMediaController(null)
                                    when (source) {
                                        is PreviewMediaSource.UriSource -> setVideoURI(source.uri)
                                        is PreviewMediaSource.FileSource -> setVideoPath(source.file.absolutePath)
                                    }
                                    setOnPreparedListener { prepared ->
                                        mediaPlayer = prepared
                                        videoPrepared = true
                                        durationMs = prepared.duration.coerceAtLeast(0)
                                        prepared.isLooping = isLooping
                                        prepared.setVolume(if (isMuted) 0f else 1f, if (isMuted) 0f else 1f)
                                        runCatching { prepared.playbackParams = prepared.playbackParams.setSpeed(playbackSpeed) }
                                        start()
                                        isPlaying = true
                                    }
                                    setOnErrorListener { _, what, extra ->
                                        playbackError = "Video playback error ($what/$extra)"
                                        isPlaying = false
                                        true
                                    }
                                    setOnCompletionListener {
                                        if (isLooping) {
                                            seekTo(0)
                                            start()
                                            isPlaying = true
                                        } else {
                                            isPlaying = false
                                            positionMs = durationMs
                                        }
                                    }
                                }
                            },
                            onRelease = {
                                it.stopPlayback()
                                player = null
                                mediaPlayer = null
                                if (isFullscreen) (context as? android.app.Activity)?.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                            }
                        )
                        }
                        if (!videoPrepared && videoPoster != null) {
                            Image(
                                bitmap = videoPoster!!.asImageBitmap(),
                                contentDescription = "$displayName poster",
                                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                        if (playbackError != null) {
                            Text(playbackError!!, color = Color.White, modifier = Modifier.align(Alignment.Center)
                                .background(Color(0xCC8B0000), RoundedCornerShape(12.dp)).padding(16.dp))
                        }
                        if (controlsVisible && !isPlaying && playbackError == null) {
                            IconButton(
                                onClick = playVideo,
                                modifier = Modifier.align(Alignment.Center).size(68.dp)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.8f), CircleShape)
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = "Play video", tint = Color.White, modifier = Modifier.size(38.dp))
                            }
                        }
                        seekText?.let {
                            Text(it, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp,
                                modifier = Modifier.align(if (seekLeft) Alignment.CenterStart else Alignment.CenterEnd)
                                    .background(Color(0x99000000), RoundedCornerShape(24.dp)).padding(14.dp))
                        }
                        if (controlsVisible) {
                            Row(
                                Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(end = 56.dp)
                                    .background(Color(0x99000000)).padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("Video", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = { videoRotation = (videoRotation - 90f + 360f) % 360f }) {
                                        Text("↶", color = Color.White, fontSize = 22.sp)
                                    }
                                    IconButton(onClick = {
                                        isFullscreen = !isFullscreen
                                        (context as? android.app.Activity)?.requestedOrientation = if (isFullscreen)
                                            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                        else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                                    }) {
                                        Text(if (isFullscreen) "⛶" else "⛶", color = Color.White, fontSize = 22.sp)
                                    }
                                    IconButton(onClick = { videoRotation = (videoRotation + 90f) % 360f }) {
                                        Text("↷", color = Color.White, fontSize = 22.sp)
                                    }
                                    IconButton(onClick = { videoZoom = when {
                                        videoZoom < 1.2f -> 1.25f
                                        videoZoom < 1.45f -> 1.5f
                                        videoZoom < 1.8f -> 2f
                                        else -> 1f
                                    } }) {
                                        Text("${videoZoom}×", color = Color.White, fontSize = 11.sp)
                                    }
                                    IconButton(onClick = { videoZoom = 1f; videoRotation = 0f }) {
                                        Text("Fit", color = Color.White, fontSize = 11.sp)
                                    }
                                }
                            }
                            Column(
                                // Keep playback controls above the shared bottom action bar.
                                Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 176.dp)
                                    .background(Color(0xCC101010)).padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Slider(
                                    value = positionMs.coerceIn(0, durationMs.coerceAtLeast(1)).toFloat(),
                                    onValueChange = { positionMs = it.toInt() },
                                    onValueChangeFinished = {
                                        player?.seekTo(positionMs.coerceIn(0, durationMs.coerceAtLeast(0)))
                                    },
                                    valueRange = 0f..durationMs.coerceAtLeast(1).toFloat()
                                )
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(formatVideoTime(positionMs), color = Color.White, fontSize = 10.sp)
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(onClick = {
                                            val target = (player?.currentPosition ?: positionMs).minus(10_000).coerceAtLeast(0)
                                            player?.seekTo(target); positionMs = target
                                        }) { Text("−10", color = Color.White, fontSize = 12.sp) }
                                        IconButton(onClick = {
                                            val current = player ?: return@IconButton
                                            if (current.isPlaying) {
                                                current.pause()
                                                isPlaying = false
                                            } else {
                                                playVideo()
                                            }
                                        }) {
                                            Icon(if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                                contentDescription = if (isPlaying) "Pause" else "Play", tint = Color.White, modifier = Modifier.size(34.dp))
                                        }
                                        IconButton(onClick = {
                                            val target = ((player?.currentPosition ?: positionMs) + 10_000).coerceAtMost(durationMs)
                                            player?.seekTo(target); positionMs = target
                                        }) { Text("+10", color = Color.White, fontSize = 12.sp) }
                                    }
                                    Text(formatVideoTime(durationMs), color = Color.White, fontSize = 10.sp)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                    TextButton(onClick = {
                                        isMuted = !isMuted
                                        mediaPlayer?.setVolume(if (isMuted) 0f else 1f, if (isMuted) 0f else 1f)
                                    }) { Text(if (isMuted) "Muted" else "Sound", color = Color.White, fontSize = 11.sp) }
                                    TextButton(onClick = {
                                        isLooping = !isLooping
                                        mediaPlayer?.isLooping = isLooping
                                    }) { Text(if (isLooping) "Repeat: On" else "Repeat: Off", color = Color.White, fontSize = 11.sp) }
                                    Box {
                                        TextButton(onClick = { speedMenuExpanded = true }) {
                                            Text("${playbackSpeed}×", color = Color.White, fontSize = 11.sp)
                                        }
                                        DropdownMenu(expanded = speedMenuExpanded, onDismissRequest = { speedMenuExpanded = false }) {
                                            listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { speed ->
                                                DropdownMenuItem(
                                                    text = { Text("${speed}×") },
                                                    onClick = {
                                                        playbackSpeed = speed
                                                        runCatching {
                                                            mediaPlayer?.let { mp -> mp.playbackParams = mp.playbackParams.setSpeed(speed) }
                                                        }
                                                        speedMenuExpanded = false
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                isAudio -> {
                    var player by remember(source) { mutableStateOf<MediaPlayer?>(null) }
                    var prepared by remember(source) { mutableStateOf(false) }
                    var playing by remember(source) { mutableStateOf(false) }
                    var playbackError by remember(source) { mutableStateOf<String?>(null) }
                    DisposableEffect(source) {
                        val mediaPlayer = MediaPlayer()
                        player = mediaPlayer
                        try {
                            when (source) {
                                is PreviewMediaSource.UriSource -> mediaPlayer.setDataSource(context, source.uri)
                                is PreviewMediaSource.FileSource -> mediaPlayer.setDataSource(source.file.absolutePath)
                            }
                            mediaPlayer.setOnPreparedListener { prepared = true }
                            mediaPlayer.setOnCompletionListener {
                                playing = false
                                runCatching { it.seekTo(0) }
                            }
                            mediaPlayer.setOnErrorListener { _, _, _ ->
                                playbackError = "This audio file could not be played."
                                playing = false
                                true
                            }
                            mediaPlayer.prepareAsync()
                        } catch (failure: Exception) {
                            playbackError = failure.message ?: "This audio file could not be opened."
                        }
                        onDispose {
                            runCatching { mediaPlayer.stop() }
                            runCatching { mediaPlayer.release() }
                            player = null
                            prepared = false
                            playing = false
                        }
                    }
                    Column(
                        Modifier.fillMaxWidth().padding(28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Audio", tint = Color.White,
                            modifier = Modifier.size(76.dp))
                        Text(displayName, color = Color.White, fontWeight = FontWeight.SemiBold,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(16.dp))
                        IconButton(
                            onClick = {
                                player?.let { current ->
                                    runCatching {
                                        if (current.isPlaying) {
                                            current.pause()
                                            playing = false
                                        } else if (prepared) {
                                            current.start()
                                            playing = true
                                        }
                                    }.onFailure { playbackError = it.message ?: "Playback failed." }
                                }
                            },
                            enabled = prepared
                        ) {
                            Icon(
                                if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = if (playing) "Pause audio" else "Play audio",
                                tint = Color.White,
                                modifier = Modifier.size(42.dp)
                            )
                        }
                        Text(
                            playbackError ?: if (prepared) "Tap to ${if (playing) "pause" else "play"}" else "Loading audio…",
                            color = if (playbackError != null) Color(0xFFFFB4AB) else Color.White.copy(alpha = .75f),
                            fontSize = 12.sp
                        )
                    }
                }
                isImage -> {
                    var scale by remember(source) { mutableFloatStateOf(1f) }
                    var offsetX by remember(source) { mutableFloatStateOf(0f) }
                    var offsetY by remember(source) { mutableFloatStateOf(0f) }
                    var rotation by remember(source) { mutableFloatStateOf(0f) }
                    var swipeOffset by remember(source) { mutableFloatStateOf(0f) }
                    val swipeScope = rememberCoroutineScope()
                    val model: Any = previewSourceModel(source)
                    var decodedBitmap by remember(source, imageCacheKey, cachedImageBitmap) {
                        mutableStateOf(cachedImageBitmap)
                    }
                    LaunchedEffect(source, imageCacheKey, cachedImageBitmapIsThumbnail) {
                        if (telegramCloudGalleryShouldDecodeFullSizeImage(
                                hasCachedBitmap = decodedBitmap != null,
                                cachedBitmapIsThumbnail = cachedImageBitmapIsThumbnail
                            ) && imageCacheKey != null && source is PreviewMediaSource.FileSource) {
                            val decoded = withContext(Dispatchers.IO) {
                                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                BitmapFactory.decodeFile(source.file.absolutePath, bounds)
                                val maxWidth = context.resources.displayMetrics.widthPixels.coerceAtLeast(1)
                                val maxHeight = context.resources.displayMetrics.heightPixels.coerceAtLeast(1)
                                var sample = 1
                                while (bounds.outWidth / (sample * 2) >= maxWidth ||
                                    bounds.outHeight / (sample * 2) >= maxHeight
                                ) sample *= 2
                                val options = BitmapFactory.Options().apply {
                                    inSampleSize = sample
                                    inPreferredConfig = Bitmap.Config.ARGB_8888
                                }
                                val raw = BitmapFactory.decodeFile(source.file.absolutePath, options)
                                    ?: return@withContext null
                                val orientation = runCatching {
                                    ExifInterface(source.file.absolutePath).getAttributeInt(
                                        ExifInterface.TAG_ORIENTATION,
                                        ExifInterface.ORIENTATION_NORMAL
                                    )
                                }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
                                val matrix = Matrix()
                                when (orientation) {
                                    ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                                    ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                                    ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                                    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
                                    ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
                                }
                                if (matrix.isIdentity) raw else {
                                    val oriented = Bitmap.createBitmap(
                                        raw, 0, 0, raw.width, raw.height, matrix, true
                                    )
                                    if (oriented !== raw) raw.recycle()
                                    oriented
                                }
                            }
                            if (decoded != null) {
                                decodedBitmap = decoded
                                onImageBitmapReady?.invoke(decoded)
                            }
                        }
                    }
                    val imageRequest = remember(model, imageCacheKey, context) {
                        ImageRequest.Builder(context)
                            .data(model)
                            .apply {
                                imageCacheKey?.let { key ->
                                    memoryCacheKey(key)
                                    // Private Vault plaintext must never enter Coil's persistent disk cache.
                                    diskCacheKey(null)
                                }
                            }
                            .build()
                    }
                    val previousModel = previousSource?.let { previewSourceModel(it) }
                    val nextModel = nextSource?.let { previewSourceModel(it) }
                    Box(
                        Modifier.fillMaxSize()
                            // Handle two-finger gestures separately so one-finger horizontal swipes
                            // remain available for moving between photos.
                            .pointerInput(source) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    var gestureActive = true
                                    while (gestureActive) {
                                        val event = awaitPointerEvent()
                                        if (event.changes.count { it.pressed } >= 2) {
                                            val active = event.changes.filter { it.pressed }
                                            val currentX = active.map { it.position.x }.average().toFloat()
                                            val currentY = active.map { it.position.y }.average().toFloat()
                                            val previousX = active.map { it.previousPosition.x }.average().toFloat()
                                            val previousY = active.map { it.previousPosition.y }.average().toFloat()
                                            val currentSpan = active.map {
                                                val dx = it.position.x - currentX
                                                val dy = it.position.y - currentY
                                                kotlin.math.sqrt(dx * dx + dy * dy)
                                            }.average().toFloat()
                                            val previousSpan = active.map {
                                                val dx = it.previousPosition.x - previousX
                                                val dy = it.previousPosition.y - previousY
                                                kotlin.math.sqrt(dx * dx + dy * dy)
                                            }.average().toFloat()
                                            val zoomChange = if (previousSpan > 0f) currentSpan / previousSpan else 1f
                                            val panX = currentX - previousX
                                            val panY = currentY - previousY
                                            if (zoomChange != 1f || panX != 0f || panY != 0f) {
                                                val newScale = (scale * zoomChange).coerceIn(1f, 5f)
                                                val factor = newScale / scale
                                                scale = newScale
                                                if (newScale <= 1.02f) {
                                                    offsetX = 0f
                                                    offsetY = 0f
                                                } else {
                                                    val maxX = (size.width * (newScale - 1f) / 2f).coerceAtLeast(0f)
                                                    val maxY = (size.height * (newScale - 1f) / 2f).coerceAtLeast(0f)
                                                    offsetX = (offsetX * factor + panX).coerceIn(-maxX, maxX)
                                                    offsetY = (offsetY * factor + panY).coerceIn(-maxY, maxY)
                                                }
                                            }
                                            event.changes.forEach { change ->
                                                if (change.positionChanged()) change.consume()
                                            }
                                        }
                                        gestureActive = event.changes.any { it.pressed }
                                    }
                                }
                            }
                            .pointerInput(source, previousSource, nextSource, scale) {
                                if (scale <= 1.02f) {
                                    detectHorizontalDragGestures(
                                        onHorizontalDrag = { change, dragAmount ->
                                            change.consume()
                                            swipeOffset = (swipeOffset + dragAmount).coerceIn(-size.width.toFloat(), size.width.toFloat())
                                        },
                                        onDragEnd = {
                                            val distance = swipeOffset
                                            if (kotlin.math.abs(distance) >= size.width * 0.22f) {
                                                if (distance > 0f) latestOnSwipeNext?.invoke() else latestOnSwipePrevious?.invoke()
                                            }
                                            swipeScope.launch {
                                                val animation = Animatable(swipeOffset)
                                                animation.animateTo(0f, animationSpec = spring(dampingRatio = 0.82f, stiffness = 420f)) {
                                                    swipeOffset = value
                                                }
                                                swipeOffset = 0f
                                            }
                                        },
                                        onDragCancel = {
                                            swipeScope.launch {
                                                val animation = Animatable(swipeOffset)
                                                animation.animateTo(0f, animationSpec = spring()) { swipeOffset = value }
                                                swipeOffset = 0f
                                            }
                                        }
                                    )
                                }
                            }
                            .pointerInput(source) {
                                detectTapGestures(
                                    onTap = { controlsVisible = !controlsVisible },
                                    onDoubleTap = {
                                        scale = if (scale > 1.02f) 1f else 2.5f
                                        offsetX = 0f
                                        offsetY = 0f
                                    }
                                )
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        if (swipeOffset > 0f && nextModel != null) {
                            AsyncImage(
                                model = nextModel, contentDescription = "Next photo",
                                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                                modifier = Modifier.fillMaxSize().graphicsLayer {
                                    translationX = -size.width + swipeOffset
                                }
                            )
                        } else if (swipeOffset < 0f && previousModel != null) {
                            AsyncImage(
                                model = previousModel, contentDescription = "Previous photo",
                                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                                modifier = Modifier.fillMaxSize().graphicsLayer {
                                    translationX = size.width + swipeOffset
                                }
                            )
                        }
                        if (decodedBitmap != null && scale <= 1.02f) {
                            Image(
                                bitmap = decodedBitmap!!.asImageBitmap(),
                                contentDescription = displayName,
                                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                                modifier = Modifier.fillMaxSize().graphicsLayer {
                                    scaleX = scale
                                    scaleY = scale
                                    translationX = if (scale > 1.02f) offsetX else swipeOffset
                                    translationY = offsetY
                                    rotationZ = rotation
                                }
                            )
                        } else {
                            AsyncImage(
                                model = imageRequest, contentDescription = displayName,
                                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                                modifier = Modifier.fillMaxSize().graphicsLayer {
                                    scaleX = scale
                                    scaleY = scale
                                    translationX = if (scale > 1.02f) offsetX else swipeOffset
                                    translationY = offsetY
                                    rotationZ = rotation
                                }
                            )
                        }
                        if (controlsVisible) {
                            Row(Modifier.align(Alignment.TopStart).padding(8.dp)
                                .background(Color(0x99000000), RoundedCornerShape(24.dp))) {
                                IconButton(onClick = { rotation = (rotation + 90f) % 360f }) {
                                    Text("↻", color = Color.White, fontSize = 24.sp)
                                }
                                IconButton(onClick = { scale = 1f; offsetX = 0f; offsetY = 0f; rotation = 0f }) {
                                    Text("1:1", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
                else -> {
                    Text(
                        "Preview is not available for this file type.",
                        color = Color.White,
                        modifier = Modifier.align(Alignment.Center).padding(24.dp)
                    )
                }
            }
            if (controlsVisible) {
                Row(
                    Modifier.align(Alignment.TopEnd).padding(8.dp)
                        .background(Color(0x99000000), RoundedCornerShape(24.dp)),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close preview", tint = Color.White)
                    }
                }
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xF0000000))))
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (!isAudio) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            horizontalAlignment = Alignment.Start
                        ) {
                            footerText?.let {
                                Text(it, color = Color.White.copy(alpha = .7f), fontSize = 10.sp)
                            }
                            Text(displayName, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    val activeSaveStatus = saveToVaultStatusText ?: saveStatusText
                    val anySaveInProgress = saveInProgress || saveToVaultInProgress
                    if (activeSaveStatus != null) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (anySaveInProgress) androidx.compose.material3.CircularProgressIndicator(
                                modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White
                            )
                            Text(activeSaveStatus, color = if (anySaveInProgress) Color.White else Color(0xFFB8E8C7),
                                fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (isInRecycleBin) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 2.dp)
                                .background(Color(0xDD171717), RoundedCornerShape(18.dp))
                                .padding(horizontal = 8.dp, vertical = 7.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(onClick = { onRestore?.invoke() }) {
                                Text("Restore", color = Color(0xFF72D6A0), fontWeight = FontWeight.SemiBold)
                            }
                            TextButton(onClick = { onDelete?.invoke() }) {
                                Text("Delete permanently", color = Color(0xFFFF8A80), fontWeight = FontWeight.SemiBold)
                            }
                        }
                    } else {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 2.dp)
                                .background(Color(0xDD171717), RoundedCornerShape(18.dp))
                                .padding(horizontal = 2.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ViewerAction(Icons.Default.Share, "Share", onShare)
                            ViewerAction(if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder, if (isFavorite) "Favorited" else "Favorite", onFavorite)
                            ViewerAction(Icons.Default.Edit, "Edit", onEdit)
                            ViewerAction(Icons.Default.Delete, "Delete", onDelete)
                            Box {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    IconButton(onClick = { moreExpanded = true }) {
                                        Icon(Icons.Default.MoreVert, contentDescription = "More actions", tint = Color.White)
                                    }
                                    Text("More", color = Color.White, fontSize = 9.sp)
                                }
                                DropdownMenu(expanded = moreExpanded, onDismissRequest = { moreExpanded = false }) {
                                    if (onRename != null && !isInRecycleBin) DropdownMenuItem(
                                        text = { Text("Rename") },
                                        leadingIcon = { Icon(Icons.Default.Edit, null) },
                                        onClick = { moreExpanded = false; onRename() }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("File information") },
                                        leadingIcon = { Icon(Icons.Default.Info, null) },
                                        onClick = { moreExpanded = false; showFileInfo = true }
                                    )
                                    if (onRecycleBin != null) DropdownMenuItem(
                                        text = { Text("Move to Recycle Bin") },
                                        leadingIcon = { Icon(Icons.Default.Delete, null) },
                                        onClick = { moreExpanded = false; onRecycleBin() }
                                    )
                                    if (onCopy != null) DropdownMenuItem(
                                        text = { Text("Copy") },
                                        leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                                        onClick = { moreExpanded = false; onCopy() }
                                    )
                                    if (onCopyToGallery != null && (isImage || isVideo || isAudio)) DropdownMenuItem(
                                        text = { Text("Copy to Gallery") },
                                        leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                                        onClick = { moreExpanded = false; onCopyToGallery() }
                                    )
                                    if (onMove != null) DropdownMenuItem(
                                        text = { Text("Move") },
                                        leadingIcon = { Icon(Icons.Default.DriveFileMove, null) },
                                        onClick = { moreExpanded = false; onMove() }
                                    )
                                    if (onHide != null) DropdownMenuItem(
                                        text = { Text(if (isHideInProgress) "Transferring…" else "Hide") },
                                        leadingIcon = { Icon(Icons.Default.VisibilityOff, null) },
                                        enabled = !isHideInProgress,
                                        onClick = { moreExpanded = false; confirmVaultTransfer = true }
                                    )
                                    if (onSaveToPhone != null) DropdownMenuItem(
                                        text = { Text(if (saveInProgress) "Saving to Phone…" else "Save to Phone") },
                                        leadingIcon = { Icon(Icons.Default.CloudDownload, null) },
                                        enabled = !saveInProgress && !saveToVaultInProgress,
                                        onClick = { moreExpanded = false; onSaveToPhone() }
                                    )
                                    if (onSaveToVault != null) DropdownMenuItem(
                                        text = { Text(if (saveToVaultInProgress) "Saving to Vault…" else "Save to Vault") },
                                        leadingIcon = { Icon(Icons.Default.Lock, null) },
                                        enabled = !saveInProgress && !saveToVaultInProgress,
                                        onClick = { moreExpanded = false; onSaveToVault() }
                                    )
                                    if (onWallpaper != null && isImage) DropdownMenuItem(
                                        text = { Text("Use as Wallpaper") },
                                        leadingIcon = { Icon(Icons.Default.Wallpaper, null) },
                                        onClick = { moreExpanded = false; onWallpaper() }
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (showFileInfo) {
                val fileSize = (source as? PreviewMediaSource.FileSource)?.file?.length()
                val typeLabel = mimeType ?: extension.takeIf { it.isNotBlank() }?.let { ".$it" } ?: "Unknown"
                AlertDialog(
                    onDismissRequest = { showFileInfo = false },
                    title = { Text("File information") },
                    text = {
                        Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
                            Text("Name: $displayName")
                            Text("Type: $typeLabel")
                            if (fileSize != null) Text("Size: ${android.text.format.Formatter.formatShortFileSize(context, fileSize)}")
                            else Text("Size: Not available")
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showFileInfo = false }) { Text("Close") }
                    }
                )
            }
            if (confirmVaultTransfer) {
                AlertDialog(
                    onDismissRequest = { confirmVaultTransfer = false },
                    title = { Text("Transfer to Vault?") },
                    text = { Text(if (isVideo) "Do you want to transfer this video to Private Vault?" else "Do you want to transfer this photo to Private Vault?") },
                    confirmButton = {
                        TextButton(
                            enabled = !isHideInProgress,
                            onClick = { confirmVaultTransfer = false; onHide?.invoke() }
                        ) { Text(if (isHideInProgress) "Transferring…" else "Yes") }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmVaultTransfer = false }) { Text("No") }
                    }
                )
            }
        }
    }
}

private fun formatVideoTime(milliseconds: Int): String {
    val totalSeconds = milliseconds.coerceAtLeast(0) / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    else String.format(java.util.Locale.US, "%02d:%02d", minutes, seconds)
}

private class SharedPdfPreviewView private constructor(
    context: android.content.Context,
    private val descriptor: ParcelFileDescriptor
) : LinearLayout(context) {
    constructor(context: android.content.Context, file: java.io.File) :
        this(context, ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))

    constructor(context: android.content.Context, descriptor: ParcelFileDescriptor, fromUri: Boolean = true) :
        this(context, descriptor)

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
        val controls = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(8, 8, 8, 8) }
        controls.addView(Button(context).apply { text = "Previous"; setOnClickListener { showPage(pageIndex - 1) } })
        pageLabel.setTextColor(android.graphics.Color.DKGRAY)
        controls.addView(pageLabel, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        controls.addView(Button(context).apply { text = "Next"; setOnClickListener { showPage(pageIndex + 1) } })
        addView(controls, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        showPage(0)
    }
    private fun showPage(index: Int) {
        if (closed || index !in 0 until renderer.pageCount) return
        pageIndex = index
        val page = renderer.openPage(index)
        val maxDimension = maxOf(page.width, page.height).coerceAtLeast(1)
        val renderScale = minOf(2f, 2048f / maxDimension)
        val bitmapWidth = (page.width * renderScale).toInt().coerceAtLeast(1)
        val bitmapHeight = (page.height * renderScale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.WHITE)
        try {
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        } finally {
            page.close()
        }
        val previousBitmap = pageImage.drawable
        pageImage.setImageBitmap(bitmap)
        (previousBitmap as? android.graphics.drawable.BitmapDrawable)?.bitmap
            ?.takeIf { it !== bitmap && !it.isRecycled }?.recycle()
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
private fun ViewerAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    action: (() -> Unit)?
) {
    if (action == null) return
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(onClick = action) {
            Icon(icon, contentDescription = label, tint = if (label == "Delete") Color(0xFFFF6B6B) else Color.White)
        }
        Text(label, color = Color.White, fontSize = 9.sp)
    }
}


private fun previewSourceModel(source: PreviewMediaSource): Any = when (source) {
    is PreviewMediaSource.UriSource -> source.uri
    is PreviewMediaSource.FileSource -> source.file
}


/** Stable identity used to recreate Android-backed preview views when the selected source changes. */
internal fun previewMediaSourceKey(source: PreviewMediaSource): String = when (source) {
    is PreviewMediaSource.UriSource -> "uri:${source.uri}"
    is PreviewMediaSource.FileSource -> "file:${source.file.absolutePath}"
}
