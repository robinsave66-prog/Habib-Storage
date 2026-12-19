package com.habib.storage.cloud

import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultRemoteCopyStatus

/**
 * Pure, side-effect-free queue planner. It never uploads anything.
 *
 * A worker must call this planner again immediately before opening the staged
 * object, then persist a QUEUED/UPLOADING receipt before starting provider I/O.
 * The local staged object is required: a remote-only catalogue entry is not a
 * source for a new upload.
 */
object VaultUploadQueuePlanner {

    enum class EnrollmentSource { MANUAL, AUTOMATIC }

    data class UploadTask(
        val fileId: String,
        val localEncryptedObjectId: String,
        val destinationAccountId: String,
        val selectedDestinationIdsForOperation: Set<String>,
        val source: EnrollmentSource
    )

    enum class SkipReason {
        NO_LOCAL_STAGED_OBJECT,
        ALREADY_VERIFIED,
        ALREADY_IN_PROGRESS,
        NOT_ENROLLED_IN_CURRENT_AUTOMATIC_GENERATION,
        UPLOADS_DISABLED_FOR_VAULT
    }

    data class Plan(
        val tasks: List<UploadTask>,
        val skipped: Map<Pair<String, String>, SkipReason>
    )

    /**
     * manualSelections maps each explicitly selected file ID to the exact
     * destination account IDs selected for that manual operation.
     * automaticDestinationIds must be the currently saved automatic set.
     */
    fun createPlan(
        catalog: VaultCatalog,
        settings: BackupSettings,
        manualSelections: Map<String, Set<String>> = emptyMap(),
        automaticDestinationIds: Set<String> = emptySet(),
        retryInterruptedUploads: Boolean = false,
        destinationGenerations: Map<String, Long> = emptyMap()
    ): Plan {
        require(manualSelections.keys.none { it.isBlank() })
        require(manualSelections.values.flatten().none { it.isBlank() })
        require(automaticDestinationIds.none { it.isBlank() })

        if (!catalog.uploadsAllowed) {
            val selectedDestinations = (manualSelections.values.flatten() + automaticDestinationIds).toSet()
            val blocked = linkedMapOf<Pair<String, String>, SkipReason>()
            catalog.files.forEach { file ->
                selectedDestinations.forEach { destination ->
                    blocked[file.fileId to destination] = SkipReason.UPLOADS_DISABLED_FOR_VAULT
                }
            }
            return Plan(tasks = emptyList(), skipped = blocked)
        }

        val tasks = mutableListOf<UploadTask>()
        val skipped = linkedMapOf<Pair<String, String>, SkipReason>()

        catalog.files.forEach { file ->
            val manualDestinations = manualSelections[file.fileId].orEmpty()
            val automaticEligible = VaultUploadEligibility.isAutomaticallyEligible(
                VaultUploadEnrollment.from(file),
                settings
            )
            val automaticDestinations = if (automaticEligible) automaticDestinationIds else emptySet()
            val selectedForOperation = (manualDestinations + automaticDestinations).toSet()
            if (selectedForOperation.isEmpty()) {
                if (automaticDestinationIds.isNotEmpty() && !automaticEligible) {
                    automaticDestinationIds.forEach { destination ->
                        skipped[file.fileId to destination] =
                            SkipReason.NOT_ENROLLED_IN_CURRENT_AUTOMATIC_GENERATION
                    }
                }
                return@forEach
            }

            val localId = file.localEncryptedObjectId
            selectedForOperation.forEach { destination ->
                val generation = destinationGenerations[destination] ?: 0L
                val existing = file.destinations.firstOrNull {
                    it.accountId == destination && it.accountGeneration == generation
                }
                val reason = when {
                    existing?.status == VaultRemoteCopyStatus.VERIFIED &&
                        !existing.remoteObjectId.isNullOrBlank() &&
                        existing.actualRemoteSizeBytes == file.encryptedObjectSizeBytes &&
                        existing.lastVerifiedAtEpochMillis != null ->
                        SkipReason.ALREADY_VERIFIED
                    existing?.status == VaultRemoteCopyStatus.QUEUED ||
                        (existing?.status == VaultRemoteCopyStatus.UPLOADING && !retryInterruptedUploads) ->
                        SkipReason.ALREADY_IN_PROGRESS
                    localId.isNullOrBlank() ->
                        SkipReason.NO_LOCAL_STAGED_OBJECT
                    else -> null
                }
                if (reason != null) {
                    skipped[file.fileId to destination] = reason
                } else {
                    val source = if (destination in manualDestinations) {
                        EnrollmentSource.MANUAL
                    } else {
                        EnrollmentSource.AUTOMATIC
                    }
                    tasks += UploadTask(
                        fileId = file.fileId,
                        localEncryptedObjectId = localId!!,
                        destinationAccountId = destination,
                        selectedDestinationIdsForOperation = selectedForOperation,
                        source = source
                    )
                }
            }
        }
        return Plan(tasks, skipped)
    }
}
