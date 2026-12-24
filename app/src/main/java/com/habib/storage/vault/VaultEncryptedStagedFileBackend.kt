package com.habib.storage.vault

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * App-private implementation of the opaque encrypted-object contract.
 *
 * This is intentionally separate from VaultEncryptedStagedFileStore: the latter
 * also owns encryption, password authentication and plaintext-size accounting.
 * This backend accepts ciphertext only and is not wired into the active pipeline.
 */
internal class VaultEncryptedStagedFileBackend(
    private val privateDirectory: File
) : VaultEncryptedObjectBackend {

    @Synchronized
    override fun createEncryptedObject(
        objectId: String,
        writeEncryptedBytes: (java.io.OutputStream) -> Unit
    ): VaultEncryptedObjectBackend.ObjectInfo {
        VaultEncryptedObjectBackend.requireValidObjectId(objectId)
        var temporary: File? = null
        var published: File? = null
        try {
            ensureSafeDirectory()
            val destination = objectFile(objectId)
            temporary = File(privateDirectory, ".$objectId.pending")
            if (destination.exists() || temporary.exists()) {
                throw IOException("Vault object ID collision.")
            }

            FileOutputStream(temporary).use { output ->
                writeEncryptedBytes(output)
                output.flush()
                output.fd.sync()
            }
            val size = temporary.length()
            require(size > 0L) { "Encrypted Vault object cannot be empty." }

            // The directory is app-private. Synchronization serializes publication
            // through this backend instance; no replace option is ever requested.
            if (destination.exists()) throw IOException("Vault object ID collision.")
            try {
                Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (failure: java.nio.file.AtomicMoveNotSupportedException) {
                throw IOException("Atomic Vault object publication is unavailable.", failure)
            }
            published = destination
            temporary = null
            return VaultEncryptedObjectBackend.ObjectInfo(objectId, size)
        } catch (failure: Exception) {
            temporary?.delete()
            published?.delete()
            throw failure
        }
    }

    override fun openEncryptedObject(objectId: String): InputStream {
        val file = objectFile(objectId)
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) {
            throw IOException("Encrypted Vault object was not found or is unsafe.")
        }
        return FileInputStream(file)
    }

    @Synchronized
    override fun deleteEncryptedObject(objectId: String): Boolean {
        val file = objectFile(objectId)
        if (!file.exists()) return false
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) {
            throw IOException("Unsafe Vault object path.")
        }
        if (!file.delete()) throw IOException("Unable to delete encrypted Vault object.")
        return true
    }

    override fun listEncryptedObjects(): List<VaultEncryptedObjectBackend.ObjectInfo> {
        ensureSafeDirectory()
        return privateDirectory.listFiles().orEmpty()
            .filter { it.name.endsWith(SUFFIX) }
            .map { file ->
                if (!file.isFile || Files.isSymbolicLink(file.toPath())) {
                    throw IOException("Unsafe encrypted Vault object found.")
                }
                val objectId = file.name.removeSuffix(SUFFIX)
                VaultEncryptedObjectBackend.requireValidObjectId(objectId)
                VaultEncryptedObjectBackend.ObjectInfo(objectId, file.length())
            }
            .sortedBy { it.objectId }
    }

    private fun ensureSafeDirectory() {
        if (!privateDirectory.exists() && !privateDirectory.mkdirs()) {
            throw IOException("Unable to create private Vault directory.")
        }
        if (!privateDirectory.isDirectory || Files.isSymbolicLink(privateDirectory.toPath())) {
            throw IOException("Vault storage location is not a safe directory.")
        }
    }

    private fun objectFile(objectId: String): File {
        VaultEncryptedObjectBackend.requireValidObjectId(objectId)
        val file = File(privateDirectory, "$objectId$SUFFIX")
        require(file.canonicalFile.parentFile == privateDirectory.canonicalFile) {
            "Vault object path escapes private storage."
        }
        return file
    }

    private companion object {
        const val SUFFIX = ".vault"
    }
}
