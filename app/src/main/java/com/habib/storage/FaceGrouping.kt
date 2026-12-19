package com.habib.storage

import android.content.Context
import android.net.Uri
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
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

/**
 * Face labels and selected-photo URIs are stored as one AES-GCM encrypted payload.
 * The non-exportable AES key is protected by Android Keystore. Legacy plaintext
 * labels are migrated only after the encrypted payload has been committed.
 */
class FaceGroupStore(context: Context) {
    private val appContext = context.applicationContext
    private val preferences: SharedPreferences = appContext.getSharedPreferences("habib_storage_face_groups_secure_v2", Context.MODE_PRIVATE)
    private val legacyPreferences = appContext.getSharedPreferences("habib_storage_face_groups_v1", Context.MODE_PRIVATE)

    @Synchronized
    fun getGroup(uri: Uri): String = readPayload().optJSONObject("groups")?.optString(uri.toString(), "").orEmpty()

    @Synchronized
    fun setGroup(uri: Uri, label: String) {
        val payload = readPayload()
        val groups = payload.optJSONObject("groups") ?: JSONObject()
        if (label.isBlank()) groups.remove(uri.toString()) else groups.put(uri.toString(), label.trim().take(48))
        payload.put("groups", groups)
        writePayload(payload)
    }

    @Synchronized
    fun getSelectedUris(): List<String> {
        val selected = readPayload().optJSONArray("selectedUris") ?: return emptyList()
        return buildList {
            for (index in 0 until selected.length()) selected.optString(index).takeIf { it.isNotBlank() }?.let(::add)
        }.distinct()
    }

    @Synchronized
    fun setSelectedUris(uris: List<String>) {
        val payload = readPayload()
        val selected = org.json.JSONArray()
        uris.map(String::trim).filter(String::isNotBlank).distinct().forEach(selected::put)
        payload.put("selectedUris", selected)
        writePayload(payload)
    }

    @Synchronized
    fun getFaceCount(uri: Uri): Int? {
        val result = readPayload().optJSONObject("scanResults")?.optJSONObject(uri.toString()) ?: return null
        return if (result.has("faceCount") && !result.isNull("faceCount")) result.optInt("faceCount") else null
    }

    @Synchronized
    fun getScanError(uri: Uri): String? {
        return readPayload().optJSONObject("scanResults")
            ?.optJSONObject(uri.toString())
            ?.optString("error")
            ?.takeIf { it.isNotBlank() }
    }

    @Synchronized
    fun setScanResult(uri: Uri, faceCount: Int?, error: String? = null) {
        val payload = readPayload()
        val results = payload.optJSONObject("scanResults") ?: JSONObject()
        val result = JSONObject()
        result.put("faceCount", faceCount ?: org.json.JSONObject.NULL)
        result.put("error", error ?: org.json.JSONObject.NULL)
        results.put(uri.toString(), result)
        payload.put("scanResults", results)
        writePayload(payload)
    }

    private fun readPayload(): JSONObject {
        val encrypted = preferences.getString(KEY_ENCRYPTED_PAYLOAD, null)
        if (encrypted != null) {
            return JSONObject(String(decrypt(Base64.decode(encrypted, Base64.NO_WRAP)), Charsets.UTF_8))
        }
        val legacyGroups = runCatching { JSONObject(legacyPreferences.getString(KEY_LEGACY_GROUPS, "{}") ?: "{}") }
            .getOrElse { JSONObject() }
        val payload = JSONObject().put("groups", legacyGroups).put("selectedUris", org.json.JSONArray())
        if (legacyPreferences.contains(KEY_LEGACY_GROUPS)) {
            writePayload(payload)
            check(legacyPreferences.edit().remove(KEY_LEGACY_GROUPS).commit()) { "Could not finish secure face-label migration." }
        }
        return payload
    }

    private fun writePayload(payload: JSONObject) {
        val encoded = Base64.encodeToString(encrypt(payload.toString().toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        check(preferences.edit().putString(KEY_ENCRYPTED_PAYLOAD, encoded).commit()) { "Could not securely save face-group data." }
    }

    private fun encrypt(plainText: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        return cipher.iv + cipher.doFinal(plainText)
    }

    private fun decrypt(payload: ByteArray): ByteArray {
        require(payload.size > GCM_IV_LENGTH_BYTES) { "Saved face-group data is invalid." }
        val iv = payload.copyOfRange(0, GCM_IV_LENGTH_BYTES)
        val encrypted = payload.copyOfRange(GCM_IV_LENGTH_BYTES, payload.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
        return cipher.doFinal(encrypted)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .setKeySize(256)
            .build())
        return generator.generateKey()
    }

    private companion object {
        const val KEY_ENCRYPTED_PAYLOAD = "encrypted_payload_v2"
        const val KEY_LEGACY_GROUPS = "groups_v1"
        const val KEY_ALIAS = "habib_storage_face_groups_aes_v2"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_LENGTH_BYTES = 12
        const val GCM_TAG_LENGTH_BITS = 128
    }
}
