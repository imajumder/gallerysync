package com.galleriesync.ui.theme

import androidx.compose.ui.graphics.Color

// Dark is the product's first theme (docs/DESIGN.md). The light set uses the
// same token names and is completed in Phase 2.

// Palette A: warm graphite with an amber accent.
val Canvas = Color(0xFF141311)
val Surface = Color(0xFF1B1A17)
val SurfaceElevated = Color(0xFF24221E)
val Ink = Color(0xFFF3F0EA)
val Muted = Color(0xFFA39E93)
val Line = Color(0xFF2E2B26)

val Accent = Color(0xFFF5B84C)
val AccentInk = Color(0xFF2A1D05)
val AccentSurface = Color(0xFF3A2C10)

val Success = Color(0xFF4ADE80)
val Warning = Color(0xFFFB923C)
val Danger = Color(0xFFF87171)

// Light counterparts, kept beside their dark twins so a Phase 2 switch is one
// line in Theme.kt and not a second design pass.
val LightCanvas = Color(0xFFFAF8F3)
val LightSurface = Color(0xFFFFFFFF)
val LightSurfaceElevated = Color(0xFFF1EEE7)
val LightInk = Color(0xFF1F1D18)
val LightMuted = Color(0xFF6E6A60)
val LightLine = Color(0xFFE6E1D7)
val LightAccent = Color(0xFFB45309)
val LightAccentInk = Color(0xFFFFFFFF)
val LightAccentSurface = Color(0xFFFDF0D5)
val LightSuccess = Color(0xFF15803D)
val LightWarning = Color(0xFFC2410C)
val LightDanger = Color(0xFFB91C1C)

/**
 * The semantic colours Material has no slot for. Queue stages use them too, so
 * "uploaded" means the same colour everywhere.
 */
object GalleryColors {
    val success = Success
    val warning = Warning

    fun queue(state: String): Color = when (state) {
        "local" -> Muted
        "pending" -> Warning
        "uploaded" -> Accent
        "synced" -> Success
        "skipped" -> Muted
        else -> Danger
    }
}
