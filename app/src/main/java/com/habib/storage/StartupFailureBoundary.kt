package com.habib.storage

import kotlinx.coroutines.CancellationException

/**
 * Best-effort boundaries for non-user-data startup work. Failures are surfaced
 * to diagnostics without preventing the rest of the app from opening.
 */
internal object StartupFailureBoundary {
    fun runCleanup(cleanup: () -> Unit, onFailure: (Throwable) -> Unit): Boolean {
        return runCatching(cleanup).onFailure(onFailure).isSuccess
    }

    suspend fun <T> runHomeLoad(load: suspend () -> T): Result<T> {
        return try {
            Result.success(load())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Result.failure(failure)
        }
    }
}
