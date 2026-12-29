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

            assertEquals(1, VaultInstalledAppArchiveFiles.cleanupMatching(cache, emptySet()))

            assertFalse(orphan.exists())
            assertTrue(unrelatedZip.exists())
            assertTrue(wrongExtension.exists())
            assertTrue(wrongCase.exists())
            assertTrue(nestedArchive.exists())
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
            assertTrue(archive.exists())

            assertTrue(VaultInstalledAppArchiveFiles.finishImport(cache, uri))
            assertFalse(archive.exists())
            assertFalse(VaultInstalledAppArchiveFiles.finishImport(cache, uri))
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
