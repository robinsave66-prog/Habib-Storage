package com.habib.storage.cloud

import com.habib.storage.vault.EncryptedVaultCatalogStore
import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultEncryptedStagedFileStore
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultCatalogImportRegistrarTest {
    private val passphrase = "a long enough vault passphrase"

    private fun file(id: String) = VaultCatalogFile(
        fileId = id,
        encryptedName = "encrypted-name-$id",
        createdAtEpochMillis = 1_800_000_000_000L,
        originalSizeBytes = 1024L,
        encryptedObjectSizeBytes = 1040L
    )

    @Test
    fun capturesCurrentAutomaticGenerationWhenFileIsImported() {
        val directory = Files.createTempDirectory("vault-import-auto").toFile()
        try {
            val store = EncryptedVaultCatalogStore(File(directory, "catalog.bin"))
            store.save(VaultCatalog(), passphrase.toCharArray())
            val registrar = VaultCatalogImportRegistrar(store) {
                BackupSettings(
                    mode = BackupSettings.MODE_AUTOMATIC_ONLY,
                    automaticEnrollmentGeneration = 7L
                )
            }

            val registered = registrar.registerImportedFile(file("auto-file"), passphrase.toCharArray())
            assertEquals(7L, registered.automaticEnrollmentGenerationAtAdd)

            val restored = store.load(passphrase.toCharArray()).files.single()
            assertEquals(7L, restored.automaticEnrollmentGenerationAtAdd)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun manualImportStaysManualEvenIfAutomaticModeIsEnabledLater() {
        val directory = Files.createTempDirectory("vault-import-manual").toFile()
        try {
            val store = EncryptedVaultCatalogStore(File(directory, "catalog.bin"))
            store.save(VaultCatalog(), passphrase.toCharArray())
            var settings = BackupSettings(mode = BackupSettings.MODE_MANUAL_ONLY)
            val registrar = VaultCatalogImportRegistrar(store) { settings }

            val registered = registrar.registerImportedFile(file("manual-file"), passphrase.toCharArray())
            settings = BackupSettings(
                mode = BackupSettings.MODE_AUTOMATIC_ONLY,
                automaticEnrollmentGeneration = 8L
            )

            val restored = store.load(passphrase.toCharArray()).files.single()
            assertNull(registered.automaticEnrollmentGenerationAtAdd)
            assertNull(restored.automaticEnrollmentGenerationAtAdd)
            assertTrue(!VaultUploadEligibility.isAutomaticallyEligible(
                VaultUploadEnrollment.from(restored), settings
            ))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun registeringAnotherFilePreservesExistingCatalogueEntries() {
        val directory = Files.createTempDirectory("vault-import-preserve").toFile()
        try {
            val store = EncryptedVaultCatalogStore(File(directory, "catalog.bin"))
            store.save(VaultCatalog(), passphrase.toCharArray())
            val registrar = VaultCatalogImportRegistrar(store) {
                BackupSettings(mode = BackupSettings.MODE_AUTOMATIC_ONLY, automaticEnrollmentGeneration = 2L)
            }

            registrar.registerImportedFile(file("first"), passphrase.toCharArray())
            registrar.registerImportedFile(file("second"), passphrase.toCharArray())

            assertEquals(
                setOf("first", "second"),
                store.load(passphrase.toCharArray()).files.map { it.fileId }.toSet()
            )
        } finally {
            directory.deleteRecursively()
        }
    }
    @Test
    fun stagedObjectReferenceAndSizesArePersistedWithEnrollment() {
        val directory = Files.createTempDirectory("vault-import-staged").toFile()
        try {
            val catalogStore = EncryptedVaultCatalogStore(File(directory, "catalog.bin"))
            catalogStore.save(VaultCatalog(), passphrase.toCharArray())
            val stagedDirectory = File(directory, "private-staged").apply { mkdirs() }
            val stagedStore = VaultEncryptedStagedFileStore(stagedDirectory)
            val sourceBytes = ByteArray(4096) { (it % 251).toByte() }
            val staged = stagedStore.store(
                ByteArrayInputStream(sourceBytes),
                passphrase.toCharArray()
            )
            val registrar = VaultCatalogImportRegistrar(catalogStore) {
                BackupSettings(mode = BackupSettings.MODE_MANUAL_ONLY)
            }

            val registered = registrar.registerStagedFile(
                file("staged-file").copy(originalSizeBytes = sourceBytes.size.toLong()),
                staged,
                passphrase.toCharArray()
            )
            val restored = catalogStore.load(passphrase.toCharArray()).files.single()

            assertEquals(staged.objectId, registered.localEncryptedObjectId)
            assertEquals(staged.objectId, restored.localEncryptedObjectId)
            assertEquals(staged.encryptedSizeBytes, restored.encryptedObjectSizeBytes)
            assertNull(restored.automaticEnrollmentGenerationAtAdd)
            assertTrue(File(stagedDirectory, "${staged.objectId}.vault").isFile)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun decoyVaultImportNeverReceivesManualOrAutomaticUploadMetadata() {
        val directory = Files.createTempDirectory("vault-import-decoy").toFile()
        try {
            val store = EncryptedVaultCatalogStore(
                File(directory, "decoy-catalog.bin"),
                uploadsAllowedIfNew = false
            )
            store.save(VaultCatalog(uploadsAllowed = false), passphrase.toCharArray())
            val registrar = VaultCatalogImportRegistrar(
                catalogStore = store,
                settingsProvider = {
                    BackupSettings(
                        mode = BackupSettings.MODE_AUTOMATIC_ONLY,
                        automaticEnrollmentGeneration = 99L
                    )
                },
                uploadEnabled = false
            )
            val candidate = file("decoy-file").copy(
                destinations = listOf(
                    com.habib.storage.vault.VaultDestinationCopy(
                        accountId = "must-not-leak",
                        remoteObjectId = null,
                        status = com.habib.storage.vault.VaultRemoteCopyStatus.QUEUED
                    )
                ),
                automaticEnrollmentGenerationAtAdd = 99L
            )

            val registered = registrar.registerImportedFile(candidate, passphrase.toCharArray())
            val restored = store.load(passphrase.toCharArray()).files.single()

            assertTrue(registered.destinations.isEmpty())
            assertNull(registered.automaticEnrollmentGenerationAtAdd)
            assertTrue(restored.destinations.isEmpty())
            assertNull(restored.automaticEnrollmentGenerationAtAdd)
            assertTrue(!store.load(passphrase.toCharArray()).uploadsAllowed)
        } finally {
            directory.deleteRecursively()
        }
    }

}
