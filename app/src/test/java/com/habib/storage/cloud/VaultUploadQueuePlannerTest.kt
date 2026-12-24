package com.habib.storage.cloud

import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultDestinationCopy
import com.habib.storage.vault.VaultRemoteCopyStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultUploadQueuePlannerTest {

    private fun file(
        id: String,
        generation: Long?,
        localId: String? = "opaque-$id",
        copies: List<VaultDestinationCopy> = emptyList()
    ) = VaultCatalogFile(
        fileId = id,
        encryptedName = "encrypted-$id",
        createdAtEpochMillis = 1_800_000_000_000L,
        originalSizeBytes = 100,
        encryptedObjectSizeBytes = 140,
        destinations = copies,
        automaticEnrollmentGenerationAtAdd = generation,
        localEncryptedObjectId = localId
    )

    private val automaticSettings = BackupSettings(
        mode = BackupSettings.MODE_AUTOMATIC_ONLY,
        automaticEnrollmentGeneration = 4L
    )

    @Test
    fun manualSelectionQueuesOnlyExplicitFileAndDestinations() {
        val catalog = VaultCatalog(
            listOf(file("one", null), file("two", null), file("three", null))
        )

        val plan = VaultUploadQueuePlanner.createPlan(
            catalog = catalog,
            settings = BackupSettings(mode = BackupSettings.MODE_MANUAL_ONLY),
            manualSelections = mapOf("two" to setOf("telegram-2", "drive-1"))
        )

        assertEquals(
            setOf("two:telegram-2", "two:drive-1"),
            plan.tasks.map { "${it.fileId}:${it.destinationAccountId}" }.toSet()
        )
        assertTrue(plan.tasks.all { it.source == VaultUploadQueuePlanner.EnrollmentSource.MANUAL })
    }

    @Test
    fun automaticQueueUsesOnlyCurrentGenerationAndSavedDestinations() {
        val catalog = VaultCatalog(
            listOf(
                file("old-manual", null),
                file("old-generation", 3L),
                file("current", 4L)
            )
        )

        val plan = VaultUploadQueuePlanner.createPlan(
            catalog = catalog,
            settings = automaticSettings,
            automaticDestinationIds = setOf("telegram-1", "drive-2")
        )

        assertEquals(
            setOf("current:telegram-1", "current:drive-2"),
            plan.tasks.map { "${it.fileId}:${it.destinationAccountId}" }.toSet()
        )
        assertEquals(
            VaultUploadQueuePlanner.SkipReason.NOT_ENROLLED_IN_CURRENT_AUTOMATIC_GENERATION,
            plan.skipped["old-manual" to "telegram-1"]
        )
        assertEquals(
            VaultUploadQueuePlanner.SkipReason.NOT_ENROLLED_IN_CURRENT_AUTOMATIC_GENERATION,
            plan.skipped["old-generation" to "drive-2"]
        )
    }

    @Test
    fun verifiedAndInProgressDestinationsAreNotQueuedAgain() {
        val verified = VaultDestinationCopy(
            accountId = "telegram-1",
            remoteObjectId = "remote-1",
            status = VaultRemoteCopyStatus.VERIFIED,
            uploadedBytes = 140,
            actualRemoteSizeBytes = 140,
            lastVerifiedAtEpochMillis = 20
        )
        val uploading = VaultDestinationCopy(
            accountId = "drive-1",
            remoteObjectId = null,
            status = VaultRemoteCopyStatus.UPLOADING,
            uploadedBytes = 40
        )
        val catalog = VaultCatalog(listOf(file("one", 4L, copies = listOf(verified, uploading))))

        val plan = VaultUploadQueuePlanner.createPlan(
            catalog = catalog,
            settings = automaticSettings,
            automaticDestinationIds = setOf("telegram-1", "drive-1", "telegram-2")
        )

        assertEquals(setOf("telegram-2"), plan.tasks.map { it.destinationAccountId }.toSet())
        assertEquals(
            VaultUploadQueuePlanner.SkipReason.ALREADY_VERIFIED,
            plan.skipped["one" to "telegram-1"]
        )
        assertEquals(
            VaultUploadQueuePlanner.SkipReason.ALREADY_IN_PROGRESS,
            plan.skipped["one" to "drive-1"]
        )

        val recoveryPlan = VaultUploadQueuePlanner.createPlan(
            catalog = catalog,
            settings = automaticSettings,
            automaticDestinationIds = setOf("telegram-1", "drive-1", "telegram-2"),
            retryInterruptedUploads = true
        )
        assertEquals(
            setOf("drive-1", "telegram-2"),
            recoveryPlan.tasks.map { it.destinationAccountId }.toSet()
        )
        assertEquals(
            VaultUploadQueuePlanner.SkipReason.ALREADY_VERIFIED,
            recoveryPlan.skipped["one" to "telegram-1"]
        )
        assertTrue("Interrupted upload must not remain marked in progress", recoveryPlan.skipped["one" to "drive-1"] == null)
    }

    @Test
    fun verifiedCopyWithWrongRemoteSizeIsQueuedForReupload() {
        val wrongSize = VaultDestinationCopy(
            accountId = "telegram-1",
            remoteObjectId = "remote-old",
            status = VaultRemoteCopyStatus.VERIFIED,
            uploadedBytes = 139L,
            actualRemoteSizeBytes = 139L,
            lastVerifiedAtEpochMillis = 10L
        )
        val catalog = VaultCatalog(listOf(file("one", 4L, copies = listOf(wrongSize))))

        val plan = VaultUploadQueuePlanner.createPlan(
            catalog = catalog,
            settings = BackupSettings(mode = BackupSettings.MODE_MANUAL_ONLY),
            manualSelections = mapOf("one" to setOf("telegram-1"))
        )

        assertEquals(setOf("telegram-1"), plan.tasks.map { it.destinationAccountId }.toSet())
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun remoteOnlyEntryCannotBeUsedAsUploadSource() {
        val catalog = VaultCatalog(listOf(file("remote-only", 4L, localId = null)))

        val plan = VaultUploadQueuePlanner.createPlan(
            catalog = catalog,
            settings = automaticSettings,
            automaticDestinationIds = setOf("telegram-1")
        )

        assertTrue(plan.tasks.isEmpty())
        assertEquals(
            VaultUploadQueuePlanner.SkipReason.NO_LOCAL_STAGED_OBJECT,
            plan.skipped["remote-only" to "telegram-1"]
        )
    }

    @Test
    fun manualAndAutomaticSelectionAreCombinedWithoutDuplicateTask() {
        val catalog = VaultCatalog(listOf(file("one", 4L)))

        val plan = VaultUploadQueuePlanner.createPlan(
            catalog = catalog,
            settings = automaticSettings,
            manualSelections = mapOf("one" to setOf("telegram-1")),
            automaticDestinationIds = setOf("telegram-1", "drive-1")
        )

        assertEquals(2, plan.tasks.size)
        val manual = plan.tasks.single { it.destinationAccountId == "telegram-1" }
        val automatic = plan.tasks.single { it.destinationAccountId == "drive-1" }
        assertEquals(VaultUploadQueuePlanner.EnrollmentSource.MANUAL, manual.source)
        assertEquals(VaultUploadQueuePlanner.EnrollmentSource.AUTOMATIC, automatic.source)
        assertEquals(setOf("telegram-1", "drive-1"), manual.selectedDestinationIdsForOperation)
        assertEquals(setOf("telegram-1", "drive-1"), automatic.selectedDestinationIdsForOperation)
    }
    @Test
    fun staleVerifiedCopyFromPreviousAccountGenerationIsQueuedAgain() {
        val stale = VaultDestinationCopy(
            accountId = "telegram-1",
            remoteObjectId = "remote-old",
            status = VaultRemoteCopyStatus.VERIFIED,
            uploadedBytes = 140L,
            actualRemoteSizeBytes = 140L,
            lastVerifiedAtEpochMillis = 20L,
            accountGeneration = 0L
        )
        val catalog = VaultCatalog(listOf(file("one", null, copies = listOf(stale))))

        val plan = VaultUploadQueuePlanner.createPlan(
            catalog = catalog,
            settings = BackupSettings(mode = BackupSettings.MODE_MANUAL_ONLY),
            manualSelections = mapOf("one" to setOf("telegram-1")),
            destinationGenerations = mapOf("telegram-1" to 1L)
        )

        assertEquals(listOf("telegram-1"), plan.tasks.map { it.destinationAccountId })
        assertTrue(plan.skipped.isEmpty())
    }

}
