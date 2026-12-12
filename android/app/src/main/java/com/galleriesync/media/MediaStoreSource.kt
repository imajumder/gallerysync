package com.galleriesync.media

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.galleriesync.core.Mime
import com.galleriesync.data.SyncPreferences
import com.galleriesync.data.Watermark

/** What the user actually granted: the whole library, a chosen subset, or nothing. */
enum class AccessLevel { FULL, SELECTED, NONE }

/**
 * Reads the device gallery - images and videos, as two MediaStore tables that
 * share their column names but not their id space, hence the two watermarks.
 * On Android 14+ `READ_MEDIA_VISUAL_USER_SELECTED` means the query returns only
 * what the user picked; the app treats that as a smaller library rather than
 * pretending the rest will arrive later.
 */
class MediaStoreSource(private val context: Context) {

    fun accessLevel(): AccessLevel {
        fun granted(permission: String): Boolean =
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

        if (Build.VERSION.SDK_INT >= 33) {
            if (granted(Manifest.permission.READ_MEDIA_IMAGES)) return AccessLevel.FULL
        } else if (granted(Manifest.permission.READ_EXTERNAL_STORAGE)) {
            return AccessLevel.FULL
        }

        if (Build.VERSION.SDK_INT >= 34 && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)) {
            return AccessLevel.SELECTED
        }

        return AccessLevel.NONE
    }

    /** Video has its own permission on Android 13+; below that the same grant covers both. */
    fun canReadVideos(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    fun images(since: Watermark, preferences: SyncPreferences): List<MediaItem> =
        query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, since, preferences)

    /**
     * Videos are watermarked by id, not by date: some devices (Samsung among
     * them) leave DATE_ADDED NULL for video rows, and a date filter would then
     * never match anything.
     */
    fun videos(since: Watermark, preferences: SyncPreferences): List<MediaItem> =
        query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, since, preferences, byId = true)

    /**
     * The newest `(date_added, id)` of the image library, or null when it is
     * empty. Deliberately unfiltered: the watermark records a position in
     * MediaStore's order, not what the folder policy would sync, so an excluded
     * photo must still move it or older camera shots would leak in.
     */
    fun newest(): Watermark? = newest(MediaStore.Images.Media.EXTERNAL_CONTENT_URI)

    fun newestVideo(): Watermark? = newest(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, byId = true)

    fun contentUri(id: Long): Uri =
        ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

    private fun newest(collection: Uri, byId: Boolean = false): Watermark? {
        val dateAdded = MediaStore.MediaColumns.DATE_ADDED
        val idColumn = MediaStore.MediaColumns._ID

        context.contentResolver.query(
            collection,
            arrayOf(idColumn, dateAdded),
            null,
            null,
            if (byId) "$idColumn DESC" else "$dateAdded DESC, $idColumn DESC",
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                return Watermark(
                    dateAddedSeconds = if (byId) 0 else cursor.getLong(cursor.getColumnIndexOrThrow(dateAdded)),
                    id = cursor.getLong(cursor.getColumnIndexOrThrow(idColumn)),
                )
            }
        }
        return null
    }

    /**
     * Items newer than [since] in the folders the preferences allow, oldest
     * first. Items still being written and trashed items are filtered in the
     * query, so no later stage has to remember: a half-written video would hash
     * to bytes that never exist again.
     */
    private fun query(
        collection: Uri,
        since: Watermark,
        preferences: SyncPreferences,
        byId: Boolean = false,
    ): List<MediaItem> {
        val dateAdded = MediaStore.MediaColumns.DATE_ADDED
        val idColumn = MediaStore.MediaColumns._ID

        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (byId) {
            clauses += "$idColumn > ?"
            args += since.id.toString()
        } else {
            clauses += "($dateAdded > ? OR ($dateAdded = ? AND $idColumn > ?))"
            args += listOf(
                since.dateAddedSeconds.toString(),
                since.dateAddedSeconds.toString(),
                since.id.toString(),
            )
        }

        // A bounded backfill: only when the user asked for older photos, and
        // only for images - video rows have no usable DATE_ADDED on some devices.
        if (!byId && preferences.backfillBeforeSetup) {
            if (preferences.backfillFromMs > 0) {
                clauses += "$dateAdded >= ?"
                args += (preferences.backfillFromMs / 1000).toString()
            }
            if (preferences.backfillToMs > 0) {
                clauses += "$dateAdded <= ?"
                args += (preferences.backfillToMs / 1000).toString()
            }
        }

        if (Build.VERSION.SDK_INT >= 29) {
            // API 26-28 has no IS_PENDING column; there the provider only
            // publishes a row once the file is complete.
            clauses += "${MediaStore.MediaColumns.IS_PENDING} = 0"
        }
        if (Build.VERSION.SDK_INT >= 30) {
            clauses += "${MediaStore.MediaColumns.IS_TRASHED} = 0"
        }

        val folderColumn = if (Build.VERSION.SDK_INT >= 29) {
            MediaStore.MediaColumns.RELATIVE_PATH
        } else {
            MediaStore.MediaColumns.DATA
        }

        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.SIZE,
            folderColumn,
        )

        val items = mutableListOf<MediaItem>()

        context.contentResolver.query(
            collection,
            projection,
            clauses.joinToString(" AND "),
            args.toTypedArray(),
            if (byId) "$idColumn ASC" else "$dateAdded ASC, $idColumn ASC",
        )?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val dateIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val folderIndex = cursor.getColumnIndexOrThrow(folderColumn)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idIndex)
                val name = cursor.getString(nameIndex).orEmpty()
                val folder = cursor.getString(folderIndex)

                if (!MediaFolders.isIncluded(MediaFolders.classify(folder), preferences)) continue

                items += MediaItem(
                    id = id,
                    uri = ContentUris.withAppendedId(collection, id).toString(),
                    dateAddedSeconds = cursor.getLong(dateIndex),
                    displayName = name,
                    mimeType = Mime.fromHint(cursor.getString(mimeIndex), name),
                    sizeBytes = cursor.getLong(sizeIndex),
                    folderPath = folder,
                )
            }
        }

        return items
    }
}
