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

    /** When the GitHub release feed was last asked; 0 means never. */
    var lastUpdateCheckMs: Long
        get() = prefs.getLong(KEY_UPDATE_AT, 0)
        set(value) = prefs.edit().putLong(KEY_UPDATE_AT, value).apply()

    /** The newer tag found by the last check, or "" when the app was current. */
    var latestVersion: String
        get() = prefs.getString(KEY_LATEST, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LATEST, value).apply()

    /** Persistent pause, toggled from the status screen or the Quick Settings tile. */
    var paused: Boolean
        get() = prefs.getBoolean(KEY_PAUSED, false)
        set(value) = prefs.edit().putBoolean(KEY_PAUSED, value).apply()

    /** Automatic syncs wait until this time; a manual sync or a share ignores it. */
    var snoozedUntilMs: Long
        get() = prefs.getLong(KEY_SNOOZE, 0)
        set(value) = prefs.edit().putLong(KEY_SNOOZE, value).apply()

    fun isHeld(nowMs: Long = System.currentTimeMillis()): Boolean =
        paused || snoozedUntilMs > nowMs

    fun reset() {
        prefs.edit().remove(KEY_BATTERY).apply()
    }

    private companion object {
        const val KEY_BATTERY = "setup.battery_acknowledged"
        const val KEY_KEEP_ALIVE = "setup.last_keep_alive"
        const val KEY_USAGE = "setup.last_usage_bytes"
        const val KEY_USAGE_AT = "setup.last_usage_at"
        const val KEY_UPDATE_AT = "setup.last_update_check"
        const val KEY_LATEST = "setup.latest_version"
        const val KEY_PAUSED = "setup.paused"
        const val KEY_SNOOZE = "setup.snoozed_until"
    }
}
