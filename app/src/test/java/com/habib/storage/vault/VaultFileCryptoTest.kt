package com.habib.storage.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class VaultFileCryptoTest {
    @Test
    fun acceptsSixCharacterVaultPasswordForEncryptionAndDecryption() {
        val crypto = VaultFileCrypto()
        val encrypted = ByteArrayOutputStream()
        crypto.encrypt(ByteArrayInputStream(byteArrayOf(7, 8, 9)), encrypted, "123456".toCharArray())
        val decrypted = ByteArrayOutputStream()
        crypto.decrypt(ByteArrayInputStream(encrypted.toByteArray()), decrypted, "123456".toCharArray())
        assertArrayEquals(byteArrayOf(7, 8, 9), decrypted.toByteArray())
    }

    @Test
    fun supportsEmptyAndExactChunkBoundaryFilesAndRejectsTruncationOrTrailingBytes() {
        val crypto = VaultFileCrypto()
        val password = "a sufficiently long vault passphrase".toCharArray()
        val emptyEncrypted = ByteArrayOutputStream()
        crypto.encrypt(ByteArrayInputStream(byteArrayOf()), emptyEncrypted, password)
        val emptyCiphertext = emptyEncrypted.toByteArray()
        val emptyPlaintext = ByteArrayOutputStream()
        crypto.decrypt(
            ByteArrayInputStream(emptyCiphertext), emptyPlaintext,
            "a sufficiently long vault passphrase".toCharArray()
        )
        assertArrayEquals(byteArrayOf(), emptyPlaintext.toByteArray())

        val exact = ByteArray(1024 * 1024) { (it * 7).toByte() }
        val exactEncrypted = ByteArrayOutputStream()
        crypto.encrypt(
            ByteArrayInputStream(exact), exactEncrypted,
            "a sufficiently long vault passphrase".toCharArray()
        )
        val exactCiphertext = exactEncrypted.toByteArray()
        val exactPlaintext = ByteArrayOutputStream()
        crypto.decrypt(
            ByteArrayInputStream(exactCiphertext), exactPlaintext,
            "a sufficiently long vault passphrase".toCharArray()
        )
        assertArrayEquals(exact, exactPlaintext.toByteArray())

        assertThrows(Exception::class.java) {
            crypto.decrypt(
                ByteArrayInputStream(exactCiphertext.copyOf(exactCiphertext.size - 5)),
                ByteArrayOutputStream(),
                "a sufficiently long vault passphrase".toCharArray()
            )
        }
        assertThrows(Exception::class.java) {
            crypto.decrypt(
                ByteArrayInputStream(exactCiphertext + byteArrayOf(1)),
                ByteArrayOutputStream(),
                "a sufficiently long vault passphrase".toCharArray()
            )
        }
        exact.fill(0)
        exactCiphertext.fill(0)
        emptyCiphertext.fill(0)
    }

    @Test
    fun streamsMultipleChunksAndRejectsWrongPasswordOrTampering() {
        val crypto = VaultFileCrypto()
        val original = ByteArray(1024 * 1024 + 37) { index -> (index * 31).toByte() }
        val encryptedOutput = ByteArrayOutputStream()

        crypto.encrypt(
            ByteArrayInputStream(original),
            encryptedOutput,
            "correct horse battery staple".toCharArray()
        )
        val encrypted = encryptedOutput.toByteArray()

        val decryptedOutput = ByteArrayOutputStream()
        crypto.decrypt(
            ByteArrayInputStream(encrypted),
            decryptedOutput,
            "correct horse battery staple".toCharArray()
        )
        assertArrayEquals(original, decryptedOutput.toByteArray())

        assertThrows(Exception::class.java) {
            crypto.decrypt(
                ByteArrayInputStream(encrypted),
                ByteArrayOutputStream(),
                "incorrect horse battery staple".toCharArray()
            )
        }

        // Header is 120 bytes; alter the first chunk's authenticated ciphertext.
        val corrupted = encrypted.copyOf()
        corrupted[125] = (corrupted[121].toInt() xor 0x40).toByte()
        assertThrows(Exception::class.java) {
            crypto.decrypt(
                ByteArrayInputStream(corrupted),
                ByteArrayOutputStream(),
                "correct horse battery staple".toCharArray()
            )
        }

        original.fill(0)
        encrypted.fill(0)
        corrupted.fill(0)
    }

    @Test
    fun clearsPassphraseWhenDecryptRejectsMalformedHeaderOrWrongPassword() {
        val crypto = VaultFileCrypto()
        val malformedPassword = "long enough vault password".toCharArray()
        assertThrows(Exception::class.java) {
            crypto.decrypt(
                ByteArrayInputStream(byteArrayOf(1, 2, 3)),
                ByteArrayOutputStream(),
                malformedPassword
            )
        }
        assertArrayEquals(CharArray(malformedPassword.size), malformedPassword)

        val encrypted = ByteArrayOutputStream()
        crypto.encrypt(
            ByteArrayInputStream(byteArrayOf(4, 5, 6)),
            encrypted,
            "correct vault password".toCharArray()
        )
        val wrongPassword = "incorrect vault password".toCharArray()
        assertThrows(Exception::class.java) {
            crypto.decrypt(
                ByteArrayInputStream(encrypted.toByteArray()),
                ByteArrayOutputStream(),
                wrongPassword
            )
        }
        assertArrayEquals(CharArray(wrongPassword.size), wrongPassword)
    }


    @Test
    fun clearsPassphraseWhenHeaderIsValidButEncryptedBodyIsTruncated() {
        val crypto = VaultFileCrypto()
        val encrypted = ByteArrayOutputStream()
        crypto.encrypt(
            ByteArrayInputStream(ByteArray(1024 * 1024 + 9) { it.toByte() }),
            encrypted,
            "a sufficiently long vault passphrase".toCharArray()
        )
        val truncated = encrypted.toByteArray().copyOf(encrypted.size() - 7)
        val password = "a sufficiently long vault passphrase".toCharArray()
        assertThrows(Exception::class.java) {
            crypto.decrypt(ByteArrayInputStream(truncated), ByteArrayOutputStream(), password)
        }
        assertArrayEquals(CharArray(password.size), password)
        truncated.fill(0)
    }

    @Test
    fun clearsPassphraseWhenEncryptRejectsShortPassword() {
        val crypto = VaultFileCrypto()
        val shortPassword = "short".toCharArray()
        assertThrows(IllegalArgumentException::class.java) {
            crypto.encrypt(ByteArrayInputStream(byteArrayOf()), ByteArrayOutputStream(), shortPassword)
        }
        assertArrayEquals(CharArray(shortPassword.size), shortPassword)
    }


    @Test
    fun rewrapsFileKeyForNewPasswordWithoutChangingEncryptedContent() {
        val crypto = VaultFileCrypto()
        val encrypted = ByteArrayOutputStream()
        crypto.encrypt(
            ByteArrayInputStream(ByteArray(4097) { (it * 13).toByte() }),
            encrypted,
            "the original vault password".toCharArray()
        )
        val originalCiphertext = encrypted.toByteArray()
        val rotated = ByteArrayOutputStream()
        crypto.rewrapPassphrase(
            ByteArrayInputStream(originalCiphertext),
            rotated,
            "the original vault password".toCharArray(),
            "the replacement vault password".toCharArray()
        )
        val rotatedCiphertext = rotated.toByteArray()
        assertArrayEquals(
            originalCiphertext.copyOfRange(120, originalCiphertext.size),
            rotatedCiphertext.copyOfRange(120, rotatedCiphertext.size)
        )
        val plaintext = ByteArrayOutputStream()
        crypto.decrypt(
            ByteArrayInputStream(rotatedCiphertext),
            plaintext,
            "the replacement vault password".toCharArray()
        )
        assertArrayEquals(ByteArray(4097) { (it * 13).toByte() }, plaintext.toByteArray())
        assertThrows(Exception::class.java) {
            crypto.decrypt(ByteArrayInputStream(rotatedCiphertext), ByteArrayOutputStream(),
                "the original vault password".toCharArray())
        }
        originalCiphertext.fill(0)
        rotatedCiphertext.fill(0)
    }

    @Test
    fun rewrapRejectsWrongCurrentPasswordBeforeWritingAnyOutputAndClearsPasswords() {
        val crypto = VaultFileCrypto()
        val encrypted = ByteArrayOutputStream()
        crypto.encrypt(ByteArrayInputStream(byteArrayOf(9, 8, 7)), encrypted,
            "the original vault password".toCharArray())
        val wrong = "a wrong current password".toCharArray()
        val next = "the replacement vault password".toCharArray()
        val output = ByteArrayOutputStream()
        assertThrows(SecurityException::class.java) {
            crypto.rewrapPassphrase(ByteArrayInputStream(encrypted.toByteArray()), output, wrong, next)
        }
        assertArrayEquals(CharArray(wrong.size), wrong)
        assertArrayEquals(CharArray(next.size), next)
        assertArrayEquals(byteArrayOf(), output.toByteArray())
    }

}
