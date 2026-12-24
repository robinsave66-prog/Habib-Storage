package com.habib.storage.cloud

import com.habib.storage.vault.VaultCatalogFile

/**
 * Immutable upload-enrollment metadata captured when a file first enters the Vault.
 * A null automaticGenerationAtAdd means the file was staged manually and must
 * never be swept into a later automatic-backup session.
 *
 * Persist this record inside the encrypted Vault catalogue, not plain preferences.
 */
data class VaultUploadEnrollment(
    val fileId: String,
    val addedAtEpochMillis: Long,
    val automaticGenerationAtAdd: Long?
) {
    init {
        require(fileId.isNotBlank())
        require(addedAtEpochMillis >= 0L)
        require(automaticGenerationAtAdd == null || automaticGenerationAtAdd >= 1L)
    }

    fun applyTo(file: VaultCatalogFile): VaultCatalogFile {
        require(file.fileId == fileId) { "Enrollment file ID does not match catalogue entry." }
        return file.copy(automaticEnrollmentGenerationAtAdd = automaticGenerationAtAdd)
    }

    companion object {
        fun from(file: VaultCatalogFile): VaultUploadEnrollment =
            VaultUploadEnrollment(
                fileId = file.fileId,
                addedAtEpochMillis = file.createdAtEpochMillis,
                automaticGenerationAtAdd = file.automaticEnrollmentGenerationAtAdd
            )

        fun capture(
            fileId: String,
            addedAtEpochMillis: Long,
            settings: BackupSettings
        ): VaultUploadEnrollment = VaultUploadEnrollment(
            fileId = fileId,
            addedAtEpochMillis = addedAtEpochMillis,
            automaticGenerationAtAdd = settings.automaticEnrollmentGeneration
                .takeIf { settings.automaticBackupEnabled }
        )
    }
}

/** Pure upload-eligibility rules; queue workers must re-check these before transfer. */
object VaultUploadEligibility {
    fun isAutomaticallyEligible(
        enrollment: VaultUploadEnrollment,
        settings: BackupSettings
    ): Boolean =
        settings.automaticBackupEnabled &&
            enrollment.automaticGenerationAtAdd != null &&
            enrollment.automaticGenerationAtAdd == settings.automaticEnrollmentGeneration

    /**
     * A destination is uploadable only when the user explicitly selected it for
     * a manual operation or the file belongs to the current automatic generation.
     * A verified copy at that destination is never uploaded again.
     */
    fun shouldUploadToDestination(
        enrollment: VaultUploadEnrollment,
        settings: BackupSettings,
        destinationAccountId: String,
        manuallySelectedFileIds: Set<String>,
        manuallySelectedDestinationIds: Set<String>,
        automaticDestinationIds: Set<String>,
        verifiedDestinationIds: Set<String>
    ): Boolean {
        if (destinationAccountId.isBlank()) return false
        if (destinationAccountId in verifiedDestinationIds) return false

        val explicitlySelected = enrollment.fileId in manuallySelectedFileIds &&
            destinationAccountId in manuallySelectedDestinationIds
        val automaticallySelected = isAutomaticallyEligible(enrollment, settings) &&
            destinationAccountId in automaticDestinationIds
        return explicitlySelected || automaticallySelected
    }
}
