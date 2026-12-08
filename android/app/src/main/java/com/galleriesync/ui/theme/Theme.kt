package com.galleriesync.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkScheme = darkColorScheme(
    primary = Accent,
    onPrimary = AccentInk,
    primaryContainer = AccentSurface,
    onPrimaryContainer = Color(0xFFFFE2B8),
    secondary = Color(0xFFD6C7A8),
    onSecondary = Color(0xFF2A2113),
    secondaryContainer = Color(0xFF3A3325),
    onSecondaryContainer = Color(0xFFF3E7CE),
    background = Canvas,
    onBackground = Ink,
    surface = Surface,
    onSurface = Ink,
    surfaceVariant = SurfaceElevated,
    onSurfaceVariant = Muted,
    surfaceContainer = Surface,
    surfaceContainerHigh = SurfaceElevated,
    surfaceContainerHighest = SurfaceElevated,
    outline = Line,
    outlineVariant = Line,
    error = Danger,
    onError = Color(0xFF2A0A0A),
    errorContainer = Color(0xFF3B1414),
    onErrorContainer = Color(0xFFFFDAD6),
)

private val LightScheme = lightColorScheme(
    primary = LightAccent,
    onPrimary = LightAccentInk,
    primaryContainer = LightAccentSurface,
    onPrimaryContainer = Color(0xFF3A2100),
    background = LightCanvas,
    onBackground = LightInk,
    surface = LightSurface,
    onSurface = LightInk,
    surfaceVariant = LightSurfaceElevated,
    onSurfaceVariant = LightMuted,
    outline = LightLine,
    outlineVariant = LightLine,
    error = LightDanger,
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

/** Dark is the default; the light scheme is ready but not offered yet. */
@Composable
fun GallerySyncTheme(darkTheme: Boolean = true, content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkScheme else LightScheme,
        typography = GalleryTypography,
        shapes = GalleryShapes,
        content = content,
    )
}
