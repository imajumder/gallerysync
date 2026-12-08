package com.galleriesync.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing

/** The durations and easing from docs/DESIGN.md, shared by every animation. */
object Motion {
    const val FAST_MS = 120
    const val STANDARD_MS = 200
    const val EMPHASISED_MS = 320

    val easing: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    /** How far a screen slides when it enters or leaves. */
    const val SLIDE_DP = 8
}
