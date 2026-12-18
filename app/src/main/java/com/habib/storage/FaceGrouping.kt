package com.habib.storage

import android.content.Context
import android.net.Uri
import android.content.SharedPreferences
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * On-device face detection only. ML Kit does not identify a person across separate
 * photos; people groups are therefore user-labelled and never inferred as identities.
 */
class OnDeviceFaceDetection(context: Context) {
    private val appContext = context.applicationContext

    suspend fun countFaces(uri: Uri): Int = suspendCancellableCoroutine { continuation ->
        val detector = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .enableTracking()
                .build()
        )
        val completed = AtomicBoolean(false)
        try {
            val image = InputImage.fromFilePath(appContext, uri)
            detector.process(image)
                .addOnSuccessListener { faces ->
                    if (completed.compareAndSet(false, true) && continuation.isActive) {
                        continuation.resume(faces.size)
                    }
                }
                .addOnFailureListener { error ->
                    if (completed.compareAndSet(false, true) && continuation.isActive) {
                        continuation.resumeWithException(error)
                    }
                }
                .addOnCompleteListener { detector.close() }
        } catch (error: Exception) {
            detector.close()
            if (completed.compareAndSet(false, true) && continuation.isActive) {
                continuation.resumeWithException(error)
            }
        }
        continuation.invokeOnCancellation {
            detector.close()
        }
    }
}

/** Local-only labels that let the user organize selected photos into people groups. */
class FaceGroupStore(context: Context) {
    private val preferences: SharedPreferences = context.applicationContext
        .getSharedPreferences("habib_storage_face_groups_v1", Context.MODE_PRIVATE)

    @Synchronized
    fun getGroup(uri: Uri): String =
        runCatching {
            val encoded = preferences.getString(KEY_GROUPS, "{}") ?: "{}"
            JSONObject(encoded).optString(uri.toString(), "")
        }.getOrDefault("")

    @Synchronized
    fun setGroup(uri: Uri, label: String) {
        val encoded = preferences.getString(KEY_GROUPS, "{}") ?: "{}"
        val groups = JSONObject(encoded)
        if (label.isBlank()) groups.remove(uri.toString())
        else groups.put(uri.toString(), label.trim().take(48))
        check(preferences.edit().putString(KEY_GROUPS, groups.toString()).commit()) {
            "Could not save the local face-group label."
        }
    }

    private companion object {
        const val KEY_GROUPS = "groups_v1"
    }
}
