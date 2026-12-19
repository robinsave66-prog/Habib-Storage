package com.habib.storage.vault.security

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.SecureRandom

/**
 * Versioned Argon2id vault key derivation.
 *
 * The supported cost profile is intentionally fixed in v1. Parameters read from
 * remote data must never be allowed to choose arbitrary CPU or memory costs.
 * The salt is public and must be stored with the encrypted vault header.
 */
data class VaultKdfHeader(
    val formatVersion: Int,
    val salt: ByteArray
) {
    init {
        require(formatVersion == CURRENT_FORMAT_VERSION) { "Unsupported vault KDF format." }
        require(salt.size == SALT_LENGTH_BYTES) { "Invalid vault salt length." }
    }

    fun copySalt(): ByteArray = salt.copyOf()

    companion object {
        const val CURRENT_FORMAT_VERSION = 1
        const val SALT_LENGTH_BYTES = 16
    }
}

/**
 * Derives a 256-bit key from the user's vault passphrase.
 *
 * This class does not persist the passphrase or derived key. Callers own the
 * returned key bytes and must clear them when the vault is locked.
 */
class VaultKeyDerivation(
    private val secureRandom: SecureRandom = SecureRandom()
) {
    fun createHeader(): VaultKdfHeader {
        val salt = ByteArray(VaultKdfHeader.SALT_LENGTH_BYTES)
        secureRandom.nextBytes(salt)
        return VaultKdfHeader(VaultKdfHeader.CURRENT_FORMAT_VERSION, salt)
    }

    fun deriveKey(passphrase: CharArray, header: VaultKdfHeader): ByteArray {
        require(passphrase.isNotEmpty()) { "Vault passphrase must not be empty." }
        require(passphrase.size >= MIN_PASSPHRASE_CHARACTERS) {
            "Vault passphrase must contain at least $MIN_PASSPHRASE_CHARACTERS characters."
        }
        // Re-validate at the trust boundary in case a mutable salt array was changed.
        require(header.salt.size == VaultKdfHeader.SALT_LENGTH_BYTES) { "Invalid vault salt length." }

        val output = ByteArray(KEY_LENGTH_BYTES)
        val saltCopy = header.salt.copyOf()
        var parameters: Argon2Parameters? = null
        try {
            val builtParameters = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withSalt(saltCopy)
                .withIterations(ITERATIONS)
                .withMemoryAsKB(MEMORY_KIB)
                .withParallelism(PARALLELISM)
                .build()
            parameters = builtParameters
            Argon2BytesGenerator().apply { init(builtParameters) }
                .generateBytes(passphrase, output)
            return output
        } catch (error: Exception) {
            output.fill(0)
            throw IllegalStateException("Vault key derivation failed.", error)
        } finally {
            parameters?.clear()
            saltCopy.fill(0)
        }
    }

    companion object {
        const val MIN_PASSPHRASE_CHARACTERS = 6
        const val KEY_LENGTH_BYTES = 32
        const val ITERATIONS = 3
        const val MEMORY_KIB = 65_536
        const val PARALLELISM = 1
    }
}
