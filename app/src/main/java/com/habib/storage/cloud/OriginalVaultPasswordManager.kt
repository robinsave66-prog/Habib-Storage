package com.habib.storage.cloud

import com.habib.storage.vault.EncryptedVaultCatalogStore
import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultFileCrypto
import com.habib.storage.vault.VaultRemoteCopyStatus
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** Transactional Original Vault password rotation. */
internal class OriginalVaultPasswordManager(private val root: File) {
    private val crypto = VaultFileCrypto()
    private val catalogFile get() = File(root, CATALOG)
    private val stagedDir get() = File(root, STAGED)
    private val fakeRecoveryFile get() = File(root, FAKE_RECOVERY)

    fun recoverInterruptedMigration() = recoverInterrupted()

    fun change(current: CharArray, next: CharArray) {
        var tx: File? = null
        try {
            require(next.size in 6..128) { "Vault password must contain between 6 and 128 characters." }
            require(!current.contentEquals(next)) { "New Vault password must be different." }
            recoverInterrupted()
            check(catalogFile.isFile) { "Original Vault was not found." }
            rejectFakeVaultPasswordCollision(next)
            val oldCatalog = EncryptedVaultCatalogStore(catalogFile, crypto).load(current.copyOf())
            check(oldCatalog.uploadsAllowed) { "Original Vault security policy is invalid." }
            check(oldCatalog.recycleBin.none { entry ->
                entry.file.destinations.any { it.status != VaultRemoteCopyStatus.DELETED }
            }) {
                "Password change is blocked because the Recycle Bin contains cloud backups or pending uploads encrypted under the current Vault password. Restore or permanently delete those Recycle Bin entries and resolve their cloud copies before changing the password."
            }
            check(oldCatalog.files.none { file ->
                file.destinations.any { it.status != VaultRemoteCopyStatus.DELETED }
            }) {
                "Password change is paused because this Vault has cloud replicas or pending uploads. Re-encrypting local files alone would make remote backups unreadable. Keep the current password until cloud-replica migration is supported."
            }
            val allCatalogFiles = oldCatalog.files + oldCatalog.recycleBin.map { it.file }
            val referenced = allCatalogFiles.mapNotNull { it.localEncryptedObjectId }.toSet()
            check(referenced.all { id ->
                val f = File(stagedDir, "$id.vault")
                runCatching { f.isFile && !Files.isSymbolicLink(f.toPath()) &&
                    f.canonicalFile.parentFile == stagedDir.canonicalFile }.getOrDefault(false)
            }) { "An Original Vault encrypted file is missing or unsafe. No password change was made." }
            if (!stagedDir.exists()) check(stagedDir.mkdirs()) { "Could not prepare Vault storage." }

            val transaction = File(root, ".$PREFIX${UUID.randomUUID()}")
            tx = transaction
            check(transaction.mkdirs()) { "Could not prepare password migration." }
            val newStaged = File(transaction, "new_staged")
            check(newStaged.mkdirs()) { "Could not prepare encrypted storage." }

            stagedDir.listFiles().orEmpty().filter { it.name.endsWith(SUFFIX) }.forEach { source ->
                check(source.isFile && !Files.isSymbolicLink(source.toPath())) { "Unsafe Vault object found." }
                reencrypt(source, File(newStaged, source.name), current, next)
            }

            val newCatalog = File(transaction, CATALOG)
            EncryptedVaultCatalogStore(newCatalog, crypto).save(oldCatalog, next.copyOf())
            val verified = EncryptedVaultCatalogStore(newCatalog, crypto).load(next.copyOf())
            check(sameCatalog(oldCatalog, verified)) { "New Vault catalogue verification failed." }
            newStaged.listFiles().orEmpty().forEach { file ->
                FileInputStream(file).use { crypto.decrypt(it, NullOutput, next.copyOf()) }
            }

            val newRecovery = if (fakeRecoveryFile.isFile) File(transaction, FAKE_RECOVERY).also {
                rewrapRecovery(fakeRecoveryFile, it, current, next)
            } else null
            publish(transaction, newStaged, newCatalog, newRecovery, next)
            tx = null
        } finally {
            tx?.let(::deleteTree)
            current.fill('\u0000')
            next.fill('\u0000')
        }
    }

    /** Prevent a rotated Original credential from making the Fake Vault namespace unreachable. */
    private fun rejectFakeVaultPasswordCollision(next: CharArray) {
        val fakeCatalog = File(root, FAKE_CATALOG)
        if (!fakeCatalog.isFile) {
            val fakeStaged = File(root, FAKE_STAGED)
            val fakeDataExists = File(root, FAKE_RECOVERY).exists() ||
                (fakeStaged.isDirectory && fakeStaged.listFiles().orEmpty().isNotEmpty())
            check(!fakeDataExists) {
                "Fake Vault data exists but its catalogue is unavailable. The new password cannot be checked safely, so no password change was made."
            }
            return
        }
        try {
            EncryptedVaultCatalogStore(fakeCatalog, crypto, uploadsAllowedIfNew = false)
                .load(next.copyOf())
            throw IllegalArgumentException(
                "The new Vault password matches your Fake Vault password. Choose a different password so both Vaults remain separately accessible."
            )
        } catch (collision: IllegalArgumentException) {
            if (collision.message.orEmpty().contains("matches your Fake Vault password")) throw collision
            throw IllegalStateException("Fake Vault credentials could not be safely checked. No password change was made.", collision)
        } catch (_: SecurityException) {
            // Authentication failed: the proposed password does not unlock Fake Vault.
        } catch (failure: Exception) {
            throw IllegalStateException("Fake Vault credentials could not be safely checked. No password change was made.", failure)
        }
    }

    private fun reencrypt(source: File, target: File, old: CharArray, next: CharArray) {
        val input = PipedInputStream(128 * 1024)
        val output = PipedOutputStream(input)
        val workerError = AtomicReference<Throwable?>(null)
        val worker = Thread({
            try { FileInputStream(source).use { crypto.decrypt(it, output, old.copyOf()) } }
            catch (t: Throwable) { workerError.set(t) }
            finally { runCatching { output.close() } }
        }, "original-vault-reencrypt").apply { isDaemon = true; start() }
        var mainError: Throwable? = null
        try {
            FileOutputStream(target).use {
                crypto.encrypt(input, it, next.copyOf())
                it.fd.sync()
            }
        } catch (t: Throwable) {
            mainError = t
            target.delete()
        } finally {
            runCatching { input.close() }
            worker.join()
        }
        mainError?.let { throw IOException("Could not re-encrypt an Original Vault file.", it) }
        workerError.get()?.let {
            target.delete()
            throw IOException("An existing Original Vault file failed authentication; old data is unchanged.", it)
        }
        check(target.isFile && target.length() > 0L) { "Re-encrypted Vault object is incomplete." }
    }

    private fun publish(tx: File, newStaged: File, newCatalog: File, newRecovery: File?, next: CharArray) {
        val oldStaged = File(root, "$STAGED.old")
        val oldCatalog = File(root, "$CATALOG.old")
        val oldRecovery = File(root, "$FAKE_RECOVERY.old")
        check(!oldStaged.exists() && !oldCatalog.exists() && !oldRecovery.exists()) { "An interrupted Vault migration needs recovery first." }
        try {
            move(stagedDir, oldStaged)
            move(catalogFile, oldCatalog)
            move(newStaged, stagedDir)
            move(newCatalog, catalogFile)
            if (newRecovery != null) {
                move(fakeRecoveryFile, oldRecovery)
                move(newRecovery, fakeRecoveryFile)
                FileInputStream(fakeRecoveryFile).use { crypto.decrypt(it, NullOutput, next.copyOf()) }
            }
            val probe = EncryptedVaultCatalogStore(catalogFile, crypto).load(next.copyOf())
            check(probe.uploadsAllowed) { "Original Vault policy verification failed." }
            FileOutputStream(File(tx, COMMITTED)).use { it.write(1); it.fd.sync() }
            deleteTree(oldStaged)
            oldCatalog.delete()
            oldRecovery.delete()
            deleteTree(tx)
        } catch (failure: Exception) {
            if (oldStaged.exists()) {
                if (stagedDir.exists()) deleteTree(stagedDir)
                move(oldStaged, stagedDir)
            }
            if (oldCatalog.exists()) {
                catalogFile.delete()
                move(oldCatalog, catalogFile)
            }
            if (oldRecovery.exists()) {
                fakeRecoveryFile.delete()
                move(oldRecovery, fakeRecoveryFile)
            }
            throw failure
        }
    }

    private fun recoverInterrupted() {
        val txs = root.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith(".$PREFIX") }
        val oldStaged = File(root, "$STAGED.old")
        val oldCatalog = File(root, "$CATALOG.old")
        val oldRecovery = File(root, "$FAKE_RECOVERY.old")
        if (txs.any { File(it, COMMITTED).isFile }) {
            deleteTree(oldStaged); oldCatalog.delete(); oldRecovery.delete(); txs.forEach(::deleteTree)
            return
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
            fakeRecoveryFile.delete()
            move(oldRecovery, fakeRecoveryFile)
        }
        txs.forEach(::deleteTree)
    }

    /** Re-wraps the Fake Vault recovery envelope because it is encrypted by the Original password. */
    private fun rewrapRecovery(source: File, target: File, old: CharArray, next: CharArray) {
        val input = PipedInputStream(64 * 1024)
        val output = PipedOutputStream(input)
        val workerError = AtomicReference<Throwable?>(null)
        val worker = Thread({
            try { FileInputStream(source).use { crypto.decrypt(it, output, old.copyOf()) } }
            catch (t: Throwable) { workerError.set(t) }
            finally { runCatching { output.close() } }
        }, "fake-vault-recovery-rewrap").apply { isDaemon = true; start() }
        var mainError: Throwable? = null
        try {
            FileOutputStream(target).use {
                crypto.encrypt(input, it, next.copyOf())
                it.fd.sync()
            }
        } catch (t: Throwable) {
            mainError = t
            target.delete()
        } finally {
            runCatching { input.close() }
            worker.join()
        }
        mainError?.let { throw IOException("Could not re-encrypt Fake Vault recovery data.", it) }
        workerError.get()?.let {
            target.delete()
            throw IOException("Fake Vault recovery data failed authentication. Original Vault remains unchanged.", it)
        }
        FileInputStream(target).use { crypto.decrypt(it, NullOutput, next.copyOf()) }
    }

    private fun sameCatalog(a: VaultCatalog, b: VaultCatalog): Boolean =
        a.uploadsAllowed == b.uploadsAllowed && a.folders == b.folders &&
            a.files.size == b.files.size && a.files.zip(b.files).all { (x, y) -> sameFile(x, y) } &&
            a.recycleBin.size == b.recycleBin.size &&
            a.recycleBin.zip(b.recycleBin).all { (x, y) ->
                x.originalFolder == y.originalFolder &&
                    x.deletedAtEpochMillis == y.deletedAtEpochMillis &&
                    sameFile(x.file, y.file)
            }

    private fun sameFile(x: com.habib.storage.vault.VaultCatalogFile,
                         y: com.habib.storage.vault.VaultCatalogFile): Boolean =
        x.fileId == y.fileId && x.encryptedName == y.encryptedName &&
            x.encryptedFolder == y.encryptedFolder && x.encryptedMimeType == y.encryptedMimeType &&
            x.createdAtEpochMillis == y.createdAtEpochMillis &&
            x.originalSizeBytes == y.originalSizeBytes &&
            x.encryptedObjectSizeBytes == y.encryptedObjectSizeBytes &&
            ((x.contentFingerprintHmac == null && y.contentFingerprintHmac == null) ||
                (x.contentFingerprintHmac != null && y.contentFingerprintHmac != null &&
                    x.contentFingerprintHmac.contentEquals(y.contentFingerprintHmac))) &&
            x.destinations == y.destinations &&
            x.automaticEnrollmentGenerationAtAdd == y.automaticEnrollmentGenerationAtAdd &&
            x.localEncryptedObjectId == y.localEncryptedObjectId

    private fun move(from: File, to: File) {
        check(from.exists()) { "A required migration file is missing." }
        try { Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE) }
        catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            throw IOException("Atomic Vault password migration is unavailable on this storage.", e)
        }
    }

    private fun deleteTree(file: File) {
        if (file.isDirectory && !Files.isSymbolicLink(file.toPath())) file.listFiles().orEmpty().forEach(::deleteTree)
        file.delete()
    }

    companion object {
        private const val CATALOG = "catalog.enc"
        private const val FAKE_CATALOG = "decoy_catalog.enc"
        private const val FAKE_STAGED = "decoy_staged"
        private const val FAKE_RECOVERY = "decoy_recovery.enc"
        private const val STAGED = "staged"
        private const val FAKE_RECOVERY = "decoy_recovery.enc"
        private const val SUFFIX = ".vault"
        private const val PREFIX = "original-vault-rotation-"
        private const val COMMITTED = "COMMITTED"
        private val NullOutput = object : OutputStream() {
            override fun write(value: Int) = Unit
            override fun write(buffer: ByteArray, offset: Int, length: Int) = Unit
        }
    }
}
