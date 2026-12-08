package com.galleriesync.ui.theme

import androidx.compose.ui.graphics.Color

// Dark is the product's first theme (docs/DESIGN.md). The light set uses the
// same token names and is completed in Phase 2.

val Canvas = Color(0xFF111114)
val Surface = Color(0xFF1A1A1F)
val SurfaceElevated = Color(0xFF232329)
val Ink = Color(0xFFF2F2F4)
val Muted = Color(0xFFA1A1AC)
val Line = Color(0xFF2C2C34)

val Accent = Color(0xFF8B8CF8)
val AccentInk = Color(0xFF14142B)
val AccentSurface = Color(0xFF2A2A55)

val Success = Color(0xFF4ADE80)
val Warning = Color(0xFFFBBF24)
val Danger = Color(0xFFF87171)

// Light counterparts, kept beside their dark twins so a Phase 2 switch is one
// line in Theme.kt and not a second design pass.
val LightCanvas = Color(0xFFFAFAF7)
val LightSurface = Color(0xFFFFFFFF)
val LightSurfaceElevated = Color(0xFFF1F1EC)
val LightInk = Color(0xFF1B1B1F)
val LightMuted = Color(0xFF6B6B76)
val LightLine = Color(0xFFE6E6EA)
val LightAccent = Color(0xFF4F46E5)
val LightAccentInk = Color(0xFFFFFFFF)
val LightAccentSurface = Color(0xFFEEEDFD)
val LightSuccess = Color(0xFF15803D)
val LightWarning = Color(0xFFB45309)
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
