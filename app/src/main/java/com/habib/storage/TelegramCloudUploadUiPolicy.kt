package com.habib.storage

import androidx.compose.runtime.mutableStateOf
import com.habib.storage.cloud.TelegramCloudUploadResult
import com.habib.storage.cloud.TelegramCloudUploadResultStage

/**
 * Process-local routing state for a Gallery-launched upload.
 *
 * This object is created with remember (never rememberSaveable), so a fresh
 * process starts with no account restriction. Leaving Upload Manager clears it.
 */
internal class TelegramCloudUploadTargetSession {
    private val targetAccountIdState = mutableStateOf<String?>(null)

    val accountId: String?
        get() = targetAccountIdState.value

    fun select(accountId: String) {
        require(accountId.isNotBlank())
        targetAccountIdState.value = accountId
    }

    fun clear() {
        targetAccountIdState.value = null
    }

    fun onNavigate(destination: String) {
        if (destination != "Upload Manager") clear()
    }
}

/** Enforces the Gallery-origin account even if UI selection state is stale or altered. */
internal fun resolveTelegramUploadAccountSelection(
    lockedAccountId: String?,
    selectedAccountIds: Set<String>,
    availableAccountIds: Set<String>
): Set<String> = if (lockedAccountId != null) {
    if (lockedAccountId in availableAccountIds) setOf(lockedAccountId) else emptySet()
} else {
    selectedAccountIds.intersect(availableAccountIds)
}

/** A queued WorkManager handoff is not a completed Telegram upload or Gallery publication. */
internal fun telegramUploadBatchSummary(
    results: List<TelegramCloudUploadResult>,
    failure: String?,
    stoppedAfterCurrentFile: Boolean
): String {
    if (failure != null) return failure
    if (stoppedAfterCurrentFile) {
        return "Upload stopped after the current file. Remaining files were not started; queued background tasks remain saved."
    }
    if (results.isEmpty()) return "No files were uploaded or queued."
    if (results.any { !it.success }) {
        return "Upload preparation finished with one or more destination errors. Check each account result and the saved upload queue."
    }

    val stages = results.map { it.stage }.toSet()
    return when {
        stages == setOf(TelegramCloudUploadResultStage.QUEUED) ->
            "Encrypted files are queued for background upload. Telegram transfer and Cloud Gallery catalogue publication are still pending; these files are not yet available in Cloud Gallery."
        stages == setOf(TelegramCloudUploadResultStage.ALREADY_PRESENT) ->
            "All selected files were already present and verified in the selected Telegram Cloud Gallery."
        else ->
            "Already-present files were verified. New encrypted copies are queued for background upload; their Telegram transfer and Cloud Gallery catalogue publication are still pending."
    }
}
