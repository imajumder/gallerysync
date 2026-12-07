package com.galleriesync.data

import android.content.Context

/**
 * Which setup steps the user has already seen. The battery step is the only
 * one that is a judgement call rather than a permission: the user may decide to
 * keep optimisations on, and the status screen keeps reminding them.
 */
class SetupStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("gallery-sync", Context.MODE_PRIVATE)

    var batteryAcknowledged: Boolean
        get() = prefs.getBoolean(KEY_BATTERY, false)
        set(value) = prefs.edit().putBoolean(KEY_BATTERY, value).apply()

    /** When the phone last sent a keep-alive query (§5.10); 0 means never. */
    var lastKeepAliveMs: Long
        get() = prefs.getLong(KEY_KEEP_ALIVE, 0)
        set(value) = prefs.edit().putLong(KEY_KEEP_ALIVE, value).apply()

    /** Bytes the bucket held at the last check; -1 means it has never been read. */
    var lastUsageBytes: Long
        get() = prefs.getLong(KEY_USAGE, -1)
        set(value) = prefs.edit().putLong(KEY_USAGE, value).apply()

    var lastUsageAtMs: Long
        get() = prefs.getLong(KEY_USAGE_AT, 0)
        set(value) = prefs.edit().putLong(KEY_USAGE_AT, value).apply()

    fun reset() {
        prefs.edit().remove(KEY_BATTERY).apply()
    }

    private companion object {
        const val KEY_BATTERY = "setup.battery_acknowledged"
        const val KEY_KEEP_ALIVE = "setup.last_keep_alive"
        const val KEY_USAGE = "setup.last_usage_bytes"
        const val KEY_USAGE_AT = "setup.last_usage_at"
    }
}
