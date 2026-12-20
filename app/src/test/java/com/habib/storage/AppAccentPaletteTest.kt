package com.habib.storage

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AppAccentPaletteTest {
    @Test
    fun everyAccentHasItsOwnPrimaryAndContainerColors() {
        val blue = appAccentPalette(AppAccent.BLUE)
        val purple = appAccentPalette(AppAccent.PURPLE)
        val teal = appAccentPalette(AppAccent.TEAL)

        assertEquals(Color(0xFF0866E8), blue.primary)
        assertEquals(Color(0xFF7048C8), purple.primary)
        assertEquals(Color(0xFF00796B), teal.primary)
        assertEquals(Color(0xFFE8F1FF), blue.primaryContainer)
        assertEquals(Color(0xFFF0E9FF), purple.primaryContainer)
        assertEquals(Color(0xFFE0F2EF), teal.primaryContainer)
        assertNotEquals(blue.primary, purple.primary)
        assertNotEquals(purple.primary, teal.primary)
        assertNotEquals(blue.primaryContainer, teal.primaryContainer)
    }
}
