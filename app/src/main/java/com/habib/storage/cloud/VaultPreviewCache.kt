package com.habib.storage.cloud

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * App-private decrypted preview cache. Entries are scoped by Vault kind and stable catalogue file ID.
 * The cache is intentionally process-persistent on disk; callers clear it once on process startup.
 */
internal class VaultPreviewCache(
    private val directory: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES
) {
    init { require(maxBytes > 0L) }

    @Synchronized
    fun getOrCreate(
        kind: com.habib.storage.vault.VaultKind,
        fileId: String,
        extension: String,
        decrypt: (OutputStream) -> Unit
    ): File {
        require(fileId.isNotBlank())
        require(extension.matches(Regex("^[a-z0-9]{2,8}$")))
        val safeDirectory = ensureDirectory()
        val target = File(safeDirectory, fileName(kind, fileId, extension))
        if (isSafeEntry(target) && target.isFile && target.length() > 0L) {
            target.setLastModified(System.currentTimeMillis())
            return target
        }
        if (target.exists()) target.delete()
        val temporary = File.createTempFile("vault-cache-tmp-", ".$extension", safeDirectory)
        try {
            FileOutputStream(temporary).use { output ->
                decrypt(output)
                output.flush()
                output.fd.sync()
            }
            check(temporary.isFile && temporary.length() > 0L) {
                "The decrypted Vault preview is empty."
            }
            if (temporary.length() > maxBytes) {
                val uncached = File.createTempFile("vault-preview-uncached-", ".$extension", safeDirectory)
                check(temporary.renameTo(uncached)) { "Could not publish the decrypted Vault preview." }
                return uncached
            }
            check(temporary.renameTo(target)) { "Could not publish the decrypted Vault preview cache." }
            trimToLimit(target)
            return target
        } catch (failure: Exception) {
            temporary.delete()
            throw failure
        }
    }

    @Synchronized
    fun find(kind: com.habib.storage.vault.VaultKind, fileId: String, extension: String): File? {
        require(extension.matches(Regex("^[a-z0-9]{2,8}$")))
        val entry = File(ensureDirectory(), fileName(kind, fileId, extension))
        if (!isSafeEntry(entry) || !entry.isFile || entry.length() <= 0L) return null
        entry.setLastModified(System.currentTimeMillis())
        return entry
    }

    @Synchronized
    fun invalidateFiles(
        kind: com.habib.storage.vault.VaultKind,
        fileIds: Set<String>,
        onInvalidated: (String) -> Unit = {}
    ) {
        fileIds.forEach { fileId ->
            remove(kind, fileId)
            onInvalidated(fileId)
        }
    }

    @Synchronized
    fun remove(kind: com.habib.storage.vault.VaultKind, fileId: String) {
        val safeDirectory = ensureDirectory()
        val prefix = filePrefix(kind, fileId)
        safeDirectory.listFiles().orEmpty().filter { it.name.startsWith(prefix) && isSafeEntry(it) }
            .forEach { it.delete() }
    }

    /** Removes cache files left by the previous app process. Called once at process startup. */
    @Synchronized
    fun clearStaleEntriesAtProcessStart() {
        clear()
    }

    @Synchronized
    fun clear() {
        val safeDirectory = ensureDirectory()
        safeDirectory.listFiles().orEmpty().filter {
            isSafeEntry(it) && (it.name.startsWith("vault-cache-") || it.name.startsWith("vault-cache-tmp-") || it.name.startsWith("vault-preview-uncached-"))
        }.forEach { it.delete() }
    }

    @Synchronized
    fun removeAllForKind(kind: com.habib.storage.vault.VaultKind) {
        val safeDirectory = ensureDirectory()
        val prefix = "vault-cache-${kind.name.lowercase()}-"
        safeDirectory.listFiles().orEmpty().filter { it.name.startsWith(prefix) && isSafeEntry(it) }
            .forEach { it.delete() }
    }

    @Synchronized
    fun clearOtherKind(keep: com.habib.storage.vault.VaultKind) {
        val safeDirectory = ensureDirectory()
        val other = if (keep == com.habib.storage.vault.VaultKind.ORIGINAL) "fake" else "original"
        safeDirectory.listFiles().orEmpty().filter {
            isSafeEntry(it) && it.name.startsWith("vault-cache-$other-")
        }.forEach { it.delete() }
    }

    @Synchronized
    fun trimToLimit(protected: File? = null) {
        val safeDirectory = ensureDirectory()
        val entries = safeDirectory.listFiles().orEmpty().filter {
            isSafeEntry(it) && it.isFile && it.name.startsWith("vault-cache-")
        }
        var total = entries.sumOf { it.length() }
        if (total <= maxBytes) return
        entries.filter { it != protected }.sortedBy { it.lastModified() }.forEach { entry ->
            if (total <= maxBytes) return@forEach
            val size = entry.length()
            if (entry.delete()) total -= size
        }
        if (total > maxBytes && protected != null && protected.length() > maxBytes) {
            protected.delete()
        }
    }

    private fun ensureDirectory(): File {
        if (!directory.exists()) check(directory.mkdirs()) { "Unable to create private Vault preview cache." }
        check(directory.isDirectory && !java.nio.file.Files.isSymbolicLink(directory.toPath())) {
            "Vault preview cache is not a safe directory."
        }
        val parent = directory.canonicalFile.parentFile
        check(parent == directory.absoluteFile.parentFile?.canonicalFile) {
            "Vault preview cache escaped app-private storage."
        }
        return directory.canonicalFile
    }

    private fun isSafeEntry(file: File): Boolean = runCatching {
        file.parentFile?.canonicalFile == directory.canonicalFile &&
            !java.nio.file.Files.isSymbolicLink(file.toPath())
    }.getOrDefault(false)

    private fun filePrefix(kind: com.habib.storage.vault.VaultKind, fileId: String): String =
        "vault-cache-${kind.name.lowercase()}-${sha256(fileId)}-"

    private fun fileName(
        kind: com.habib.storage.vault.VaultKind,
        fileId: String,
        extension: String
    ): String = filePrefix(kind, fileId) + "." + extension

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 1024L * 1024L * 1024L
    }
}
