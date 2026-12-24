package com.habib.storage.cloud

import com.habib.storage.vault.VaultFileCrypto
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudFileCryptoTest {
    @Test
    fun cloudFormatRoundTripsAndUsesItsOwnHeader() {
        val crypto = TelegramCloudFileCrypto()
        val plaintext = ByteArray(4097) { (it * 17).toByte() }
        val encrypted = ByteArrayOutputStream()
        val password = "separate cloud password".toCharArray()

        crypto.encrypt(ByteArrayInputStream(plaintext), encrypted, password)

        assertArrayEquals(CharArray(password.size), password)
        assertTrue(encrypted.toByteArray().copyOfRange(0, 9)
            .contentEquals("HABCLOUD1".toByteArray(Charsets.US_ASCII)))

        val decryptPassword = "separate cloud password".toCharArray()
        val restored = ByteArrayOutputStream()
        crypto.decrypt(ByteArrayInputStream(encrypted.toByteArray()), restored, decryptPassword)

        assertArrayEquals(plaintext, restored.toByteArray())
        assertArrayEquals(CharArray(decryptPassword.size), decryptPassword)
        plaintext.fill(0)
    }


    @Test
    fun newlyNamedCloudObjectCanBeDownloadedAndDecrypted() {
        val remoteName = newTelegramCloudOpaqueFileName()
        assertTrue(remoteName.matches(Regex("^[a-f0-9]{32}\\.hsv$")))

        val plaintext = "new encrypted Cloud object".toByteArray(Charsets.UTF_8)
        val encrypted = ByteArrayOutputStream()
        TelegramCloudFileCrypto().encrypt(
            ByteArrayInputStream(plaintext),
            encrypted,
            "new cloud password".toCharArray()
        )
        val downloaded = ByteArrayOutputStream()
        TelegramCloudFileCrypto().decrypt(
            ByteArrayInputStream(encrypted.toByteArray()),
            downloaded,
            "new cloud password".toCharArray()
        )
        assertArrayEquals(plaintext, downloaded.toByteArray())
    }

    @Test
    fun cloudFilesCannotBeOpenedThroughPrivateVaultCrypto() {
        val cloud = TelegramCloudFileCrypto()
        val encrypted = ByteArrayOutputStream()
        cloud.encrypt(
            ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)),
            encrypted,
            "same visible password".toCharArray()
        )

        assertThrows(Exception::class.java) {
            VaultFileCrypto().decrypt(
                ByteArrayInputStream(encrypted.toByteArray()),
                ByteArrayOutputStream(),
                "same visible password".toCharArray()
            )
        }

        // Even stripping the Cloud format marker does not bridge the password domains.
        val cloudBody = encrypted.toByteArray().copyOfRange(9, encrypted.size())
        assertThrows(Exception::class.java) {
            VaultFileCrypto().decrypt(
                ByteArrayInputStream(cloudBody),
                ByteArrayOutputStream(),
                "same visible password".toCharArray()
            )
        }
        cloudBody.fill(0)
    }

    @Test
    fun decryptsPreviouslyUploadedLegacyCloudObjects() {
        val legacy = ByteArrayOutputStream()
        VaultFileCrypto().encrypt(
            ByteArrayInputStream(byteArrayOf(5, 4, 3, 2, 1)),
            legacy,
            "legacy cloud passphrase".toCharArray()
        )

        val restored = ByteArrayOutputStream()
        TelegramCloudFileCrypto().decrypt(
            ByteArrayInputStream(legacy.toByteArray()),
            restored,
            "legacy cloud passphrase".toCharArray()
        )
        assertArrayEquals(byteArrayOf(5, 4, 3, 2, 1), restored.toByteArray())
    }

    @Test
    fun rejectsWrongCloudPasswordAndDamagedCloudHeader() {
        val crypto = TelegramCloudFileCrypto()
        val encrypted = ByteArrayOutputStream()
        crypto.encrypt(
            ByteArrayInputStream(byteArrayOf(8, 7, 6)),
            encrypted,
            "correct cloud password".toCharArray()
        )

        val wrong = "incorrect cloud password".toCharArray()
        assertThrows(Exception::class.java) {
            crypto.decrypt(ByteArrayInputStream(encrypted.toByteArray()), ByteArrayOutputStream(), wrong)
        }
        assertArrayEquals(CharArray(wrong.size), wrong)

        val damaged = encrypted.toByteArray()
        damaged[0] = (damaged[0].toInt() xor 0x20).toByte()
        val password = "correct cloud password".toCharArray()
        assertThrows(Exception::class.java) {
            crypto.decrypt(ByteArrayInputStream(damaged), ByteArrayOutputStream(), password)
        }
        assertArrayEquals(CharArray(password.size), password)
        damaged.fill(0)
    }

    @Test
    fun rejectsPasswordsOutsideCloudPasswordPolicyAndClearsThem() {
        val short = "short".toCharArray()
        assertThrows(IllegalArgumentException::class.java) {
            TelegramCloudFileCrypto().encrypt(
                ByteArrayInputStream(byteArrayOf()),
                ByteArrayOutputStream(),
                short
            )
        }
        assertArrayEquals(CharArray(short.size), short)
    }
}
