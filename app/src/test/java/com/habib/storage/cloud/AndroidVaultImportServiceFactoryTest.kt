package com.habib.storage.cloud

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.habib.storage.VaultSessionSecurityPolicy
import com.habib.storage.vault.EncryptedVaultCatalogStore
import com.habib.storage.vault.VaultFileCrypto
import com.habib.storage.vault.LocalVaultRecoveryArchive
import com.habib.storage.vault.VaultCatalog
import java.nio.file.Files
import com.habib.storage.vault.VaultDestinationCopy
import com.habib.storage.vault.VaultKind
import com.habib.storage.vault.VaultRemoteCopyStatus
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidVaultImportServiceFactoryTest {
    @Test
    fun importUsesNoBackupPrivateStorageAndPersistsEncryptedCatalogueReference() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val service = AndroidVaultImportServiceFactory(context).create()
        val password = "correct horse battery".toCharArray()

        val imported = service.import(
            source = ByteArrayInputStream("private vault import test".toByteArray()),
            displayName = "private-photo.jpg",
            mimeType = "image/jpeg",
            vaultPassphrase = password
        )

        val root = File(context.noBackupFilesDir, "private_vault")
        val stagedDirectory = File(root, "staged")
        val catalogFile = File(root, "catalog.enc")
        assertTrue(root.isDirectory)
        assertTrue(stagedDirectory.isDirectory)
        assertTrue(catalogFile.isFile)
        assertTrue(stagedDirectory.listFiles().orEmpty().any { it.extension == "vault" })
        assertEquals(0, password.count { it != '\u0000' })

        val catalog = EncryptedVaultCatalogStore(catalogFile, VaultFileCrypto())
            .load("correct horse battery".toCharArray())
        val saved = catalog.files.single { it.fileId == imported.fileId }
        assertNotNull(saved.localEncryptedObjectId)
        assertEquals("private-photo.jpg", saved.encryptedName)
        assertEquals("image/jpeg", saved.encryptedMimeType)
        assertEquals(25L, saved.originalSizeBytes)
    }

    @Test
    fun localVaultRenameSucceedsAndPersistsWhenTelegramAccountIsOffline() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AndroidVaultImportServiceFactory(context)
        factory.create().import(
            source = ByteArrayInputStream("offline rename fixture".toByteArray()),
            displayName = "before.pdf",
            mimeType = "application/pdf",
            vaultPassphrase = "correct horse battery".toCharArray()
        )

        val remoteCopy = VaultDestinationCopy(
            accountId = "offline-telegram-account",
            remoteObjectId = "123:456",
            status = VaultRemoteCopyStatus.VERIFIED,
            uploadedBytes = 64L,
            actualRemoteSizeBytes = 64L,
            lastVerifiedAtEpochMillis = 1L
        )
        val updated = factory.updateCatalog(
            "correct horse battery".toCharArray(),
            VaultKind.ORIGINAL
        ) { latest ->
            latest.copy(files = latest.files.map { file ->
                file.copy(encryptedName = "renamed.pdf", destinations = listOf(remoteCopy))
            })
        }

        assertEquals("renamed.pdf", updated.files.single().encryptedName)
        val reopened = factory.verifyOriginalVaultPassword("correct horse battery".toCharArray())
        assertEquals("renamed.pdf", reopened.files.single().encryptedName)
        assertEquals("offline-telegram-account", reopened.files.single().destinations.single().accountId)
    }

    @Test
    fun firstOpenCreatesEncryptedVaultAndWrongPasswordCannotOpenIt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AndroidVaultImportServiceFactory(context)
        val first = factory.openCatalog("correct horse battery".toCharArray())
        assertTrue(first.files.isEmpty())
        assertTrue(factory.hasVault())

        val reopened = factory.openCatalog("correct horse battery".toCharArray())
        assertTrue(reopened.files.isEmpty())

        try {
            factory.openCatalog("incorrect horse battery".toCharArray())
            fail("Wrong Vault password must not unlock the encrypted catalogue.")
        } catch (_: SecurityException) {
            // Expected: authenticated encryption rejects the wrong password.
        }
    }
    @Test
    fun correctPasswordOpensExistingVaultOnFirstAttemptAfterScreenOff() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("habib_storage_vault_unlock", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val factory = AndroidVaultImportServiceFactory(context)
        val password = "correct horse battery"
        factory.openByPassword(password.toCharArray())

        // Simulate a locked Vault that still has a stale Gallery selection when
        // Activity.ACTION_SCREEN_OFF is observed. The same invalidation decision used
        // by PrivateVaultScreen must clear the selection before the first password press.
        var pendingUris = listOf(Uri.parse("content://media/external/images/media/123"))
        var pendingImportStartedAt = 1_000L
        var pendingImportScreenOffGeneration = 0
        val currentScreenOffGeneration = 1
        assertTrue(
            VaultSessionSecurityPolicy.shouldInvalidatePendingImportAfterScreenOff(
                hasPendingImports = pendingUris.isNotEmpty(),
                pendingScreenOffGeneration = pendingImportScreenOffGeneration,
                currentScreenOffGeneration = currentScreenOffGeneration
            )
        )
        pendingUris = emptyList()
        pendingImportStartedAt = 0L
        pendingImportScreenOffGeneration = currentScreenOffGeneration

        // The first correct password now follows the real factory open path with a
        // fresh context; it must not inherit the old Gallery deadline or generation.
        val unlockContext = VaultSessionSecurityPolicy.createUnlockAttemptContext(
            nowElapsedRealtime = 5_000_000L,
            currentScreenOffGeneration = currentScreenOffGeneration,
            hasPendingImports = pendingUris.isNotEmpty(),
            pendingImportStartedAt = pendingImportStartedAt,
            pendingImportScreenOffGeneration = pendingImportScreenOffGeneration
        )
        assertTrue(pendingUris.isEmpty())
        assertEquals(5_000_000L, unlockContext.startedAtElapsedRealtime)
        assertEquals(currentScreenOffGeneration, unlockContext.screenOffGeneration)

        val opened = factory.openByPassword(password.toCharArray())
        assertTrue(opened.kind == VaultKind.ORIGINAL)
        assertTrue(factory.hasVault())
    }

    @Test
    fun imagePreviewDecryptsOnlyIntoPrivateCacheAndCanBeDeleted() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AndroidVaultImportServiceFactory(context)
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val payload = ByteArrayOutputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            output.toByteArray()
        }
        bitmap.recycle()
        val imported = factory.create().import(
            source = ByteArrayInputStream(payload),
            displayName = "private-photo.png",
            mimeType = "image/png",
            vaultPassphrase = "correct horse battery".toCharArray()
        )
        val catalog = factory.openCatalog("correct horse battery".toCharArray())
        val objectId = requireNotNull(catalog.files.single { it.fileId == imported.fileId }.localEncryptedObjectId)

        val preview = factory.decryptImagePreview(objectId, "png", "correct horse battery".toCharArray())
        assertEquals(payload.toList(), preview.readBytes().toList())
        assertEquals(File(context.cacheDir, "private_vault_previews").canonicalFile, preview.parentFile?.canonicalFile)
        assertTrue(preview.isFile)
        assertTrue(preview.extension == "png")
        assertNotNull(BitmapFactory.decodeFile(preview.absolutePath))

        assertTrue(preview.delete())
        assertFalse(preview.exists())
    }


    @Test
    fun videoPreviewDecryptsToPrivateCacheWithVideoExtensionAndCanBeDeleted() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AndroidVaultImportServiceFactory(context)
        val payload = ByteArray(4096) { (it % 251).toByte() }
        val imported = factory.create().import(
            source = ByteArrayInputStream(payload),
            displayName = "private-clip.mp4",
            mimeType = "video/mp4",
            vaultPassphrase = "correct horse battery".toCharArray()
        )
        val catalog = factory.openCatalog("correct horse battery".toCharArray())
        val objectId = requireNotNull(catalog.files.single { it.fileId == imported.fileId }.localEncryptedObjectId)

        val preview = factory.decryptVideoPreview(objectId, "mp4", "correct horse battery".toCharArray())
        assertEquals(payload.toList(), preview.readBytes().toList())
        assertEquals(File(context.cacheDir, "private_vault_previews").canonicalFile, preview.parentFile?.canonicalFile)
        assertTrue(preview.isFile)
        assertEquals("mp4", preview.extension)

        assertTrue(preview.delete())
        assertFalse(preview.exists())
    }



    @Test
    fun openingAnotherPreviewDoesNotDeleteActiveOrRecentPreviewFilesAndReleaseIsScoped() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AndroidVaultImportServiceFactory(context)
        val payload = ByteArray(128) { it.toByte() }
        val imported = factory.create().import(
            source = ByteArrayInputStream(payload),
            displayName = "preview-test.jpg",
            mimeType = "image/jpeg",
            vaultPassphrase = "correct horse battery".toCharArray()
        )
        val catalog = factory.openCatalog("correct horse battery".toCharArray())
        val objectId = requireNotNull(catalog.files.single { it.fileId == imported.fileId }.localEncryptedObjectId)
        val firstActive = factory.decryptImagePreview(objectId, "jpg", "correct horse battery".toCharArray())

        val directory = File(context.cacheDir, "private_vault_previews")
        val abandoned = File(directory, "vault-abandoned-preview.jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(System.currentTimeMillis() - 8L * 24 * 60 * 60 * 1000)
        }
        val recent = File(directory, "vault-recent-preview.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }

        val secondActive = factory.decryptImagePreview(objectId, "jpg", "correct horse battery".toCharArray())

        assertTrue("An active preview must survive another decrypt operation.", firstActive.isFile)
        assertTrue("The newly created preview must exist.", secondActive.isFile)
        assertFalse("Abandoned previews older than the retention period should be cleaned.", abandoned.exists())
        assertTrue("Recent preview files must not be removed by cleanup.", recent.isFile)

        factory.releasePreviewFile(firstActive)
        assertFalse("Explicit release should delete the selected preview.", firstActive.exists())
        assertTrue("Releasing one preview must not delete another active preview.", secondActive.isFile)
        factory.releasePreviewFile(secondActive)
        assertFalse(secondActive.exists())
        recent.delete()
    }


    @Test
    fun pdfPreviewDecryptsToPrivateCacheAndCanBeDeleted() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AndroidVaultImportServiceFactory(context)
        // Robolectric does not implement PdfDocument.startPage(); this test verifies
        // encrypted staging/decryption/cache lifecycle, not PDF rendering itself.
        val payload = "%PDF-1.4\n% Private Vault PDF preview fixture\n".toByteArray()
        val imported = factory.create().import(
            source = ByteArrayInputStream(payload),
            displayName = "private-document.pdf",
            mimeType = "application/pdf",
            vaultPassphrase = "correct horse battery".toCharArray()
        )
        val catalog = factory.openCatalog("correct horse battery".toCharArray())
        val objectId = requireNotNull(catalog.files.single { it.fileId == imported.fileId }.localEncryptedObjectId)

        val preview = factory.decryptPdfPreview(objectId, "correct horse battery".toCharArray())
        assertEquals(payload.toList(), preview.readBytes().toList())
        assertEquals("pdf", preview.extension)
        assertEquals(File(context.cacheDir, "private_vault_previews").canonicalFile, preview.parentFile?.canonicalFile)
        assertTrue(preview.delete())
        assertFalse(preview.exists())
    }
    @Test
    fun clearPreviewCacheRemovesActiveAndAbandonedDecryptedCopies() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AndroidVaultImportServiceFactory(context)
        val payload = ByteArray(256) { it.toByte() }
        val imported = factory.create().import(
            source = ByteArrayInputStream(payload),
            displayName = "cache-cleanup.jpg",
            mimeType = "image/jpeg",
            vaultPassphrase = "correct horse battery".toCharArray()
        )
        val catalog = factory.openCatalog("correct horse battery".toCharArray())
        val objectId = requireNotNull(catalog.files.single { it.fileId == imported.fileId }.localEncryptedObjectId)
        val active = factory.decryptImagePreview(objectId, "jpg", "correct horse battery".toCharArray())
        val directory = File(context.cacheDir, "private_vault_previews")
        val thumbnail = File(directory, "vault-thumbnail.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        factory.clearPreviewCache()

        assertFalse("Lock/startup cleanup must remove the active decrypted preview.", active.exists())
        assertFalse("All decrypted thumbnail copies must also be removed.", thumbnail.exists())
        assertTrue(directory.isDirectory)
    }

    @Test
    fun repeatedIncorrectVaultPasswordsTriggerPersistentLockout() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var now = 1_000_000L
        val factory = AndroidVaultImportServiceFactory(context) { now }
        factory.openByPassword("correct horse battery".toCharArray())

        repeat(5) {
            try {
                factory.openByPassword("incorrect horse battery".toCharArray())
                fail("Incorrect Vault password must be rejected.")
            } catch (_: IllegalArgumentException) {
                // Each failed authentication is counted without revealing which Vault matched.
            }
        }
        try {
            factory.openByPassword("correct horse battery".toCharArray())
            fail("A correct password must remain blocked during lockout.")
        } catch (failure: VaultTemporarilyLockedException) {
            assertTrue(failure.message.orEmpty().contains("30 seconds"))
        }

        now += 30_000L
        assertTrue(factory.openByPassword("correct horse battery".toCharArray()).catalog.files.isEmpty())
    }

    @Test
    fun restoreRejectsPasswordMatchingFakeVaultBeforePublishingAnyBackupFiles() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("habib_storage_vault_unlock", Context.MODE_PRIVATE).edit().clear().commit()
        val factory = AndroidVaultImportServiceFactory(context)
        val originalPassword = "separate original password"
        val fakePassword = "shared fake restore password"
        factory.openByPassword(originalPassword.toCharArray())
        factory.createFakeVault(originalPassword.toCharArray(), fakePassword.toCharArray())

        val sourceRoot = Files.createTempDirectory("habib-restore-fake-collision").toFile()
        try {
            EncryptedVaultCatalogStore(File(sourceRoot, "catalog.enc"), VaultFileCrypto())
                .save(VaultCatalog(), fakePassword.toCharArray())
            val archive = ByteArrayOutputStream()
            LocalVaultRecoveryArchive(sourceRoot, VaultKind.ORIGINAL)
                .export(archive, fakePassword.toCharArray())

            try {
                factory.restoreLocalRecovery(
                    ByteArrayInputStream(archive.toByteArray()),
                    fakePassword.toCharArray(),
                    VaultKind.ORIGINAL,
                    originalPassword.toCharArray()
                )
                fail("Restore must reject an Original password that matches Fake Vault.")
            } catch (failure: IllegalArgumentException) {
                assertTrue(failure.message.orEmpty().contains("This password cannot be used for Private Vault."))
            }

            assertTrue(factory.openByPassword(originalPassword.toCharArray()).kind == VaultKind.ORIGINAL)
            assertTrue(factory.openByPassword(fakePassword.toCharArray()).kind == VaultKind.FAKE)
            assertTrue(File(context.noBackupFilesDir, "private_vault/staged").listFiles().orEmpty().isEmpty())
        } finally {
            sourceRoot.deleteRecursively()
        }
    }

    @Test
    fun repeatedWrongRestorePasswordsTriggerTheSamePersistentLockoutAsVaultUnlock() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("habib_storage_vault_unlock", Context.MODE_PRIVATE).edit().clear().commit()
        var now = 2_000_000L
        val factory = AndroidVaultImportServiceFactory(context) { now }
        val targetPassword = "target original password"
        val sourcePassword = "source recovery password"
        factory.openByPassword(targetPassword.toCharArray())

        val sourceRoot = Files.createTempDirectory("habib-restore-lockout").toFile()
        try {
            EncryptedVaultCatalogStore(File(sourceRoot, "catalog.enc"), VaultFileCrypto())
                .save(VaultCatalog(), sourcePassword.toCharArray())
            val archive = ByteArrayOutputStream()
            LocalVaultRecoveryArchive(sourceRoot, VaultKind.ORIGINAL)
                .export(archive, sourcePassword.toCharArray())
            val archiveBytes = archive.toByteArray()

            repeat(5) {
                try {
                    factory.restoreLocalRecovery(
                        ByteArrayInputStream(archiveBytes),
                        "incorrect restore password".toCharArray(),
                        VaultKind.ORIGINAL,
                        targetPassword.toCharArray()
                    )
                    fail("Incorrect recovery password must be rejected.")
                } catch (_: SecurityException) {
                    // Wrong archive password is counted by the shared Vault lockout.
                }
            }
            try {
                factory.restoreLocalRecovery(
                    ByteArrayInputStream(archiveBytes), sourcePassword.toCharArray(),
                    VaultKind.ORIGINAL, targetPassword.toCharArray()
                )
                fail("Restore must remain blocked while the Vault lockout is active.")
            } catch (failure: VaultTemporarilyLockedException) {
                assertTrue(failure.message.orEmpty().contains("30 seconds"))
            }
            now += 30_000L
            val restored = factory.restoreLocalRecovery(
                ByteArrayInputStream(archiveBytes), sourcePassword.toCharArray(),
                VaultKind.ORIGINAL, targetPassword.toCharArray()
            )
            assertTrue(restored.vaultPassphrase.contentEquals(sourcePassword.toCharArray()))
            restored.vaultPassphrase.fill('\u0000')
        } finally {
            sourceRoot.deleteRecursively()
        }
    }

    @Test
    fun missingOriginalCatalogueWithExistingEncryptedObjectsRequiresRestore() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AndroidVaultImportServiceFactory(context)
        val imported = factory.create().import(
            source = ByteArrayInputStream("preserve this encrypted object".toByteArray()),
            displayName = "preserve.bin",
            mimeType = "application/octet-stream",
            vaultPassphrase = "correct horse battery".toCharArray()
        )
        val root = File(context.noBackupFilesDir, "private_vault")
        val catalog = File(root, "catalog.enc")
        val objectFile = File(root, "staged").listFiles().orEmpty().single { it.extension == "vault" }
        assertTrue(objectFile.isFile)
        assertTrue(catalog.delete())

        try {
            factory.openByPassword("new empty vault password".toCharArray())
            fail("A missing catalogue must require restore instead of creating an empty Vault.")
        } catch (failure: VaultRestoreRequiredException) {
            assertTrue(failure.message.orEmpty().contains("Restore your previous Vault backup"))
        }
        assertFalse(catalog.exists())
        assertTrue(objectFile.isFile)
        try {
            factory.create().import(
                source = ByteArrayInputStream("must not create a replacement empty Vault".toByteArray()),
                displayName = "must-not-appear.bin",
                mimeType = "application/octet-stream",
                vaultPassphrase = "new empty vault password".toCharArray()
            )
            fail("Import must require recovery when the previous catalogue is missing.")
        } catch (failure: VaultRestoreRequiredException) {
            assertTrue(failure.message.orEmpty().contains("Restore your previous Vault backup"))
        }
        assertTrue(objectFile.isFile)
        assertEquals(1, File(root, "staged").listFiles().orEmpty().count { it.extension == "vault" })
    }

    @Test
    fun savedVaultChannelOnAnyTelegramAccountRequiresRecoveryBeforeEmptyInitialization() {
        val disconnectedAccount = CloudAccount.new(
            provider = CloudProvider.TELEGRAM,
            displayName = "Telegram Account 01",
            enabled = false
        )
        val secondAccount = CloudAccount.new(
            provider = CloudProvider.TELEGRAM,
            displayName = "Telegram Account 02"
        )
        val unrelatedAccount = CloudAccount.new(
            provider = CloudProvider.GOOGLE_DRIVE,
            displayName = "Google Drive"
        )
        val savedChannels = mapOf(secondAccount.id to 987654321L)

        assertFalse(
            TelegramVaultRecoveryGuardPolicy.hasSavedChannelForAnyAccount(
                listOf(disconnectedAccount, unrelatedAccount),
                savedChannels::get
            )
        )
        assertTrue(
            TelegramVaultRecoveryGuardPolicy.hasSavedChannelForAnyAccount(
                listOf(disconnectedAccount, secondAccount, unrelatedAccount),
                savedChannels::get
            )
        )
    }

    @Test
    fun legacyGalleryProofCannotAuthorizeDeletionAfterVaultRenameOrEntryRemoval() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AndroidVaultImportServiceFactory(context)
        val fixtureId = System.nanoTime()
        val sourceUri = Uri.parse("content://media/external/images/media/$fixtureId")
        val originalName = "gallery-source-$fixtureId.jpg"

        // Import directly into the encrypted Vault. AndroidKeyStore-backed pending-queue
        // encryption is device-only and is not available in this Robolectric JVM test.
        val importedResult = factory.create().import(
            source = ByteArrayInputStream("gallery source fixture".toByteArray()),
            displayName = originalName,
            mimeType = "image/jpeg",
            vaultPassphrase = "correct horse battery".toCharArray()
        )
        val importedCatalog = factory.openCatalog("correct horse battery".toCharArray())
        val imported = importedCatalog.files.single { it.fileId == importedResult.fileId }
        val objectId = requireNotNull(imported.localEncryptedObjectId)
        // A legacy URI-only proof has no content fingerprint. It must never authorize
        // deletion after an external Gallery app may have replaced the item at this URI.
        context.getSharedPreferences("vault_gallery_import_sources", Context.MODE_PRIVATE)
            .edit()
            .putString("verified_source_file_$sourceUri", imported.fileId + "|" + objectId)
            .commit()
        assertFalse(factory.isGallerySourceVerified(sourceUri))

        val renamed = factory.updateCatalog("correct horse battery".toCharArray(), VaultKind.ORIGINAL) { latest ->
            latest.copy(files = latest.files.map { file ->
                if (file.fileId == imported.fileId) file.copy(encryptedName = "renamed-gallery-source.jpg") else file
            })
        }
        assertEquals("renamed-gallery-source.jpg", renamed.files.single { it.fileId == imported.fileId }.encryptedName)
        assertFalse("A legacy proof must remain unauthorized after rename.", factory.isGallerySourceVerified(sourceUri))

        factory.updateCatalog("correct horse battery".toCharArray(), VaultKind.ORIGINAL) { latest ->
            latest.copy(files = latest.files.filterNot { it.fileId == imported.fileId })
        }
        assertFalse("A removed Vault entry must no longer authorize Gallery original deletion.", factory.isGallerySourceVerified(sourceUri))
    }
}
