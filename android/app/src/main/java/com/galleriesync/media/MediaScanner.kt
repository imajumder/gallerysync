package com.galleriesync.media

import com.galleriesync.core.MAX_BYTE_SIZE
import com.galleriesync.core.Mime
import com.galleriesync.data.Watermark

/** One image row from MediaStore, reduced to what the sync needs. */
data class MediaItem(
    val id: Long,
    val uri: String,
    val dateAddedSeconds: Long,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    /** Where the gallery keeps it, e.g. `DCIM/Camera/`; null on Android 9 and below. */
    val folderPath: String? = null,
)

data class ScanResult(val newItems: List<MediaItem>, val watermark: Watermark)

/**
 * The pure half of the trigger: which photos are newer than the watermark, in
 * the order the producer should handle them, and what the watermark becomes.
 */
object MediaScanner {

    /**
     * New means strictly after the watermark in `(dateAddedSeconds, id)`
     * order. The watermark only moves past items actually returned, so hitting
     * [limit] leaves the rest for the next pass instead of skipping them.
     */
    fun select(items: List<MediaItem>, watermark: Watermark, limit: Int = 20, byId: Boolean = false): ScanResult {
        if (limit <= 0) return ScanResult(emptyList(), watermark)

        // Some devices return NULL DATE_ADDED for video rows (Samsung does),
        // so the video library is ordered and watermarked by MediaStore id,
        // which only grows as files are added.
        val fresh = items.asSequence()
            .filter { if (byId) it.id > watermark.id else it.isNewerThan(watermark) }
            .sortedWith(if (byId) compareBy { it.id } else compareBy({ it.dateAddedSeconds }, { it.id }))
            .take(limit)
            .toList()

        val last = fresh.lastOrNull() ?: return ScanResult(emptyList(), watermark)
        return ScanResult(fresh, if (byId) Watermark(0, last.id) else Watermark(last.dateAddedSeconds, last.id))
    }

    /** Protocol §2: 1 … 50 MiB and one of the five supported types. */
    fun isSyncable(item: MediaItem): Boolean = whyNotSyncable(item) == null

    /** Short, stable reasons for the status screen and the queue's `skip_reason`. */
    fun whyNotSyncable(item: MediaItem): String? = when {
        item.sizeBytes <= 0 -> "empty"
        item.sizeBytes > MAX_BYTE_SIZE -> "too-large"
        !Mime.isSupported(item.mimeType) -> "unsupported-type"
        else -> null
    }

    private fun MediaItem.isNewerThan(watermark: Watermark): Boolean =
        dateAddedSeconds > watermark.dateAddedSeconds ||
            (dateAddedSeconds == watermark.dateAddedSeconds && id > watermark.id)
}
