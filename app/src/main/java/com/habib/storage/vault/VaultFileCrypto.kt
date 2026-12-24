package com.habib.storage.vault

import com.habib.storage.vault.security.VaultKeyDerivation
import com.habib.storage.vault.security.VaultKdfHeader
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.AEADBadTagException
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Versioned streaming encrypted-file container.
 *
 * A fresh random DEK encrypts every file. The DEK is wrapped by an Argon2id
 * passphrase-derived key. Each chunk uses AES-256-GCM with a unique nonce and
 * authenticated file/chunk context. Callers should decrypt into a temporary
 * file and publish it only after this method returns successfully.
 *
 * The caller owns and must clear the supplied passphrase. Streams are flushed
 * but not closed by this class.
 */
class VaultFileCrypto(
    private val keyDerivation: VaultKeyDerivation = VaultKeyDerivation(),
    private val secureRandom: SecureRandom = SecureRandom()
) {
    fun encrypt(
        input: InputStream,
        output: OutputStream,
        passphrase: CharArray
    ) {
        var saltForHeader: ByteArray? = null
        try {
            require(passphrase.size >= VaultKeyDerivation.MIN_PASSPHRASE_CHARACTERS) {
                "Vault passphrase must contain at least ${VaultKeyDerivation.MIN_PASSPHRASE_CHARACTERS} characters."
            }
            val kdfHeader = keyDerivation.createHeader()
            val headerSalt = kdfHeader.copySalt()
            saltForHeader = headerSalt
            val masterKey = try {
                keyDerivation.deriveKey(passphrase, kdfHeader)
            } catch (error: Exception) {
                headerSalt.fill(0)
                throw error
            } finally {
                kdfHeader.salt.fill(0)
            }
            val fileId = randomBytes(FILE_ID_LENGTH)
            val fileKey = randomBytes(KEY_LENGTH)
            val wrapNonce = randomBytes(NONCE_LENGTH)
            val chunkNoncePrefix = randomBytes(NONCE_PREFIX_LENGTH)
            var wrappedKey: ByteArray? = null
            val buffer = ByteArray(CHUNK_SIZE)
            try {
                wrappedKey = crypt(
                    Cipher.ENCRYPT_MODE, masterKey, wrapNonce, wrapAad(fileId), fileKey
                )
                require(wrappedKey.size == WRAPPED_KEY_LENGTH) { "Unexpected wrapped key length." }

                val data = DataOutputStream(BufferedOutputStream(output))
                data.write(MAGIC)
                data.writeInt(FORMAT_VERSION)
                data.writeInt(kdfHeader.formatVersion)
                data.write(headerSalt)
                data.write(fileId)
                data.write(wrapNonce)
                data.write(wrappedKey)
                data.write(chunkNoncePrefix)
                data.writeInt(CHUNK_SIZE)

                val source = BufferedInputStream(input)
                var counter = 0L
                while (true) {
                    val count = readChunk(source, buffer)
                    if (count == 0) break
                    check(counter < MAX_CHUNK_COUNTER) { "Vault file exceeds supported chunk count." }
                    val nonce = chunkNonce(chunkNoncePrefix, counter)
                    val plaintextChunk = buffer.copyOf(count)
                    val ciphertext = try {
                        crypt(
                            Cipher.ENCRYPT_MODE, fileKey, nonce,
                            chunkAad(fileId, counter, count), plaintextChunk
                        )
                    } finally {
                        plaintextChunk.fill(0)
                        nonce.fill(0)
                        buffer.fill(0, 0, count)
                    }
                    try {
                        data.writeInt(count)
                        data.write(ciphertext)
                    } finally {
                        ciphertext.fill(0)
                    }
                    counter++
                }

                val finalNonce = chunkNonce(chunkNoncePrefix, counter)
                val finalTag = try {
                    crypt(
                        Cipher.ENCRYPT_MODE, fileKey, finalNonce,
                        chunkAad(fileId, counter, FINAL_RECORD_LENGTH), ByteArray(0)
                    )
                } finally {
                    finalNonce.fill(0)
                }
                try {
                    data.writeInt(FINAL_RECORD_LENGTH)
                    data.write(finalTag)
                    data.flush()
                } finally {
                    finalTag.fill(0)
                }
            } finally {
                buffer.fill(0)
                wrappedKey?.fill(0)
                masterKey.fill(0)
                fileKey.fill(0)
                fileId.fill(0)
                wrapNonce.fill(0)
                chunkNoncePrefix.fill(0)
                kdfHeader.salt.fill(0)
            }
        } finally {
            saltForHeader?.fill(0)
            passphrase.fill(0.toChar())
        }
    }

    /**
     * Changes only the passphrase-wrapped data-encryption key in a Vault file.
     *
     * The random file key and authenticated content chunks remain byte-for-byte
     * unchanged. This makes cloud password rotation a bounded-memory streaming
     * operation: callers can download one encrypted object, rewrap it, upload a
     * replacement, then fully decrypt-verify that replacement before publishing
     * its new remote reference. The caller must discard partial output on failure.
     *
     * Streams are not closed. Both passphrase arrays are cleared before return.
     */
    fun rewrapPassphrase(
        input: InputStream,
        output: OutputStream,
        currentPassphrase: CharArray,
        nextPassphrase: CharArray
    ) {
        var oldSalt: ByteArray? = null
        var fileId: ByteArray? = null
        var oldWrapNonce: ByteArray? = null
        var oldWrappedKey: ByteArray? = null
        var chunkNoncePrefix: ByteArray? = null
        var oldMasterKey: ByteArray? = null
        var nextMasterKey: ByteArray? = null
        var fileKey: ByteArray? = null
        var nextSalt: ByteArray? = null
        var nextWrapNonce: ByteArray? = null
        var nextWrappedKey: ByteArray? = null
        try {
            require(currentPassphrase.size >= VaultKeyDerivation.MIN_PASSPHRASE_CHARACTERS) {
                "Current Vault password is invalid."
            }
            require(nextPassphrase.size >= VaultKeyDerivation.MIN_PASSPHRASE_CHARACTERS) {
                "New Vault password must contain at least ${VaultKeyDerivation.MIN_PASSPHRASE_CHARACTERS} characters."
            }
            require(!currentPassphrase.contentEquals(nextPassphrase)) {
                "New Vault password must be different."
            }

            val data = DataInputStream(BufferedInputStream(input))
            val magic = ByteArray(MAGIC.size)
            try {
                data.readFully(magic)
                if (!magic.contentEquals(MAGIC)) throw GeneralSecurityException("Not a supported Vault file.")
            } finally {
                magic.fill(0)
            }
            if (data.readInt() != FORMAT_VERSION) throw GeneralSecurityException("Unsupported Vault file version.")
            val kdfVersion = data.readInt()
            oldSalt = ByteArray(VaultKdfHeader.SALT_LENGTH_BYTES).also(data::readFully)
            fileId = ByteArray(FILE_ID_LENGTH).also(data::readFully)
            oldWrapNonce = ByteArray(NONCE_LENGTH).also(data::readFully)
            oldWrappedKey = ByteArray(WRAPPED_KEY_LENGTH).also(data::readFully)
            chunkNoncePrefix = ByteArray(NONCE_PREFIX_LENGTH).also(data::readFully)
            val chunkSize = data.readInt()
            if (chunkSize != CHUNK_SIZE) throw GeneralSecurityException("Unsupported Vault chunk size.")

            oldMasterKey = keyDerivation.deriveKey(
                currentPassphrase, VaultKdfHeader(kdfVersion, oldSalt!!)
            )
            fileKey = try {
                crypt(Cipher.DECRYPT_MODE, oldMasterKey!!, oldWrapNonce!!, wrapAad(fileId!!), oldWrappedKey!!)
            } catch (_: AEADBadTagException) {
                throw SecurityException("Incorrect Vault password or damaged file.")
            }
            if (fileKey!!.size != KEY_LENGTH) throw GeneralSecurityException("Invalid encrypted file key.")

            val nextHeader = keyDerivation.createHeader()
            nextSalt = nextHeader.copySalt()
            try {
                nextMasterKey = keyDerivation.deriveKey(nextPassphrase, nextHeader)
            } finally {
                nextHeader.salt.fill(0)
            }
            nextWrapNonce = randomBytes(NONCE_LENGTH)
            nextWrappedKey = crypt(
                Cipher.ENCRYPT_MODE, nextMasterKey!!, nextWrapNonce!!,
                wrapAad(fileId!!), fileKey!!
            )
            if (nextWrappedKey!!.size != WRAPPED_KEY_LENGTH) {
                throw GeneralSecurityException("Unexpected wrapped key length.")
            }

            val result = DataOutputStream(BufferedOutputStream(output))
            result.write(MAGIC)
            result.writeInt(FORMAT_VERSION)
            result.writeInt(VaultKdfHeader.CURRENT_FORMAT_VERSION)
            result.write(nextSalt!!)
            result.write(fileId!!)
            result.write(nextWrapNonce!!)
            result.write(nextWrappedKey!!)
            result.write(chunkNoncePrefix!!)
            result.writeInt(CHUNK_SIZE)

            val buffer = ByteArray(128 * 1024)
            try {
                while (true) {
                    val count = data.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    result.write(buffer, 0, count)
                    buffer.fill(0, 0, count)
                }
                result.flush()
            } finally {
                buffer.fill(0)
            }
        } finally {
            oldSalt?.fill(0)
            fileId?.fill(0)
            oldWrapNonce?.fill(0)
            oldWrappedKey?.fill(0)
            chunkNoncePrefix?.fill(0)
            oldMasterKey?.fill(0)
            nextMasterKey?.fill(0)
            fileKey?.fill(0)
            nextSalt?.fill(0)
            nextWrapNonce?.fill(0)
            nextWrappedKey?.fill(0)
            currentPassphrase.fill('\u0000')
            nextPassphrase.fill('\u0000')
        }
    }

    /**
     * Decrypts authenticated chunks to the supplied output stream.
     * On any error, callers must discard the output (prefer a temporary file).
     */
    fun decrypt(
        input: InputStream,
        output: OutputStream,
        passphrase: CharArray
    ) {
        val data = DataInputStream(BufferedInputStream(input))
        var salt: ByteArray? = null
        var fileId: ByteArray? = null
        var wrapNonce: ByteArray? = null
        var wrappedKey: ByteArray? = null
        var noncePrefix: ByteArray? = null
        var masterKey: ByteArray? = null
        var fileKey: ByteArray? = null
        try {
            val magic = ByteArray(MAGIC.size)
            try {
                data.readFully(magic)
                if (!magic.contentEquals(MAGIC)) {
                    throw GeneralSecurityException("Not a supported Vault file.")
                }
            } finally {
                magic.fill(0)
            }
            val version = data.readInt()
            if (version != FORMAT_VERSION) throw GeneralSecurityException("Unsupported Vault file version.")

            val kdfVersion = data.readInt()
            salt = ByteArray(VaultKdfHeader.SALT_LENGTH_BYTES).also(data::readFully)
            fileId = ByteArray(FILE_ID_LENGTH).also(data::readFully)
            wrapNonce = ByteArray(NONCE_LENGTH).also(data::readFully)
            wrappedKey = ByteArray(WRAPPED_KEY_LENGTH).also(data::readFully)
            noncePrefix = ByteArray(NONCE_PREFIX_LENGTH).also(data::readFully)
            val chunkSize = data.readInt()
            if (chunkSize != CHUNK_SIZE) throw GeneralSecurityException("Unsupported Vault chunk size.")

            masterKey = keyDerivation.deriveKey(passphrase, VaultKdfHeader(kdfVersion, salt!!))
            fileKey = try {
                crypt(Cipher.DECRYPT_MODE, masterKey!!, wrapNonce!!, wrapAad(fileId!!), wrappedKey!!)
            } catch (_: AEADBadTagException) {
                throw SecurityException("Incorrect Vault password or damaged file.")
            }
            if (fileKey!!.size != KEY_LENGTH) {
                throw GeneralSecurityException("Invalid encrypted file key.")
            }

            val destination = BufferedOutputStream(output)
            var counter = 0L
            while (true) {
                val length = try {
                    data.readInt()
                } catch (_: EOFException) {
                    throw GeneralSecurityException("Vault file is truncated.")
                }
                if (length == FINAL_RECORD_LENGTH) {
                    val tag = ByteArray(TAG_LENGTH)
                    val nonce = chunkNonce(noncePrefix!!, counter)
                    try {
                        data.readFully(tag)
                        val finalPlaintext = crypt(
                            Cipher.DECRYPT_MODE,
                            fileKey!!,
                            nonce,
                            chunkAad(fileId!!, counter, FINAL_RECORD_LENGTH),
                            tag
                        )
                        try {
                            if (finalPlaintext.isNotEmpty()) {
                                throw GeneralSecurityException("Invalid final record.")
                            }
                        } finally {
                            finalPlaintext.fill(0)
                        }
                    } catch (_: AEADBadTagException) {
                        throw GeneralSecurityException("Vault file authentication failed.")
                    } finally {
                        nonce.fill(0)
                        tag.fill(0)
                    }
                    if (data.read() != -1) throw GeneralSecurityException("Unexpected data after Vault file end.")
                    destination.flush()
                    break
                }
                if (length !in 1..CHUNK_SIZE) throw GeneralSecurityException("Invalid Vault chunk length.")
                check(counter < MAX_CHUNK_COUNTER) { "Vault file exceeds supported chunk count." }
                val encrypted = ByteArray(length + TAG_LENGTH)
                val nonce = chunkNonce(noncePrefix!!, counter)
                try {
                    data.readFully(encrypted)
                    val plaintext = try {
                        crypt(
                            Cipher.DECRYPT_MODE,
                            fileKey!!,
                            nonce,
                            chunkAad(fileId!!, counter, length),
                            encrypted
                        )
                    } catch (_: AEADBadTagException) {
                        throw GeneralSecurityException("Vault file authentication failed.")
                    }
                    try {
                        if (plaintext.size != length) throw GeneralSecurityException("Invalid decrypted chunk.")
                        destination.write(plaintext)
                    } finally {
                        plaintext.fill(0)
                    }
                } finally {
                    encrypted.fill(0)
                    nonce.fill(0)
                }
                counter++
            }
        } finally {
            salt?.fill(0)
            fileId?.fill(0)
            wrapNonce?.fill(0)
            wrappedKey?.fill(0)
            noncePrefix?.fill(0)
            masterKey?.fill(0)
            fileKey?.fill(0)
            passphrase.fill(0.toChar())
        }
    }

    private fun readChunk(input: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val count = input.read(buffer, total, buffer.size - total)
            if (count < 0) break
            if (count == 0) continue
            total += count
        }
        return total
    }

    private fun crypt(
        mode: Int,
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        bytes: ByteArray
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_LENGTH * 8, nonce))
        try {
            cipher.updateAAD(aad)
            return cipher.doFinal(bytes)
        } finally {
            aad.fill(0)
        }
    }

    private fun wrapAad(fileId: ByteArray): ByteArray =
        WRAP_CONTEXT + fileId

    private fun chunkAad(fileId: ByteArray, counter: Long, length: Int): ByteArray {
        val result = ByteArray(CHUNK_CONTEXT.size + fileId.size + 8 + 4)
        var offset = 0
        CHUNK_CONTEXT.copyInto(result, offset); offset += CHUNK_CONTEXT.size
        fileId.copyInto(result, offset); offset += fileId.size
        for (i in 7 downTo 0) result[offset++] = (counter ushr (i * 8)).toByte()
        for (i in 3 downTo 0) result[offset++] = (length ushr (i * 8)).toByte()
        return result
    }

    private fun chunkNonce(prefix: ByteArray, counter: Long): ByteArray {
        val nonce = ByteArray(NONCE_LENGTH)
        prefix.copyInto(nonce)
        for (i in 0..3) nonce[NONCE_PREFIX_LENGTH + i] =
            (counter ushr ((3 - i) * 8)).toByte()
        return nonce
    }

    private fun randomBytes(size: Int): ByteArray =
        ByteArray(size).also(secureRandom::nextBytes)

    companion object {
        private val MAGIC = byteArrayOf(0x48, 0x41, 0x42, 0x56, 0x4c, 0x54, 0x30, 0x31) // HABVLT01
        private const val FORMAT_VERSION = 1
        private const val FILE_ID_LENGTH = 16
        private const val KEY_LENGTH = 32
        private const val NONCE_LENGTH = 12
        private const val NONCE_PREFIX_LENGTH = 8
        private const val TAG_LENGTH = 16
        private const val WRAPPED_KEY_LENGTH = KEY_LENGTH + TAG_LENGTH
        private const val CHUNK_SIZE = 1024 * 1024
        private const val FINAL_RECORD_LENGTH = -1
        private const val MAX_CHUNK_COUNTER = 0xffff_fffeL
        private val WRAP_CONTEXT = "HabibStorage/VaultFileKey/v1".toByteArray(Charsets.UTF_8)
        private val CHUNK_CONTEXT = "HabibStorage/VaultChunk/v1".toByteArray(Charsets.UTF_8)
    }
}
