package com.habib.storage

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

internal data class AppAccentPalette(
    val primary: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color
)

internal fun appAccentPalette(accent: AppAccent): AppAccentPalette = when (accent) {
    AppAccent.BLUE -> AppAccentPalette(
        primary = Color(0xFF0866E8),
        primaryContainer = Color(0xFFE8F1FF),
        onPrimaryContainer = Color(0xFF0645B5)
    )
    AppAccent.PURPLE -> AppAccentPalette(
        primary = Color(0xFF7048C8),
        primaryContainer = Color(0xFFF0E9FF),
        onPrimaryContainer = Color(0xFF4D2B99)
    )
    AppAccent.TEAL -> AppAccentPalette(
        primary = Color(0xFF00796B),
        primaryContainer = Color(0xFFE0F2EF),
        onPrimaryContainer = Color(0xFF00574F)
    )
}

@Composable
internal fun HabibStorageTheme(
    accent: AppAccent,
    content: @Composable () -> Unit
) {
    val palette = appAccentPalette(accent)
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = palette.primary,
            onPrimary = Color.White,
            primaryContainer = palette.primaryContainer,
            onPrimaryContainer = palette.onPrimaryContainer,
            secondary = palette.primary,
            onSecondary = Color.White,
            secondaryContainer = palette.primaryContainer,
            onSecondaryContainer = palette.onPrimaryContainer,
            tertiary = palette.primary,
            onTertiary = Color.White,
            tertiaryContainer = palette.primaryContainer,
            onTertiaryContainer = palette.onPrimaryContainer,
            background = Color(0xFFF7F9FE),
            surface = Color.White,
            surfaceVariant = palette.primaryContainer,
            onSurface = Color(0xFF17243A),
            onSurfaceVariant = Color(0xFF5B6B82),
            outline = palette.primary.copy(alpha = 0.55f)
        ),
        content = content
    )
}
