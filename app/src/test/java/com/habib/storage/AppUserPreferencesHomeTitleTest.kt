package com.habib.storage

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppUserPreferencesHomeTitleTest {
    private lateinit var context: Context
    private lateinit var preferences: AppUserPreferences

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("habib_storage_user_preferences_v1", Context.MODE_PRIVATE)
            .edit().clear().commit()
        preferences = AppUserPreferences(context)
    }

    @Test
    fun savesEnglishHomeTitleAndPersistsIt() {
        preferences.setHomeTitle("Habib's Storage 2.0")
        assertEquals("Habib's Storage 2.0", AppUserPreferences(context).getHomeTitle())
        assertNull(HomeTitlePolicy.validationError("Habib's Storage 2.0"))
    }

    @Test
    fun rejectsNonEnglishHomeTitleWithoutSavingIt() {
        assertThrows(IllegalArgumentException::class.java) {
            preferences.setHomeTitle("হাবিব স্টোরেজ")
        }
        assertEquals(AppUserPreferences.DEFAULT_HOME_TITLE, preferences.getHomeTitle())
    }

    @Test
    fun resetRestoresDefaultHomeTitle() {
        preferences.setHomeTitle("My Private Files")
        preferences.resetHomeTitle()
        assertEquals("Habib Storage", preferences.getHomeTitle())
    }
}
