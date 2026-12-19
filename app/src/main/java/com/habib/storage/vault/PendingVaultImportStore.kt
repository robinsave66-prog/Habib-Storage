package com.habib.storage.vault

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.DataInputStream
import java.io.EOFException
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Holds gallery-to-Vault transfers while the password-protected Vault catalogue is locked.
 *
 * Pending media is encrypted immediately with a non-exportable, device-bound Android Keystore
 * AES-GCM key. The pending queue is app-private and excluded from Android backup. On the next
 * successful Vault unlock, callers import each authenticated stream into the normal password-
 * protected Vault pipeline; an item is deleted from this queue only after that import succeeds.
 */
class PendingVaultImportStore(context: Context) {
    private val appContext = context.applicationContext
    private val directory = File(appContext.noBackupFilesDir, DIRECTORY)

    data class PendingMetadata(
        val displayName: String,
        val mimeType: String?,
        val folder: String,
        val sourceUri: String? = null
    )

    fun enqueue(
        source: InputStream,
        displayName: String,
        mimeType: String?,
        folder: String,
        sourceUri: String? = null
    ): String {
        require(displayName.isNotBlank())
        require(folder in setOf(PICTURES_FOLDER, VIDEOS_FOLDER, AUDIO_FOLDER, PHOTOS_FOLDER))
        require(mimeType == null || mimeType.isNotBlank())
        require(sourceUri == null || sourceUri.isNotBlank())
        val id = UUID.randomUUID().toString()
        ensureDirectory()
        val target = pendingFile(id)
        val temporary = File(directory, ".$id.tmp")
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                // Let Android Keystore generate the randomized IV; supplying one is forbidden
                // when randomizedEncryptionRequired is enabled for this key.
                init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            }
            val nonce = cipher.iv ?: throw IOException("Android Keystore did not generate a Vault transfer IV.")
            check(nonce.size == NONCE_BYTES) { "Android Keystore generated an invalid Vault transfer IV." }
            FileOutputStream(temporary).use { fileOutput ->
                fileOutput.write(nonce)
                val cipherOutput = CipherOutputStream(NonClosingOutputStream(fileOutput), cipher)
                DataOutputStream(cipherOutput).use { encrypted ->
                    encrypted.writeUTF(displayName.take(MAX_METADATA_CHARS))
                    encrypted.writeBoolean(mimeType != null)
                    if (mimeType != null) encrypted.writeUTF(mimeType.take(MAX_METADATA_CHARS))
                    encrypted.writeUTF(folder)
                    encrypted.writeBoolean(sourceUri != null)
                    if (sourceUri != null) encrypted.writeUTF(sourceUri.take(MAX_METADATA_CHARS))
                    source.use { it.copyTo(encrypted, BUFFER_SIZE) }
                }
                fileOutput.fd.sync()
            }
            if (!temporary.renameTo(target)) throw IOException("Unable to publish encrypted Vault transfer.")
            return id
        } catch (failure: Exception) {
            temporary.delete()
            target.delete()
            throw failure
        } finally {
            runCatching { source.close() }
        }
    }

    /** Imports every queued item. Failed items remain encrypted for a later retry. */
    fun importAll(
        importOne: (InputStream, PendingMetadata) -> Unit,
        onImported: (PendingMetadata) -> Unit = {}
    ): Int {
        ensureDirectory()
        var imported = 0
        directory.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(EXTENSION) }
            .sortedBy { it.name }
            .forEach { file ->
                // A malformed or unauthenticated queue item is retained for inspection/retry,
                // but it must not prevent later independent transfers from being imported.
                try {
                    val id = file.name.removeSuffix(EXTENSION)
                    pendingFile(id) // validates the UUID and canonical parent
                    val metadata = FileInputStream(file).use { encryptedFile ->
                        val nonce = ByteArray(NONCE_BYTES)
                        DataInputStream(encryptedFile).readFully(nonce)
                        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                            init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, nonce))
                        }
                        nonce.fill(0)
                        val decrypted = CipherInputStream(encryptedFile, cipher)
                        val metadataInput = DataInputStream(decrypted)
                        val displayName = metadataInput.readUTF()
                        val mimeType = if (metadataInput.readBoolean()) metadataInput.readUTF() else null
                        val folder = metadataInput.readUTF()
                        val sourceUri = try {
                            if (metadataInput.readBoolean()) metadataInput.readUTF() else null
                        } catch (_: EOFException) {
                            // Existing encrypted queue items predate source-URI tracking.
                            null
                        }
                        val parsed = PendingMetadata(displayName, mimeType, folder, sourceUri)
                        require(parsed.folder in setOf(PICTURES_FOLDER, VIDEOS_FOLDER, AUDIO_FOLDER, PHOTOS_FOLDER)) {
                            "Invalid pending Vault destination."
                        }
                        // importOne consumes this stream fully; GCM authentication is checked at EOF.
                        importOne(metadataInput, parsed)
                        parsed
                    }
                    if (!file.delete()) throw IOException("Imported Vault item could not be removed from the pending queue.")
                    onImported(metadata)
                    imported++
                } catch (_: Exception) {
                    // Keep this encrypted item. Continue processing the remaining queue.
                }
            }
        return imported
    }

    fun pendingCount(): Int {
        ensureDirectory()
        return directory.listFiles().orEmpty().count { it.isFile && it.name.endsWith(EXTENSION) }
    }

    private fun ensureDirectory() {
        if (!directory.exists() && !directory.mkdirs()) throw IOException("Unable to create private Vault transfer queue.")
        if (!directory.isDirectory || java.nio.file.Files.isSymbolicLink(directory.toPath()) ||
            directory.canonicalFile.parentFile != appContext.noBackupFilesDir.canonicalFile) {
            throw IOException("Unsafe private Vault transfer queue.")
        }
    }

    private fun pendingFile(id: String): File {
        val canonical = UUID.fromString(id).toString()
        require(canonical == id.lowercase()) { "Invalid pending Vault transfer ID." }
        return File(directory, "$canonical$EXTENSION").also {
            require(it.canonicalFile.parentFile == directory.canonicalFile) { "Pending Vault path escaped private storage." }
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private class NonClosingOutputStream(output: FileOutputStream) : FilterOutputStream(output) {
        override fun close() { flush() }
    }

    companion object {
        const val PICTURES_FOLDER = "Pictures"
        const val PHOTOS_FOLDER = "Photos" // Legacy queued transfers remain readable.
        const val VIDEOS_FOLDER = "Videos"
        const val AUDIO_FOLDER = "Audio"
        private const val DIRECTORY = "pending_vault_imports"
        private const val EXTENSION = ".pending"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "habib-storage-vault-pending-import-v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_METADATA_CHARS = 10_000
    }
}
