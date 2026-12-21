package com.habib.storage.vault

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import java.util.concurrent.Semaphore
import kotlinx.coroutines.CancellationException

/** Cross-entry-point barrier that prevents a backup worker from racing any Vault restore. */
internal object LocalVaultRestoreGate {
    private const val PREFERENCES = "local_vault_restore_gate"
    private const val KEY_ACTIVE = "restore_in_progress"
    private const val KEY_STARTED_AT = "restore_started_at"
    private const val MAX_RESTORE_AGE_MILLIS = 24L * 60L * 60L * 1000L
    private val stateLock = Any()
    private val backupLock = Semaphore(1, true)

    /** Sets the durable gate first, then waits for any already-running backup to finish. */
    fun begin(context: Context): Boolean {
        synchronized(stateLock) {
            if (isActiveLocked(context)) return false
            val prefs = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            check(prefs.edit()
                .putBoolean(KEY_ACTIVE, true)
                .putLong(KEY_STARTED_AT, System.currentTimeMillis())
                .commit()) {
                "Could not safely pause automatic Vault backup for restore."
            }
        }
        backupLock.acquire()
        return true
    }

    fun end(context: Context) {
        try {
            synchronized(stateLock) {
                check(context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_ACTIVE, false).remove(KEY_STARTED_AT).commit()) {
                    "Could not release the Vault restore safety lock."
                }
            }
        } finally {
            backupLock.release()
        }
    }

    /** The worker holds this lock across credential loading and the complete backup. */
    fun tryAcquireBackup(context: Context): Boolean {
        if (!backupLock.tryAcquire()) return false
        if (isActive(context)) {
            backupLock.release()
            return false
        }
        return true
    }

    fun releaseBackup() = backupLock.release()

    fun isActive(context: Context): Boolean = synchronized(stateLock) {
        isActiveLocked(context)
    }

    private fun isActiveLocked(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ACTIVE, false)) return false
        val startedAt = prefs.getLong(KEY_STARTED_AT, 0L)
        val age = System.currentTimeMillis() - startedAt
        // A backwards wall-clock jump fails closed. A stale lease is released after
        // process death so an abandoned restore cannot block backups forever.
        if (startedAt <= 0L || age < 0L || age <= MAX_RESTORE_AGE_MILLIS) return true
        check(prefs.edit().putBoolean(KEY_ACTIVE, false).remove(KEY_STARTED_AT).commit()) {
            "Could not recover an abandoned Vault restore lock."
        }
        return false
    }
}

/** Runs phone-local Vault backup without requiring the Vault screen to remain open. */
internal class LocalVaultIncrementalBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        if (!LocalVaultRestoreGate.tryAcquireBackup(applicationContext)) return Result.retry()
        return try {
            runBackup()
        } finally {
            LocalVaultRestoreGate.releaseBackup()
        }
    }

    private suspend fun runBackup(): Result {
        val configuration = LocalVaultBackupConfiguration(applicationContext)
        val setup = try {
            configuration.setup()
        } catch (cancelled: CancellationException) {
            // WorkManager cancellation is a control-flow event, not a backup failure.
            throw cancelled
        } catch (failure: Exception) {
            LocalVaultBackupStatus(applicationContext).markFailure(
                failure.message ?: "Local backup credentials could not be opened."
            )
            return Result.failure(workDataOf(KEY_ERROR to (failure.message ?: "Local backup credentials are invalid.")))
        } ?: return Result.failure(
            workDataOf(KEY_ERROR to "Local backup folder and credentials are unavailable. Unlock the Vault and configure backup again.")
        )
        val uri = setup.treeUri
        val credentials = setup.credentials
        LocalVaultBackupStatus(applicationContext).markRunning()
        return try {
            val forceRecoveryRefresh = configuration.requiresRecoveryRefresh()
            val result = LocalVaultIncrementalBackupStore(applicationContext).backup(
                uri,
                credentials.vaultPassphrase,
                credentials.recoveryCode,
                forceRecoveryRefresh
            )
            if (forceRecoveryRefresh) configuration.markRecoveryRefreshComplete()
            val status = LocalVaultBackupStatus(applicationContext)
            status.markSuccess(
                result.generation,
                result.fileCount,
                result.copiedObjects,
                result.copiedBytes
            )
            if (status.consumeDirty()) {
                // One follow-up covers every Vault change that arrived during this run.
                LocalVaultBackupScheduler.enqueue(applicationContext)
            }
            Result.success(
                workDataOf(
                    KEY_GENERATION to result.generation,
                    KEY_FILES to result.fileCount,
                    KEY_COPIED_OBJECTS to result.copiedObjects,
                    KEY_COPIED_BYTES to result.copiedBytes
                )
            )
        } catch (cancelled: CancellationException) {
            // Preserve WorkManager's stopped/cancelled state; never record it as ERROR.
            throw cancelled
        } catch (failure: Exception) {
            LocalVaultBackupStatus(applicationContext).markFailure(
                failure.message ?: "Local backup failed."
            )
            if (runAttemptCount < MAX_RETRIES && failure !is SecurityException) {
                Result.retry()
            } else {
                Result.failure(workDataOf(KEY_ERROR to (failure.message ?: "Local backup failed.")))
            }
        } finally {
            credentials.vaultPassphrase.fill('\u0000')
            credentials.recoveryCode.fill('\u0000')
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "habib_storage_original_vault_local_incremental_backup"
        const val KEY_ERROR = "error"
        const val KEY_GENERATION = "generation"
        const val KEY_FILES = "files"
        const val KEY_COPIED_OBJECTS = "copied_objects"
        const val KEY_COPIED_BYTES = "copied_bytes"
        private const val MAX_RETRIES = 8
    }
}

/** Durable, user-readable state; it contains no Vault names, credentials, or file content. */
internal class LocalVaultBackupStatus(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("local_vault_backup_status", Context.MODE_PRIVATE)

    fun markPending() {
        prefs.edit().putString(KEY_STATE, STATE_PENDING).putString(KEY_ERROR, null)
            .putLong(KEY_UPDATED, System.currentTimeMillis()).apply()
    }

    fun markRunning() {
        prefs.edit().putString(KEY_STATE, STATE_RUNNING).putLong(KEY_UPDATED, System.currentTimeMillis()).apply()
    }

    fun markDirty() {
        prefs.edit().putBoolean(KEY_DIRTY, true).commit()
    }

    @Synchronized
    fun consumeDirty(): Boolean {
        val dirty = prefs.getBoolean(KEY_DIRTY, false)
        if (dirty) prefs.edit().putBoolean(KEY_DIRTY, false).commit()
        return dirty
    }

    fun markSuccess(generation: Long, files: Int, copiedObjects: Int, copiedBytes: Long) {
        prefs.edit()
            .putString(KEY_STATE, STATE_UP_TO_DATE)
            .putLong(KEY_GENERATION, generation)
            .putInt(KEY_FILES, files)
            .putInt(KEY_COPIED_OBJECTS, copiedObjects)
            .putLong(KEY_COPIED_BYTES, copiedBytes)
            .putString(KEY_ERROR, null)
            .putLong(KEY_UPDATED, System.currentTimeMillis())
            .commit()
    }

    fun markFailure(message: String) {
        prefs.edit().putString(KEY_STATE, STATE_ERROR).putString(KEY_ERROR, message.take(240))
            .putLong(KEY_UPDATED, System.currentTimeMillis()).apply()
    }

    fun markAfterExternalRestore(wasConfigured: Boolean, reason: String) {
        prefs.edit()
            .putString(KEY_STATE, if (wasConfigured) STATE_ERROR else STATE_NOT_CONFIGURED)
            .putString(KEY_ERROR, if (wasConfigured) reason.take(240) else null)
            .putLong(KEY_UPDATED, System.currentTimeMillis())
            .commit()
    }

    fun state(): String = prefs.getString(KEY_STATE, STATE_NOT_CONFIGURED) ?: STATE_NOT_CONFIGURED
    fun error(): String? = prefs.getString(KEY_ERROR, null)
    fun isStale(): Boolean =
        System.currentTimeMillis() - prefs.getLong(KEY_UPDATED, 0L) > MAX_ACTIVE_AGE_MS

    companion object {
        const val STATE_NOT_CONFIGURED = "NOT_CONFIGURED"
        const val STATE_PENDING = "PENDING"
        const val STATE_RUNNING = "RUNNING"
        const val STATE_UP_TO_DATE = "UP_TO_DATE"
        const val STATE_ERROR = "ERROR"
        private const val KEY_STATE = "state"
        private const val KEY_DIRTY = "dirty_during_backup"
        private const val KEY_ERROR = "error"
        private const val KEY_GENERATION = "generation"
        private const val KEY_FILES = "files"
        private const val KEY_COPIED_OBJECTS = "copied_objects"
        private const val KEY_COPIED_BYTES = "copied_bytes"
        private const val KEY_UPDATED = "updated_at"
        private const val MAX_ACTIVE_AGE_MS = 30L * 60L * 1000L
    }
}

/** Coalesces rapid Vault changes while ensuring changes made during a running backup are queued. */
internal object LocalVaultBackupScheduler {
    @Synchronized
    fun enqueue(context: Context) {
        val app = context.applicationContext
        if (LocalVaultRestoreGate.isActive(app)) return
        if (!LocalVaultBackupConfiguration(app).isConfigured()) return
        val status = LocalVaultBackupStatus(app)
        if ((status.state() == LocalVaultBackupStatus.STATE_PENDING ||
                status.state() == LocalVaultBackupStatus.STATE_RUNNING) && !status.isStale()) {
            status.markDirty()
            return
        }
        status.markPending()
        val request = OneTimeWorkRequestBuilder<LocalVaultIncrementalBackupWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(
            LocalVaultIncrementalBackupWorker.UNIQUE_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
    }
}
