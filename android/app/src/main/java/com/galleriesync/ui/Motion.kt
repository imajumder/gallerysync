package com.galleriesync.ui

import android.content.Context
import android.provider.Settings

/**
 * Whether the user has turned animations off ("Remove animations" in
 * Accessibility, or the developer animation scale). A reduced-motion user gets
 * instant transitions, not a different app.
 */
internal fun animationsEnabled(context: Context): Boolean = runCatching {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
}.getOrDefault(true)
