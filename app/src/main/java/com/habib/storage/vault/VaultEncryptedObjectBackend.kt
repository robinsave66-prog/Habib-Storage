package com.habib.storage.vault

import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Storage boundary for opaque, already-encrypted Vault objects.
 *
 * Implementations must store ciphertext only. They must never receive plaintext
 * filenames or credentials. Each instance is scoped to exactly one Vault namespace
 * (Original OR Fake); callers must not share an instance across those namespaces.
 *
 * This contract is deliberately not wired into the active Vault pipeline yet.
 * The app-private File implementation remains authoritative until the import,
 * recovery, password-rotation, preview and backup paths have all been migrated.
 */
internal interface VaultEncryptedObjectBackend {

    data class ObjectInfo(
        val objectId: String,
        val encryptedSizeBytes: Long
    )

    /**
     * Atomically publishes a new encrypted object.
     *
     * [writeEncryptedBytes] is invoked with a backend-owned output stream.
     * If writing, flushing, verification, or publication fails, the implementation
     * must remove its temporary/partially-published object and preserve all existing
     * objects. An existing object ID must never be overwritten.
     */
    fun createEncryptedObject(
        objectId: String,
        writeEncryptedBytes: (OutputStream) -> Unit
    ): ObjectInfo

    /** Opens ciphertext only. The caller owns and must close the returned stream. */
    fun openEncryptedObject(objectId: String): InputStream

    /**
     * Deletes one ciphertext object. Callers may invoke this only after the
     * encrypted catalogue confirms that no live entry references the object.
     */
    fun deleteEncryptedObject(objectId: String): Boolean

    /** Lists only valid, opaque Vault object IDs in this backend's namespace. */
    fun listEncryptedObjects(): List<ObjectInfo>

    companion object {
        /** Shared strict ID validation for every backend implementation. */
        fun requireValidObjectId(objectId: String) {
            val canonical = try {
                UUID.fromString(objectId).toString()
            } catch (failure: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid encrypted Vault object ID.", failure)
            }
            require(canonical == objectId.lowercase()) {
                "Invalid encrypted Vault object ID."
            }
        }
    }
}
