package com.habib.storage

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery

/**
 * Persists only the monotonic time at which the unlocked app entered the background.
 * No password, Vault key, or file metadata is stored here.
 */
internal class AppLockBackgroundState(context: Context) {
    private val preferences = context.applicationContext
        .getSharedPreferences("habib_storage_app_lock_session", Context.MODE_PRIVATE)

    fun markBackgrounded(elapsedRealtimeMillis: Long) {
        preferences.edit()
            .putLong(KEY_BACKGROUNDED_AT, elapsedRealtimeMillis)
            .commit()
    }

    fun takeBackgroundedAt(): Long? {
        val value = preferences.getLong(KEY_BACKGROUNDED_AT, 0L)
        preferences.edit().remove(KEY_BACKGROUNDED_AT).commit()
        return value.takeIf { it > 0L }
    }

    fun clear() {
        preferences.edit().remove(KEY_BACKGROUNDED_AT).commit()
    }

    private companion object {
        const val KEY_BACKGROUNDED_AT = "backgrounded_at_elapsed_realtime"
    }
}

/**
 * A running WorkManager operation is treated as active work for App Lock timeout purposes.
 * The query is performed by MainActivity on Dispatchers.IO, never on the main thread.
 */
internal object AppLockBackgroundPolicy {
    const val TIMEOUT_MILLIS = 10 * 60 * 1000L

    fun hasActiveWork(context: Context): Boolean {
        val query = WorkQuery.fromStates(listOf(WorkInfo.State.RUNNING))
        return WorkManager.getInstance(context.applicationContext)
            .getWorkInfos(query)
            .get()
            .any { it.state == WorkInfo.State.RUNNING }
    }
}
