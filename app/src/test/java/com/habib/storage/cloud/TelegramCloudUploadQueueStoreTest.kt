package com.habib.storage.cloud

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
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
    fun unleasedUploadingJobIsRecoveredIntoVisibleRetryableQueueState() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file).copy(
            state = TelegramCloudUploadJobState.UPLOADING,
            leaseOwner = null,
            leaseExpiresAtEpochMillis = null
        )
        store.save(queued)

        val recovered = store.recoverExpiredLeases(nowEpochMillis = System.currentTimeMillis())
        assertEquals(1, recovered.size)
        assertEquals(TelegramCloudUploadJobState.QUEUED, recovered.single().state)
        assertNull(recovered.single().leaseOwner)
        assertTrue(recovered.single().lastError!!.contains("stopped responding"))
        assertEquals(TelegramCloudUploadJobState.QUEUED, store.get(queued.jobId)?.state)
    }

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
    fun persistedWorkerJobKeepsTheExactAccountAndChannelDestination() {
        val file = stagedFile("11111111111111111111111111111111.hsv")
        val queued = job(file, accountId = "gallery-origin-account").copy(channelId = 987654321L)
        TelegramCloudUploadQueueStore(context).save(queued)

        val restored = TelegramCloudUploadQueueStore(context).get(queued.jobId)!!
        val workerTarget = telegramCloudUploadWorkerTarget(restored)

        assertEquals("gallery-origin-account", workerTarget.accountId)
        assertEquals(987654321L, workerTarget.channelId)
        assertEquals(queued.accountId, restored.accountId)
        assertEquals(queued.channelId, restored.channelId)
    }

    @Test
    fun queuedWorkerJobCannotBeRetargetedToAnotherAccountOrChannel() {
        val file = stagedFile("22222222222222222222222222222222.hsv")
        val queued = job(file, accountId = "fixed-account").copy(channelId = 555L)
        val store = TelegramCloudUploadQueueStore(context)
        store.save(queued)

        assertThrows(IllegalArgumentException::class.java) {
            store.save(queued.copy(accountId = "different-account"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.save(queued.copy(channelId = 556L))
        }

        val unchanged = store.get(queued.jobId)!!
        assertEquals("fixed-account", unchanged.accountId)
        assertEquals(555L, unchanged.channelId)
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
    fun automaticRetryVerifiesPersistedEncryptedCopyHashBeforeRemoteCleanup() {
        val file = stagedFile()
        val jobId = "automatic-retry-hash-job"
        val metadata = File(
            file.parentFile,
            "catalog-meta-" +
                java.util.UUID.nameUUIDFromBytes(jobId.toByteArray()).toString() + ".hsc"
        ).apply { writeBytes(byteArrayOf(9, 8, 7, 6)) }
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file).copy(
            jobId = jobId,
            catalogMetadataPath = metadata.absolutePath,
            requiresRekeyBeforeUpload = true
        )
        store.save(queued)

        val restored = TelegramCloudUploadQueueStore(context).get(queued.jobId)!!
        assertTrue(restored.stagingSha256?.matches(Regex("^[a-f0-9]{64}$")) == true)
        assertTrue(restored.catalogMetadataSha256?.matches(Regex("^[a-f0-9]{64}$")) == true)
        assertTrue(store.verifyStagingCopyForAutomaticRetry(queued.jobId))

        // Keep the exact byte count while corrupting the encrypted staging data.
        file.writeBytes(byteArrayOf(4, 3, 2, 1))
        val failure = assertThrows(IllegalStateException::class.java) {
            store.verifyStagingCopyForAutomaticRetry(queued.jobId)
        }
        assertTrue(failure.message!!.contains("SHA-256"))
        assertTrue(file.exists())
        assertTrue(metadata.exists())
    }

    @Test
    fun manualRetryRejectsChangedMetadataBeforeRemoteCleanupAndMarksJobFailed() {
        val file = stagedFile()
        val metadata = File(file.parentFile, "catalog-meta-" +
            java.util.UUID.nameUUIDFromBytes("manual-retry-job".toByteArray()).toString() + ".hsc")
            .apply { writeBytes(byteArrayOf(9, 8, 7, 6)) }
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file).copy(
            jobId = "manual-retry-job",
            catalogMetadataPath = metadata.absolutePath,
            state = TelegramCloudUploadJobState.FAILED
        )
        store.save(queued)
        assertTrue(store.verifyStagingAndMetadataForManualRetry(queued.jobId))

        metadata.writeBytes(byteArrayOf(6, 7, 8, 9))
        val failure = assertThrows(IllegalStateException::class.java) {
            store.verifyStagingAndMetadataForManualRetry(queued.jobId)
        }

        assertTrue(failure.message!!.contains("metadata", ignoreCase = true))
        assertTrue(failure.message!!.contains("left untouched"))
        assertTrue(file.exists())
        assertTrue(metadata.exists())
        val failed = store.get(queued.jobId)!!
        assertEquals(TelegramCloudUploadJobState.FAILED, failed.state)
        assertTrue(failed.lastError!!.contains("SHA-256"))
    }

    @Test
    fun manualRetryRejectsMissingMetadataAndPreservesEncryptedStagingCopy() {
        val file = stagedFile()
        val metadata = File(file.parentFile, "catalog-meta-" +
            java.util.UUID.nameUUIDFromBytes("missing-meta-job".toByteArray()).toString() + ".hsc")
            .apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file).copy(
            jobId = "missing-meta-job",
            catalogMetadataPath = metadata.absolutePath,
            state = TelegramCloudUploadJobState.PAUSED
        )
        store.save(queued)
        metadata.delete()

        val failure = assertThrows(IllegalStateException::class.java) {
            store.verifyStagingAndMetadataForManualRetry(queued.jobId)
        }

        assertTrue(failure.message!!.contains("metadata is missing"))
        assertTrue(failure.message!!.contains("left untouched"))
        assertTrue(file.exists())
        assertEquals(TelegramCloudUploadJobState.FAILED, store.get(queued.jobId)?.state)
    }

    @Test
    fun existingLegacyRecordWithoutMetadataDigestCannotGainANewBaselineOnSave() {
        val file = stagedFile()
        val jobId = "legacy-metadata-baseline-missing"
        val metadata = File(file.parentFile, "catalog-meta-" +
            java.util.UUID.nameUUIDFromBytes(jobId.toByteArray()).toString() + ".hsc")
            .apply { writeBytes(byteArrayOf(9, 8, 7, 6)) }
        val store = TelegramCloudUploadQueueStore(context)
        val original = job(file).copy(jobId = jobId, catalogMetadataPath = metadata.absolutePath)
        store.save(original)
        assertTrue(store.get(jobId)?.catalogMetadataSha256?.isNotBlank() == true)

        val preferences = context.getSharedPreferences("telegram_cloud_upload_queue_v1", Context.MODE_PRIVATE)
        val saved = org.json.JSONArray(preferences.getString(TelegramCloudUploadQueueStore.KEY_JOBS, null))
        val legacyIndex = (0 until saved.length()).first { index ->
            saved.getJSONObject(index).optString("jobId") == jobId
        }
        saved.getJSONObject(legacyIndex).remove("catalogMetadataSha256")
        assertTrue(preferences.edit()
            .putString(TelegramCloudUploadQueueStore.KEY_JOBS, saved.toString())
            .commit())

        val legacy = store.get(jobId)!!
        assertNull(legacy.catalogMetadataSha256)
        store.save(
            legacy.copy(
                state = TelegramCloudUploadJobState.CATALOG_PENDING,
                messageId = 789L,
                remoteFileId = "legacy-remote-file",
                remoteSizeBytes = file.length(),
                uploadedAtEpochMillis = 1_700_000_000_000L,
                uploadedBytes = file.length(),
                updatedAtEpochMillis = legacy.updatedAtEpochMillis + 1L
            )
        )

        val stillUntrusted = store.get(jobId)!!
        assertNull(stillUntrusted.catalogMetadataSha256)
        assertFalse(store.verifyPendingCatalogMetadata(jobId))
        val failed = store.get(jobId)!!
        assertEquals(TelegramCloudUploadJobState.FAILED, failed.state)
        assertTrue(failed.lastError!!.contains("trusted SHA-256 baseline"))
        assertTrue(failed.lastError!!.contains("left untouched"))
        assertEquals("legacy-remote-file", failed.remoteFileId)
        assertTrue(file.isFile)
        assertTrue(metadata.isFile)
    }

    @Test
    fun corruptCatalogPendingMetadataMarksJobFailedInsteadOfRemainingPending() {
        val file = stagedFile()
        val metadata = File(file.parentFile, "catalog-meta-" +
            java.util.UUID.nameUUIDFromBytes("corrupt-pending-job".toByteArray()).toString() + ".hsc")
            .apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val store = TelegramCloudUploadQueueStore(context)
        val pending = job(file).copy(
            jobId = "corrupt-pending-job",
            catalogMetadataPath = metadata.absolutePath,
            messageId = 456L,
            remoteFileId = "remote-file-456",
            remoteSizeBytes = file.length(),
            uploadedAtEpochMillis = 1_700_000_000_000L,
            state = TelegramCloudUploadJobState.CATALOG_PENDING
        )
        store.save(pending)
        metadata.writeBytes(byteArrayOf(4, 3, 2, 1))

        assertFalse(store.verifyPendingCatalogMetadata(pending.jobId))

        val failed = store.get(pending.jobId)!!
        assertEquals(TelegramCloudUploadJobState.FAILED, failed.state)
        assertTrue(failed.lastError!!.contains("SHA-256"))
        assertTrue(file.exists())
        assertTrue(metadata.exists())
    }

    @Test
    fun manualRetryRejectsLegacyJobWithoutCatalogueMetadataBeforeRemoteCleanup() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file).copy(
            jobId = "legacy-manual-no-metadata",
            state = TelegramCloudUploadJobState.FAILED,
            catalogMetadataPath = null
        )
        store.save(queued)

        val failure = assertThrows(IllegalStateException::class.java) {
            store.verifyStagingAndMetadataForManualRetry(queued.jobId)
        }

        assertTrue(failure.message!!.contains("catalogue metadata", ignoreCase = true))
        assertTrue(failure.message!!.contains("left untouched"))
        assertTrue(file.exists())
        assertEquals(TelegramCloudUploadJobState.FAILED, store.get(queued.jobId)?.state)
    }

    @Test
    fun automaticRetryRejectsLegacyJobWithoutCatalogueMetadataBeforeRemoteCleanup() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file).copy(
            jobId = "legacy-auto-no-metadata",
            state = TelegramCloudUploadJobState.QUEUED,
            requiresRekeyBeforeUpload = true,
            catalogMetadataPath = null
        )
        store.save(queued)

        val failure = assertThrows(IllegalStateException::class.java) {
            store.verifyStagingCopyForAutomaticRetry(queued.jobId)
        }

        assertTrue(failure.message!!.contains("catalogue metadata", ignoreCase = true))
        assertTrue(failure.message!!.contains("left untouched"))
        assertTrue(file.exists())
        assertEquals(TelegramCloudUploadJobState.FAILED, store.get(queued.jobId)?.state)
    }

    @Test
    fun automaticRetryRejectsChangedMetadataBeforeRemoteCleanupAndMarksJobFailed() {
        val file = stagedFile()
        val metadata = File(file.parentFile, "catalog-meta-" +
            java.util.UUID.nameUUIDFromBytes("automatic-meta-job".toByteArray()).toString() + ".hsc")
            .apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file).copy(
            jobId = "automatic-meta-job",
            catalogMetadataPath = metadata.absolutePath,
            requiresRekeyBeforeUpload = true
        )
        store.save(queued)
        metadata.writeBytes(byteArrayOf(4, 3, 2, 1))

        val failure = assertThrows(IllegalStateException::class.java) {
            store.verifyStagingCopyForAutomaticRetry(queued.jobId)
        }
        assertTrue(failure.message!!.contains("metadata", ignoreCase = true))
        assertTrue(failure.message!!.contains("left untouched"))
        assertTrue(file.exists())
        assertTrue(metadata.exists())
        assertEquals(TelegramCloudUploadJobState.FAILED, store.get(queued.jobId)?.state)
        assertTrue(store.get(queued.jobId)?.lastError!!.contains("SHA-256"))
    }

    @Test
    fun automaticRetryRejectsMissingMetadataAndKeepsOldUploadSafe() {
        val file = stagedFile()
        val metadata = File(file.parentFile, "catalog-meta-" +
            java.util.UUID.nameUUIDFromBytes("automatic-missing-meta-job".toByteArray()).toString() + ".hsc")
            .apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file).copy(
            jobId = "automatic-missing-meta-job",
            catalogMetadataPath = metadata.absolutePath,
            requiresRekeyBeforeUpload = true
        )
        store.save(queued)
        metadata.delete()

        val failure = assertThrows(IllegalStateException::class.java) {
            store.verifyStagingCopyForAutomaticRetry(queued.jobId)
        }
        assertTrue(failure.message!!.contains("metadata", ignoreCase = true))
        assertTrue(failure.message!!.contains("left untouched"))
        assertTrue(file.exists())
        assertEquals(TelegramCloudUploadJobState.FAILED, store.get(queued.jobId)?.state)
    }

    @Test
    fun expiredUploadingLeaseBecomesRecoverableForRetryOrDelete() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file)
        store.save(queued)

        val claimed = store.claim(
            jobId = queued.jobId,
            owner = "stalled-worker",
            leaseDurationMillis = 1_000L,
            nowEpochMillis = 10_000L
        )!!
        // claim() owns the lease; the worker changes the visible state to UPLOADING.
        store.save(
            claimed.copy(
                state = TelegramCloudUploadJobState.UPLOADING,
                updatedAtEpochMillis = 10_001L
            )
        )
        assertEquals(TelegramCloudUploadJobState.UPLOADING, store.get(queued.jobId)?.state)

        val recovered = store.recoverExpiredLeases(nowEpochMillis = 11_001L)
        assertEquals(1, recovered.size)
        assertEquals(TelegramCloudUploadJobState.QUEUED, recovered.single().state)
        assertNull(recovered.single().leaseOwner)
        assertTrue(recovered.single().requiresRekeyBeforeUpload)
        assertTrue(recovered.single().lastError!!.contains("stopped responding"))
        assertTrue(store.removeAndDelete(queued.jobId))
        assertTrue(store.getAll().isEmpty())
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
    fun acceptsDistinctIsolatedStagingFilesForTwoAccountsUploadingTheSameFile() {
        val root = File(context.filesDir, "telegram_cloud_upload_staging")
        val firstId = java.util.UUID.randomUUID().toString()
        val secondId = java.util.UUID.randomUUID().toString()
        val firstDirectory = File(root, "job-$firstId").apply { mkdirs() }
        val secondDirectory = File(root, "job-$secondId").apply { mkdirs() }
        val firstFile = File(firstDirectory, "0123456789abcdef0123456789abcdef.hsv")
            .apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val secondFile = File(secondDirectory, firstFile.name)
            .apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val store = TelegramCloudUploadQueueStore(context)

        store.save(job(firstFile, "telegram-account-1").copy(jobId = firstId))
        store.save(job(secondFile, "telegram-account-2").copy(jobId = secondId))

        assertEquals(2, store.getAll().size)
        assertTrue(firstFile.canonicalPath != secondFile.canonicalPath)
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

    @Test
    fun onlyOneStoreInstanceCanClaimAnUnexpiredLease() {
        val file = stagedFile()
        val first = TelegramCloudUploadQueueStore(context)
        val second = TelegramCloudUploadQueueStore(context)
        val queued = job(file)
        first.save(queued)

        val claimed = first.claim(queued.jobId, "foreground-a", 500L, 1_000L)
        assertEquals("foreground-a", claimed?.leaseOwner)
        assertEquals(1_500L, claimed?.leaseExpiresAtEpochMillis)
        assertEquals(null, second.claim(queued.jobId, "worker-b", 500L, 1_200L))
        assertEquals("foreground-a", second.get(queued.jobId)?.leaseOwner)
    }

    @Test
    fun expiredLeaseCanBeClaimedByRecoveryWorker() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file)
        store.save(queued)
        store.claim(queued.jobId, "foreground-a", 500L, 1_000L)

        val recovered = TelegramCloudUploadQueueStore(context)
            .claim(queued.jobId, "worker-b", 500L, 1_500L)

        assertEquals("worker-b", recovered?.leaseOwner)
        assertEquals(2_000L, recovered?.leaseExpiresAtEpochMillis)
    }

    @Test
    fun onlyLeaseOwnerCanRenewOrReleaseLease() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file)
        store.save(queued)
        store.claim(queued.jobId, "worker-a", 500L, 1_000L)

        assertEquals(null, store.renewLease(queued.jobId, "worker-b", 500L, 1_100L))
        assertFalse(store.release(queued.jobId, "worker-b"))
        val renewed = store.renewLease(queued.jobId, "worker-a", 700L, 1_100L)
        assertEquals(1_800L, renewed?.leaseExpiresAtEpochMillis)
        assertTrue(store.release(queued.jobId, "worker-a"))
        assertEquals(null, store.get(queued.jobId)?.leaseOwner)
        assertEquals(null, store.get(queued.jobId)?.leaseExpiresAtEpochMillis)
    }

    @Test
    fun verifiedAndCancelledJobsCannotBeClaimed() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        val verified = job(file).copy(state = TelegramCloudUploadJobState.VERIFIED)
        store.save(verified)
        assertEquals(null, store.claim(verified.jobId, "worker", 500L, 1_000L))

        val cancelledFile = stagedFile("fedcba9876543210fedcba9876543210.hsv")
        val cancelled = job(cancelledFile).copy(state = TelegramCloudUploadJobState.CANCELLED)
        store.save(cancelled)
        assertEquals(null, store.claim(cancelled.jobId, "worker", 500L, 1_000L))
    }

    @Test
    fun catalogPendingJobPersistsRemoteReferencesAndCannotBeReuploaded() {
        val file = stagedFile()
        val metadata = File(file.parentFile, "catalog-meta-" +
            java.util.UUID.nameUUIDFromBytes("pending-job".toByteArray()).toString() + ".hsc")
            .apply { writeBytes(byteArrayOf(9, 8, 7)) }
        val pending = job(file).copy(
            jobId = "pending-job",
            catalogMetadataPath = metadata.absolutePath,
            messageId = 456L,
            remoteFileId = "remote-file-456",
            remoteSizeBytes = file.length(),
            uploadedAtEpochMillis = 1_700_000_000_000L,
            state = TelegramCloudUploadJobState.CATALOG_PENDING
        )
        val store = TelegramCloudUploadQueueStore(context)
        store.save(pending)

        val restored = TelegramCloudUploadQueueStore(context).get(pending.jobId)
        assertEquals(TelegramCloudUploadJobState.CATALOG_PENDING, restored?.state)
        assertEquals(456L, restored?.messageId)
        assertEquals("remote-file-456", restored?.remoteFileId)
        assertEquals(metadata.absolutePath, restored?.catalogMetadataPath)
        assertEquals(null, store.claim(pending.jobId, "worker", 500L, 1_800_000_000_000L))
        assertTrue(file.exists())
        assertTrue(metadata.exists())
    }

    @Test
    fun legacyQueueRecordsWithoutLeaseFieldsRemainReadable() {
        val file = stagedFile()
        val queued = job(file)
        val legacyRecord = org.json.JSONObject().apply {
            put("jobId", queued.jobId)
            put("accountId", queued.accountId)
            put("channelId", queued.channelId)
            put("opaqueFileName", queued.opaqueFileName)
            put("stagingPath", queued.stagingPath)
            put("expectedSizeBytes", queued.expectedSizeBytes)
            put("messageId", org.json.JSONObject.NULL)
            put("uploadedBytes", 0L)
            put("state", TelegramCloudUploadJobState.QUEUED.name)
            put("lastError", org.json.JSONObject.NULL)
            put("createdAtEpochMillis", queued.createdAtEpochMillis)
            put("updatedAtEpochMillis", queued.updatedAtEpochMillis)
        }
        context.getSharedPreferences("telegram_cloud_upload_queue_v1", Context.MODE_PRIVATE)
            .edit().putString("jobs_v1", org.json.JSONArray().put(legacyRecord).toString()).commit()

        val restored = TelegramCloudUploadQueueStore(context).get(queued.jobId)
        assertEquals(queued.jobId, restored?.jobId)
        assertEquals(null, restored?.leaseOwner)
        assertEquals(null, restored?.leaseExpiresAtEpochMillis)
        assertEquals(true, restored?.requiresRekeyBeforeUpload)
    }

    @Test
    fun staleQueueSnapshotCannotOverwriteNewerProgressOrState() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file)
        store.save(queued)
        val latest = queued.copy(
            uploadedBytes = 4L,
            state = TelegramCloudUploadJobState.UPLOADING,
            updatedAtEpochMillis = queued.createdAtEpochMillis + 10L
        )
        store.save(latest)
        store.save(queued.copy(
            uploadedBytes = 1L,
            state = TelegramCloudUploadJobState.QUEUED,
            updatedAtEpochMillis = queued.createdAtEpochMillis + 2L
        ))

        val restored = store.get(queued.jobId)
        assertEquals(4L, restored?.uploadedBytes)
        assertEquals(TelegramCloudUploadJobState.UPLOADING, restored?.state)
    }

    @Test
    fun pausedJobSurvivesStoreRecreationAndIsNotClaimedUntilExplicitResume() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file)
        store.save(queued)

        store.pauseForAccounts(setOf(queued.accountId))
        val restored = TelegramCloudUploadQueueStore(context).get(queued.jobId)
        assertEquals(TelegramCloudUploadJobState.PAUSED, restored?.state)
        assertTrue(restored?.requiresRekeyBeforeUpload == true)
        assertEquals(null, store.claim(queued.jobId, "worker", 500L, System.currentTimeMillis()))

        val resumed = store.resumePausedForAccounts(setOf(queued.accountId)).single()
        assertEquals(TelegramCloudUploadJobState.QUEUED, resumed.state)
        assertTrue(resumed.requiresRekeyBeforeUpload)
        assertNull(store.claim(queued.jobId, "worker", 500L, System.currentTimeMillis()))
        val rekeyed = store.rekeyForAutomaticRetry(queued.jobId)!!
        assertNotEquals(resumed.opaqueFileName, rekeyed.opaqueFileName)
        assertEquals("worker", store.claim(queued.jobId, "worker", 500L, System.currentTimeMillis())?.leaseOwner)
    }

    @Test
    fun retryUsesFreshOpaqueNameAndClearsStaleRemoteMessageIdentity() {
        val oldFile = stagedFile()
        val originalBytes = oldFile.readBytes()
        val store = TelegramCloudUploadQueueStore(context)
        val failed = job(oldFile).copy(
            state = TelegramCloudUploadJobState.FAILED,
            retryCount = TelegramCloudUploadQueueStore.MAX_RETRIES,
            messageId = 456L,
            uploadedBytes = 2L
        )
        store.save(failed)

        val retried = store.retry(failed.jobId)!!
        val newFile = File(retried.stagingPath)

        assertNotEquals(failed.opaqueFileName, retried.opaqueFileName)
        assertTrue(retried.opaqueFileName.matches(Regex("^[a-f0-9]{32}\\.hsv$")))
        assertEquals(retried.opaqueFileName, newFile.name)
        assertTrue(newFile.isFile)
        assertArrayEquals(originalBytes, newFile.readBytes())
        assertFalse(oldFile.exists())
        assertNull(retried.messageId)
        assertNull(retried.remoteFileId)
        assertNull(retried.remoteSizeBytes)
        assertNull(retried.uploadedAtEpochMillis)
        assertEquals(0L, retried.uploadedBytes)
        assertEquals(TelegramCloudUploadJobState.QUEUED, retried.state)
    }

    @Test
    fun pausedAndQueuedRetriesBothReceiveFreshOpaqueNamesAndResetProgress() {
        listOf(
            TelegramCloudUploadJobState.PAUSED,
            TelegramCloudUploadJobState.QUEUED
        ).forEachIndexed { index, oldState ->
            val oldName = if (index == 0) "00000000000000000000000000000001.hsv"
                else "00000000000000000000000000000002.hsv"
            val oldFile = stagedFile(oldName)
            val originalBytes = oldFile.readBytes()
            val store = TelegramCloudUploadQueueStore(context)
            val old = job(oldFile).copy(
                state = oldState,
                messageId = 700L + index,
                uploadedBytes = 2L,
                remoteFileId = "old-remote-$index",
                remoteSizeBytes = oldFile.length(),
                uploadedAtEpochMillis = 900L
            )
            store.save(old)

            val retried = store.retry(old.jobId)!!
            assertEquals(TelegramCloudUploadJobState.QUEUED, retried.state)
            assertNotEquals(old.opaqueFileName, retried.opaqueFileName)
            assertEquals(retried.opaqueFileName, File(retried.stagingPath).name)
            assertArrayEquals(originalBytes, File(retried.stagingPath).readBytes())
            assertFalse(oldFile.exists())
            assertNull(retried.messageId)
            assertNull(retried.remoteFileId)
            assertNull(retried.remoteSizeBytes)
            assertNull(retried.uploadedAtEpochMillis)
            assertEquals(0L, retried.uploadedBytes)
        }
    }

    @Test
    fun legacyQueuedRecordRequiresRemoteCleanupAndFreshNameBeforeClaim() {
        val file = stagedFile()
        val queued = job(file)
        val legacyRecord = org.json.JSONObject().apply {
            put("jobId", queued.jobId)
            put("accountId", queued.accountId)
            put("channelId", queued.channelId)
            put("opaqueFileName", queued.opaqueFileName)
            put("stagingPath", queued.stagingPath)
            put("expectedSizeBytes", queued.expectedSizeBytes)
            put("messageId", 456L)
            put("uploadedBytes", 2L)
            put("retryCount", 1)
            put("state", TelegramCloudUploadJobState.QUEUED.name)
            put("lastError", "interrupted")
            put("createdAtEpochMillis", queued.createdAtEpochMillis)
            put("updatedAtEpochMillis", queued.updatedAtEpochMillis)
        }
        context.getSharedPreferences("telegram_cloud_upload_queue_v1", Context.MODE_PRIVATE)
            .edit().putString("jobs_v1", org.json.JSONArray().put(legacyRecord).toString()).commit()

        val store = TelegramCloudUploadQueueStore(context)
        val restored = store.get(queued.jobId)!!
        assertTrue(restored.requiresRekeyBeforeUpload)
        assertNull(store.claim(queued.jobId, "worker", 500L, System.currentTimeMillis()))
        val rekeyed = store.rekeyForAutomaticRetry(queued.jobId)!!
        assertNotEquals(restored.opaqueFileName, rekeyed.opaqueFileName)
        assertEquals(1, rekeyed.retryCount)
        assertFalse(rekeyed.requiresRekeyBeforeUpload)
        assertEquals("worker", store.claim(queued.jobId, "worker", 500L, System.currentTimeMillis())?.leaseOwner)
    }

    @Test
    fun automaticFailureRequiresRekeyAndKeepsFiniteRetryCount() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file)
        store.save(queued)
        val claimed = store.claim(queued.jobId, "worker", 500L, 1_000L)!!
        val failed = store.recordFailure(queued.jobId, "worker", "temporary network error")!!
        assertEquals(1, failed.retryCount)
        assertTrue(failed.requiresRekeyBeforeUpload)
        assertNull(store.claim(queued.jobId, "worker-again", 500L, 2_000L))
        val rekeyed = store.rekeyForAutomaticRetry(queued.jobId)!!
        assertEquals(1, rekeyed.retryCount)
        assertFalse(rekeyed.requiresRekeyBeforeUpload)
        assertNotEquals(claimed.opaqueFileName, rekeyed.opaqueFileName)
    }

    @Test
    fun retryKeepsSharedStagingFileForAnotherAccount() {
        val sharedFile = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        val failed = job(sharedFile, "telegram-account-1").copy(
            state = TelegramCloudUploadJobState.FAILED,
            messageId = 456L,
            uploadedBytes = 2L
        )
        val otherAccount = job(sharedFile, "telegram-account-2")
        store.save(failed)
        store.save(otherAccount)

        val retried = store.retry(failed.jobId)!!

        assertNotEquals(failed.stagingPath, retried.stagingPath)
        assertTrue(sharedFile.isFile)
        assertEquals(sharedFile.absolutePath, store.get(otherAccount.jobId)?.stagingPath)
    }

    @Test
    fun repeatedFailuresStopAfterConfiguredRetryLimit() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file)
        store.save(queued)

        var current = store.claim(queued.jobId, "worker", 500L, 1_000L)!!
        repeat(TelegramCloudUploadQueueStore.MAX_RETRIES) { attempt ->
            current = store.recordFailure(queued.jobId, "worker", "network unavailable")!!
            assertEquals(attempt + 1, current.retryCount)
            if (attempt < TelegramCloudUploadQueueStore.MAX_RETRIES - 1) {
                val rekeyed = store.rekeyForAutomaticRetry(queued.jobId)!!
                assertEquals(attempt + 1, rekeyed.retryCount)
                current = store.claim(queued.jobId, "worker", 500L, 2_000L + attempt * 1_000L)!!
            }
        }

        assertEquals(TelegramCloudUploadJobState.FAILED, current.state)
        assertTrue(current.lastError!!.contains("Stopped after"))
        assertEquals(null, store.claim(queued.jobId, "worker-again", 500L, 10_000L))
    }
    @Test
    fun metadataWithoutRecordedDigestIsRejectedBeforeAnyTelegramCleanup() {
        val file = stagedFile()
        val metadata = File(file.parentFile, "catalog-meta-" +
            java.util.UUID.nameUUIDFromBytes("missing-digest".toByteArray()).toString() + ".hsc")
            .apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val queued = job(file).copy(
            jobId = "missing-digest",
            catalogMetadataPath = metadata.absolutePath,
            catalogMetadataSha256 = null,
            state = TelegramCloudUploadJobState.FAILED
        )
        val store = TelegramCloudUploadQueueStore(context)
        store.save(queued)
        val saved = store.get(queued.jobId)!!
        assertTrue(!saved.catalogMetadataSha256.isNullOrBlank())

        metadata.writeBytes(byteArrayOf(9, 8, 7, 6))
        val failure = assertThrows(IllegalStateException::class.java) {
            store.verifyStagingAndMetadataForManualRetry(queued.jobId)
        }
        assertTrue(failure.message!!.contains("metadata", ignoreCase = true))
        assertTrue(failure.message!!.contains("left untouched"))
        assertTrue(file.exists())
        assertTrue(metadata.exists())
        assertEquals(TelegramCloudUploadJobState.FAILED, store.get(queued.jobId)?.state)
    }

    @Test
    fun automaticRetryRejectsInternallyCorruptedMetadataBeforeRemoteCleanup() {
        val file = stagedFile()
        val metadata = File(file.parentFile, "catalog-meta-" +
            java.util.UUID.nameUUIDFromBytes("automatic-corruption".toByteArray()).toString() + ".hsc")
            .apply { writeBytes(byteArrayOf(1, 3, 5, 7)) }
        val queued = job(file).copy(
            jobId = "automatic-corruption",
            catalogMetadataPath = metadata.absolutePath,
            state = TelegramCloudUploadJobState.QUEUED,
            requiresRekeyBeforeUpload = true
        )
        val store = TelegramCloudUploadQueueStore(context)
        store.save(queued)
        metadata.writeBytes(byteArrayOf(2, 4, 6, 8))

        val failure = assertThrows(IllegalStateException::class.java) {
            store.verifyStagingCopyForAutomaticRetry(queued.jobId)
        }
        assertTrue(failure.message!!.contains("metadata", ignoreCase = true))
        assertTrue(failure.message!!.contains("Telegram channel files were left untouched"))
        assertTrue(file.exists())
        assertTrue(metadata.exists())
        assertEquals(TelegramCloudUploadJobState.FAILED, store.get(queued.jobId)?.state)
    }

    @Test
    fun legacyVerifiedUploadWithoutCatalogueMetadataRemainsVisibleAsFailed() {
        val file = stagedFile()
        val store = TelegramCloudUploadQueueStore(context)
        val verified = job(file).copy(
            state = TelegramCloudUploadJobState.VERIFIED,
            catalogMetadataPath = null,
            catalogMetadataSha256 = null
        )
        store.save(verified)

        val failed = store.failVerifiedJobsMissingCatalogMetadata(nowEpochMillis = 1234L).single()

        assertEquals(verified.jobId, failed.jobId)
        assertEquals(TelegramCloudUploadJobState.FAILED, failed.state)
        assertTrue(failed.lastError!!.contains("catalogue metadata", ignoreCase = true))
        assertTrue(failed.lastError!!.contains("retained", ignoreCase = true))
        assertTrue(file.exists())
        assertEquals(TelegramCloudUploadJobState.FAILED, store.get(verified.jobId)?.state)
    }

    @Test
    fun catalogPendingUploadWithMissingMetadataIsConvertedToVisibleFailure() {
        val file = stagedFile()
        val metadata = File(
            file.parentFile,
            "catalog-meta-" + java.util.UUID.nameUUIDFromBytes("pending-missing-metadata".toByteArray()).toString() + ".hsc"
        ).apply { writeBytes(byteArrayOf(3, 5, 7, 9)) }
        val store = TelegramCloudUploadQueueStore(context)
        val pending = job(file).copy(
            jobId = "pending-missing-metadata",
            state = TelegramCloudUploadJobState.CATALOG_PENDING,
            messageId = 789L,
            remoteFileId = "pending-remote-file",
            remoteSizeBytes = file.length(),
            uploadedAtEpochMillis = 1_700_000_000_000L,
            uploadedBytes = file.length(),
            catalogMetadataPath = metadata.absolutePath
        )
        store.save(pending)
        metadata.delete()

        assertFalse(store.verifyPendingCatalogMetadata(pending.jobId))
        val failed = store.get(pending.jobId)!!
        assertEquals(TelegramCloudUploadJobState.FAILED, failed.state)
        assertTrue(failed.lastError!!.contains("metadata", ignoreCase = true))
        assertTrue(file.exists())
    }

    @Test
    fun verifiedUploadWithDeletedMetadataFileIsNotSilentlyRemoved() {
        val file = stagedFile()
        val metadata = File(
            file.parentFile,
            "catalog-meta-" + java.util.UUID.nameUUIDFromBytes("verified-deleted-metadata".toByteArray()).toString() + ".hsc"
        ).apply { writeBytes(byteArrayOf(7, 7, 7, 7)) }
        val store = TelegramCloudUploadQueueStore(context)
        val verified = job(file).copy(
            jobId = "verified-deleted-metadata",
            state = TelegramCloudUploadJobState.VERIFIED,
            catalogMetadataPath = metadata.absolutePath
        )
        store.save(verified)
        metadata.delete()

        val failed = store.failVerifiedJobsMissingCatalogMetadata(nowEpochMillis = 4321L).single()

        assertEquals(TelegramCloudUploadJobState.FAILED, failed.state)
        assertTrue(failed.lastError!!.contains("missing", ignoreCase = true))
        assertTrue(file.exists())
        assertEquals(TelegramCloudUploadJobState.FAILED, store.get(verified.jobId)?.state)
    }


@Test
    fun claimedWorkerRejectsChangedCatalogueMetadataBeforeRemoteUploadAndKeepsStaging() {
        val file = stagedFile()
        val metadata = File(file.parentFile, "catalog-meta-" +
            java.util.UUID.nameUUIDFromBytes("worker-metadata-baseline".toByteArray()).toString() + ".hsc")
            .apply { writeBytes(byteArrayOf(4, 3, 2, 1)) }
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file).copy(
            jobId = "worker-metadata-baseline",
            catalogMetadataPath = metadata.absolutePath
        )
        store.save(queued)
        val claimed = store.claim(queued.jobId, "worker-owner")!!
        assertEquals("worker-owner", claimed.leaseOwner)

        metadata.writeBytes(byteArrayOf(1, 2, 3, 4))
        val failure = store.verifyClaimedUploadInputs(queued.jobId, "worker-owner")

        assertTrue(failure!!.contains("SHA-256"))
        assertTrue(failure.contains("left untouched"))
        val failed = store.get(queued.jobId)!!
        assertEquals(TelegramCloudUploadJobState.FAILED, failed.state)
        assertNull(failed.leaseOwner)
        assertTrue(file.isFile)
        assertTrue(metadata.isFile)
        assertNull(failed.remoteFileId)
    }

    @Test
    fun claimedWorkerRejectsMissingMetadataBaselineAndRetainsEncryptedStaging() {
        val file = stagedFile()
        val metadata = File(file.parentFile, "catalog-meta-" +
            java.util.UUID.nameUUIDFromBytes("worker-missing-baseline".toByteArray()).toString() + ".hsc")
            .apply { writeBytes(byteArrayOf(5, 6, 7, 8)) }
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file).copy(
            jobId = "worker-missing-baseline",
            catalogMetadataPath = metadata.absolutePath
        )
        store.save(queued)
        val preferences = context.getSharedPreferences("telegram_cloud_upload_queue_v1", Context.MODE_PRIVATE)
        val records = org.json.JSONArray(preferences.getString(TelegramCloudUploadQueueStore.KEY_JOBS, null))
        val index = (0 until records.length()).first { records.getJSONObject(it).optString("jobId") == queued.jobId }
        records.getJSONObject(index).remove("catalogMetadataSha256")
        assertTrue(preferences.edit().putString(TelegramCloudUploadQueueStore.KEY_JOBS, records.toString()).commit())
        val claimed = store.claim(queued.jobId, "worker-owner")!!
        assertEquals("worker-owner", claimed.leaseOwner)

        val failure = store.verifyClaimedUploadInputs(queued.jobId, "worker-owner")

        assertTrue(failure!!.contains("trusted SHA-256 baseline"))
        assertEquals(TelegramCloudUploadJobState.FAILED, store.get(queued.jobId)?.state)
        assertTrue(file.isFile)
        assertTrue(metadata.isFile)
    }

    @Test
    fun expiredCatalogPendingLeaseIsReleasedForRetryAndDelete() {
        val file = stagedFile()
        val metadata = File(file.parentFile, "catalog-meta-" +
            java.util.UUID.nameUUIDFromBytes("stuck-catalog-lease".toByteArray()).toString() + ".hsc")
            .apply { writeBytes(byteArrayOf(8, 7, 6, 5)) }
        val store = TelegramCloudUploadQueueStore(context)
        val pending = job(file).copy(
            jobId = "stuck-catalog-lease",
            state = TelegramCloudUploadJobState.CATALOG_PENDING,
            messageId = 789L,
            remoteFileId = "pending-remote-file",
            remoteSizeBytes = file.length(),
            uploadedAtEpochMillis = 1_700_000_000_000L,
            uploadedBytes = file.length(),
            catalogMetadataPath = metadata.absolutePath,
            leaseOwner = "stuck-catalog-worker",
            leaseExpiresAtEpochMillis = 10_000L
        )
        store.save(pending)

        val recovered = store.recoverExpiredLeases(nowEpochMillis = 10_001L)

        assertEquals(1, recovered.size)
        assertEquals(TelegramCloudUploadJobState.CATALOG_PENDING, recovered.single().state)
        assertNull(recovered.single().leaseOwner)
        assertTrue(recovered.single().lastError!!.contains("Retry Sync and Delete"))
        assertTrue(store.removeAndDelete(pending.jobId))
        assertFalse(file.exists())
        assertFalse(metadata.exists())
    }

    @Test
    fun catalogPendingLeaseCanBeReleasedAfterWorkerCancellationEvenBeforeRecordedExpiry() {
        val file = stagedFile()
        val metadata = File(file.parentFile, "catalog-meta-" +
            java.util.UUID.nameUUIDFromBytes("catalog-worker-cancelled".toByteArray()).toString() + ".hsc")
            .apply { writeBytes(byteArrayOf(2, 4, 6, 8)) }
        val store = TelegramCloudUploadQueueStore(context)
        val pending = job(file).copy(
            jobId = "catalog-worker-cancelled",
            state = TelegramCloudUploadJobState.CATALOG_PENDING,
            messageId = 987L,
            remoteFileId = "remote-catalog-worker-cancelled",
            remoteSizeBytes = file.length(),
            uploadedAtEpochMillis = 1_700_000_000_000L,
            uploadedBytes = file.length(),
            catalogMetadataPath = metadata.absolutePath,
            leaseOwner = "stopped-catalog-worker",
            leaseExpiresAtEpochMillis = System.currentTimeMillis() - 1L
        )
        store.save(pending)

        assertTrue(store.releaseCatalogPendingLeaseAfterWorkerStopped(pending.jobId))
        val available = store.get(pending.jobId)!!
        assertNull(available.leaseOwner)
        assertNull(available.leaseExpiresAtEpochMillis)
        assertEquals(TelegramCloudUploadJobState.CATALOG_PENDING, available.state)
        assertTrue(store.removeAndDelete(pending.jobId))
    }

    @Test
    fun liveCatalogPublisherLeaseCannotBeReleasedByUserAction() {
        val file = stagedFile("abababababababababababababababab.hsv")
        val metadata = File(
            file.parentFile,
            "catalog-meta-" + java.util.UUID.nameUUIDFromBytes("live-release-lease".toByteArray()).toString() + ".hsc"
        ).apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val store = TelegramCloudUploadQueueStore(context)
        val pending = job(file).copy(
            jobId = "live-release-lease",
            state = TelegramCloudUploadJobState.CATALOG_PENDING,
            messageId = 904L,
            remoteFileId = "remote-live-904",
            remoteSizeBytes = file.length(),
            uploadedAtEpochMillis = System.currentTimeMillis(),
            catalogMetadataPath = metadata.absolutePath,
            leaseOwner = "live-publisher",
            leaseExpiresAtEpochMillis = System.currentTimeMillis() + 60_000L
        )
        store.save(pending)

        assertFalse(store.releaseCatalogPendingLeaseAfterWorkerStopped(pending.jobId))
        val unchanged = store.get(pending.jobId)!!
        assertEquals("live-publisher", unchanged.leaseOwner)
        assertTrue((unchanged.leaseExpiresAtEpochMillis ?: 0L) > System.currentTimeMillis())
        assertEquals(TelegramCloudUploadJobState.CATALOG_PENDING, unchanged.state)
        assertThrows(IllegalStateException::class.java) { store.removeAndDelete(pending.jobId) }
        assertEquals("live-publisher", store.get(pending.jobId)?.leaseOwner)
    }

    @Test
    fun ownerlessMetadataVerificationDoesNotMutateJobWithLivePublisherLease() {
        val file = stagedFile("cdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd.hsv")
        val jobId = "ownerless-live-publisher-verification"
        val metadata = File(
            file.parentFile,
            "catalog-meta-" + java.util.UUID.nameUUIDFromBytes(jobId.toByteArray()).toString() + ".hsc"
        ).apply { writeBytes(byteArrayOf(1, 3, 5, 7)) }
        val store = TelegramCloudUploadQueueStore(context)
        val pending = job(file).copy(
            jobId = jobId,
            state = TelegramCloudUploadJobState.CATALOG_PENDING,
            messageId = 905L,
            remoteFileId = "remote-live-905",
            remoteSizeBytes = file.length(),
            uploadedAtEpochMillis = System.currentTimeMillis(),
            catalogMetadataPath = metadata.absolutePath,
            leaseOwner = "active-publisher",
            leaseExpiresAtEpochMillis = System.currentTimeMillis() + 60_000L
        )
        store.save(pending)
        metadata.writeBytes(byteArrayOf(7, 5, 3, 1))

        assertFalse(store.verifyPendingCatalogMetadata(jobId))
        val unchanged = store.get(jobId)!!
        assertEquals(TelegramCloudUploadJobState.CATALOG_PENDING, unchanged.state)
        assertEquals("active-publisher", unchanged.leaseOwner)
        assertTrue((unchanged.leaseExpiresAtEpochMillis ?: 0L) > System.currentTimeMillis())
        assertTrue(file.isFile)
        assertTrue(metadata.isFile)
    }

    @Test
    fun failedPendingCatalogMetadataVerificationReleasesLeaseAndKeepsLocalInputs() {
        val file = stagedFile("10000000000000000000000000000001.hsv")
        val jobId = "pending-metadata-failure-flow"
        val metadata = File(
            file.parentFile,
            "catalog-meta-" + java.util.UUID.nameUUIDFromBytes(jobId.toByteArray()).toString() + ".hsc"
        ).apply { writeBytes(byteArrayOf(1, 3, 5, 7)) }
        val store = TelegramCloudUploadQueueStore(context)
        store.save(job(file).copy(
            jobId = jobId,
            catalogMetadataPath = metadata.absolutePath,
            state = TelegramCloudUploadJobState.CATALOG_PENDING,
            messageId = 901L,
            remoteFileId = "pending-remote-901",
            remoteSizeBytes = file.length(),
            uploadedAtEpochMillis = System.currentTimeMillis()
        ))
        assertTrue(store.claimCatalogPending(jobId, "catalog-publisher-a") != null)
        metadata.writeBytes(byteArrayOf(7, 5, 3, 1))
        assertFalse(store.verifyPendingCatalogMetadata(jobId, "catalog-publisher-a"))

        val failed = store.get(jobId)!!
        assertEquals(TelegramCloudUploadJobState.FAILED, failed.state)
        assertNull(failed.leaseOwner)
        assertNull(failed.leaseExpiresAtEpochMillis)
        assertTrue(file.isFile)
        assertTrue(metadata.isFile)
        assertTrue(failed.lastError!!.contains("SHA-256"))
        assertNull(store.claimCatalogPending(jobId, "catalog-publisher-b"))
    }

    @Test
    fun expiredCatalogPendingLeaseCanBeClaimedAgain() {
        val file = stagedFile("20000000000000000000000000000002.hsv")
        val jobId = "pending-expired-lease-flow"
        val metadata = File(
            file.parentFile,
            "catalog-meta-" + java.util.UUID.nameUUIDFromBytes(jobId.toByteArray()).toString() + ".hsc"
        ).apply { writeBytes(byteArrayOf(2, 4, 6, 8)) }
        val store = TelegramCloudUploadQueueStore(context)
        store.save(job(file).copy(
            jobId = jobId,
            catalogMetadataPath = metadata.absolutePath,
            state = TelegramCloudUploadJobState.CATALOG_PENDING,
            messageId = 902L,
            remoteFileId = "pending-remote-902",
            remoteSizeBytes = file.length(),
            uploadedAtEpochMillis = System.currentTimeMillis(),
            leaseOwner = "stopped-publisher",
            leaseExpiresAtEpochMillis = System.currentTimeMillis() - 1L
        ))
        val recovered = store.recoverExpiredLeases(nowEpochMillis = System.currentTimeMillis())
        assertEquals(1, recovered.count { it.jobId == jobId })
        assertNull(store.get(jobId)?.leaseOwner)
        val claimed = store.claimCatalogPending(jobId, "replacement-publisher")
        assertEquals("replacement-publisher", claimed?.leaseOwner)
        assertTrue(store.isCatalogPendingLeaseOwned(jobId, "replacement-publisher"))
    }

    @Test
    fun catalogPublishLeasePreventsSecondPublisherAndRequiresOwnerForFinalization() {
        val file = stagedFile("30000000000000000000000000000003.hsv")
        val jobId = "pending-single-publisher-flow"
        val metadata = File(
            file.parentFile,
            "catalog-meta-" + java.util.UUID.nameUUIDFromBytes(jobId.toByteArray()).toString() + ".hsc"
        ).apply { writeBytes(byteArrayOf(3, 6, 9, 12)) }
        val store = TelegramCloudUploadQueueStore(context)
        store.save(job(file).copy(
            jobId = jobId,
            catalogMetadataPath = metadata.absolutePath,
            state = TelegramCloudUploadJobState.CATALOG_PENDING,
            messageId = 903L,
            remoteFileId = "pending-remote-903",
            remoteSizeBytes = file.length(),
            uploadedAtEpochMillis = System.currentTimeMillis()
        ))
        assertTrue(store.claimCatalogPending(jobId, "publisher-one") != null)
        assertNull(store.claimCatalogPending(jobId, "publisher-two"))
        assertFalse(store.isCatalogPendingLeaseOwned(jobId, "publisher-two"))
        assertTrue(store.isCatalogPendingLeaseOwned(jobId, "publisher-one"))
        assertTrue(store.removeCatalogPending(jobId, "publisher-one"))
        assertNull(store.get(jobId))
    }

    @Test
    fun expiredUploadLeaseCannotBeRenewedByThePreviousWorker() {
        val file = stagedFile("40000000000000000000000000000004.hsv")
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file).copy(
            jobId = "expired-upload-lease-renewal",
            state = TelegramCloudUploadJobState.UPLOADING
        )
        store.save(queued)
        assertTrue(store.claim(
            queued.jobId, "old-worker", leaseDurationMillis = 100L, nowEpochMillis = 1_000L
        ) != null)
        assertNull(store.renewLease(queued.jobId, "old-worker", nowEpochMillis = 1_101L))
        val recovered = store.recoverExpiredLeases(nowEpochMillis = 1_101L)
        assertTrue(recovered.any { it.jobId == queued.jobId })
        assertNull(store.get(queued.jobId)?.leaseOwner)
    }

    @Test
    fun staleProgressSaveCannotClearAnActiveUploadLease() {
        val file = stagedFile("50000000000000000000000000000005.hsv")
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file).copy(jobId = "stale-lease-save-flow")
        store.save(queued)
        val claimed = store.claim(queued.jobId, "current-worker")!!
        store.save(claimed.copy(
            state = TelegramCloudUploadJobState.UPLOADING,
            leaseOwner = null,
            leaseExpiresAtEpochMillis = null,
            updatedAtEpochMillis = claimed.updatedAtEpochMillis + 1L
        ))
        assertEquals("current-worker", store.get(queued.jobId)?.leaseOwner)
    }


    @Test
    fun expiredLeasesAreReleasedForPausedQueuedAndFailedJobs() {
        listOf(
            TelegramCloudUploadJobState.PAUSED,
            TelegramCloudUploadJobState.QUEUED,
            TelegramCloudUploadJobState.FAILED
        ).forEachIndexed { index, state ->
            val uniqueName = listOf(
                "a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1.hsv",
                "b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2.hsv",
                "c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3.hsv"
            )[index]
            val file = stagedFile(uniqueName)
            val store = TelegramCloudUploadQueueStore(context)
            val queued = job(file).copy(
                jobId = "expired-lease-$index",
                state = state,
                leaseOwner = "stuck-worker",
                leaseExpiresAtEpochMillis = 10L
            )
            store.save(queued)
            val recovered = store.recoverExpiredLeases(nowEpochMillis = 11L)
            val updated = recovered.single { it.jobId == queued.jobId }
            assertEquals(state, updated.state)
            assertNull(updated.leaseOwner)
            assertNull(updated.leaseExpiresAtEpochMillis)
            assertNull(store.get(queued.jobId)?.leaseOwner)
        }
    }

    @Test
    fun retryReleasesExpiredLeaseButNeverStealsLiveLease() {
        val file = stagedFile("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb.hsv")
        val store = TelegramCloudUploadQueueStore(context)
        val queued = job(file).copy(
            jobId = "retry-expired-lease",
            state = TelegramCloudUploadJobState.FAILED,
            leaseOwner = "stale-worker",
            leaseExpiresAtEpochMillis = 1L
        )
        store.save(queued)
        val retried = store.retry(queued.jobId)
        assertEquals(TelegramCloudUploadJobState.QUEUED, retried?.state)
        assertNotEquals(queued.opaqueFileName, retried?.opaqueFileName)

        val activeFile = stagedFile("cccccccccccccccccccccccccccccccc.hsv")
        val active = job(activeFile).copy(
            jobId = "retry-live-lease",
            state = TelegramCloudUploadJobState.FAILED,
            leaseOwner = "live-worker",
            leaseExpiresAtEpochMillis = System.currentTimeMillis() + 60_000L
        )
        store.save(active)
        assertThrows(IllegalStateException::class.java) { store.retry(active.jobId) }
        assertEquals("live-worker", store.get(active.jobId)?.leaseOwner)
    }

    @Test
    fun deletedJobCannotBeResurrectedByAnOlderSnapshot() {
        val file = stagedFile("dddddddddddddddddddddddddddddddd.hsv")
        val store = TelegramCloudUploadQueueStore(context)
        val original = job(file).copy(jobId = "deleted-snapshot-job")
        store.save(original)
        assertTrue(store.removeAndDelete(original.jobId))
        assertThrows(IllegalStateException::class.java) { store.save(original) }
        assertNull(store.get(original.jobId))
        assertTrue(TelegramCloudUploadQueueStore(context).getAll().none { it.jobId == original.jobId })
    }

    @Test
    fun deleteReleasesExpiredLeaseButRejectsLivePublicationLease() {
        val store = TelegramCloudUploadQueueStore(context)
        val expiredFile = stagedFile("eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee.hsv")
        val expired = job(expiredFile).copy(
            jobId = "delete-expired-lease",
            state = TelegramCloudUploadJobState.PAUSED,
            leaseOwner = "stale-worker",
            leaseExpiresAtEpochMillis = 1L
        )
        store.save(expired)
        assertTrue(store.removeAndDelete(expired.jobId))

        val activeFile = stagedFile("ffffffffffffffffffffffffffffffff.hsv")
        val active = job(activeFile).copy(
            jobId = "delete-live-lease",
            state = TelegramCloudUploadJobState.PAUSED,
            leaseOwner = "publishing-worker",
            leaseExpiresAtEpochMillis = System.currentTimeMillis() + 60_000L
        )
        store.save(active)
        assertThrows(IllegalStateException::class.java) { store.removeAndDelete(active.jobId) }
        assertEquals("publishing-worker", store.get(active.jobId)?.leaseOwner)
    }

    @Test
    fun deleteRemovesEveryInactiveRecoverableUploadStateAndItsEncryptedCopy() {
        val states = listOf(
            TelegramCloudUploadJobState.QUEUED,
            TelegramCloudUploadJobState.PAUSED,
            TelegramCloudUploadJobState.FAILED,
            TelegramCloudUploadJobState.CANCELLED,
            TelegramCloudUploadJobState.UPLOADING,
            TelegramCloudUploadJobState.CATALOG_PENDING
        )
        val store = TelegramCloudUploadQueueStore(context)
        states.forEachIndexed { index, state ->
            val name = "%032x.hsv".format(index + 100)
            val file = stagedFile(name)
            val jobId = "delete-inactive-$state"
            val metadata = if (state == TelegramCloudUploadJobState.CATALOG_PENDING) {
                File(
                    file.parentFile,
                    "catalog-meta-" +
                        java.util.UUID.nameUUIDFromBytes(jobId.toByteArray()).toString() + ".hsc"
                ).apply { writeBytes(byteArrayOf(9, 8, 7, 6)) }
            } else null
            val queued = job(file).copy(
                jobId = jobId,
                state = state,
                messageId = if (metadata != null) 1_000L + index else null,
                remoteFileId = if (metadata != null) "remote-$index" else null,
                remoteSizeBytes = if (metadata != null) file.length() else null,
                uploadedAtEpochMillis = if (metadata != null) 1_700_000_000_000L else null,
                catalogMetadataPath = metadata?.absolutePath,
                leaseOwner = null,
                leaseExpiresAtEpochMillis = null
            )
            store.save(queued)
            assertTrue("Delete should succeed for $state", store.removeAndDelete(queued.jobId))
            assertNull("Queue row should be removed for $state", store.get(queued.jobId))
            assertFalse("Encrypted staging copy should be removed for $state", file.exists())
        }
    }

    @Test
    fun deleteNeverRemovesAnyRecoverableUploadWhileItsPublisherLeaseIsLive() {
        val states = listOf(
            TelegramCloudUploadJobState.QUEUED,
            TelegramCloudUploadJobState.PAUSED,
            TelegramCloudUploadJobState.FAILED,
            TelegramCloudUploadJobState.CANCELLED,
            TelegramCloudUploadJobState.UPLOADING,
            TelegramCloudUploadJobState.CATALOG_PENDING
        )
        val store = TelegramCloudUploadQueueStore(context)
        states.forEachIndexed { index, state ->
            val name = "%032x.hsv".format(index + 200)
            val file = stagedFile(name)
            val jobId = "delete-live-$state"
            val metadata = if (state == TelegramCloudUploadJobState.CATALOG_PENDING) {
                File(
                    file.parentFile,
                    "catalog-meta-" +
                        java.util.UUID.nameUUIDFromBytes(jobId.toByteArray()).toString() + ".hsc"
                ).apply { writeBytes(byteArrayOf(6, 5, 4, 3)) }
            } else null
            val queued = job(file).copy(
                jobId = jobId,
                state = state,
                messageId = if (metadata != null) 2_000L + index else null,
                remoteFileId = if (metadata != null) "remote-live-$index" else null,
                remoteSizeBytes = if (metadata != null) file.length() else null,
                uploadedAtEpochMillis = if (metadata != null) 1_700_000_000_000L else null,
                catalogMetadataPath = metadata?.absolutePath,
                leaseOwner = "publisher-$state",
                leaseExpiresAtEpochMillis = System.currentTimeMillis() + 60_000L
            )
            store.save(queued)
            val failure = assertThrows(IllegalStateException::class.java) {
                store.removeAndDelete(queued.jobId)
            }
            assertTrue(failure.message!!.contains("still active"))
            assertEquals("publisher-$state", store.get(queued.jobId)?.leaseOwner)
            assertTrue("Encrypted staging copy must remain for $state", file.exists())
        }
    }

}
