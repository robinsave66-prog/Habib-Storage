package com.habib.storage.cloud

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.work.WorkInfo
import androidx.work.WorkManager
import android.provider.MediaStore
import com.habib.storage.AppUserPreferences
import com.habib.storage.vault.EncryptedVaultCatalogStore
import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogCodec
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultGalleryExportPolicy
import com.habib.storage.vault.VaultEncryptedStagedFileStore
import com.habib.storage.vault.VaultFileCrypto
import com.habib.storage.vault.LocalVaultRecoveryArchive
import com.habib.storage.vault.LocalVaultIncrementalBackupStore
import com.habib.storage.vault.LocalVaultBackupScheduler
import com.habib.storage.vault.LocalVaultBackupConfiguration
import com.habib.storage.vault.LocalVaultBackupStatus
import com.habib.storage.vault.LocalVaultIncrementalBackupWorker
import com.habib.storage.vault.LocalVaultRestoreGate
import com.habib.storage.vault.VaultKind
import com.habib.storage.telegram.TelegramVaultChannelCandidate
import com.habib.storage.telegram.TelegramVaultRecoveryStateStore
import com.habib.storage.vault.WipingByteArrayOutputStream
import com.habib.storage.vault.PendingVaultImportStore
import java.io.InputStream
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.FileInputStream
import java.security.MessageDigest

data class OpenedPrivateVault(val catalog: VaultCatalog, val kind: VaultKind)

/** Conservative recovery check: a saved channel on any Telegram account blocks empty initialization. */
internal object TelegramVaultRecoveryGuardPolicy {
    fun hasSavedChannelForAnyAccount(
        accounts: List<CloudAccount>,
        channelIdForAccount: (String) -> Long?
    ): Boolean = accounts
        .asSequence()
        .filter { it.provider == CloudProvider.TELEGRAM }
        .any { account -> channelIdForAccount(account.id) != null }
}


/** Private Vault pipeline backed only by Android no-backup app-private storage. */
class AndroidVaultImportServiceFactory(
    context: Context,
    currentTimeMillis: () -> Long = System::currentTimeMillis
) {
    private val appContext = context.applicationContext
    private val previewCache by lazy { VaultPreviewCache(File(appContext.cacheDir, PREVIEW_DIRECTORY)) }

    init {
        synchronized(PREVIEW_PROCESS_LOCK) {
            if (!processPreviewCacheCleaned) {
                clearPreviewCache()
                processPreviewCacheCleaned = true
            }
        }
    }

    private val unlockLockout = VaultUnlockLockout(appContext, currentTimeMillis)
    private val pendingImports = PendingVaultImportStore(appContext)
    private val gallerySourceFingerprints by lazy { GallerySourceFingerprintStore(appContext) }
    private val fakePasswordManager by lazy { FakeVaultPasswordManager(privateRoot()) }
    private val originalPasswordManager by lazy { OriginalVaultPasswordManager(privateRoot()) }

    fun create(kind: VaultKind = VaultKind.ORIGINAL): VaultImportService {
        val root = privateRoot()
        val crypto = VaultFileCrypto()
        val stagedStore = VaultEncryptedStagedFileStore(File(root, stagedDirectory(kind)), crypto)
        val catalogStore = EncryptedVaultCatalogStore(
            File(root, catalogFileName(kind)),
            crypto,
            uploadsAllowedIfNew = kind == VaultKind.ORIGINAL
        )
        var firstInitializationAllowed = false
        val catalogFile = File(root, catalogFileName(kind))
        val registrar = VaultCatalogImportRegistrar(
            catalogStore = catalogStore,
            settingsProvider = if (kind == VaultKind.ORIGINAL) {
                BackupSettingsRepository(appContext)::getSettings
            } else {
                { BackupSettings(mode = BackupSettings.MODE_MANUAL_ONLY) }
            },
            uploadEnabled = kind == VaultKind.ORIGINAL
        )
        return VaultImportService(
            stage = { input, passphrase ->
                if (kind == VaultKind.ORIGINAL && !catalogFile.isFile) {
                    if (hasRecoverableVaultDataWithoutOriginalCatalog()) {
                        throw VaultRestoreRequiredException(
                            "Your previous Vault data or a Telegram Vault backup was found, but its local encrypted catalogue is missing. Restore your previous Vault backup before importing new files. Existing encrypted files and cloud backups have been left untouched."
                        )
                    }
                    firstInitializationAllowed = true
                }
                stagedStore.store(input, passphrase)
            },
            register = { entry, stagedObject, passphrase ->
                if (!catalogFile.isFile) {
                    check(kind == VaultKind.ORIGINAL && firstInitializationAllowed) {
                        "The Vault catalogue disappeared during import. Restore your previous Vault backup; no empty catalogue was created."
                    }
                    catalogStore.save(VaultCatalog(uploadsAllowed = true), passphrase.copyOf())
                    firstInitializationAllowed = false
                }
                val registered = registrar.registerStagedFile(entry, stagedObject, passphrase)
                if (kind == VaultKind.ORIGINAL) {
                    LocalVaultBackupScheduler.enqueue(appContext)
                    VaultCloudBackupScheduler.enqueue(appContext)
                }
                registered
            }
        )
    }

    /**
     * Opens an existing encrypted catalogue or creates an empty one on first use.
     * The supplied password is consumed and cleared by the store.
     */
    fun enqueueLockedImport(
        source: InputStream,
        displayName: String,
        mimeType: String?,
        isVideo: Boolean,
        isAudio: Boolean = false,
        sourceUri: Uri? = null
    ): String {
        val prefs = sourceUri?.let {
            appContext.getSharedPreferences(GALLERY_IMPORT_PREFERENCES, Context.MODE_PRIVATE)
        }
        synchronized(galleryImportLock) {
            val sourceKey = sourceUri?.toString()
            if (sourceKey != null && prefs != null) {
                val proofKey = GallerySourceProofPolicy.proofKey(sourceKey)
                val verifiedProof = prefs.getString(proofKey, null)
                val proofParts = verifiedProof?.split('|', limit = 3).orEmpty()
                val proofStillValid = proofParts.size == 3 &&
                    proofParts[0].isNotBlank() && proofParts[1].isNotBlank() &&
                    gallerySourceFingerprints.isValid(proofParts[2]) &&
                    runCatching {
                        VaultEncryptedStagedFileStore(File(privateRoot(), STAGED_DIRECTORY))
                            .containsObject(proofParts[1]) &&
                            gallerySourceFingerprints.matches(
                                proofParts[2],
                                gallerySourceFingerprints.fingerprint(sourceUri!!)
                            )
                    }.getOrDefault(false)
                check(!proofStillValid) {
                    "This exact Gallery file is already verified in Private Vault."
                }
                if (verifiedProof != null && !proofStillValid) {
                    val legacyVerified = prefs.getStringSet(VERIFIED_GALLERY_SOURCES, emptySet()).orEmpty() - sourceKey
                    check(prefs.edit().remove(proofKey)
                        .putStringSet(VERIFIED_GALLERY_SOURCES, legacyVerified).commit()) {
                        "A stale Gallery verification record could not be cleared safely."
                    }
                }

                val existingId = prefs.all.entries.firstOrNull { (key, value) ->
                    key.startsWith(PENDING_SOURCE_PREFIX) && value == sourceKey
                }?.key?.removePrefix(PENDING_SOURCE_PREFIX)
                if (!existingId.isNullOrBlank()) {
                    val pendingFingerprint = prefs.getString("$PENDING_SOURCE_FINGERPRINT_PREFIX$existingId", null)
                    val samePendingSource = pendingFingerprint?.let { expected ->
                        runCatching {
                            gallerySourceFingerprints.matches(expected, gallerySourceFingerprints.fingerprint(sourceUri!!))
                        }.getOrDefault(false)
                    } ?: false
                    if (samePendingSource) {
                        source.close()
                        return existingId
                    }
                    check(prefs.edit()
                        .remove("$PENDING_SOURCE_PREFIX$existingId")
                        .remove("$PENDING_SOURCE_FINGERPRINT_PREFIX$existingId")
                        .commit()) {
                        "A stale pending Gallery identity record could not be cleared safely."
                    }
                }
            }

            val destinationFolder = when {
                isVideo -> PendingVaultImportStore.VIDEOS_FOLDER
                isAudio -> PendingVaultImportStore.AUDIO_FOLDER
                else -> PendingVaultImportStore.PICTURES_FOLDER
            }
            val idAndFingerprint = if (sourceUri != null) {
                gallerySourceFingerprints.consumeAndFingerprint(source) { fingerprintedSource ->
                    pendingImports.enqueue(fingerprintedSource, displayName, mimeType, destinationFolder)
                }
            } else {
                pendingImports.enqueue(source, displayName, mimeType, destinationFolder) to null
            }
            val id = idAndFingerprint.first
            val fingerprint = idAndFingerprint.second
            if (sourceKey != null && prefs != null) {
                val editor = prefs.edit().putString("$PENDING_SOURCE_PREFIX$id", sourceKey)
                if (fingerprint != null) editor.putString("$PENDING_SOURCE_FINGERPRINT_PREFIX$id", fingerprint)
                check(editor.commit()) {
                    "The encrypted Vault transfer was queued, but its duplicate-protection record could not be saved."
                }
            }
            return id
        }
    }

    fun pendingImportCount(): Int = pendingImports.pendingCount()

    fun isGallerySourcePending(uri: Uri): Boolean = synchronized(galleryImportLock) {
        appContext.getSharedPreferences(GALLERY_IMPORT_PREFERENCES, Context.MODE_PRIVATE)
            .all.entries.any { (key, value) -> key.startsWith(PENDING_SOURCE_PREFIX) && value == uri.toString() }
    }

    fun isGallerySourceVerified(uri: Uri): Boolean = synchronized(galleryImportLock) {
        val prefs = appContext.getSharedPreferences(GALLERY_IMPORT_PREFERENCES, Context.MODE_PRIVATE)
        val proofKey = GallerySourceProofPolicy.proofKey(uri.toString())
        val proof = prefs.getString(proofKey, null) ?: return@synchronized false
        val proofParts = proof.split('|', limit = 3)
        if (proofParts.size != 3 || proofParts[0].isBlank() || proofParts[1].isBlank() ||
            !gallerySourceFingerprints.isValid(proofParts[2])
        ) {
            check(prefs.edit().remove(proofKey).commit()) {
                "A legacy Gallery proof could not be cleared safely; import was stopped."
            }
            return@synchronized false
        }
        val objectExists = runCatching {
            VaultEncryptedStagedFileStore(File(privateRoot(), STAGED_DIRECTORY)).containsObject(proofParts[1])
        }.getOrDefault(false)
        if (!objectExists) return@synchronized false
        val currentFingerprint = runCatching { gallerySourceFingerprints.fingerprint(uri) }.getOrNull()
            ?: return@synchronized false
        if (!gallerySourceFingerprints.matches(proofParts[2], currentFingerprint)) {
            check(prefs.edit().remove(proofKey).commit()) {
                "The Gallery file changed after its earlier Vault import. Its old verification proof was cleared; import the current file before removing it."
            }
            return@synchronized false
        }
        true
    }

    /**
     * Records deletion evidence only after the current Gallery bytes match the
     * authenticated plaintext of the exact encrypted object imported into Vault.
     */
    fun recordGallerySourceProof(
        uri: Uri,
        file: VaultCatalogFile,
        vaultPassphrase: CharArray,
        kind: VaultKind = VaultKind.ORIGINAL
    ): Boolean {
        val objectId = file.localEncryptedObjectId ?: run {
            vaultPassphrase.fill('\u0000')
            return false
        }
        if (kind != VaultKind.ORIGINAL) {
            vaultPassphrase.fill('\u0000')
            return false
        }
        try {
            val sourceFingerprint = gallerySourceFingerprints.fingerprint(uri)
            val staged = VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
            val importedFingerprint = gallerySourceFingerprints.produceAndFingerprint { output ->
                staged.openEncrypted(objectId).use { encrypted ->
                    VaultFileCrypto().decrypt(encrypted, output, vaultPassphrase.copyOf())
                }
            }.second
            if (!gallerySourceFingerprints.matches(sourceFingerprint, importedFingerprint)) return false
            synchronized(galleryImportLock) {
                val prefs = appContext.getSharedPreferences(GALLERY_IMPORT_PREFERENCES, Context.MODE_PRIVATE)
                check(prefs.edit()
                    .putString(
                        GallerySourceProofPolicy.proofKey(uri.toString()),
                        "${file.fileId}|${objectId}|${sourceFingerprint}"
                    )
                    .commit()) { "Could not safely save the Gallery file identity proof." }
            }
            return true
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    fun reconcileVerifiedGallerySources(catalog: VaultCatalog) = synchronized(galleryImportLock) {
        val prefs = appContext.getSharedPreferences(GALLERY_IMPORT_PREFERENCES, Context.MODE_PRIVATE)
        val retainedIds = (catalog.files.map { it.fileId } + catalog.recycleBin.map { it.file.fileId }).toSet()
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(VERIFIED_SOURCE_FILE_PREFIX) }.forEach { key ->
            val proofParts = prefs.getString(key, null)?.split('|', limit = 3).orEmpty()
            if (proofParts.size != 3 || proofParts[0].isBlank() || proofParts[1].isBlank() ||
                !gallerySourceFingerprints.isValid(proofParts[2]) ||
                proofParts[0] !in retainedIds ||
                !runCatching {
                    VaultEncryptedStagedFileStore(File(privateRoot(), STAGED_DIRECTORY)).containsObject(proofParts[1])
                }.getOrDefault(false)
            ) editor.remove(key)
        }
        check(editor.commit()) { "Could not persist Gallery source verification reconciliation." }
    }

    /** Invalidate deletion proofs before a catalogue write; reconciliation restores only live entries. */
    private fun invalidateVerifiedGallerySources() = synchronized(galleryImportLock) {
        val prefs = appContext.getSharedPreferences(GALLERY_IMPORT_PREFERENCES, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(VERIFIED_SOURCE_FILE_PREFIX) }.forEach(editor::remove)
        check(editor.commit()) { "Could not safely invalidate Gallery source verification proofs." }
    }

    fun markGallerySourceRemoved(uri: Uri) {
        synchronized(galleryImportLock) {
            val prefs = appContext.getSharedPreferences(GALLERY_IMPORT_PREFERENCES, Context.MODE_PRIVATE)
            val verified = prefs.getStringSet(VERIFIED_GALLERY_SOURCES, emptySet()).orEmpty().toMutableSet()
            verified.remove(uri.toString())
            val editor = prefs.edit()
                // The actual deletion proof is stored under this per-URI key. Removing only
                // the legacy StringSet left stale proof behind when MediaStore reused an ID.
                .remove(GallerySourceProofPolicy.proofKey(uri.toString()))
                .remove(PENDING_SOURCE_FINGERPRINT_PREFIX + uri.toString())
                .putStringSet(VERIFIED_GALLERY_SOURCES, verified)
            prefs.all.entries
                .filter { (key, value) -> key.startsWith(PENDING_SOURCE_PREFIX) && value == uri.toString() }
                .forEach { (key, _) ->
                    val queueId = key.removePrefix(PENDING_SOURCE_PREFIX)
                    editor.remove(key).remove("$PENDING_SOURCE_FINGERPRINT_PREFIX$queueId")
                }
            check(editor.commit()) {
                "Could not clear Gallery verification evidence after the original was removed."
            }
        }
    }

    fun openCatalog(vaultPassphrase: CharArray): VaultCatalog =
        openCatalogForKind(VaultKind.ORIGINAL, vaultPassphrase, processPendingImports = true)

    /** Authenticate an Original Vault password without processing queued imports or mutating its catalogue. */
    fun verifyOriginalVaultPassword(vaultPassphrase: CharArray): VaultCatalog =
        openCatalogForKind(VaultKind.ORIGINAL, vaultPassphrase, processPendingImports = false)

    private fun openCatalogForKind(
        kind: VaultKind,
        vaultPassphrase: CharArray,
        processPendingImports: Boolean
    ): VaultCatalog {
        val file = File(privateRoot(), catalogFileName(kind))
        val store = EncryptedVaultCatalogStore(
            file,
            VaultFileCrypto(),
            uploadsAllowedIfNew = kind == VaultKind.ORIGINAL
        )
        try {
            val opened = if (file.isFile) store.load(vaultPassphrase.copyOf()) else {
                if (kind == VaultKind.ORIGINAL && hasRecoverableVaultDataWithoutOriginalCatalog()) {
                    throw VaultRestoreRequiredException(
                        "Your previous Vault data or a Telegram Vault backup was found, but its local encrypted catalogue is missing. Restore your previous Vault backup before opening or creating a new one. Existing encrypted files and cloud backups have been left untouched."
                    )
                }
                val emptyCatalog = VaultCatalog(uploadsAllowed = kind == VaultKind.ORIGINAL)
                store.save(emptyCatalog, vaultPassphrase.copyOf())
                emptyCatalog
            }
            if (processPendingImports && kind == VaultKind.ORIGINAL) {
                // The legacy gallery transfer queue belongs only to the Original Vault.
                // Decoy unlocks must never consume or expose these queued items.
                runCatching {
                    val importedFileIdsByQueue = mutableMapOf<String, String>()
                    pendingImports.importAll(
                        importOne = { encryptedInput, metadata ->
                            val imported = create(VaultKind.ORIGINAL).import(
                                source = encryptedInput,
                                displayName = metadata.displayName,
                                mimeType = metadata.mimeType,
                                vaultPassphrase = vaultPassphrase.copyOf(),
                                folder = metadata.folder
                            )
                            importedFileIdsByQueue[metadata.queueId] =
                                imported.fileId + "|" + requireNotNull(imported.localEncryptedObjectId)
                        },
                        onImported = { metadata ->
                            synchronized(galleryImportLock) {
                                val prefs = appContext.getSharedPreferences(GALLERY_IMPORT_PREFERENCES, Context.MODE_PRIVATE)
                                val sourceUri = prefs.getString("$PENDING_SOURCE_PREFIX${metadata.queueId}", null)
                                val proof = importedFileIdsByQueue[metadata.queueId]
                                val fingerprint = prefs.getString(
                                    "$PENDING_SOURCE_FINGERPRINT_PREFIX${metadata.queueId}", null
                                )
                                val editor = prefs.edit()
                                    .remove("$PENDING_SOURCE_PREFIX${metadata.queueId}")
                                    .remove("$PENDING_SOURCE_FINGERPRINT_PREFIX${metadata.queueId}")
                                if (sourceUri != null && !proof.isNullOrBlank() &&
                                    !fingerprint.isNullOrBlank() && gallerySourceFingerprints.isValid(fingerprint)
                                ) {
                                    editor.putString(VERIFIED_SOURCE_FILE_PREFIX + sourceUri, "$proof|$fingerprint")
                                }
                                check(editor.commit()) {
                                    "Could not safely persist the imported Gallery file identity."
                                }
                            }
                        }
                    )
                }
            }
            val result = if (processPendingImports) store.load(vaultPassphrase.copyOf()) else opened
            if (kind == VaultKind.ORIGINAL) reconcileVerifiedGallerySources(result)
            if (kind == VaultKind.ORIGINAL) {
                retryPendingTelegramManifest(result, vaultPassphrase.copyOf())
            }
            return result
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    /** Password routing: either credential opens only its matching encrypted catalogue. */
    fun openByPassword(vaultPassphrase: CharArray): OpenedPrivateVault {
        try {
            unlockLockout.requireUnlocked()
            originalPasswordManager.recoverInterruptedMigration()
            val originalFile = File(privateRoot(), catalogFileName(VaultKind.ORIGINAL))
            if (!originalFile.isFile) {
                LocalVaultRecoveryArchive(privateRoot(), VaultKind.ORIGINAL).recoverInterruptedRestore()
                if (hasRecoverableVaultDataWithoutOriginalCatalog()) {
                    throw VaultRestoreRequiredException(
                        "Your previous Vault data or a Telegram Vault backup was found, but its local encrypted catalogue is missing. Restore your previous Vault backup before opening or creating a new one. Existing encrypted files and cloud backups have been left untouched."
                    )
                }
                val firstVault = openCatalogForKind(VaultKind.ORIGINAL, vaultPassphrase.copyOf(), processPendingImports = true)
                unlockLockout.recordSuccess()
                return OpenedPrivateVault(firstVault, VaultKind.ORIGINAL)
            }
            // A stale marker must not prevent opening a valid existing Vault; the
            // recovery path itself still refuses to overwrite inconsistent data.
            runCatching { LocalVaultRecoveryArchive(privateRoot(), VaultKind.ORIGINAL).recoverInterruptedRestore() }
            // Fall back to Fake Vault only when authentication fails. If the Original
            // password decrypts the catalogue but its contents are invalid, surface that
            // real data/format error instead of silently opening another namespace.
            val original = try {
                openCatalogForKind(VaultKind.ORIGINAL, vaultPassphrase.copyOf(), processPendingImports = true)
            } catch (_: SecurityException) {
                null
            }
            if (original != null) {
                unlockLockout.recordSuccess()
                return OpenedPrivateVault(original, VaultKind.ORIGINAL)
            }

            // Only repair the Fake namespace after Original authentication failed;
            // a Fake Vault recovery issue must never prevent access to Original Vault.
            fakePasswordManager.recoverInterruptedMigration()
            val fakeFile = File(privateRoot(), catalogFileName(VaultKind.FAKE))
            if (fakeFile.isFile) {
                val fake = try {
                    openCatalogForKind(VaultKind.FAKE, vaultPassphrase.copyOf(), processPendingImports = false)
                } catch (_: SecurityException) {
                    null
                }
                if (fake != null) {
                    unlockLockout.recordSuccess()
                    return OpenedPrivateVault(fake, VaultKind.FAKE)
                }
            }
            unlockLockout.recordFailure()
            throw IllegalArgumentException("Incorrect Vault password.")
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    /** Change the Original Vault password after re-encrypting its catalogue and local objects. */
    fun changeOriginalVaultPassword(currentPassphrase: CharArray, newPassphrase: CharArray): String? {
        // Keep a short-lived copy because the migration manager consumes both arguments.
        // The Keystore credential is refreshed only after the on-device Vault migration commits.
        val backupPassword = newPassphrase.copyOf()
        try {
            try {
                OriginalVaultPasswordManager(privateRoot()).change(currentPassphrase, newPassphrase)
                previewCache.removeAllForKind(VaultKind.ORIGINAL)
            } finally {
                currentPassphrase.fill('\u0000')
            }

            return try {
                val configuration = LocalVaultBackupConfiguration(appContext)
                if (!configuration.isConfigured()) {
                    "Automatic local backup is not configured. Choose a phone-local Internal storage or SD card folder to enable it."
                } else {
                    configuration.updateVaultPasswordAfterRotation(backupPassword)
                    LocalVaultBackupScheduler.enqueue(appContext)
                    null
                }
            } catch (failure: Exception) {
                val warning = "Vault password changed, but local backup refresh failed. Keep the app data and reconfigure/repair local backup before relying on recovery. ${failure.message ?: "Unknown backup error."}"
                runCatching { LocalVaultBackupStatus(appContext).markFailure(warning) }
                warning
            }
        } finally {
            backupPassword.fill('\u0000')
        }
    }

    /** Creates the separate decoy catalogue only after the Original password is verified. */
    fun createFakeVault(originalPassphrase: CharArray, fakePassphrase: CharArray) =
        fakePasswordManager.create(originalPassphrase, fakePassphrase)

    /** Change the Fake Vault password after authenticating both vault credentials. */
    fun changeFakeVaultPassword(
        originalPassphrase: CharArray,
        currentFakePassphrase: CharArray,
        newFakePassphrase: CharArray
    ) {
        fakePasswordManager.change(originalPassphrase, currentFakePassphrase, newFakePassphrase)
        previewCache.removeAllForKind(VaultKind.FAKE)
    }

    /** Recover a forgotten Fake Vault password using the Original Vault credential. */
    fun recoverFakeVaultPassword(
        originalPassphrase: CharArray,
        newFakePassphrase: CharArray
    ) {
        fakePasswordManager.recover(originalPassphrase, newFakePassphrase)
        previewCache.removeAllForKind(VaultKind.FAKE)
    }

    fun hasFakeVaultRecovery(): Boolean =
        File(privateRoot(), FAKE_RECOVERY_FILE).isFile

    fun saveCatalog(
        catalog: VaultCatalog,
        vaultPassphrase: CharArray,
        kind: VaultKind = VaultKind.ORIGINAL
    ) {
        try {
            EncryptedVaultCatalogStore(
                File(privateRoot(), catalogFileName(kind)),
                VaultFileCrypto(),
                uploadsAllowedIfNew = kind == VaultKind.ORIGINAL
            ).save(catalog, vaultPassphrase.copyOf())
            if (kind == VaultKind.ORIGINAL) {
                // Local metadata changes are authoritative. A Telegram manifest is a
                // secondary index and must never turn a committed phone change into failure.
                LocalVaultBackupScheduler.enqueue(appContext)
                publishAndTrackTelegramManifest(catalog, vaultPassphrase)
            }
        } finally {
            vaultPassphrase.fill(0.toChar())
        }
    }

    /**
     * Applies a metadata change to the latest on-disk catalogue under its cross-process
     * lock. This prevents stale UI snapshots from overwriting backup/upload updates.
     */
    fun updateCatalog(
        vaultPassphrase: CharArray,
        kind: VaultKind = VaultKind.ORIGINAL,
        mutation: (VaultCatalog) -> VaultCatalog
    ): VaultCatalog {
        try {
            val store = EncryptedVaultCatalogStore(
                File(privateRoot(), catalogFileName(kind)),
                VaultFileCrypto(),
                uploadsAllowedIfNew = kind == VaultKind.ORIGINAL
            )
            val updated = if (kind == VaultKind.ORIGINAL) {
                synchronized(galleryImportLock) {
                    // Keep existing proofs while the catalogue write is in progress.
                    // Readers are blocked by this lock; after commit, reconcile the
                    // original proofs against retained file IDs and live encrypted objects.
                    // Clearing first would destroy the very proofs needed for rename retention.
                    val committed = store.update(vaultPassphrase.copyOf(), mutation)
                    reconcileVerifiedGallerySources(committed)
                    committed
                }
            } else {
                store.update(vaultPassphrase.copyOf(), mutation)
            }
            if (kind == VaultKind.ORIGINAL) {
                LocalVaultBackupScheduler.enqueue(appContext)
                publishAndTrackTelegramManifest(updated, vaultPassphrase)
            }
            return updated
        } finally {
            vaultPassphrase.fill(0.toChar())
        }
    }

    private fun publishAndTrackTelegramManifest(
        catalog: VaultCatalog,
        vaultPassphrase: CharArray
    ) {
        val failedAccounts = runCatching {
            publishTelegramManifestsForCatalog(catalog, vaultPassphrase.copyOf())
        }.getOrElse { setOf(MANIFEST_RETRY_UNKNOWN_ACCOUNT) }
        val published = failedAccounts.isEmpty()
        appContext.getSharedPreferences(MANIFEST_RETRY_PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(MANIFEST_RETRY_PENDING, !published)
            .apply()
        if (!published) {
            // Automatic backup has its own durable retry/backoff policy when enabled.
            // Manual-only Vaults retry the pending manifest on the next unlock or edit.
            runCatching { VaultCloudBackupScheduler.enqueue(appContext) }
        }
    }

    private fun retryPendingTelegramManifest(catalog: VaultCatalog, vaultPassphrase: CharArray) {
        val preferences = appContext.getSharedPreferences(MANIFEST_RETRY_PREFERENCES, Context.MODE_PRIVATE)
        if (!preferences.getBoolean(MANIFEST_RETRY_PENDING, false)) return
        publishAndTrackTelegramManifest(catalog, vaultPassphrase)
    }

    private fun publishTelegramManifestsForCatalog(
        catalog: VaultCatalog,
        vaultPassphrase: CharArray,
        targetAccountIds: Set<String>? = null
    ): Set<String> {
        val eligibleAccountIds = (catalog.files.map { it.destinations } +
            catalog.recycleBin.map { it.file.destinations })
            .flatten()
            .filter {
                it.status == com.habib.storage.vault.VaultRemoteCopyStatus.VERIFIED &&
                    !it.remoteObjectId.isNullOrBlank()
            }
            .map { it.accountId }
            .toSet()
        val telegramAccounts = SharedPreferencesCloudAccountRepository(appContext)
            .getAccounts()
            .filter { it.provider == CloudProvider.TELEGRAM }
        val telegramAccountIds = telegramAccounts.map { it.id }.toSet()
        val targetIds = eligibleAccountIds.intersect(telegramAccountIds)
            .let { ids -> if (targetAccountIds == null) ids else ids.intersect(targetAccountIds) }
        if (targetIds.isEmpty()) return emptySet()

        val eligibleAccounts = telegramAccounts.filter { it.id in targetIds }
        val failedAccountIds = linkedSetOf<String>()
        val publisher = TelegramVaultManifestPublisher(
            clients = RegisteredTelegramTdLibClientResolver(appContext),
            channels = TelegramVaultChannelRepository(appContext),
            cacheDirectory = appContext.cacheDir
        )
        targetIds.forEach { accountId ->
            val account = eligibleAccounts.firstOrNull { it.id == accountId }
            // A deliberately disabled account is not an automatic destination.
            if (account == null || !account.enabled) return@forEach
            if (account.connectionState != CloudConnectionState.CONNECTED) {
                failedAccountIds += accountId
                return@forEach
            }
            try {
                publisher.publish(catalog, account, vaultPassphrase.copyOf())
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep account outcomes independent: one offline or failed account
                // must not hide the status of other selected Telegram destinations.
                failedAccountIds += accountId
            }
        }
        return failedAccountIds
    }

    /**
     * Uploads every currently enrolled Original Vault file with a local encrypted
     * staged object to the selected, connected Telegram destinations. Fake Vault
     * is never opened by this worker entry point.
     */
    fun uploadAutomaticVaultFiles(vaultPassphrase: CharArray): List<VaultUploadOperationResult> {
        try {
            val root = privateRoot()
            val crypto = VaultFileCrypto()
            val catalogStore = EncryptedVaultCatalogStore(
                File(root, CATALOG_FILE),
                crypto,
                uploadsAllowedIfNew = true
            )
            val catalog = catalogStore.load(vaultPassphrase.copyOf())
            require(catalog.uploadsAllowed) { "Uploads are disabled for this Vault." }

            val settings = BackupSettingsRepository(appContext).getSettings()
            require(settings.automaticBackupEnabled) { "Automatic Vault backup is disabled." }
            val accounts = SharedPreferencesCloudAccountRepository(appContext)
            val selectedTelegramAccounts = accounts.getAccounts().filter {
                it.provider == CloudProvider.TELEGRAM && it.enabled &&
                    it.id in BackupDestinationRepository(appContext).getSelectedAccountIds()
            }
            // Keep selected but disconnected accounts in the operation's destination set.
            // The coordinator records their failures so WorkManager can retry them.
            val selectedTelegramIds = selectedTelegramAccounts.map { it.id }.toSet()
            val destinationGenerations = selectedTelegramAccounts.associate {
                it.id to it.vaultBackupGeneration
            }
            val disconnectedSelectedIds = selectedTelegramAccounts
                .filter { it.connectionState != CloudConnectionState.CONNECTED }
                .map { it.id }
                .toSet()
            if (selectedTelegramIds.isEmpty()) return emptyList()

            val plan = VaultUploadQueuePlanner.createPlan(
                catalog = catalog,
                settings = settings,
                automaticDestinationIds = selectedTelegramIds,
                retryInterruptedUploads = true,
                destinationGenerations = destinationGenerations
            )
            val fileIds = plan.tasks.map { it.fileId }.distinct()
            if (fileIds.isEmpty()) {
                // Even when every file is already verified, publish a fresh manifest so
                // a second automatic-backup pass refreshes the recovery snapshot.
                val manifestFailures = publishTelegramManifestsForCatalog(
                    catalog,
                    vaultPassphrase.copyOf(),
                    selectedTelegramIds
                )
                return (disconnectedSelectedIds + manifestFailures).map { accountId ->
                    VaultUploadOperationResult(
                        selectedDestinationIds = setOf(accountId),
                        verifiedDestinationIds = emptySet(),
                        failedDestinationIds = setOf(accountId),
                        skippedDestinationIds = emptySet()
                    )
                }
            }

            val telegramProvider = TelegramVaultUploadProvider(
                clients = RegisteredTelegramTdLibClientResolver(appContext),
                channels = TelegramVaultChannelRepository(appContext),
                cacheDirectory = appContext.cacheDir,
                vaultPassphraseProvider = { vaultPassphrase.copyOf() },
                isPremiumAccount = AppUserPreferences(appContext)::isTelegramPremiumDeclared
            )
            val coordinator = VaultUploadOperationCoordinator(
                catalog = EncryptedVaultUploadCatalogAccess(catalogStore),
                stagedFiles = EncryptedVaultUploadStagedFiles(
                    VaultEncryptedStagedFileStore(File(root, STAGED_DIRECTORY), crypto)
                ),
                accounts = accounts,
                settingsProvider = BackupSettingsRepository(appContext)::getSettings,
                automaticDestinationIdsProvider = { selectedTelegramIds },
                providers = TelegramAwareVaultUploadProviderResolver(telegramProvider)
            )

            val results = fileIds.map { fileId ->
                coordinator.execute(
                    fileId = fileId,
                    mode = VaultUploadOperationMode.AUTOMATIC,
                    vaultPassphrase = vaultPassphrase.copyOf()
                )
            }
            // Publish the latest snapshot after every attempt, including retries that
            // failed, so the remote manifest never remains behind the local catalogue.
            val latestCatalog = catalogStore.load(vaultPassphrase.copyOf())
            val manifestFailures = publishTelegramManifestsForCatalog(
                latestCatalog,
                vaultPassphrase.copyOf(),
                selectedTelegramIds
            )
            val alreadyReportedFailures = results.flatMap { it.failedDestinationIds }.toSet()
            val additionalFailures = (disconnectedSelectedIds + manifestFailures) - alreadyReportedFailures
            return results + additionalFailures.map { accountId ->
                VaultUploadOperationResult(
                    selectedDestinationIds = setOf(accountId),
                    verifiedDestinationIds = emptySet(),
                    failedDestinationIds = setOf(accountId),
                    skippedDestinationIds = emptySet()
                )
            }
        } finally {
            vaultPassphrase.fill(0.toChar())
        }
    }

    /**
     * Manually uploads one Original Vault encrypted object to the selected Telegram
     * private-channel destinations. The encrypted local Vault object and catalogue
     * reference remain untouched so the Original Vault stays fully available offline.
     */
    fun uploadFileToTelegram(
        fileId: String,
        vaultPassphrase: CharArray,
        destinationAccountIds: Set<String>
    ): VaultUploadOperationResult {
        require(destinationAccountIds.isNotEmpty()) { "Select at least one connected Telegram account." }
        val root = privateRoot()
        val crypto = VaultFileCrypto()
        val provider = TelegramVaultUploadProvider(
            clients = RegisteredTelegramTdLibClientResolver(appContext),
            channels = TelegramVaultChannelRepository(appContext),
            cacheDirectory = appContext.cacheDir,
            vaultPassphraseProvider = { vaultPassphrase.copyOf() },
            isPremiumAccount = AppUserPreferences(appContext)::isTelegramPremiumDeclared
        )
        val coordinator = VaultUploadOperationCoordinator(
            catalog = EncryptedVaultUploadCatalogAccess(
                EncryptedVaultCatalogStore(File(root, CATALOG_FILE), crypto)
            ),
            stagedFiles = EncryptedVaultUploadStagedFiles(
                VaultEncryptedStagedFileStore(File(root, STAGED_DIRECTORY), crypto)
            ),
            accounts = SharedPreferencesCloudAccountRepository(appContext),
            settingsProvider = BackupSettingsRepository(appContext)::getSettings,
            automaticDestinationIdsProvider = BackupDestinationRepository(appContext)::getSelectedAccountIds,
            providers = TelegramAwareVaultUploadProviderResolver(provider)
        )
        try {
            val result = coordinator.execute(
                fileId = fileId,
                mode = VaultUploadOperationMode.MANUAL,
                manualDestinationIds = destinationAccountIds,
                vaultPassphrase = vaultPassphrase.copyOf()
            )
            if (result.verifiedDestinationIds.isNotEmpty()) {
                val latestCatalog = EncryptedVaultCatalogStore(
                    File(root, CATALOG_FILE),
                    crypto
                ).load(vaultPassphrase.copyOf())
                publishTelegramManifestsForCatalog(
                    latestCatalog,
                    vaultPassphrase,
                    destinationAccountIds
                )
            }
            return result
        } finally {
            vaultPassphrase.fill(0.toChar())
        }
    }

    /**
     * Downloads one verified Telegram replica as encrypted bytes, authenticates it
     * with the Vault password, then publishes the local encrypted object reference.
     * The remote Telegram message is never modified or deleted.
     */
    fun downloadFileFromTelegram(
        fileId: String,
        vaultPassphrase: CharArray
    ): VaultCatalogFile {
        var temporary: File? = null
        try {
            require(fileId.isNotBlank())
            val root = privateRoot()
            val crypto = VaultFileCrypto()
            val catalogStore = EncryptedVaultCatalogStore(File(root, CATALOG_FILE), crypto)
            val catalog = catalogStore.load(vaultPassphrase.copyOf())
            val entry = catalog.files.firstOrNull { it.fileId == fileId }
                ?: throw IllegalArgumentException("Vault file was not found.")
            if (!entry.localEncryptedObjectId.isNullOrBlank()) return entry

            val accounts = SharedPreferencesCloudAccountRepository(appContext)
            val telegramCopy = entry.destinations.firstOrNull { copy ->
                copy.status == com.habib.storage.vault.VaultRemoteCopyStatus.VERIFIED &&
                    !copy.remoteObjectId.isNullOrBlank() &&
                    accounts.getAccounts().any { it.id == copy.accountId && it.vaultBackupGeneration == copy.accountGeneration && it.provider == CloudProvider.TELEGRAM && it.enabled }
            } ?: throw IllegalStateException("No verified Telegram backup is available for this file.")

            val account = accounts.getAccounts().first { it.id == telegramCopy.accountId }
            check(account.connectionState == CloudConnectionState.CONNECTED) {
                "Reconnect the Telegram account that contains this backup before downloading."
            }
            val parts = requireNotNull(telegramCopy.remoteObjectId).split(':')
            require(parts.size == 2)
            val chatId = parts[0].toLongOrNull()?.takeIf { it != 0L }
                ?: throw IllegalStateException("Saved Telegram backup reference is invalid.")
            val messageId = parts[1].toLongOrNull()?.takeIf { it != 0L }
                ?: throw IllegalStateException("Saved Telegram backup reference is invalid.")

            temporary = File.createTempFile("hsv-remote-", ".encrypted", appContext.cacheDir)
            val client = RegisteredTelegramTdLibClientResolver(appContext).resolve(account.id)
            runBlocking(Dispatchers.IO) {
                client.awaitReady()
                client.downloadEncryptedDocument(chatId, messageId, temporary!!)
            }
            check(temporary!!.length() == entry.encryptedObjectSizeBytes) {
                "Downloaded Telegram backup does not match the Vault catalogue size."
            }

            val staged = VaultEncryptedStagedFileStore(File(root, STAGED_DIRECTORY), crypto)
            val imported = FileInputStream(temporary!!).use { encrypted ->
                staged.importEncrypted(
                    encrypted,
                    entry.encryptedObjectSizeBytes,
                    vaultPassphrase.copyOf()
                )
            }
            check(imported.originalSizeBytes == entry.originalSizeBytes) {
                "Downloaded Telegram backup plaintext size does not match the Vault catalogue."
            }
            val updated = entry.copy(localEncryptedObjectId = imported.objectId)
            catalogStore.putFile(updated, vaultPassphrase.copyOf())
            return updated
        } finally {
            temporary?.delete()
            vaultPassphrase.fill('\u0000')
        }
    }

    /**
     * Exports one verified Telegram replica as authenticated plaintext directly
     * into the user's selected SAF folder. No plaintext cache file is created.
     * The remote Telegram message and every cloud copy remain unchanged.
     */
    /**
     * Saves any Vault file into the user's chosen SAF folder. Local encrypted objects
     * are decrypted directly into the destination; Telegram-only entries stream from
     * their verified remote replica without creating a plaintext cache file.
     */
    fun exportFileToPhone(
        file: VaultCatalogFile,
        vaultPassphrase: CharArray,
        treeUri: Uri,
        kind: VaultKind = VaultKind.ORIGINAL
    ): Uri {
        val objectId = file.localEncryptedObjectId
        if (objectId.isNullOrBlank()) {
            require(kind == VaultKind.ORIGINAL) {
                "This Fake Vault file has no local encrypted copy to save."
            }
            return exportFileFromTelegram(file.fileId, vaultPassphrase, treeUri)
        }
        try {
            val mimeType = com.habib.storage.vault.VaultPhoneExportPolicy
                .resolveMimeType(file.encryptedMimeType, file.encryptedName)
            val staged = VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
            return CloudDownloadExportService(appContext).exportGenerated(
                treeUri = treeUri,
                displayName = file.encryptedName,
                mimeType = mimeType,
                expectedSizeBytes = file.originalSizeBytes,
                subfolderName = CloudDownloadFolderPolicy.folderNameFor(mimeType)
            ) { destination ->
                staged.openEncrypted(objectId).use { encrypted ->
                    VaultFileCrypto().decrypt(encrypted, destination, vaultPassphrase.copyOf())
                }
            }
        } finally {
            vaultPassphrase.fill(0.toChar())
        }
    }

    fun exportFileFromTelegram(
        fileId: String,
        vaultPassphrase: CharArray,
        treeUri: Uri
    ): Uri {
        var temporary: File? = null
        try {
            require(fileId.isNotBlank())
            val root = privateRoot()
            val crypto = VaultFileCrypto()
            val catalogStore = EncryptedVaultCatalogStore(File(root, CATALOG_FILE), crypto)
            val catalog = catalogStore.load(vaultPassphrase.copyOf())
            val entry = catalog.files.firstOrNull { it.fileId == fileId }
                ?: throw IllegalArgumentException("Vault file was not found.")
            val accounts = SharedPreferencesCloudAccountRepository(appContext)
            val telegramCopy = entry.destinations.firstOrNull { copy ->
                copy.status == com.habib.storage.vault.VaultRemoteCopyStatus.VERIFIED &&
                    !copy.remoteObjectId.isNullOrBlank() &&
                    accounts.getAccounts().any {
                        it.id == copy.accountId &&
                            it.vaultBackupGeneration == copy.accountGeneration &&
                            it.provider == CloudProvider.TELEGRAM &&
                            it.enabled &&
                            it.connectionState == CloudConnectionState.CONNECTED
                    }
            } ?: throw IllegalStateException("No connected, verified Telegram backup is available for this file.")

            val account = accounts.getAccounts().first { it.id == telegramCopy.accountId }
            val parts = requireNotNull(telegramCopy.remoteObjectId).split(':')
            require(parts.size == 2)
            val chatId = parts[0].toLongOrNull()?.takeIf { it != 0L }
                ?: throw IllegalStateException("Saved Telegram backup reference is invalid.")
            val messageId = parts[1].toLongOrNull()?.takeIf { it != 0L }
                ?: throw IllegalStateException("Saved Telegram backup reference is invalid.")

            temporary = File.createTempFile("hsv-export-", ".encrypted", appContext.cacheDir)
            val client = RegisteredTelegramTdLibClientResolver(appContext).resolve(account.id)
            runBlocking(Dispatchers.IO) {
                client.awaitReady()
                client.downloadEncryptedDocument(chatId, messageId, temporary!!)
            }
            check(temporary!!.length() == entry.encryptedObjectSizeBytes) {
                "Downloaded Telegram backup does not match the Vault catalogue size."
            }

            val exportMimeType = com.habib.storage.vault.VaultPhoneExportPolicy.resolveMimeType(
                entry.encryptedMimeType,
                entry.encryptedName
            )
            return CloudDownloadExportService(appContext).exportGenerated(
                treeUri = treeUri,
                displayName = entry.encryptedName,
                mimeType = exportMimeType,
                expectedSizeBytes = entry.originalSizeBytes,
                subfolderName = CloudDownloadFolderPolicy.folderNameFor(exportMimeType)
            ) { destination ->
                FileInputStream(temporary!!).use { encrypted ->
                    crypto.decrypt(encrypted, destination, vaultPassphrase.copyOf())
                }
            }
        } finally {
            temporary?.delete()
            vaultPassphrase.fill('\u0000')
        }
    }

    /**
     * Decrypts a Telegram-only file directly into the existing app-private preview
     * cache. The encrypted download is temporary and is deleted after preview
     * creation; no permanent plaintext or staged local copy is created.
     */
    fun decryptTelegramPreview(
        file: VaultCatalogFile,
        previewExtension: String,
        vaultPassphrase: CharArray,
        cacheFileId: String = file.fileId
    ): File {
        try {
            return previewCache.getOrCreate(VaultKind.ORIGINAL, cacheFileId, previewExtension) { output ->
                val accounts = SharedPreferencesCloudAccountRepository(appContext)
                val remoteCopy = file.destinations.firstOrNull { copy ->
                    copy.status == com.habib.storage.vault.VaultRemoteCopyStatus.VERIFIED &&
                        !copy.remoteObjectId.isNullOrBlank() &&
                        accounts.getAccounts().any { it.id == copy.accountId && it.vaultBackupGeneration == copy.accountGeneration && it.provider == CloudProvider.TELEGRAM && it.enabled }
                } ?: throw IllegalStateException("No verified Telegram backup is available for this file.")
                val account = accounts.getAccounts().first { it.id == remoteCopy.accountId }
                check(account.connectionState == CloudConnectionState.CONNECTED) {
                    "Reconnect the Telegram account that contains this backup before viewing it."
                }
                val parts = requireNotNull(remoteCopy.remoteObjectId).split(':')
                require(parts.size == 2)
                val chatId = parts[0].toLongOrNull()?.takeIf { it != 0L }
                    ?: throw IllegalStateException("Saved Telegram backup reference is invalid.")
                val messageId = parts[1].toLongOrNull()?.takeIf { it != 0L }
                    ?: throw IllegalStateException("Saved Telegram backup reference is invalid.")
                val encryptedTemporary = File.createTempFile("hsv-remote-", ".encrypted", appContext.cacheDir)
                try {
                    val client = RegisteredTelegramTdLibClientResolver(appContext).resolve(account.id)
                    runBlocking(Dispatchers.IO) {
                        client.awaitReady()
                        client.downloadEncryptedDocument(chatId, messageId, encryptedTemporary)
                    }
                    check(encryptedTemporary.length() == file.encryptedObjectSizeBytes) {
                        "Downloaded Telegram backup does not match the Vault catalogue size."
                    }
                    FileInputStream(encryptedTemporary).use { encrypted ->
                        VaultFileCrypto().decrypt(encrypted, output, vaultPassphrase.copyOf())
                    }
                } finally {
                    encryptedTemporary.delete()
                }
            }.also { preview ->
                if (!preview.isFile || preview.length() != file.originalSizeBytes) {
                    previewCache.remove(VaultKind.ORIGINAL, cacheFileId)
                    throw IllegalStateException("Decrypted Telegram preview size does not match the Vault catalogue.")
                }
            }
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    fun deleteLocalEncryptedObject(objectId: String, kind: VaultKind = VaultKind.ORIGINAL) {
        VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
            .deleteObject(objectId)
    }

    /**
     * Copies one authenticated Vault media object into the matching public media collection.
     * The Vault catalogue and encrypted source object are never changed by this operation.
     */
    fun copyToGallery(
        file: VaultCatalogFile,
        vaultPassphrase: CharArray,
        kind: VaultKind = VaultKind.ORIGINAL
    ): Uri {
        try {
            val objectId = file.localEncryptedObjectId
                ?: throw IllegalStateException("This file has no local encrypted copy to export.")
            val mimeType = VaultGalleryExportPolicy.resolveMimeType(file.encryptedMimeType, file.encryptedName)
                ?: throw IllegalArgumentException("Only image, video, and audio files can be copied to Gallery.")
            val mediaKind = VaultGalleryExportPolicy.mediaKind(mimeType)
                ?: throw IllegalArgumentException("Only image, video, and audio files can be copied to Gallery.")
            val displayName = VaultGalleryExportPolicy.safeDisplayName(file.encryptedName)
            val staged = VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val collection = when (mediaKind) {
                    com.habib.storage.vault.VaultGalleryMediaKind.IMAGE ->
                        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    com.habib.storage.vault.VaultGalleryMediaKind.VIDEO ->
                        MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    com.habib.storage.vault.VaultGalleryMediaKind.AUDIO ->
                        MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        "${mediaKind.publicDirectory}/Habib Storage"
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = appContext.contentResolver.insert(collection, values)
                    ?: throw IllegalStateException("Android could not create the Gallery copy.")
                try {
                    VaultGalleryCopyVerification.copyAndPublish(
                        expectedSizeBytes = file.originalSizeBytes,
                        openDestination = {
                            appContext.contentResolver.openOutputStream(uri, "w")
                                ?: throw IllegalStateException("Android could not open the Gallery copy for writing.")
                        },
                        decrypt = { countedDestination ->
                            staged.openEncrypted(objectId).use { encrypted ->
                                VaultFileCrypto().decrypt(
                                    encrypted,
                                    countedDestination,
                                    vaultPassphrase.copyOf()
                                )
                            }
                        },
                        publish = {
                            val published = ContentValues().apply {
                                put(MediaStore.MediaColumns.IS_PENDING, 0)
                            }
                            if (appContext.contentResolver.update(uri, published, null, null) <= 0) {
                                throw IllegalStateException("The Gallery copy could not be published.")
                            }
                        },
                        publishedSizeBytes = {
                            runCatching {
                                appContext.contentResolver.query(
                                    uri,
                                    arrayOf(MediaStore.MediaColumns.SIZE),
                                    null,
                                    null,
                                    null
                                )?.use { cursor ->
                                    if (cursor.moveToFirst()) cursor.getLong(0) else null
                                }
                            }.getOrNull()
                        },
                        deleteGalleryCopy = {
                            appContext.contentResolver.delete(uri, null, null)
                        }
                    )
                    return uri
                } catch (failure: Exception) {
                    runCatching { appContext.contentResolver.delete(uri, null, null) }
                    throw failure
                }
            }

            if (appContext.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                throw SecurityException("Allow storage access to copy media to Gallery on Android 8 or 9.")
            }
            val publicRoot = Environment.getExternalStoragePublicDirectory(mediaKind.publicDirectory)
            val directory = File(publicRoot, "Habib Storage")
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("Unable to create the public media folder.")
            }
            check(directory.isDirectory && directory.canonicalFile.parentFile == publicRoot.canonicalFile) {
                "The public media folder is not a safe directory."
            }
            val dot = displayName.lastIndexOf('.')
            val base = if (dot > 0) displayName.substring(0, dot) else displayName
            val extension = if (dot > 0) displayName.substring(dot) else ""
            var destination = File(directory, displayName)
            var suffix = 2
            while (destination.exists()) {
                destination = File(directory, "$base ($suffix)$extension")
                suffix++
                check(suffix < 10_000) { "Unable to choose a unique Gallery filename." }
            }
            try {
                FileOutputStream(destination).use { output ->
                    staged.openEncrypted(objectId).use { encrypted ->
                        VaultFileCrypto().decrypt(encrypted, output, vaultPassphrase.copyOf())
                    }
                    output.fd.sync()
                }
                if (destination.length() != file.originalSizeBytes) {
                    throw IllegalStateException("The Gallery copy size could not be verified; the Vault original was kept.")
                }
                MediaScannerConnection.scanFile(
                    appContext,
                    arrayOf(destination.absolutePath),
                    arrayOf(mimeType),
                    null
                )
                return Uri.fromFile(destination)
            } catch (failure: Exception) {
                destination.delete()
                throw failure
            }
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    /**
     * One restore boundary shared by Vault, Telegram Account, local-folder and ZIP entry points.
     * The worker is gated before cancellation, and old status/configuration is never reported
     * as current after a committed external restore.
     */
    private inline fun <T> withBackupRestoreLifecycle(
        successReason: String,
        action: () -> T
    ): T {
        val configuration = LocalVaultBackupConfiguration(appContext)
        val wasConfigured = configuration.isConfigured()
        val cloudBackupWasConfigured = VaultCloudBackupCredentialStore(appContext).hasCredential()
        val workManager = try {
            WorkManager.getInstance(appContext)
        } catch (failure: IllegalStateException) {
            if (wasConfigured || cloudBackupWasConfigured) {
                throw IllegalStateException(
                    "Automatic backup is configured but WorkManager is unavailable. Restore was stopped before changing Vault data.",
                    failure
                )
            }
            null
        }
        check(LocalVaultRestoreGate.begin(appContext)) {
            "Another Vault restore is already in progress. Wait for it to finish before starting another restore."
        }
        var restoreCommitted = false
        var resumePreviousBackup = false
        var resumePreviousCloudBackup = false
        try {
            if (workManager != null) {
                // Both the phone-local generation worker and Telegram cloud uploader can
                // read or mutate the Original Vault catalogue. Stop and await both before restore.
                runBlocking(Dispatchers.IO) { VaultCloudBackupScheduler.cancelAndAwait(appContext) }
                workManager.cancelUniqueWork(LocalVaultIncrementalBackupWorker.UNIQUE_WORK_NAME).result.get()
                val stillRunning = workManager.getWorkInfosForUniqueWork(
                    LocalVaultIncrementalBackupWorker.UNIQUE_WORK_NAME
                ).get().any { it.state == WorkInfo.State.RUNNING }
                check(!stillRunning) {
                    "Automatic local backup is still finishing. Restore was not started; try again shortly."
                }
            }
            if (wasConfigured) {
                LocalVaultBackupStatus(appContext).markFailure(
                    "Vault restore is in progress. The previous backup status is temporarily invalid."
                )
            } else {
                LocalVaultBackupStatus(appContext).markAfterExternalRestore(
                    false, "Vault restore is in progress; no local backup is connected."
                )
            }
            val result = action()
            restoreCommitted = true
            try {
                configuration.clear()
            } catch (failure: Exception) {
                LocalVaultBackupStatus(appContext).markFailure(
                    "Vault restore completed, but the previous backup connection could not be safely cleared. Automatic backup remains paused: ${failure.message ?: "settings error"}"
                )
                throw failure
            }
            LocalVaultBackupStatus(appContext).markAfterExternalRestore(wasConfigured, successReason)
            return result
        } catch (failure: Exception) {
            if (!restoreCommitted && cloudBackupWasConfigured) {
                resumePreviousCloudBackup = true
            }
            if (!restoreCommitted && wasConfigured && configuration.isConfigured()) {
                LocalVaultBackupStatus(appContext).markFailure(
                    "Restore did not complete. The previous local backup remains connected and is being resumed."
                )
                resumePreviousBackup = true
            } else if (!wasConfigured) {
                LocalVaultBackupStatus(appContext).markAfterExternalRestore(
                    false, "Restore did not complete; no local backup is connected."
                )
            } else if (restoreCommitted) {
                LocalVaultBackupStatus(appContext).markFailure(
                    "Restore completed, but backup settings need attention. Automatic backup remains paused."
                )
            }
            throw failure
        } finally {
            LocalVaultRestoreGate.end(appContext)
            if (resumePreviousBackup) LocalVaultBackupScheduler.enqueue(appContext)
            if (resumePreviousCloudBackup) VaultCloudBackupScheduler.enqueue(appContext)
        }
    }

    private inline fun <T> withRestoreLockout(action: () -> T): T {
        unlockLockout.requireUnlocked()
        return try {
            action().also { unlockLockout.recordSuccess() }
        } catch (failure: SecurityException) {
            unlockLockout.recordFailure()
            throw failure
        }
    }

    private fun validateRestoredOriginalPassword(passphrase: CharArray) {
        fakePasswordManager.requirePasswordDoesNotMatchFake(passphrase)
    }

    /** Writes a passphrase-recoverable encrypted archive without changing local Vault data. */
    fun exportLocalRecovery(
        output: java.io.OutputStream,
        passphrase: CharArray,
        kind: VaultKind = VaultKind.ORIGINAL
    ): LocalVaultRecoveryArchive.ExportResult =
        LocalVaultRecoveryArchive(privateRoot(), kind).export(output, passphrase)

    /** Restores only into an empty namespace after authenticating the catalogue and every object. */
    fun restoreLocalRecovery(
        input: InputStream,
        passphrase: CharArray,
        kind: VaultKind = VaultKind.ORIGINAL,
        existingVaultPassphrase: CharArray? = null
    ): LocalVaultRecoveryArchive.RestoreResult {
        val restore = {
            withRestoreLockout {
                LocalVaultRecoveryArchive(privateRoot(), kind).restore(
                    input, passphrase, existingVaultPassphrase,
                    beforePublish = if (kind == VaultKind.ORIGINAL) ::validateRestoredOriginalPassword else null
                )
            }
        }
        return if (kind == VaultKind.ORIGINAL) {
            withBackupRestoreLifecycle(
                successReason = "Vault was restored from a Recovery ZIP. The previous phone-local backup was disconnected and preserved.",
                action = restore
            )
        } else restore()
    }

    /** Restores a phone-local incremental set with the same password throttling and pre-publish guard. */
    fun restoreLocalIncrementalBackup(
        treeUri: Uri,
        passphrase: CharArray,
        existingVaultPassphrase: CharArray? = null
    ): LocalVaultRecoveryArchive.RestoreResult = withBackupRestoreLifecycle(
        successReason = "Local Vault restore completed. The previous backup connection was cleared; the selected folder will be reconnected only after its Vault identity is verified."
    ) {
        withRestoreLockout {
            LocalVaultIncrementalBackupStore(appContext).restore(
                treeUri, passphrase, existingVaultPassphrase, ::validateRestoredOriginalPassword
            )
        }
    }

    /**
     * Restores a Telegram-only Vault from a selected private channel's encrypted manifest.
     * It refuses to overwrite any existing local Original Vault catalogue.
     */
    fun restoreTelegramVaultManifest(
        accountId: String,
        candidate: TelegramVaultChannelCandidate,
        vaultPassphrase: CharArray
    ): VaultCatalog = withBackupRestoreLifecycle(
        successReason = "Vault was restored from Telegram. The previous phone-local backup was disconnected and preserved."
    ) {
        withRestoreLockout {
            restoreTelegramVaultManifestUnlocked(accountId, candidate, vaultPassphrase)
        }
    }

    private fun restoreTelegramVaultManifestUnlocked(
        accountId: String,
        candidate: TelegramVaultChannelCandidate,
        vaultPassphrase: CharArray
    ): VaultCatalog {
        var encryptedManifest: File? = null
        var plaintextManifest: ByteArray? = null
        try {
            require(accountId.isNotBlank())
            validateRestoredOriginalPassword(vaultPassphrase.copyOf())
            val account = SharedPreferencesCloudAccountRepository(appContext)
                .getAccounts().firstOrNull {
                    it.id == accountId && it.provider == CloudProvider.TELEGRAM &&
                        it.enabled && it.connectionState == CloudConnectionState.CONNECTED
                } ?: throw IllegalStateException("Connect the Telegram account before restoring its Vault.")

            val root = privateRoot()
            val catalogFile = File(root, CATALOG_FILE)
            if (catalogFile.exists()) {
                // Authenticate and inspect an existing catalogue before deciding whether
                // it is safe to replace. Any user files, recycle-bin entries, or custom
                // folders block recovery; a pristine empty first-run catalogue is safe.
                val existing = EncryptedVaultCatalogStore(
                    catalogFile,
                    VaultFileCrypto(),
                    uploadsAllowedIfNew = true
                ).load(vaultPassphrase.copyOf())
                check(
                    existing.files.isEmpty() &&
                        existing.recycleBin.isEmpty() &&
                        existing.folders == VaultCatalog.DEFAULT_FOLDERS
                ) {
                    "A non-empty local Original Vault already exists. It will not be overwritten by Telegram recovery."
                }
            }

            val client = RegisteredTelegramTdLibClientResolver(appContext).resolve(account.id)
            // A candidate may have become stale or been altered after discovery. Recheck
            // channel privacy, exact locator filename and manifest size before download.
            runBlocking(Dispatchers.IO) {
                client.verifyPrivateVaultManifestCandidate(candidate)
            }
            encryptedManifest = File.createTempFile("hsv-manifest-recovery-", ".encrypted", appContext.cacheDir)
            runBlocking(Dispatchers.IO) {
                client.awaitReady()
                client.downloadEncryptedDocument(
                    candidate.chatId,
                    candidate.manifestMessageId,
                    requireNotNull(encryptedManifest)
                )
            }
            check(encryptedManifest!!.length() == candidate.encryptedManifestSizeBytes) {
                "Downloaded Telegram manifest size does not match the selected channel record."
            }

            val plaintext = WipingByteArrayOutputStream()
            try {
                FileInputStream(encryptedManifest!!).use { input ->
                    VaultFileCrypto().decrypt(input, plaintext, vaultPassphrase.copyOf())
                }
                plaintextManifest = plaintext.copyBytes()
            } finally {
                plaintext.wipe()
            }
            val decoded = VaultCatalogCodec.decode(requireNotNull(plaintextManifest))
            plaintextManifest = null // VaultCatalogCodec.decode wipes its input on every exit path.

            val restored = TelegramVaultManifestRecoveryMapper.forAccount(
                decoded,
                account.id,
                candidate.chatId,
                account.vaultBackupGeneration
            )
            check(
                restored.files.size == decoded.files.size &&
                    restored.recycleBin.size == decoded.recycleBin.size
            ) {
                "The selected channel does not match every encrypted Vault manifest reference. No local data was changed."
            }

            // Persist the selected destination first. If the catalogue write fails,
            // retry remains safe because no local Vault data has been published yet.
            TelegramVaultChannelRepository(appContext).saveChannelId(account.id, candidate.chatId)
            EncryptedVaultCatalogStore(
                catalogFile,
                VaultFileCrypto(),
                uploadsAllowedIfNew = true
            ).save(restored, vaultPassphrase.copyOf())
            return restored
        } finally {
            plaintextManifest?.fill(0)
            encryptedManifest?.delete()
            vaultPassphrase.fill(0.toChar())
        }
    }

    /** Finds encrypted Vault manifests in the selected, already-connected Telegram account. */
    fun discoverTelegramVaultManifests(accountId: String): List<TelegramVaultChannelCandidate> {
        require(accountId.isNotBlank())
        val account = SharedPreferencesCloudAccountRepository(appContext).getAccounts().firstOrNull {
            it.id == accountId && it.provider == CloudProvider.TELEGRAM &&
                it.enabled && it.connectionState == CloudConnectionState.CONNECTED
        } ?: throw IllegalStateException("Connect the Telegram account before searching for a Vault.")
        val client = RegisteredTelegramTdLibClientResolver(appContext).resolve(account.id)
        return runBlocking(Dispatchers.IO) {
            client.awaitReady()
            client.discoverPrivateVaultManifestChannels()
        }
    }

    fun hasVault(): Boolean = File(privateRoot(), catalogFileName(VaultKind.ORIGINAL)).isFile ||
        hasRecoverableVaultDataWithoutOriginalCatalog()

    private fun hasRecoverableVaultDataWithoutOriginalCatalog(): Boolean {
        val root = privateRoot()
        val originalCatalog = File(root, CATALOG_FILE)
        if (originalCatalog.isFile) return false
        val staged = File(root, STAGED_DIRECTORY)
        if (staged.isDirectory && staged.listFiles().orEmpty().any { it.isFile || it.isDirectory }) return true
        if (LocalVaultBackupConfiguration(appContext).isConfigured()) return true
        // An encrypted Gallery import may still be waiting for the Original Vault
        // password. Never initialize a new empty catalogue while that recoverable
        // user data exists; if the queue cannot be inspected, fail closed as well.
        if (runCatching { pendingImports.pendingCount() }.getOrElse { return true } > 0) return true
        // A channel reference can outlive the discovery-candidate cache. Check every
        // Telegram account, including disabled/disconnected accounts, before allowing
        // an empty Vault to be initialized.
        if (hasSavedTelegramVaultChannel()) return true
        // Saved Telegram Vault manifest candidates are encrypted in the per-account
        // recovery state. Their presence must offer recovery before empty initialization.
        if (hasPendingTelegramVaultRecovery()) return true
        return root.listFiles().orEmpty().any { entry ->
            entry.name == "catalog.enc.old" ||
                entry.name == "catalog.enc.lock" ||
                entry.name == ".catalog.enc.restore-pending" ||
                entry.name.startsWith(".catalog.enc.restore-") ||
                entry.name == "staged.old" ||
                entry.name == FAKE_CATALOG_FILE ||
                entry.name == FAKE_RECOVERY_FILE ||
                entry.name == "decoy_staged.old" ||
                entry.name.startsWith(".original-vault-rotation-") ||
                entry.name.startsWith(".fake-vault-migration-")
        }
    }

    private fun hasSavedTelegramVaultChannel(): Boolean {
        val telegramAccounts = runCatching {
            SharedPreferencesCloudAccountRepository(appContext).getAccounts()
                .filter { it.provider == CloudProvider.TELEGRAM }
        }.getOrElse { return true }
        if (telegramAccounts.isEmpty()) return false
        val channels = TelegramVaultChannelRepository(appContext)
        return runCatching {
            TelegramVaultRecoveryGuardPolicy.hasSavedChannelForAnyAccount(
                telegramAccounts,
                channels::getChannelId
            )
        }.getOrElse { true }
    }

    private fun hasPendingTelegramVaultRecovery(): Boolean {
        val telegramAccounts = runCatching {
            SharedPreferencesCloudAccountRepository(appContext).getAccounts()
                .filter { it.provider == CloudProvider.TELEGRAM }
        }.getOrElse { return true }
        if (telegramAccounts.isEmpty()) return false
        val recoveryDirectory = File(appContext.noBackupFilesDir, "telegram_vault_recovery_v1")
        val stateStore = TelegramVaultRecoveryStateStore(appContext)
        return telegramAccounts.any { account ->
            val stateFile = File(recoveryDirectory, "${account.id}.state")
            if (!stateFile.isFile) false
            else runCatching { stateStore.load(account.id).candidates.isNotEmpty() }.getOrElse { true }
        }
    }

    fun hasFakeVault(): Boolean =
        File(privateRoot(), catalogFileName(VaultKind.FAKE)).isFile

    private fun catalogFileName(kind: VaultKind): String =
        if (kind == VaultKind.ORIGINAL) CATALOG_FILE else FAKE_CATALOG_FILE

    private fun stagedDirectory(kind: VaultKind): String =
        if (kind == VaultKind.ORIGINAL) STAGED_DIRECTORY else FAKE_STAGED_DIRECTORY

    /**
     * Legacy temporary-preview API retained for existing callers.
     * The caller owns the returned file and must release it when finished.
     */
    fun decryptImagePreview(
        objectId: String,
        previewExtension: String,
        vaultPassphrase: CharArray,
        kind: VaultKind = VaultKind.ORIGINAL
    ): File {
        check(previewExtension in setOf("jpg", "jpeg", "png", "webp", "gif", "img")) {
            "Unsupported private preview image format."
        }
        val directory = File(appContext.cacheDir, PREVIEW_DIRECTORY)
        try {
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("Unable to create private preview cache.")
            }
            check(directory.isDirectory && !java.nio.file.Files.isSymbolicLink(directory.toPath())) {
                "Preview cache is not a safe directory."
            }
            check(directory.canonicalFile.parentFile == appContext.cacheDir.canonicalFile) {
                "Preview cache escaped app-private storage."
            }
            directory.listFiles().orEmpty().forEach { stale ->
                if (stale.isFile && !java.nio.file.Files.isSymbolicLink(stale.toPath()) &&
                    stale.canonicalPath !in activePreviewPaths &&
                    System.currentTimeMillis() - stale.lastModified() > ABANDONED_PREVIEW_MAX_AGE_MS
                ) stale.delete()
            }
            val preview = File.createTempFile("vault-image-preview-", ".$previewExtension", directory)
            try {
                val staged = VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
                staged.openEncrypted(objectId).use { encrypted ->
                    FileOutputStream(preview).use { output ->
                        VaultFileCrypto().decrypt(encrypted, output, vaultPassphrase.copyOf())
                        output.fd.sync()
                    }
                }
                check(preview.isFile && preview.length() > 0L) { "The encrypted image is empty." }
                activePreviewPaths.add(preview.canonicalPath)
                return preview
            } catch (failure: Exception) {
                preview.delete()
                throw failure
            }
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    /**
     * Decrypts an image only into this app's private cache for an in-app preview.
     * The returned file is retained in the bounded app-private cache for reuse.
     */
    fun decryptImagePreview(
        objectId: String,
        previewExtension: String,
        vaultPassphrase: CharArray,
        kind: VaultKind,
        cacheFileId: String
    ): File {
        check(previewExtension in setOf("jpg", "jpeg", "png", "webp", "gif", "img")) {
            "Unsupported private preview image format."
        }
        try {
            return previewCache.getOrCreate(kind, cacheFileId, previewExtension) { output ->
                VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
                    .openEncrypted(objectId).use { encrypted ->
                        VaultFileCrypto().decrypt(encrypted, output, vaultPassphrase.copyOf())
                    }
            }
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    fun decryptVideoPreview(
        objectId: String,
        previewExtension: String,
        vaultPassphrase: CharArray,
        kind: VaultKind,
        cacheFileId: String
    ): File {
        check(previewExtension in setOf("mp4", "m4v", "3gp", "webm", "mkv", "mov")) {
            "Unsupported private preview video format."
        }
        try {
            return previewCache.getOrCreate(kind, cacheFileId, previewExtension) { output ->
                VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
                    .openEncrypted(objectId).use { encrypted ->
                        VaultFileCrypto().decrypt(encrypted, output, vaultPassphrase.copyOf())
                    }
            }
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    fun decryptAudioPreview(
        objectId: String,
        previewExtension: String,
        vaultPassphrase: CharArray,
        kind: VaultKind,
        cacheFileId: String
    ): File {
        check(previewExtension in setOf("mp3", "m4a", "aac", "wav", "ogg", "flac", "opus", "amr")) {
            "Unsupported private preview audio format."
        }
        try {
            return previewCache.getOrCreate(kind, cacheFileId, previewExtension) { output ->
                VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
                    .openEncrypted(objectId).use { encrypted ->
                        VaultFileCrypto().decrypt(encrypted, output, vaultPassphrase.copyOf())
                    }
            }
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    fun decryptPdfPreview(
        objectId: String,
        vaultPassphrase: CharArray,
        kind: VaultKind,
        cacheFileId: String
    ): File {
        try {
            return previewCache.getOrCreate(kind, cacheFileId, "pdf") { output ->
                VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
                    .openEncrypted(objectId).use { encrypted ->
                        VaultFileCrypto().decrypt(encrypted, output, vaultPassphrase.copyOf())
                    }
            }
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    /**
     * Decrypts a video only into app-private cache for in-app playback.
     * The caller must stop playback and delete the returned file when closed.
     */
    fun decryptVideoPreview(
        objectId: String,
        previewExtension: String,
        vaultPassphrase: CharArray,
        kind: VaultKind = VaultKind.ORIGINAL
    ): File {
        check(previewExtension in setOf("mp4", "m4v", "3gp", "webm", "mkv", "mov")) {
            "Unsupported private preview video format."
        }
        val directory = File(appContext.cacheDir, PREVIEW_DIRECTORY)
        try {
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("Unable to create private preview cache.")
            }
            check(directory.isDirectory && !java.nio.file.Files.isSymbolicLink(directory.toPath())) {
                "Preview cache is not a safe directory."
            }
            check(directory.canonicalFile.parentFile == appContext.cacheDir.canonicalFile) {
                "Preview cache escaped app-private storage."
            }
            directory.listFiles().orEmpty().forEach { stale ->
                if (
                    stale.isFile &&
                    !java.nio.file.Files.isSymbolicLink(stale.toPath()) &&
                    stale.canonicalPath !in activePreviewPaths &&
                    System.currentTimeMillis() - stale.lastModified() > ABANDONED_PREVIEW_MAX_AGE_MS
                ) stale.delete()
            }
            val preview = File.createTempFile("vault-video-preview-", ".$previewExtension", directory)
            try {
                val staged = VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
                staged.openEncrypted(objectId).use { encrypted ->
                    FileOutputStream(preview).use { output ->
                        VaultFileCrypto().decrypt(encrypted, output, vaultPassphrase.copyOf())
                        output.fd.sync()
                    }
                }
                check(preview.isFile && preview.length() > 0L) { "The encrypted video is empty." }
                activePreviewPaths.add(preview.canonicalPath)
                return preview
            } catch (failure: Exception) {
                preview.delete()
                throw failure
            }
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }


    /**
     * Decrypts an audio file only into app-private cache for in-app playback.
     * The caller must stop playback and delete the returned file.
     */
    fun decryptAudioPreview(
        objectId: String,
        previewExtension: String,
        vaultPassphrase: CharArray,
        kind: VaultKind = VaultKind.ORIGINAL
    ): File {
        check(previewExtension in setOf("mp3", "m4a", "aac", "wav", "ogg", "flac", "opus", "amr")) {
            "Unsupported private audio preview format."
        }
        val directory = File(appContext.cacheDir, PREVIEW_DIRECTORY)
        try {
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("Unable to create private preview cache.")
            }
            check(directory.isDirectory && !java.nio.file.Files.isSymbolicLink(directory.toPath())) {
                "Preview cache is not a safe directory."
            }
            check(directory.canonicalFile.parentFile == appContext.cacheDir.canonicalFile) {
                "Preview cache escaped app-private storage."
            }
            directory.listFiles().orEmpty().forEach { stale ->
                if (
                    stale.isFile &&
                    !java.nio.file.Files.isSymbolicLink(stale.toPath()) &&
                    stale.canonicalPath !in activePreviewPaths &&
                    System.currentTimeMillis() - stale.lastModified() > ABANDONED_PREVIEW_MAX_AGE_MS
                ) stale.delete()
            }
            val preview = File.createTempFile("vault-audio-preview-", ".$previewExtension", directory)
            try {
                val staged = VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
                staged.openEncrypted(objectId).use { encrypted ->
                    FileOutputStream(preview).use { output ->
                        VaultFileCrypto().decrypt(encrypted, output, vaultPassphrase.copyOf())
                        output.fd.sync()
                    }
                }
                check(preview.isFile && preview.length() > 0L) { "The encrypted audio file is empty." }
                activePreviewPaths.add(preview.canonicalPath)
                return preview
            } catch (failure: Exception) {
                preview.delete()
                throw failure
            }
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }


    /**
     * Decrypts a PDF only into app-private cache for in-app rendering.
     * The caller must close its PdfRenderer and delete the returned file.
     */
    fun decryptPdfPreview(
        objectId: String,
        vaultPassphrase: CharArray,
        kind: VaultKind = VaultKind.ORIGINAL
    ): File {
        val directory = File(appContext.cacheDir, PREVIEW_DIRECTORY)
        try {
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("Unable to create private preview cache.")
            }
            check(directory.isDirectory && !java.nio.file.Files.isSymbolicLink(directory.toPath())) {
                "Preview cache is not a safe directory."
            }
            check(directory.canonicalFile.parentFile == appContext.cacheDir.canonicalFile) {
                "Preview cache escaped app-private storage."
            }
            directory.listFiles().orEmpty().forEach { stale ->
                if (
                    stale.isFile &&
                    !java.nio.file.Files.isSymbolicLink(stale.toPath()) &&
                    stale.canonicalPath !in activePreviewPaths &&
                    System.currentTimeMillis() - stale.lastModified() > ABANDONED_PREVIEW_MAX_AGE_MS
                ) stale.delete()
            }
            val preview = File.createTempFile("vault-pdf-preview-", ".pdf", directory)
            try {
                val staged = VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
                staged.openEncrypted(objectId).use { encrypted ->
                    FileOutputStream(preview).use { output ->
                        VaultFileCrypto().decrypt(encrypted, output, vaultPassphrase.copyOf())
                        output.fd.sync()
                    }
                }
                check(preview.isFile && preview.length() > 0L) { "The encrypted PDF is empty." }
                activePreviewPaths.add(preview.canonicalPath)
                return preview
            } catch (failure: Exception) {
                preview.delete()
                throw failure
            }
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    /**
     * Clears decrypted previews during process-start initialization; Vault lock never calls this.
     */
    fun clearPreviewCache() {
        previewCache.clear()
        val directory = File(appContext.cacheDir, PREVIEW_DIRECTORY)
        directory.listFiles().orEmpty().filter { file ->
            file.isFile && !java.nio.file.Files.isSymbolicLink(file.toPath())
        }.forEach { it.delete() }
        activePreviewPaths.clear()
    }

    fun clearOtherKindPreviewCache(keep: VaultKind) {
        previewCache.clearOtherKind(keep)
    }

    fun findCachedPreview(kind: VaultKind, fileId: String, extension: String): File? =
        previewCache.find(kind, fileId, extension)

    fun invalidatePreviewCache(kind: VaultKind, fileId: String) {
        previewCache.remove(kind, fileId)
    }

    fun invalidatePreviewCaches(
        kind: VaultKind,
        fileIds: Set<String>,
        onInvalidated: (String) -> Unit = {}
    ) {
        previewCache.invalidateFiles(kind, fileIds, onInvalidated)
    }

    /** Preview files are retained until process startup cleanup, LRU eviction, or explicit invalidation. */
    fun releasePreviewFile(preview: File) {
        val directory = File(appContext.cacheDir, PREVIEW_DIRECTORY)
        val safePreview = runCatching { preview.canonicalFile }.getOrNull() ?: return
        if (safePreview.parentFile != directory.canonicalFile) return
        if (java.nio.file.Files.isSymbolicLink(safePreview.toPath())) return
        if (safePreview.name.startsWith("vault-preview-uncached-") ||
            safePreview.name.startsWith("vault-image-preview-") ||
            safePreview.name.startsWith("vault-video-preview-") ||
            safePreview.name.startsWith("vault-audio-preview-") ||
            safePreview.name.startsWith("vault-pdf-preview-")
        ) {
            safePreview.delete()
            activePreviewPaths.remove(safePreview.canonicalPath)
            return
        }
        if (!safePreview.name.startsWith("vault-cache-")) return
        // Cached decrypted files are intentionally reusable after closing the preview.
    }

    private fun privateRoot(): File {
        val root = File(appContext.noBackupFilesDir, VAULT_DIRECTORY)
        if (!root.exists() && !root.mkdirs()) {
            throw IllegalStateException("Unable to create private Vault storage.")
        }
        check(root.isDirectory && root.canonicalFile == root.absoluteFile.canonicalFile) {
            "Private Vault storage path is not a directory."
        }
        return root
    }

    private companion object {
        const val VAULT_DIRECTORY = "private_vault"
        const val STAGED_DIRECTORY = "staged"
        const val CATALOG_FILE = "catalog.enc"
        const val FAKE_CATALOG_FILE = "decoy_catalog.enc"
        const val FAKE_STAGED_DIRECTORY = "decoy_staged"
        const val FAKE_RECOVERY_FILE = "decoy_recovery.enc"
        const val PREVIEW_DIRECTORY = "private_vault_previews"
        const val MANIFEST_RETRY_PREFERENCES = "vault_manifest_retry"
        const val MANIFEST_RETRY_PENDING = "manifest_retry_pending"
        const val MANIFEST_RETRY_UNKNOWN_ACCOUNT = "unknown"
        const val GALLERY_IMPORT_PREFERENCES = "vault_gallery_import_sources"
        const val PENDING_SOURCE_PREFIX = "pending_source_"
        const val PENDING_SOURCE_FINGERPRINT_PREFIX = "pending_source_fingerprint_"
        private val galleryImportLock = Any()
        private val PREVIEW_PROCESS_LOCK = Any()
        @Volatile private var processPreviewCacheCleaned = false
        const val VERIFIED_GALLERY_SOURCES = "verified_gallery_sources"
        const val VERIFIED_SOURCE_FILE_PREFIX = "verified_source_file_"
        const val ABANDONED_PREVIEW_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        private val activePreviewPaths: MutableSet<String> =
            java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    }
}


/** Stable key and pure state helpers for Gallery deletion evidence. */
internal object GallerySourceProofPolicy {
    fun proofKey(sourceUri: String): String = "verified_source_file_" + sourceUri

    fun hasProof(preferences: Map<String, String?>, sourceUri: String): Boolean {
        val parts = preferences[proofKey(sourceUri)]?.split('|', limit = 3).orEmpty()
        return parts.size == 3 && parts.all { it.isNotBlank() } &&
            isValidFingerprint(parts[2])
    }

    fun isValidFingerprint(value: String): Boolean =
        value.matches(Regex("^[a-f0-9]{64}$"))

    fun matchesFingerprint(expected: String, actual: String): Boolean {
        if (!isValidFingerprint(expected) || !isValidFingerprint(actual)) return false
        val expectedBytes = expected.toByteArray(Charsets.US_ASCII)
        val actualBytes = actual.toByteArray(Charsets.US_ASCII)
        return try {
            MessageDigest.isEqual(expectedBytes, actualBytes)
        } finally {
            expectedBytes.fill(0)
            actualBytes.fill(0)
        }
    }

    fun afterSourceRemoved(
        preferences: Map<String, String?>,
        sourceUri: String
    ): Map<String, String?> = preferences - proofKey(sourceUri)
}
