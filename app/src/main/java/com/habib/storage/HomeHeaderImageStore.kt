package com.habib.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.ImageDecoder
import android.os.Build
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.max
import kotlin.math.min

data class HomeHeaderCropRect(val left: Int, val top: Int, val size: Int)

private data class HomeHeaderImageLoadState(
    val loading: Boolean,
    val bitmap: Bitmap? = null,
    val error: String? = null
)

object HomeHeaderCropPolicy {
    data class Offset(val x: Float, val y: Float)

    fun clampOffset(
        imageWidth: Float, imageHeight: Float, frameSize: Float,
        zoom: Float, offsetX: Float, offsetY: Float
    ): Offset {
        val scale = frameSize / min(imageWidth, imageHeight).coerceAtLeast(1f) * zoom.coerceAtLeast(1f)
        val maxX = max(0f, (imageWidth * scale - frameSize) / 2f)
        val maxY = max(0f, (imageHeight * scale - frameSize) / 2f)
        return Offset(offsetX.coerceIn(-maxX, maxX), offsetY.coerceIn(-maxY, maxY))
    }

    fun cropRect(
        imageWidth: Int, imageHeight: Int, zoom: Float,
        offsetX: Float, offsetY: Float, frameSize: Float
    ): HomeHeaderCropRect {
        require(imageWidth > 0 && imageHeight > 0 && frameSize > 0f)
        val side = min(imageWidth, imageHeight) / zoom.coerceAtLeast(1f)
        val scale = frameSize / side
        val left = ((imageWidth - side) / 2f - offsetX / scale).coerceIn(0f, imageWidth - side)
        val top = ((imageHeight - side) / 2f - offsetY / scale).coerceIn(0f, imageHeight - side)
        val intSide = side.toInt().coerceAtLeast(1).coerceAtMost(min(imageWidth, imageHeight))
        return HomeHeaderCropRect(
            left.toInt().coerceIn(0, imageWidth - intSide),
            top.toInt().coerceIn(0, imageHeight - intSide),
            intSide
        )
    }
}

object HomeHeaderImageStore {
    private const val FILE_NAME = "home_header_image.jpg"
    private const val MAX_DECODE_DIMENSION = 2048
    private const val OUTPUT_SIZE = 512

    fun existingFile(context: Context): File? = runCatching {
        val file = File(context.noBackupFilesDir, FILE_NAME)
        if (!file.isFile || file.length() <= 0L) return@runCatching null
        val hasJpegEnvelope = RandomAccessFile(file, "r").use { input ->
            if (input.length() < 4L) {
                false
            } else {
                val startMarker = input.readUnsignedShort()
                input.seek(input.length() - 2L)
                val endMarker = input.readUnsignedShort()
                startMarker == 0xFFD8 && endMarker == 0xFFD9
            }
        }
        val decoded = if (hasJpegEnvelope) BitmapFactory.decodeFile(file.absolutePath) else null
        if (decoded == null) {
            file.delete()
            null
        } else {
            decoded.recycle()
            file
        }
    }.getOrNull()

    fun remove(context: Context) {
        val target = File(context.noBackupFilesDir, FILE_NAME)
        check(!target.exists() || target.delete()) { "Could not remove Home header image" }
    }

    fun decodeForCrop(context: Context, uri: Uri): Bitmap {
        // Read the picker URI exactly once. All decoders and EXIF parsing share these bytes.
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("Cannot open selected image: provider returned no data")
        return decodeForCropBytes(bytes)
    }

    internal fun decodeForCropBytes(bytes: ByteArray): Bitmap {
        require(bytes.isNotEmpty()) { "Cannot open selected image: file is empty" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val bitmapFactoryBitmap = if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            var sample = 1
            while (max(bounds.outWidth / sample, bounds.outHeight / sample) > MAX_DECODE_DIMENSION) sample *= 2
            BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample }
            )
        } else null

        val decoded = bitmapFactoryBitmap ?: decodeWithImageDecoder(bytes)
            ?: error("Unsupported or corrupt image data (BitmapFactory and ImageDecoder could not decode it)")

        // A malformed EXIF block must never discard an otherwise valid decoded image.
        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        return applyExifOrientation(decoded, orientation)
    }

    private fun decodeWithImageDecoder(bytes: ByteArray): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return runCatching {
            val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val width = info.size.width
                val height = info.size.height
                val largest = max(width, height)
                if (largest > MAX_DECODE_DIMENSION) {
                    val scale = MAX_DECODE_DIMENSION.toFloat() / largest
                    decoder.setTargetSize(
                        (width * scale).toInt().coerceAtLeast(1),
                        (height * scale).toInt().coerceAtLeast(1)
                    )
                }
                decoder.isMutableRequired = true
            }
        }.getOrNull()
    }

    fun saveCropped(context: Context, uri: Uri, crop: HomeHeaderCropRect) {
        val source = decodeForCrop(context, uri)
        try {
            saveCroppedBitmap(context, source, crop)
        } finally {
            source.recycle()
        }
    }

    internal fun saveCroppedBitmap(context: Context, source: Bitmap, crop: HomeHeaderCropRect) {
        require(crop.size > 0 && crop.left >= 0 && crop.top >= 0)
        require(crop.left + crop.size <= source.width && crop.top + crop.size <= source.height)
        val square = Bitmap.createBitmap(source, crop.left, crop.top, crop.size, crop.size)
        try {
            val output = if (square.width > OUTPUT_SIZE) Bitmap.createScaledBitmap(square, OUTPUT_SIZE, OUTPUT_SIZE, true) else square
            try {
                val directory = context.noBackupFilesDir
                val target = File(directory, FILE_NAME)
                val temp = File(directory, "$FILE_NAME.tmp")
                try {
                    FileOutputStream(temp).use { stream ->
                        check(output.compress(Bitmap.CompressFormat.JPEG, 88, stream))
                        stream.fd.sync()
                    }
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    if (temp.exists()) temp.delete()
                }
            } finally {
                if (output !== square) output.recycle()
            }
        } finally {
            square.recycle()
        }
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.setRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.setRotate(-90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            .also { if (it !== bitmap) bitmap.recycle() }
    }
}

@Composable
internal fun HomeHeaderCropDialog(
    uri: Uri, errorMessage: String?, onCancel: () -> Unit,
    onSave: (HomeHeaderCropRect) -> Unit
) {
    val context = LocalContext.current
    val loadState by produceState(initialValue = HomeHeaderImageLoadState(loading = true), uri) {
        val result = withContext(Dispatchers.IO) {
            runCatching { HomeHeaderImageStore.decodeForCrop(context, uri) }
        }
        value = HomeHeaderImageLoadState(
            loading = false,
            bitmap = result.getOrNull(),
            error = result.exceptionOrNull()?.let { failure ->
                failure.cause?.message ?: failure.message ?: failure.javaClass.simpleName
            }?.take(140)
        )
    }
    val bitmap = loadState.bitmap
    DisposableEffect(bitmap) {
        onDispose { bitmap?.recycle() }
    }
    var zoom by remember(uri) { mutableFloatStateOf(1f) }
    var offsetX by remember(uri) { mutableFloatStateOf(0f) }
    var offsetY by remember(uri) { mutableFloatStateOf(0f) }
    var frameSizePx by remember(uri) { mutableFloatStateOf(1f) }
    val latestZoom by rememberUpdatedState(zoom)
    val latestOffsetX by rememberUpdatedState(offsetX)
    val latestOffsetY by rememberUpdatedState(offsetY)
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth().padding(20.dp), shape = RoundedCornerShape(20.dp), color = Color.White) {
            Column(Modifier.fillMaxWidth().padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Crop Home header image", color = Color(0xFF17243A), fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(14.dp))
                if (bitmap == null && loadState.loading) {
                    CircularProgressIndicator()
                    Text("Loading photo…", color = Color(0xFF5B6B82), fontSize = 12.sp)
                } else if (bitmap == null) {
                    Text("This photo could not be opened: ${loadState.error ?: "unknown image error"}. Choose another image.", color = MaterialTheme.colorScheme.error)
                } else {
                    Canvas(
                        Modifier.fillMaxWidth().aspectRatio(1f)
                            .clip(RoundedCornerShape(12.dp)).background(Color(0xFF101828))
                            .onSizeChanged { frameSizePx = it.width.toFloat() }
                            .pointerInput(bitmap) {
                                detectTransformGestures { _, pan, gestureZoom, _ ->
                                    val nextZoom = (latestZoom * gestureZoom).coerceIn(1f, 4f)
                                    val safe = HomeHeaderCropPolicy.clampOffset(
                                        bitmap.width.toFloat(), bitmap.height.toFloat(),
                                        minOf(size.width, size.height).toFloat(), nextZoom,
                                        latestOffsetX + pan.x, latestOffsetY + pan.y
                                    )
                                    zoom = nextZoom
                                    offsetX = safe.x
                                    offsetY = safe.y
                                }
                            }
                    ) {
                        val scale = size.minDimension / minOf(bitmap.width, bitmap.height).toFloat() * zoom
                        val drawWidth = (bitmap.width * scale).toInt().coerceAtLeast(1)
                        val drawHeight = (bitmap.height * scale).toInt().coerceAtLeast(1)
                        val safe = HomeHeaderCropPolicy.clampOffset(
                            bitmap.width.toFloat(), bitmap.height.toFloat(), size.minDimension,
                            zoom, offsetX, offsetY
                        )
                        drawImage(
                            bitmap.asImageBitmap(),
                            dstOffset = androidx.compose.ui.unit.IntOffset(
                                ((size.width - drawWidth) / 2f + safe.x).toInt(),
                                ((size.height - drawHeight) / 2f + safe.y).toInt()
                            ),
                            dstSize = androidx.compose.ui.unit.IntSize(drawWidth, drawHeight)
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("Drag to position • Pinch or use the slider to zoom", color = Color(0xFF5B6B82), fontSize = 12.sp)
                    Slider(
                        value = zoom, onValueChange = { next ->
                            zoom = next.coerceIn(1f, 4f)
                            val safe = HomeHeaderCropPolicy.clampOffset(
                                bitmap.width.toFloat(), bitmap.height.toFloat(), frameSizePx,
                                zoom, offsetX, offsetY
                            )
                            offsetX = safe.x
                            offsetY = safe.y
                        }, valueRange = 1f..4f
                    )
                }
                if (errorMessage != null) Text(errorMessage, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onCancel) { Text("Cancel") }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = {
                        val image = bitmap ?: return@Button
                        onSave(HomeHeaderCropPolicy.cropRect(
                            image.width, image.height, zoom, offsetX, offsetY, frameSizePx.coerceAtLeast(1f)
                        ))
                    }, enabled = bitmap != null && frameSizePx > 1f) { Text("Save") }
                }
            }
        }
    }
}
