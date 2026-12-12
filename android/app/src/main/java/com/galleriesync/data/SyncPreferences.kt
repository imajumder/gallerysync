package com.galleriesync.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The user's choices about when and what to sync. Defaults follow the brief:
 * Wi-Fi only on, charging not required, only the camera roll unless the user
 * asks for more, and nothing from before setup unless they opt into backfill.
 */
@Serializable
data class SyncPreferences(
    val wifiOnly: Boolean = true,
    val onlyWhileCharging: Boolean = false,
    val includeScreenshots: Boolean = false,
    val includeWhatsApp: Boolean = false,
    val includeDownloads: Boolean = false,
    val includeVideos: Boolean = true,
    val backfillBeforeSetup: Boolean = false,
    /** Optional bounds for a backfill, epoch millis; 0 = unbounded. */
    val backfillFromMs: Long = 0,
    val backfillToMs: Long = 0,
    /** Automatic syncs stay away below this battery percentage. */
    val batteryFloor: Int = 15,
) {
    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun fromJson(text: String): SyncPreferences =
            runCatching { json.decodeFromString(serializer(), text) }.getOrDefault(SyncPreferences())
    }
}

class SettingsStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("gallery-sync", Context.MODE_PRIVATE)

    fun load(): SyncPreferences = prefs.getString(KEY, null)?.let(SyncPreferences::fromJson) ?: SyncPreferences()

    fun save(value: SyncPreferences) {
        prefs.edit().putString(KEY, value.toJson()).apply()
    }

    private companion object {
        const val KEY = "preferences.v1"
    }
}
