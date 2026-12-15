package com.habib.storage.cloud

import com.habib.storage.vault.VaultFileCrypto
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.security.GeneralSecurityException

/**
 * Telegram Cloud file encryption boundary.
 *
 * Cloud files have their own outer format marker and a Cloud-specific password
 * domain. The existing streaming AES-256-GCM/Argon2id primitive is reused, but
 * the Cloud domain prefix ensures that the same text password derives a
 * different key from the Private Vault domain. Vault files and catalogs are
 * not read or modified here.
 *
 * The caller owns the streams. The supplied password is cleared on return.
 */
class TelegramCloudFileCrypto(
    private val fileCrypto: VaultFileCrypto = VaultFileCrypto()
) {
    fun encrypt(input: InputStream, output: OutputStream, password: CharArray) {
        var cloudPassword: CharArray? = null
        try {
            validatePassword(password)
            cloudPassword = domainSeparatedPassword(password)
            DataOutputStream(output).apply {
                write(MAGIC)
                flush()
            }
            fileCrypto.encrypt(input, output, cloudPassword)
        } finally {
            cloudPassword?.fill('\u0000')
            password.fill('\u0000')
        }
    }

    fun decrypt(input: InputStream, output: OutputStream, password: CharArray) {
        var cloudPassword: CharArray? = null
        try {
            validatePassword(password)
            // New Cloud files have a domain-specific marker. Older Cloud uploads
            // used the original streaming container directly; keep them readable
            // without weakening the new format's Cloud-specific key derivation.
            val replay = PushbackInputStream(input, MAGIC.size)
            val header = ByteArray(MAGIC.size)
            var headerBytesRead = 0
            try {
                while (headerBytesRead < header.size) {
                    val count = replay.read(header, headerBytesRead, header.size - headerBytesRead)
                    if (count < 0) break
                    headerBytesRead += count
                }
                if (headerBytesRead == MAGIC.size && header.contentEquals(MAGIC)) {
                    cloudPassword = domainSeparatedPassword(password)
                    fileCrypto.decrypt(replay, output, cloudPassword)
                } else {
                    if (headerBytesRead > 0) replay.unread(header, 0, headerBytesRead)
                    // Legacy objects remain encrypted and authenticated by the same
                    // streaming AES-GCM format and the passphrase used at upload time.
                    fileCrypto.decrypt(replay, output, password)
                }
            } finally {
                header.fill(0)
            }
        } finally {
            cloudPassword?.fill('\u0000')
            password.fill('\u0000')
        }
    }

    private fun validatePassword(password: CharArray) {
        require(password.size in MIN_PASSWORD_LENGTH..MAX_PASSWORD_LENGTH) {
            "Cloud Storage password must contain between 6 and 128 characters."
        }
    }

    private fun domainSeparatedPassword(password: CharArray): CharArray {
        val prefix = PASSWORD_DOMAIN.toCharArray()
        return CharArray(prefix.size + password.size).also { result ->
            prefix.copyInto(result)
            password.copyInto(result, prefix.size)
            prefix.fill('\u0000')
        }
    }

    companion object {
        private val MAGIC = "HABCLOUD1".toByteArray(Charsets.US_ASCII)
        private const val PASSWORD_DOMAIN = "HabibStorage/TelegramCloud/v1:"
        private const val MIN_PASSWORD_LENGTH = 6
        private const val MAX_PASSWORD_LENGTH = 128
    }
}
