package com.habib.storage

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class VaultInstalledAppArchiveCleanupTest {

    private fun cacheDirectory(): File =
        Files.createTempDirectory("habib-vault-archive-test").toFile()

    @Test
    fun cleanupAfterProcessDeathDeletesOnlyExactTopLevelAppArchives() {
        val cache = cacheDirectory()
        try {
            val orphan = File(cache, "habib-vault-apps-orphan.zip").apply { writeText("plain app archive") }
            val unrelatedZip = File(cache, "other-export.zip").apply { writeText("keep") }
            val wrongExtension = File(cache, "habib-vault-apps-not-zip.txt").apply { writeText("keep") }
            val wrongCase = File(cache, "habib-vault-apps-upper.ZIP").apply { writeText("keep") }
            val nested = File(cache, "nested").apply { mkdirs() }
            val nestedArchive = File(nested, "habib-vault-apps-nested.zip").apply { writeText("keep") }
            val matchingNameDirectory = File(cache, "habib-vault-apps-directory.zip").apply { mkdirs() }

            assertEquals(1, VaultInstalledAppArchiveFiles.cleanupOrphans(cache))

            assertFalse(orphan.exists())
            assertTrue(unrelatedZip.exists())
            assertTrue(wrongExtension.exists())
            assertTrue(wrongCase.exists())
            assertTrue(nestedArchive.exists())
            assertTrue(matchingNameDirectory.isDirectory)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun cleanupSkipsAnActiveArchiveAndCanRemoveItAfterOwnershipEnds() {
        val cache = cacheDirectory()
        try {
            val archive = File(cache, "habib-vault-apps-active.zip").apply { writeText("active") }
            val activePath = archive.canonicalPath
            assertEquals(0, VaultInstalledAppArchiveFiles.cleanupMatching(cache, setOf(activePath)))
            assertTrue(archive.exists())
            assertEquals(1, VaultInstalledAppArchiveFiles.cleanupMatching(cache, emptySet()))
            assertFalse(archive.exists())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun importLeasePreventsEarlyCleanupAndFinishesWithOneScopedDelete() {
        val cache = cacheDirectory()
        try {
            val archive = VaultInstalledAppArchiveFiles.create(cache)
            archive.writeText("app archive")
            val uri = Uri.fromFile(archive)
            val unrelated = File(cache, "unrelated-cache.bin").apply { writeText("keep") }

            VaultInstalledAppArchiveFiles.beginImport(cache, uri)
            assertFalse(VaultInstalledAppArchiveFiles.deleteFromUri(cache, uri))
            assertFalse(VaultInstalledAppArchiveFiles.deleteOwned(cache, archive))
            assertTrue(archive.exists())

            assertTrue(VaultInstalledAppArchiveFiles.finishImport(cache, uri))
            assertFalse(archive.exists())
            assertFalse(VaultInstalledAppArchiveFiles.finishImport(cache, uri))

            // The same finally cleanup is required when encrypted import fails.
            val failedArchive = VaultInstalledAppArchiveFiles.create(cache)
            failedArchive.writeText("failed import archive")
            val failedUri = Uri.fromFile(failedArchive)
            VaultInstalledAppArchiveFiles.beginImport(cache, failedUri)
            assertTrue(VaultInstalledAppArchiveFiles.finishImport(cache, failedUri))
            assertFalse(failedArchive.exists())
            assertTrue(unrelated.exists())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun directVaultAppArchiveContainsBaseSplitAndVersionMetadata() {
        val cache = cacheDirectory()
        try {
            val baseApk = File(cache, "base.apk").apply { writeText("base-bytes") }
            val splitApk = File(cache, "split_config.en.apk").apply { writeText("split-bytes") }
            val appInfo = android.content.pm.ApplicationInfo().apply {
                packageName = "com.example.testapp"
                sourceDir = baseApk.absolutePath
                splitSourceDirs = arrayOf(splitApk.absolutePath)
            }
            val packageInfo = android.content.pm.PackageInfo().apply {
                versionName = "3.2.1"
                versionCode = 321
            }
            val archive = File(cache, "test-app-export.zip")

            writeInstalledAppArchive(
                listOf(ExportableInstalledApp("com.example.testapp", "Test App", appInfo, packageInfo)),
                archive
            )

            java.util.zip.ZipFile(archive).use { zip ->
                assertTrue(zip.getEntry("apps/com.example.testapp/base.apk") != null)
                assertTrue(zip.getEntry("apps/com.example.testapp/split-0.apk") != null)
                val metadata = zip.getInputStream(zip.getEntry("metadata.json"))
                    .bufferedReader().use { it.readText() }
                assertTrue(metadata.contains("\"packageName\": \"com.example.testapp\""))
                assertTrue(metadata.contains("\"versionName\": \"3.2.1\""))
                assertTrue(metadata.contains("\"versionCode\": 321"))
            }
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun failedArchiveExportDeletesPartialPlaintextAndPreservesOtherFiles() {
        val cache = cacheDirectory()
        try {
            val baseApk = File(cache, "base.apk").apply { writeText("base") }
            val missingSplit = File(cache, "missing-split.apk")
            val appInfo = android.content.pm.ApplicationInfo().apply {
                packageName = "com.example.broken"
                sourceDir = baseApk.absolutePath
                splitSourceDirs = arrayOf(missingSplit.absolutePath)
            }
            val packageInfo = android.content.pm.PackageInfo()
            val archive = VaultInstalledAppArchiveFiles.create(cache)
            val unrelated = File(cache, "other-cache.bin").apply { writeText("keep") }

            try {
                writeInstalledAppArchive(
                    listOf(ExportableInstalledApp("com.example.broken", "Broken App", appInfo, packageInfo)),
                    archive
                )
                throw AssertionError("Expected missing split APK to fail archive export")
            } catch (expected: IllegalStateException) {
                // A missing split must fail closed, not publish a partial archive.
            } finally {
                VaultInstalledAppArchiveFiles.deleteOwned(cache, archive)
            }

            assertFalse(archive.exists())
            assertTrue(unrelated.exists())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun cancelledExportDeletesItsOwnedArchiveAndPreservesOtherCacheFiles() {
        val cache = cacheDirectory()
        try {
            val archive = VaultInstalledAppArchiveFiles.create(cache)
            archive.writeText("partial plaintext archive")
            val unrelated = File(cache, "thumbnail-cache.bin").apply { writeText("keep") }

            assertTrue(VaultInstalledAppArchiveFiles.deleteOwned(cache, archive))
            assertFalse(archive.exists())
            assertTrue(unrelated.exists())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun rejectedHandoffDeletesOnlyMatchingArchiveUri() {
        val cache = cacheDirectory()
        try {
            val archive = File(cache, "habib-vault-apps-rejected.zip").apply { writeText("archive") }
            val unrelated = File(cache, "some-other-file.zip").apply { writeText("keep") }
            val unrelatedCache = File(cache, "other-cache.bin").apply { writeText("keep") }

            assertTrue(VaultInstalledAppArchiveFiles.deleteFromUri(cache, Uri.fromFile(archive)))
            assertFalse(archive.exists())
            assertFalse(VaultInstalledAppArchiveFiles.deleteFromUri(cache, Uri.fromFile(unrelated)))
            assertFalse(VaultInstalledAppArchiveFiles.deleteFromUri(cache, Uri.fromFile(unrelatedCache)))
            assertTrue(unrelated.exists())
            assertTrue(unrelatedCache.exists())
        } finally {
            cache.deleteRecursively()
        }
    }
}
