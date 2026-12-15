package com.habib.storage.cloud

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Cloud password verifier and portable recovery-package manager.
 *
 * Only encrypted verifier/recovery envelopes are persisted. The Cloud password
 * is never written in plaintext. A 256-bit one-time recovery code encrypts an
 * envelope containing the Cloud password; users must keep the exported package
 * and recovery code separately. Losing either means the Cloud password cannot
 * be recovered from that package.
 */
class TelegramCloudPasswordManager(
    private val root: File,
    private val crypto: TelegramCloudFileCrypto = TelegramCloudFileCrypto(),
    private val random: SecureRandom = SecureRandom()
) {
    private val packageFile: File get() = File(root, PACKAGE_FILE)

    fun isConfigured(): Boolean = packageFile.isFile

    /**
     * Creates encrypted verifier and recovery envelopes in memory.
     * The returned package must be exported and safely stored before activation.
     */
    fun prepare(password: CharArray): PreparedTelegramCloudPassword {
        try {
            validatePassword(password)
            val recoveryBytes = ByteArray(RECOVERY_BYTES).also(random::nextBytes)
            val recoveryCode = recoveryBytes.toHex()
            recoveryBytes.fill(0)

            val verifier = ByteArrayOutputStream()
            crypto.encrypt(
                ByteArrayInputStream(VERIFIER_CHALLENGE),
                verifier,
                password.copyOf()
            )

            val passwordBytes = encodePassword(password)
            val recoveryEnvelope = ByteArrayOutputStream()
            try {
                crypto.encrypt(
                    ByteArrayInputStream(passwordBytes),
                    recoveryEnvelope,
                    recoveryCode.toCharArray()
                )
            } finally {
                passwordBytes.fill(0)
            }

            val encoded = encodePackage(verifier.toByteArray(), recoveryEnvelope.toByteArray())
            return PreparedTelegramCloudPassword(recoveryCode, encoded)
        } finally {
            password.fill('\u0000')
        }
    }

    /** Activates a setup only after the entered password matches its verifier. */
    fun activate(
        preparedPackage: ByteArray,
        password: CharArray
    ) {
        try {
            check(!packageFile.exists()) {
                "Cloud password is already configured. Use the recovery restore flow instead."
            }
            val parts = decodePackage(preparedPackage)
            checkPassword(parts.verifier, password)
            persist(preparedPackage)
        } finally {
            password.fill('\u0000')
        }
    }

    /** Imports a portable package or activates a prepared setup using its recovery code. */
    fun restore(portablePackage: ByteArray, recoveryCode: CharArray): CharArray {
        try {
            check(!packageFile.exists()) { "Cloud password is already configured on this device." }
            requireRecoveryCode(recoveryCode)
            val recovered = recoverPassword(decodePackage(portablePackage), recoveryCode)
            try {
                persist(portablePackage)
                return recovered
            } catch (failure: Exception) {
                recovered.fill('\u0000')
                throw failure
            }
        } finally {
            recoveryCode.fill('\u0000')
        }
    }

    /** Verifies an entered password against the authenticated encrypted challenge. */
    fun verify(password: CharArray): Boolean {
        try {
            if (!packageFile.isFile) return false
            val parts = decodePackage(packageFile.readBytes())
            return runCatching {
                checkPassword(parts.verifier, password)
                true
            }.getOrDefault(false)
        } catch (_: Exception) {
            return false
        } finally {
            password.fill('\u0000')
        }
    }

    /**
     * Decrypts the recovery envelope and returns the original Cloud password.
     * The supplied recovery code is consumed and cleared.
     */
    fun recover(recoveryCode: CharArray): CharArray {
        try {
            requireRecoveryCode(recoveryCode)
            check(packageFile.isFile) { "Cloud password recovery package is not available on this device." }
            val parts = decodePackage(packageFile.readBytes())
            return recoverPassword(parts, recoveryCode)
        } finally {
            recoveryCode.fill('\u0000')
        }
    }

    /** Returns the encrypted portable package; callers should export it via SAF. */
    fun exportRecoveryPackage(): ByteArray {
        check(packageFile.isFile) { "Cloud password has not been configured." }
        return packageFile.readBytes()
    }

    /**
     * Exports only the password-encrypted challenge for storage in the Telegram Cloud
     * channel. The recovery envelope and recovery code are never included in this marker.
     */
    fun exportRemoteVerifier(): ByteArray {
        check(packageFile.isFile) { "Cloud password has not been configured." }
        return decodePackage(packageFile.readBytes()).verifier.copyOf()
    }

    /**
     * Verifies a password against a verifier downloaded from Telegram. This does not
     * create or modify local recovery configuration; callers must persist the full
     * recovery package separately if they need cross-device password recovery.
     */
    fun verifyRemoteVerifier(verifier: ByteArray, password: CharArray): Boolean {
        try {
            require(verifier.isNotEmpty() && verifier.size <= MAX_PACKAGE_BYTES) {
                "Telegram Cloud password verifier is invalid."
            }
            checkPassword(verifier.copyOf(), password)
            return true
        } catch (_: Exception) {
            return false
        } finally {
            password.fill('\\u0000')
        }
    }

    private fun recoverPassword(parts: PackageParts, recoveryCode: CharArray): CharArray {
        val plaintext = WipingByteArrayOutputStream()
        try {
            crypto.decrypt(
                ByteArrayInputStream(parts.recoveryEnvelope),
                plaintext,
                recoveryCode.copyOf()
            )
            val recoveredBytes = plaintext.takeAndWipe()
            val recovered = try { decodePassword(recoveredBytes) } finally { recoveredBytes.fill(0) }
            try {
                checkPassword(parts.verifier, recovered)
                return recovered
            } catch (failure: Exception) {
                recovered.fill('\u0000')
                throw SecurityException("Recovery code is incorrect or the recovery package is damaged.", failure)
            }
        } catch (failure: Exception) {
            throw SecurityException("Recovery code is incorrect or the recovery package is damaged.", failure)
        } finally {
            plaintext.wipe()
        }
    }

    private fun checkPassword(verifier: ByteArray, password: CharArray) {
        val plaintext = WipingByteArrayOutputStream()
        try {
            crypto.decrypt(
                ByteArrayInputStream(verifier),
                plaintext,
                password.copyOf()
            )
            val actual = plaintext.takeAndWipe()
            try {
                if (!MessageDigest.isEqual(VERIFIER_CHALLENGE, actual)) {
                    throw SecurityException("Cloud password verification failed.")
                }
            } finally {
                actual.fill(0)
            }
        } catch (failure: Exception) {
            throw SecurityException("Incorrect Cloud Storage password.", failure)
        } finally {
            plaintext.wipe()
        }
    }

    private fun persist(bytes: ByteArray) {
        check(root.exists() || root.mkdirs()) { "Could not create Cloud password storage." }
        val temporary = File(root, "$PACKAGE_FILE.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            check(temporary.renameTo(packageFile)) {
                "Could not safely save the encrypted Cloud password package."
            }
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun validatePassword(password: CharArray) {
        require(password.size in MIN_PASSWORD_LENGTH..MAX_PASSWORD_LENGTH) {
            "Cloud Storage password must contain between 6 and 128 characters."
        }
    }

    private fun requireRecoveryCode(code: CharArray) {
        require(code.size == RECOVERY_CODE_LENGTH && code.all {
            it in '0'..'9' || it in 'A'..'F'
        }) { "Enter the 64-character Cloud recovery code." }
    }

    private fun encodePassword(password: CharArray): ByteArray {
        val buffer = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(CharBuffer.wrap(password))
        return ByteArray(buffer.remaining()).also(buffer::get)
    }

    private fun decodePassword(bytes: ByteArray): CharArray {
        val buffer = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
        return CharArray(buffer.remaining()) { buffer.get() }
    }

    private fun encodePackage(verifier: ByteArray, recoveryEnvelope: ByteArray): ByteArray {
        require(verifier.isNotEmpty() && recoveryEnvelope.isNotEmpty())
        require(verifier.size <= MAX_COMPONENT_BYTES && recoveryEnvelope.size <= MAX_COMPONENT_BYTES)
        return ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.write(MAGIC)
                output.writeInt(FORMAT_VERSION)
                output.writeInt(verifier.size)
                output.write(verifier)
                output.writeInt(recoveryEnvelope.size)
                output.write(recoveryEnvelope)
            }
            bytes.toByteArray()
        }
    }

    private fun decodePackage(bytes: ByteArray): PackageParts {
        require(bytes.size in (MAGIC.size + 12)..MAX_PACKAGE_BYTES) {
            "Cloud password recovery package is invalid."
        }
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val magic = ByteArray(MAGIC.size)
            input.readFully(magic)
            require(magic.contentEquals(MAGIC) && input.readInt() == FORMAT_VERSION) {
                "Unsupported Cloud password recovery package."
            }
            val verifierSize = input.readInt()
            require(verifierSize in 1..MAX_COMPONENT_BYTES && verifierSize <= input.available()) {
                "Cloud password verifier is invalid."
            }
            val verifier = ByteArray(verifierSize)
            input.readFully(verifier)
            val envelopeSize = input.readInt()
            require(envelopeSize in 1..MAX_COMPONENT_BYTES && envelopeSize == input.available()) {
                "Cloud password recovery envelope is invalid."
            }
            val envelope = ByteArray(envelopeSize)
            input.readFully(envelope)
            return PackageParts(verifier, envelope)
        }
    }

    private class WipingByteArrayOutputStream : ByteArrayOutputStream() {
        fun takeAndWipe(): ByteArray = toByteArray().also { wipe() }
        fun wipe() {
            buf.fill(0)
            reset()
        }
    }

    private data class PackageParts(val verifier: ByteArray, val recoveryEnvelope: ByteArray)

    companion object {
        private const val PACKAGE_FILE = "telegram_cloud_password_v1.bin"
        private const val FORMAT_VERSION = 1
        private const val MIN_PASSWORD_LENGTH = 6
        private const val MAX_PASSWORD_LENGTH = 128
        private const val RECOVERY_BYTES = 32
        private const val RECOVERY_CODE_LENGTH = RECOVERY_BYTES * 2
        private const val MAX_COMPONENT_BYTES = 128 * 1024
        private const val MAX_PACKAGE_BYTES = MAX_COMPONENT_BYTES * 2 + 128
        private val MAGIC = "HABCLOUDPW1".toByteArray(Charsets.US_ASCII)
        private val VERIFIER_CHALLENGE =
            "Habib Storage Telegram Cloud password verification v1".toByteArray(Charsets.US_ASCII)

        private fun ByteArray.toHex(): String = joinToString("") {
            "%02X".format(java.util.Locale.US, it.toInt() and 0xFF)
        }
    }
}

data class PreparedTelegramCloudPassword(
    val recoveryCode: String,
    val portablePackage: ByteArray
)
