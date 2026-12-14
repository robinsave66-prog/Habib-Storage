package com.habib.storage.vault

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Persistence boundary for an already-encrypted Vault catalogue.
 *
 * The contract deliberately accepts and returns ciphertext only. Encryption,
 * authentication, catalogue decoding, and writer serialization remain the
 * responsibility of the existing Vault layers.
 */
internal interface EncryptedVaultCatalogStorage {
    /** Returns the committed ciphertext, or null when this namespace is not initialized. */
    fun readCommitted(maxBytes: Int): ByteArray?

    /** Replaces the committed ciphertext using the storage implementation's publication strategy. */
    fun writeAtomically(encryptedBytes: ByteArray)
}

/**
 * File-backed implementation matching the existing catalogue store's disk protocol:
 * same-directory temporary file, fd.sync(), atomic move where supported, and the
 * same replacement fallback. The caller must hold the existing per-catalogue lock
 * for the complete read/modify/write transaction.
 */
internal class FileEncryptedVaultCatalogStorage(
    private val catalogFile: File
) : EncryptedVaultCatalogStorage {

    override fun readCommitted(maxBytes: Int): ByteArray? {
        require(maxBytes > 0) { "Maximum catalogue size must be positive." }
        if (!catalogFile.isFile) return null

        val length = Files.size(catalogFile.toPath())
        if (length > maxBytes.toLong()) {
            throw IOException("Vault catalogue exceeds the supported size.")
        }

        val bytes = catalogFile.readBytes()
        if (bytes.size > maxBytes) {
            bytes.fill(0)
            throw IOException("Vault catalogue exceeds the supported size.")
        }
        return bytes
    }

    override fun writeAtomically(encryptedBytes: ByteArray) {
        require(encryptedBytes.isNotEmpty()) { "Encrypted catalogue must not be empty." }

        val parent = catalogFile.absoluteFile.parentFile
            ?: throw IOException("Catalogue directory is unavailable.")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("Could not create the Vault catalogue directory.")
        }
        if (!parent.isDirectory) {
            throw IOException("Catalogue parent is not a directory.")
        }

        val temporaryFile = File(parent, catalogFile.name + ".tmp")
        try {
            FileOutputStream(temporaryFile).use { output ->
                output.write(encryptedBytes)
                output.fd.sync()
            }
            try {
                Files.move(
                    temporaryFile.toPath(),
                    catalogFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(
                    temporaryFile.toPath(),
                    catalogFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } finally {
            if (temporaryFile.exists()) temporaryFile.delete()
        }
    }
}
