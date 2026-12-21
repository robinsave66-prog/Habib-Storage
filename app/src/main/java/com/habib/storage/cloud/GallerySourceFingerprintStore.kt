package com.habib.storage.cloud

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/**
 * Device-bound HMAC for checking whether a Gallery URI still contains the exact
 * bytes that were imported. A plain content hash is never persisted.
 */
internal class GallerySourceFingerprintStore(context: Context) {
    private val resolver = context.applicationContext.contentResolver

    fun fingerprint(uri: Uri): String {
        val input = resolver.openInputStream(uri)
            ?: throw IOException("The Gallery file is no longer available for identity verification.")
        return consumeAndFingerprint(input) { stream ->
            val buffer = ByteArray(BUFFER_SIZE)
            try {
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (count > 0) Unit
                }
            } finally {
                buffer.fill(0)
            }
        }.second
    }

    fun <T> consumeAndFingerprint(
        source: InputStream,
        consume: (InputStream) -> T
    ): Pair<T, String> {
        val mac = newMac()
        val wrapped = object : FilterInputStream(source) {
            override fun read(): Int {
                val value = super.read()
                if (value >= 0) mac.update(value.toByte())
                return value
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = super.read(buffer, offset, length)
                if (count > 0) mac.update(buffer, offset, count)
                return count
            }
        }
        try {
            val result = consume(wrapped)
            val digest = mac.doFinal()
            return try {
                result to digest.toHex()
            } finally {
                digest.fill(0)
            }
        } finally {
            runCatching { wrapped.close() }
        }
    }

    fun <T> produceAndFingerprint(consume: (java.io.OutputStream) -> T): Pair<T, String> {
        val mac = newMac()
        val sink = object : java.io.OutputStream() {
            override fun write(value: Int) { mac.update(value.toByte()) }
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                mac.update(buffer, offset, length)
            }
        }
        val result = consume(sink)
        val digest = mac.doFinal()
        return try {
            result to digest.toHex()
        } finally {
            digest.fill(0)
        }
    }

    fun matches(expected: String, actual: String): Boolean {
        if (!isValid(expected) || !isValid(actual)) return false
        val expectedBytes = expected.hexToBytes()
        val actualBytes = actual.hexToBytes()
        return try {
            MessageDigest.isEqual(expectedBytes, actualBytes)
        } finally {
            expectedBytes.fill(0)
            actualBytes.fill(0)
        }
    }

    fun isValid(value: String): Boolean = value.matches(Regex("^[a-f0-9]{64}$"))

    private fun newMac(): Mac = Mac.getInstance("HmacSHA256").apply {
        init(getOrCreateKey())
    }

    private fun getOrCreateKey(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            ).setDigests(KeyProperties.DIGEST_SHA256).build()
        )
        return generator.generateKey()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.hexToBytes(): ByteArray =
        chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "habib_storage_gallery_source_hmac_v1"
        const val BUFFER_SIZE = 64 * 1024
    }
}
