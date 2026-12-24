package com.habib.storage

import android.content.Context

/** Durable screen-off generation used to invalidate stale picker and Vault callbacks. */
internal class VaultScreenOffGenerationStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "vault_screen_off_generation_v1",
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun read(): Int = preferences.getInt(KEY_GENERATION, 0).coerceAtLeast(0)

    @Synchronized
    fun incrementAndGet(currentGeneration: Int): Int {
        val next = maxOf(read(), currentGeneration).let {
            if (it == Int.MAX_VALUE) 1 else it + 1
        }
        check(preferences.edit().putInt(KEY_GENERATION, next).commit()) {
            "Could not preserve the phone screen-off security generation."
        }
        return next
    }

    companion object {
        private const val KEY_GENERATION = "generation"
    }
}
