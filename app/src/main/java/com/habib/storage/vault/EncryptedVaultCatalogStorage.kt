package com.habib.storage.vault

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Persistence boundary for an already-encrypted Vault catalogue.
 *
 * Streams contain ciphertext only. Encryption, authentication, catalogue decoding,
 * and writer serialization remain the responsibility of the existing Vault layers.
 */
internal interface EncryptedVaultCatalogStorage {
    /** Opens the committed ciphertext, or returns null when this namespace is not initialized. */
    fun openCommitted(maxBytes: Int): InputStream?

    /** Publishes a complete ciphertext stream using the implementation's commit protocol. */
    fun writeAtomically(writeEncrypted: (OutputStream) -> Unit)
}

/**
 * File-backed implementation matching the existing disk protocol: same-directory
 * temporary file, fd.sync(), atomic move where supported, and replacement fallback.
 * The caller must hold the existing per-catalogue lock for the full transaction.
 */
internal class FileEncryptedVaultCatalogStorage(
    private val catalogFile: File
) : EncryptedVaultCatalogStorage {

    override fun openCommitted(maxBytes: Int): InputStream? {
        require(maxBytes > 0) { "Maximum catalogue size must be positive." }
        if (!catalogFile.isFile) return null

        if (Files.size(catalogFile.toPath()) > maxBytes.toLong()) {
            throw IOException("Vault catalogue exceeds the supported size.")
        }
        return SizeLimitedInputStream(FileInputStream(catalogFile), maxBytes)
    }

    override fun writeAtomically(writeEncrypted: (OutputStream) -> Unit) {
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
                writeEncrypted(output)
                output.flush()
                output.fd.sync()
            }
            if (!temporaryFile.isFile || temporaryFile.length() <= 0L) {
                throw IOException("Encrypted catalogue output is empty.")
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

    private class SizeLimitedInputStream(
        input: InputStream,
        private val maxBytes: Int
    ) : FilterInputStream(input) {
        private var bytesRead = 0L

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) {
                bytesRead++
                if (bytesRead > maxBytes.toLong()) {
                    throw IOException("Vault catalogue exceeds the supported size.")
                }
            }
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val remaining = maxBytes.toLong() - bytesRead
            if (remaining <= 0L) {
                val extra = super.read()
                if (extra < 0) return -1
                throw IOException("Vault catalogue exceeds the supported size.")
            }
            val count = super.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
            if (count > 0) bytesRead += count
            return count
        }
    }
}
