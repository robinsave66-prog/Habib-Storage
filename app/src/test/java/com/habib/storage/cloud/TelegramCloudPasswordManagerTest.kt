package com.habib.storage.cloud

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudPasswordManagerTest {
    @Test
    fun setupVerifiesPasswordAndNeverStoresItInPlaintext() {
        val root = Files.createTempDirectory("telegram-cloud-password").toFile()
        val manager = TelegramCloudPasswordManager(root)
        val password = "my separate cloud password".toCharArray()
        try {
            val prepared = manager.prepare(password)
            assertArrayEquals(CharArray(password.size), password)
            assertEqualsRecoveryCodeShape(prepared.recoveryCode)
            assertFalse(manager.isConfigured())

            manager.activate(prepared.portablePackage, "my separate cloud password".toCharArray())
            assertTrue(manager.isConfigured())
            assertTrue(manager.verify("my separate cloud password".toCharArray()))
            assertFalse(manager.verify("wrong cloud password".toCharArray()))

            val persisted = File(root, "telegram_cloud_password_v1.bin").readBytes()
            assertFalse(String(persisted, Charsets.ISO_8859_1).contains("my separate cloud password"))
            assertFalse(String(prepared.portablePackage, Charsets.ISO_8859_1).contains("my separate cloud password"))
            persisted.fill(0)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun recoveryCodeRecoversPasswordAndPortablePackageRestoresOnAnotherDevice() {
        val firstRoot = Files.createTempDirectory("telegram-cloud-password-first").toFile()
        val secondRoot = Files.createTempDirectory("telegram-cloud-password-second").toFile()
        val password = "portable cloud recovery password".toCharArray()
        try {
            val first = TelegramCloudPasswordManager(firstRoot)
            val prepared = first.prepare(password)
            first.activate(prepared.portablePackage, "portable cloud recovery password".toCharArray())

            val recovered = first.recover(prepared.recoveryCode.toCharArray())
            assertArrayEquals("portable cloud recovery password".toCharArray(), recovered)
            recovered.fill('\u0000')

            val portablePackage = first.exportRecoveryPackage()
            val second = TelegramCloudPasswordManager(secondRoot)
            val restored = second.restore(portablePackage, prepared.recoveryCode.toCharArray())
            assertArrayEquals("portable cloud recovery password".toCharArray(), restored)
            assertTrue(second.verify(restored.copyOf()))
            restored.fill('\u0000')
            portablePackage.fill(0)
        } finally {
            password.fill('\u0000')
            firstRoot.deleteRecursively()
            secondRoot.deleteRecursively()
        }
    }

    @Test
    fun freshlyPreparedPackageCanBeActivatedUsingItsRecoveryCode() {
        val root = Files.createTempDirectory("telegram-cloud-password-activate").toFile()
        try {
            val manager = TelegramCloudPasswordManager(root)
            val prepared = manager.prepare("prepared cloud password".toCharArray())
            val activatedPassword = manager.restore(
                prepared.portablePackage,
                prepared.recoveryCode.toCharArray()
            )
            assertArrayEquals("prepared cloud password".toCharArray(), activatedPassword)
            activatedPassword.fill('\u0000')
            assertTrue(manager.verify("prepared cloud password".toCharArray()))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun wrongRecoveryCodeDoesNotCreateLocalConfiguration() {
        val sourceRoot = Files.createTempDirectory("telegram-cloud-password-source").toFile()
        val targetRoot = Files.createTempDirectory("telegram-cloud-password-target").toFile()
        try {
            val source = TelegramCloudPasswordManager(sourceRoot)
            val prepared = source.prepare("portable recovery password".toCharArray())
            val target = TelegramCloudPasswordManager(targetRoot)

            assertThrows(SecurityException::class.java) {
                target.restore(prepared.portablePackage, "A".repeat(64).toCharArray())
            }
            assertFalse(target.isConfigured())
        } finally {
            sourceRoot.deleteRecursively()
            targetRoot.deleteRecursively()
        }
    }

    @Test
    fun malformedPackageAndRepeatedActivationAreRejected() {
        val root = Files.createTempDirectory("telegram-cloud-password-invalid").toFile()
        try {
            val manager = TelegramCloudPasswordManager(root)
            assertThrows(IllegalArgumentException::class.java) {
                manager.prepare("short".toCharArray())
            }
            val prepared = manager.prepare("valid cloud password".toCharArray())
            val damaged = prepared.portablePackage.copyOf().also { it[0] = 0 }
            assertThrows(IllegalArgumentException::class.java) {
                manager.activate(damaged, "valid cloud password".toCharArray())
            }
            manager.activate(prepared.portablePackage, "valid cloud password".toCharArray())
            assertThrows(IllegalStateException::class.java) {
                manager.activate(prepared.portablePackage, "valid cloud password".toCharArray())
            }
            damaged.fill(0)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun remoteVerifierCanBeCheckedOnAnotherDeviceWithoutRecoveryEnvelope() {
        val sourceRoot = Files.createTempDirectory("telegram-cloud-verifier-source").toFile()
        val targetRoot = Files.createTempDirectory("telegram-cloud-verifier-target").toFile()
        try {
            val source = TelegramCloudPasswordManager(sourceRoot)
            val prepared = source.prepare("remote cloud verifier password".toCharArray())
            source.activate(prepared.portablePackage, "remote cloud verifier password".toCharArray())

            val remoteVerifier = source.exportRemoteVerifier()
            assertTrue(remoteVerifier.isNotEmpty())
            assertFalse(remoteVerifier.contentEquals(prepared.portablePackage))

            // A fresh device can verify the downloaded challenge without importing
            // the recovery envelope or creating local password configuration.
            val target = TelegramCloudPasswordManager(targetRoot)
            assertTrue(target.verifyRemoteVerifier(
                remoteVerifier.copyOf(),
                "remote cloud verifier password".toCharArray()
            ))
            assertFalse(target.isConfigured())
            assertFalse(target.verifyRemoteVerifier(
                remoteVerifier.copyOf(),
                "incorrect remote password".toCharArray()
            ))
            assertFalse(target.isConfigured())
            assertFalse(String(remoteVerifier, Charsets.ISO_8859_1)
                .contains("remote cloud verifier password"))
            remoteVerifier.fill(0)
        } finally {
            sourceRoot.deleteRecursively()
            targetRoot.deleteRecursively()
        }
    }

    private fun assertEqualsRecoveryCodeShape(code: String) {
        assertTrue(code.length == 64)
        assertTrue(code.all { it in '0'..'9' || it in 'A'..'F' })
    }
}
