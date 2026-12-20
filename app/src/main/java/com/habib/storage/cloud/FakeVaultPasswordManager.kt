package com.habib.storage.cloud

import com.habib.storage.vault.EncryptedVaultCatalogStore
import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultFileCrypto
import com.habib.storage.vault.VaultKind
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Password management for the isolated Fake Vault namespace.
 *
 * A recovery envelope stores the Fake Vault credential encrypted by the
 * authenticated Original Vault credential. It contains no plaintext password.
 * Every staged object and the catalogue are re-encrypted before the namespace
 * is switched. Old files are retained until the complete new namespace verifies.
 */
internal class FakeVaultPasswordManager(
    private val root: File
) {
    private val crypto = VaultFileCrypto()
    private val catalogFile get() = File(root, FAKE_CATALOG)
    private val stagedDir get() = File(root, FAKE_STAGED)
    private val recoveryFile get() = File(root, RECOVERY_FILE)
    @Volatile private var migrationRecoveryChecked = false

    fun recoverInterruptedMigration() = synchronized(MigrationLock) {
        if (migrationRecoveryChecked) return@synchronized
        val transactions = root.listFiles().orEmpty().filter {
            it.isDirectory && it.name.startsWith(".$MIGRATION_PREFIX")
        }
        val oldStaged = File(root, "$FAKE_STAGED.old")
        val oldCatalog = File(root, "$FAKE_CATALOG.old")
        val oldRecovery = File(root, "$RECOVERY_FILE.old")
        val committed = transactions.any { File(it, COMMITTED_MARKER).isFile }
        val hadRecoveryEnvelope = transactions.any { File(it, HAD_RECOVERY_MARKER).isFile }
        val hadOldCatalog = oldCatalog.exists()
        if (committed) {
            deleteTree(oldStaged)
            oldCatalog.delete()
            oldRecovery.delete()
            transactions.forEach(::deleteTree)
            migrationRecoveryChecked = true
            return@synchronized
        }
        if (oldStaged.exists()) {
            if (stagedDir.exists()) deleteTree(stagedDir)
            move(oldStaged, stagedDir)
        }
        if (oldCatalog.exists()) {
            catalogFile.delete()
            move(oldCatalog, catalogFile)
        }
        if (oldRecovery.exists()) {
            recoveryFile.delete()
            move(oldRecovery, recoveryFile)
        } else if (hadOldCatalog && !hadRecoveryEnvelope) {
            // A legacy Fake Vault had no recovery envelope before this rotation.
            recoveryFile.delete()
        }
        transactions.forEach(::deleteTree)
        migrationRecoveryChecked = true
    }

    fun create(originalPassword: CharArray, fakePassword: CharArray) = synchronized(MigrationLock) {
        try {
            recoverInterruptedMigration()
            requireDifferent(originalPassword, fakePassword)
            verifyOriginal(originalPassword)
            check(!catalogFile.exists()) { "Fake Vault has already been created." }
            check(!recoveryFile.exists()) { "Fake Vault recovery data already exists; contact support before continuing." }
            val store = EncryptedVaultCatalogStore(catalogFile, crypto, uploadsAllowedIfNew = false)
            store.save(VaultCatalog(uploadsAllowed = false), fakePassword.copyOf())
            try {
                writeRecoveryEnvelope(originalPassword, fakePassword)
            } catch (failure: Exception) {
                catalogFile.delete()
                throw failure
            }
        } finally {
            originalPassword.fill('\u0000')
            fakePassword.fill('\u0000')
        }
    }

    /** Change with the current Fake Vault password; also installs/refreshes recovery. */
    fun change(
        originalPassword: CharArray,
        currentFakePassword: CharArray,
        newFakePassword: CharArray
    ) = synchronized(MigrationLock) { rotate(originalPassword, currentFakePassword, newFakePassword) }

    /** Recover without the old Fake Vault password, using its Original-password envelope. */
    fun recover(
        originalPassword: CharArray,
        newFakePassword: CharArray
    ) = synchronized(MigrationLock) {
        var recovered: CharArray? = null
        try {
            recoverInterruptedMigration()
            verifyOriginal(originalPassword)
            recovered = readRecoveryEnvelope(originalPassword.copyOf())
                ?: throw IllegalStateException(
                    "Recovery is not configured for this Fake Vault. To enable recovery, enter the current Fake Vault password once in Change Password."
                )
            rotateVerified(originalPassword.copyOf(), recovered.copyOf(), newFakePassword.copyOf())
        } finally {
            originalPassword.fill('\u0000')
            newFakePassword.fill('\u0000')
            recovered?.fill('\u0000')
        }
    }

    private fun rotate(
        originalPassword: CharArray,
        currentFakePassword: CharArray,
        newFakePassword: CharArray
    ) {
        try {
            recoverInterruptedMigration()
            verifyOriginal(originalPassword)
            rotateVerified(originalPassword.copyOf(), currentFakePassword.copyOf(), newFakePassword.copyOf())
        } finally {
            originalPassword.fill('\u0000')
            currentFakePassword.fill('\u0000')
            newFakePassword.fill('\u0000')
        }
    }

    private fun rotateVerified(
        originalPassword: CharArray,
        oldFakePassword: CharArray,
        newFakePassword: CharArray
    ) {
        var transaction: File? = null
        try {
            requireDifferent(originalPassword, newFakePassword)
            require(newFakePassword.size >= 6) { "Fake Vault password must contain at least 6 characters." }
            val oldCatalog = EncryptedVaultCatalogStore(catalogFile, crypto, false).load(oldFakePassword.copyOf())
            check(!oldCatalog.uploadsAllowed) { "Fake Vault security policy is invalid; password change was stopped." }
            check(stagedDir.isDirectory || oldCatalog.files.none { it.localEncryptedObjectId != null }) {
                "Fake Vault encrypted storage is missing. No data was changed."
            }
            if (!stagedDir.exists()) {
                check(stagedDir.mkdirs()) { "Could not prepare Fake Vault encrypted storage. No data was changed." }
            }
            val referencedObjects = oldCatalog.files.mapNotNull { it.localEncryptedObjectId }.toSet()
            check(referencedObjects.all { objectId ->
                runCatching { File(stagedDir, "$objectId.vault").canonicalFile.parentFile == stagedDir.canonicalFile &&
                    File(stagedDir, "$objectId.vault").isFile &&
                    !Files.isSymbolicLink(File(stagedDir, "$objectId.vault").toPath()) }.getOrDefault(false)
            }) { "A Fake Vault file is missing or unsafe. No password change was committed." }

            val id = UUID.randomUUID().toString()
            val txDir = File(root, ".$MIGRATION_PREFIX$id")
            transaction = txDir
            check(txDir.mkdirs()) { "Could not prepare secure Fake Vault password change." }
            val newStaged = File(txDir, "new_staged")
            check(newStaged.mkdirs()) { "Could not prepare new encrypted storage." }

            // Re-encrypt every staged object, including unreferenced objects, preserving IDs.
            stagedDir.listFiles().orEmpty()
                .filter { it.name.endsWith(OBJECT_SUFFIX) }
                .forEach { source ->
                    check(source.isFile && !Files.isSymbolicLink(source.toPath())) {
                        "Unsafe Fake Vault object found; password change was stopped."
                    }
                    val target = File(newStaged, source.name)
                    reencryptFile(source, target, oldFakePassword, newFakePassword)
                }

            val newCatalogFile = File(txDir, FAKE_CATALOG)
            EncryptedVaultCatalogStore(newCatalogFile, crypto, false).save(
                oldCatalog.copy(uploadsAllowed = false),
                newFakePassword.copyOf()
            )
            // Verify catalogue and every newly encrypted object before switching anything.
            val verified = EncryptedVaultCatalogStore(newCatalogFile, crypto, false).load(newFakePassword.copyOf())
            check(sameCatalog(verified, oldCatalog.copy(uploadsAllowed = false))) {
                "New Fake Vault catalogue verification failed. Original data remains unchanged."
            }
            newStaged.listFiles().orEmpty().forEach { verifyEncryptedObject(it, newFakePassword) }

            val newRecovery = File(txDir, RECOVERY_FILE)
            writeRecoveryEnvelopeTo(newRecovery, originalPassword, newFakePassword)

            commit(txDir, newStaged, newCatalogFile, newRecovery, newFakePassword)
            transaction = null
        } finally {
            transaction?.let(::deleteTree)
            originalPassword.fill('\u0000')
            oldFakePassword.fill('\u0000')
            newFakePassword.fill('\u0000')
        }
    }

    private fun reencryptFile(
        source: File,
        target: File,
        oldPassword: CharArray,
        newPassword: CharArray
    ) {
        val pipeIn = PipedInputStream(128 * 1024)
        val pipeOut = PipedOutputStream(pipeIn)
        val workerFailure = AtomicReference<Throwable?>(null)
        val worker = Thread({
            try {
                FileInputStream(source).use { input ->
                    crypto.decrypt(input, pipeOut, oldPassword.copyOf())
                }
            } catch (failure: Throwable) {
                workerFailure.set(failure)
            } finally {
                runCatching { pipeOut.close() }
            }
        }, "fake-vault-reencrypt").apply { isDaemon = true; start() }

        var mainFailure: Throwable? = null
        try {
            FileOutputStream(target).use { output ->
                crypto.encrypt(pipeIn, output, newPassword.copyOf())
                output.fd.sync()
            }
        } catch (failure: Throwable) {
            mainFailure = failure
            target.delete()
        } finally {
            runCatching { pipeIn.close() }
            worker.join()
        }
        mainFailure?.let { throw IOException("Could not re-encrypt a Fake Vault file.", it) }
        workerFailure.get()?.let {
            target.delete()
            throw IOException("An existing Fake Vault file could not be authenticated; no password change was committed.", it)
        }
        check(target.isFile && target.length() > 0L) { "Re-encrypted Fake Vault file is incomplete." }
    }

    private fun verifyEncryptedObject(file: File, password: CharArray) {
        FileInputStream(file).use { input ->
            crypto.decrypt(input, NullOutputStream, password.copyOf())
        }
    }

    private fun commit(
        transaction: File,
        newStaged: File,
        newCatalog: File,
        newRecovery: File,
        newFakePassword: CharArray
    ) {
        val oldStaged = File(root, "$FAKE_STAGED.old")
        val oldCatalog = File(root, "$FAKE_CATALOG.old")
        val oldRecovery = File(root, "$RECOVERY_FILE.old")
        check(!oldStaged.exists() && !oldCatalog.exists() && !oldRecovery.exists()) {
            "A previous Fake Vault migration needs recovery before another password change."
        }

        try {
            if (recoveryFile.exists()) {
                FileOutputStream(File(transaction, HAD_RECOVERY_MARKER)).use {
                    it.write(byteArrayOf(1))
                    it.fd.sync()
                }
            }
            move(stagedDir, oldStaged)
            move(catalogFile, oldCatalog)
            if (recoveryFile.exists()) move(recoveryFile, oldRecovery)
            move(newStaged, stagedDir)
            move(newCatalog, catalogFile)
            move(newRecovery, recoveryFile)

            // Verify published paths before recording the transaction as committed.
            val newCatalogRead = EncryptedVaultCatalogStore(catalogFile, crypto, false)
            val catalogProbe = newCatalogRead.load(newFakePassword.copyOf())
            check(!catalogProbe.uploadsAllowed) { "Fake Vault upload policy verification failed." }
            val marker = File(transaction, COMMITTED_MARKER)
            FileOutputStream(marker).use { it.write(byteArrayOf(1)); it.fd.sync() }
            deleteTree(oldStaged)
            oldCatalog.delete()
            oldRecovery.delete()
            deleteTree(transaction)
        } catch (failure: Exception) {
            // Roll back to the complete old namespace. Never remove the last good copy.
            val hadOldCatalogBackup = oldCatalog.exists()
            if (oldStaged.exists()) {
                if (stagedDir.exists()) deleteTree(stagedDir)
                move(oldStaged, stagedDir)
            }
            if (oldCatalog.exists()) {
                catalogFile.delete()
                move(oldCatalog, catalogFile)
            }
            if (oldRecovery.exists()) {
                recoveryFile.delete()
                move(oldRecovery, recoveryFile)
            } else if (hadOldCatalogBackup && !File(transaction, HAD_RECOVERY_MARKER).isFile) {
                recoveryFile.delete()
            }
            throw failure
        }
    }

    private fun sameCatalog(left: VaultCatalog, right: VaultCatalog): Boolean {
        if (left.uploadsAllowed != right.uploadsAllowed || left.folders != right.folders ||
            left.files.size != right.files.size) return false
        return left.files.zip(right.files).all { (a, b) ->
            a.fileId == b.fileId &&
                a.encryptedName == b.encryptedName &&
                a.encryptedFolder == b.encryptedFolder &&
                a.encryptedMimeType == b.encryptedMimeType &&
                a.createdAtEpochMillis == b.createdAtEpochMillis &&
                a.originalSizeBytes == b.originalSizeBytes &&
                a.encryptedObjectSizeBytes == b.encryptedObjectSizeBytes &&
                ((a.contentFingerprintHmac == null && b.contentFingerprintHmac == null) ||
                    (a.contentFingerprintHmac != null && b.contentFingerprintHmac != null &&
                        a.contentFingerprintHmac.contentEquals(b.contentFingerprintHmac))) &&
                a.destinations == b.destinations &&
                a.automaticEnrollmentGenerationAtAdd == b.automaticEnrollmentGenerationAtAdd &&
                a.localEncryptedObjectId == b.localEncryptedObjectId
        }
    }

    /** Reject a restored Original password that would make an existing Fake Vault inaccessible. */
    fun requirePasswordDoesNotMatchFake(candidate: CharArray) = synchronized(MigrationLock) {
        try {
            recoverInterruptedMigration()
            if (!catalogFile.isFile) {
                val fakeDataExists = recoveryFile.exists() ||
                    (stagedDir.isDirectory && stagedDir.listFiles().orEmpty().any { it.isFile || it.isDirectory })
                check(!fakeDataExists) {
                    "Fake Vault data exists but its catalogue is missing. The restore password cannot be checked safely, so restore was stopped and existing data was preserved."
                }
                return@synchronized
            }
            try {
                EncryptedVaultCatalogStore(catalogFile, crypto, uploadsAllowedIfNew = false)
                    .load(candidate.copyOf())
                throw IllegalArgumentException(
                    "This restore password matches your Fake Vault password. Choose a different Original Vault password; Fake Vault data must remain separately accessible."
                )
            } catch (collision: IllegalArgumentException) {
                if (collision.message.orEmpty().contains("matches your Fake Vault password")) throw collision
                throw IllegalStateException("Fake Vault credentials could not be safely checked. Restore was stopped and no data was changed.", collision)
            } catch (_: SecurityException) {
                // The candidate does not authenticate the Fake Vault catalogue.
            } catch (failure: Exception) {
                throw IllegalStateException("Fake Vault credentials could not be safely checked. Restore was stopped and no data was changed.", failure)
            }
        } finally {
            candidate.fill('\\u0000')
        }
    }

    private fun verifyOriginal(password: CharArray) {
        val original = File(root, ORIGINAL_CATALOG)
        check(original.isFile) { "Original Vault was not found." }
        EncryptedVaultCatalogStore(original, crypto).load(password.copyOf())
    }

    private fun requireDifferent(original: CharArray, fake: CharArray) {
        require(fake.size in 6..128) { "Fake Vault password must contain between 6 and 128 characters." }
        require(!original.contentEquals(fake)) { "Original and Fake Vault passwords must be different." }
    }

    private fun writeRecoveryEnvelope(original: CharArray, fake: CharArray) {
        val temp = File(root, ".$RECOVERY_FILE.tmp")
        try {
            writeRecoveryEnvelopeTo(temp, original, fake)
            move(temp, recoveryFile)
        } finally {
            temp.delete()
        }
    }

    private fun writeRecoveryEnvelopeTo(target: File, original: CharArray, fake: CharArray) {
        val encoded = Charsets.UTF_8.newEncoder().encode(java.nio.CharBuffer.wrap(fake))
        val bytes = ByteArray(encoded.remaining()).also(encoded::get)
        try {
            FileOutputStream(target).use { output ->
                crypto.encrypt(ByteArrayInputStream(bytes), output, original.copyOf())
                output.fd.sync()
            }
        } finally {
            bytes.fill(0)
            if (encoded.hasArray()) encoded.array().fill(0)
        }
    }

    private fun readRecoveryEnvelope(original: CharArray): CharArray? {
        if (!recoveryFile.isFile) return null
        val output = ByteArrayOutputStream()
        try {
            FileInputStream(recoveryFile).use { input -> crypto.decrypt(input, output, original) }
            val bytes = output.toByteArray()
            try {
                require(bytes.size in 6..512) { "Fake Vault recovery data is invalid." }
                val decoded = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes))
                return CharArray(decoded.remaining()).also(decoded::get).also {
                    if (decoded.hasArray()) decoded.array().fill('\u0000')
                }
            } finally {
                bytes.fill(0)
            }
        } finally {
            output.reset()
        }
    }

    private fun move(source: File, destination: File) {
        check(source.exists()) { "Expected migration file is missing." }
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (failure: java.nio.file.AtomicMoveNotSupportedException) {
            throw IOException("Atomic Fake Vault migration is not supported on this storage.", failure)
        }
    }

    private fun deleteTree(file: File) {
        if (file.isDirectory && !Files.isSymbolicLink(file.toPath())) {
            file.listFiles().orEmpty().forEach(::deleteTree)
        }
        file.delete()
    }

    companion object {
        private val MigrationLock = Any()
        private const val ORIGINAL_CATALOG = "catalog.enc"
        private const val FAKE_CATALOG = "decoy_catalog.enc"
        private const val FAKE_STAGED = "decoy_staged"
        private const val RECOVERY_FILE = "decoy_recovery.enc"
        private const val OBJECT_SUFFIX = ".vault"
        private const val MIGRATION_PREFIX = "fake-vault-rotation-"
        private const val COMMITTED_MARKER = "COMMITTED"
        private const val HAD_RECOVERY_MARKER = "HAD_RECOVERY"
        private val NullOutputStream = object : OutputStream() {
            override fun write(value: Int) = Unit
            override fun write(buffer: ByteArray, offset: Int, length: Int) = Unit
        }
    }
}
