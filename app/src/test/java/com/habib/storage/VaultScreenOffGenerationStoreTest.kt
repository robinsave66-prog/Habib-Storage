package com.habib.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VaultScreenOffGenerationStoreTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun screenOffGenerationSurvivesStoreAndActivityRecreation() {
        val first = VaultScreenOffGenerationStore(context)
        assertEquals(0, first.read())
        assertEquals(1, first.incrementAndGet(0))
        assertEquals(2, first.incrementAndGet(1))

        val recreated = VaultScreenOffGenerationStore(context)
        assertEquals(2, recreated.read())
        assertEquals(3, recreated.incrementAndGet(0))
        assertEquals(3, VaultScreenOffGenerationStore(context).read())
    }

    @Test
    fun generationNeverMovesBackwardWhenActivityHasNewerInMemoryValue() {
        val store = VaultScreenOffGenerationStore(context)
        assertEquals(4, store.incrementAndGet(3))
        assertEquals(9, store.incrementAndGet(8))
        assertEquals(9, VaultScreenOffGenerationStore(context).read())
    }
}
