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
 * Reads the device gallery. On Android 14+ `READ_MEDIA_VISUAL_USER_SELECTED`
 * means the query returns only the photos the user picked - the app treats
 * that as a smaller library rather than pretending the rest will arrive later.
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

    /**
     * Images newer than [since] in the folders the preferences allow, oldest
     * first. Items still being written and trashed items are filtered in the
     * query, so no later stage has to remember to do it: a half-written photo
     * would hash to bytes that never exist again.
     */
    fun images(since: Watermark, preferences: SyncPreferences): List<MediaItem> {
        val dateAdded = MediaStore.Images.Media.DATE_ADDED
        val idColumn = MediaStore.Images.Media._ID

        val clauses = mutableListOf("($dateAdded > ? OR ($dateAdded = ? AND $idColumn > ?))")
        val args = mutableListOf(
            since.dateAddedSeconds.toString(),
            since.dateAddedSeconds.toString(),
            since.id.toString(),
        )

        if (Build.VERSION.SDK_INT >= 29) {
            // API 26-28 has no IS_PENDING column; there the media provider only
            // publishes a row once the file is complete.
            clauses += "${MediaStore.Images.Media.IS_PENDING} = 0"
        }
        if (Build.VERSION.SDK_INT >= 30) {
            clauses += "${MediaStore.Images.Media.IS_TRASHED} = 0"
        }

        val folderColumn = if (Build.VERSION.SDK_INT >= 29) {
            MediaStore.Images.Media.RELATIVE_PATH
        } else {
            MediaStore.Images.Media.DATA
        }

        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.SIZE,
            folderColumn,
        )

        val items = mutableListOf<MediaItem>()

        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            clauses.joinToString(" AND "),
            args.toTypedArray(),
            "$dateAdded ASC, $idColumn ASC",
        )?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val mimeIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
            val dateIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val folderIndex = cursor.getColumnIndexOrThrow(folderColumn)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idIndex)
                val name = cursor.getString(nameIndex).orEmpty()
                val folder = cursor.getString(folderIndex)

                if (!MediaFolders.isIncluded(MediaFolders.classify(folder), preferences)) continue

                items += MediaItem(
                    id = id,
                    uri = contentUri(id).toString(),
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

    fun contentUri(id: Long): Uri =
        ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

    /**
     * The newest `(date_added, id)` in the whole library, or null when it is
     * empty. Deliberately unfiltered: the watermark records a position in
     * MediaStore's order, not what the folder policy would sync, so a photo in
     * an excluded folder must still move it or older camera shots would leak in.
     */
    fun newest(): Watermark? {
        val dateAdded = MediaStore.Images.Media.DATE_ADDED
        val idColumn = MediaStore.Images.Media._ID

        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(idColumn, dateAdded),
            null,
            null,
            "$dateAdded DESC, $idColumn DESC",
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                return Watermark(
                    dateAddedSeconds = cursor.getLong(cursor.getColumnIndexOrThrow(dateAdded)),
                    id = cursor.getLong(cursor.getColumnIndexOrThrow(idColumn)),
                )
            }
        }
        return null
    }
}
