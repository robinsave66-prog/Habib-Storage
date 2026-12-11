package com.habib.storage.cloud

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test

class BackupDestinationRepositoryTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun persistsSelectedDestinationIdsIndependently() {
        val repository = BackupDestinationRepository(context)
        repository.saveSelectedAccountIds(setOf("telegram-1", "drive-1"))

        val reloaded = BackupDestinationRepository(context)
        assertEquals(setOf("telegram-1", "drive-1"), reloaded.getSelectedAccountIds())
    }

    @Test
    fun returnedSelectionCannotMutateStoredSet() {
        val repository = BackupDestinationRepository(context)
        repository.saveSelectedAccountIds(setOf("telegram-1"))

        val returned = repository.getSelectedAccountIds().toMutableSet()
        returned.add("dropbox-1")

        assertEquals(setOf("telegram-1"), repository.getSelectedAccountIds())
    }
}
