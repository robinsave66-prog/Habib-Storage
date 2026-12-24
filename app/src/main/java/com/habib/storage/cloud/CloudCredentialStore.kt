package com.habib.storage.cloud

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores provider access/refresh tokens encrypted with an Android Keystore AES key.
 *
 * Credential files live under noBackupFilesDir: Android backup/restore must not
 * copy ciphertext without its non-exportable Keystore key. After device migration
 * the provider should request sign-in again.
 */
class CloudCredentialStore internal constructor(
    context: Context,
    private val keyProvider: CloudCredentialKeyProvider
) {
    constructor(context: Context) : this(
        context.applicationContext,
        AndroidKeystoreCloudCredentialKeyProvider()
    )

    private val directory = File(context.applicationContext.noBackupFilesDir, DIRECTORY_NAME)

    @Synchronized
    fun save(accountId: String, credential: ByteArray) {
        validateAccountId(accountId)
        require(credential.isNotEmpty()) { "Credential must not be empty." }
        check(directory.exists() || directory.mkdirs()) { "Could not create secure credential storage." }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider.getOrCreateKey())
        cipher.updateAAD(accountId.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(credential)
        val record = byteArrayOf(RECORD_VERSION) + cipher.iv + encrypted

        val destination = fileFor(accountId)
        val temporary = File(directory, "${destination.name}.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(record)
                output.fd.sync()
            }
            check(temporary.renameTo(destination)) { "Could not safely save encrypted credential." }
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    @Synchronized
    fun get(accountId: String): ByteArray? {
        validateAccountId(accountId)
        val source = fileFor(accountId)
        if (!source.isFile) return null

        return try {
            val record = source.readBytes()
            require(record.size > IV_LENGTH + 1 && record[0] == RECORD_VERSION) {
                "Encrypted credential record is invalid."
            }
            val iv = record.copyOfRange(1, 1 + IV_LENGTH)
            val encrypted = record.copyOfRange(1 + IV_LENGTH, record.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider.getOrCreateKey(), GCMParameterSpec(TAG_LENGTH_BITS, iv))
            cipher.updateAAD(accountId.toByteArray(Charsets.UTF_8))
            cipher.doFinal(encrypted)
        } catch (error: Exception) {
            throw IllegalStateException("Could not decrypt the saved credential for this account.", error)
        }
    }

    @Synchronized
    fun remove(accountId: String): Boolean {
        validateAccountId(accountId)
        val source = fileFor(accountId)
        return !source.exists() || source.delete()
    }

    private fun fileFor(accountId: String): File {
        val encodedId = Base64.encodeToString(
            accountId.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        return File(directory, "$encodedId.credential")
    }

    private fun validateAccountId(accountId: String) {
        require(accountId.isNotBlank()) { "Account id must not be blank." }
    }

    private companion object {
        const val DIRECTORY_NAME = "cloud_credentials_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val RECORD_VERSION: Byte = 1
        const val IV_LENGTH = 12
        const val TAG_LENGTH_BITS = 128
    }
}

internal interface CloudCredentialKeyProvider {
    fun getOrCreateKey(): SecretKey
}

private class AndroidKeystoreCloudCredentialKeyProvider : CloudCredentialKeyProvider {
    override fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "habib_storage_cloud_credentials_aes_v1"
    }
}
