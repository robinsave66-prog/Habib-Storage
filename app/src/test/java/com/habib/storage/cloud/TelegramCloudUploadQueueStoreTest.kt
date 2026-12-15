package com.habib.storage.cloud

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TelegramCloudUploadQueueStoreTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private fun stagedFile(name: String = "0123456789abcdef0123456789abcdef.hsv"): File {
        val directory = File(context.filesDir, "telegram_cloud_upload_staging")
        check(directory.mkdirs() || directory.isDirectory)
        return File(directory, name).apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
    }

    private fun job(file: File, accountId: String = "telegram-account-1") =
        TelegramCloudUploadJob(
            accountId = accountId,
            channelId = 123L,
            opaqueFileName = file.name,
            stagingPath = file.absolutePath,
            expectedSizeBytes = file.length()
        )

    @Test
    fun queueSurvivesStoreRecreationAndPersistsProgressAndMessageId() {
        val file = stagedFile()
        val firstStore = TelegramCloudUploadQueueStore(context)
        val queued = job(file)
        firstStore.save(queued)
        firstStore.save(
            queued.copy(
                messageId = 456L,
                uploadedBytes = 2L,
                state = TelegramCloudUploadJobState.UPLOADING,
                updatedAtEpochMillis = queued.createdAtEpochMillis + 1L
            )
        )

        val restored = TelegramCloudUploadQueueStore(context).get(queued.jobId)
        assertEquals(456L, restored?.messageId)
        assertEquals(2L, restored?.uploadedBytes)
        assertEquals(TelegramCloudUploadJobState.UPLOADING, restored?.state)
        assertEquals(file.absolutePath, restored?.stagingPath)
    }

    @Test
    fun sameEncryptedFileCannotBeQueuedTwiceForOneAccount() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        store.save(job(file))
        assertThrows(IllegalArgumentException::class.java) {
            store.save(job(file))
        }
        assertEquals(1, store.getAll().size)
    }

    @Test
    fun sameEncryptedFileCanBeQueuedForDifferentTelegramAccounts() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        store.save(job(file, "telegram-account-1"))
        store.save(job(file, "telegram-account-2"))
        assertEquals(2, store.getAll().size)
    }

    @Test
    fun rejectsStagingPathsOutsidePrivateCloudDirectory() {
        val outside = File(context.cacheDir, "0123456789abcdef0123456789abcdef.hsv")
            .apply { writeBytes(byteArrayOf(1)) }
        val store = TelegramCloudUploadQueueStore(context)
        assertThrows(IllegalArgumentException::class.java) {
            store.save(
                TelegramCloudUploadJob(
                    accountId = "telegram-account-1",
                    channelId = 123L,
                    opaqueFileName = outside.name,
                    stagingPath = outside.absolutePath,
                    expectedSizeBytes = outside.length()
                )
            )
        }
        assertTrue(store.getAll().isEmpty())
    }

    @Test
    fun removeDeletesOnlyQueueMetadataAndNotTheStagedFile() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file)
        store.save(queued)

        assertTrue(store.remove(queued.jobId))
        assertFalse(store.remove(queued.jobId))
        assertTrue(file.exists())
        assertTrue(store.getAll().isEmpty())
    }
}
