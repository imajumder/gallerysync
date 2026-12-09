package com.galleriesync.data

import android.content.Context

/**
 * How far the scanner has got, as `(date_added, id)`. Persisted so a process
 * death cannot skip a photo or rescan the library from the beginning.
 */
data class Watermark(val dateAddedSeconds: Long = 0, val id: Long = 0)

class WatermarkStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("gallery-sync", Context.MODE_PRIVATE)

    fun get() = Watermark(
        dateAddedSeconds = prefs.getLong(KEY_DATE, 0),
        id = prefs.getLong(KEY_ID, 0),
    )

    /**
     * False until a watermark has been written. The first run uses this to
     * decide between "start where the library is now" (the default: only
     * photos taken after setup) and "scan from the beginning" (backfill).
     */
    fun isInitialized(): Boolean = prefs.contains(KEY_DATE)

    fun set(watermark: Watermark) {
        prefs.edit()
            .putLong(KEY_DATE, watermark.dateAddedSeconds)
            .putLong(KEY_ID, watermark.id)
            .apply()
    }

    // Videos live in a different MediaStore table, so their ids and timestamps
    // are a different order: they need their own watermark or one kind would
    // silently skip items of the other.
    fun getVideo() = Watermark(
        dateAddedSeconds = prefs.getLong(KEY_VIDEO_DATE, 0),
        id = prefs.getLong(KEY_VIDEO_ID, 0),
    )

    fun setVideo(watermark: Watermark) {
        prefs.edit()
            .putLong(KEY_VIDEO_DATE, watermark.dateAddedSeconds)
            .putLong(KEY_VIDEO_ID, watermark.id)
            .apply()
    }

    fun isVideoInitialized(): Boolean = prefs.contains(KEY_VIDEO_DATE)

    fun clear() {
        prefs.edit()
            .remove(KEY_DATE).remove(KEY_ID)
            .remove(KEY_VIDEO_DATE).remove(KEY_VIDEO_ID)
            .apply()
    }

    private companion object {
        const val KEY_DATE = "watermark.date_added"
        const val KEY_ID = "watermark.id"
        const val KEY_VIDEO_DATE = "watermark.video.date_added"
        const val KEY_VIDEO_ID = "watermark.video.id"
    }
}
