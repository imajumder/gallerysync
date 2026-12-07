package com.galleriesync.media

import com.galleriesync.data.SyncPreferences

/** The gallery folders the brief names, plus everything else. */
enum class MediaFolder { CAMERA, SCREENSHOTS, WHATSAPP, DOWNLOADS, OTHER }

/**
 * Folder policy, kept out of the MediaStore query so it can be tested without a
 * device. The camera roll is always in; the other named folders are opt-in; an
 * unclassified folder is out by default, which is what "default folder:
 * Camera" means. On Android 9 and below the path is unknown (null), and
 * excluding everything would be worse than including it, so unknown is in.
 */
object MediaFolders {

    fun classify(folderPath: String?): MediaFolder {
        if (folderPath.isNullOrBlank()) return MediaFolder.CAMERA
        val segments = folderPath
            .replace('\\', '/')
            .lowercase()
            .split('/')
            .filter { it.isNotBlank() }

        return when {
            segments.any { it.contains("screenshot") } -> MediaFolder.SCREENSHOTS
            segments.any { it.contains("whatsapp") } -> MediaFolder.WHATSAPP
            segments.any { it == "download" || it == "downloads" } -> MediaFolder.DOWNLOADS
            segments.any { it == "camera" } || segments.firstOrNull() == "dcim" -> MediaFolder.CAMERA
            else -> MediaFolder.OTHER
        }
    }

    fun isIncluded(folder: MediaFolder, preferences: SyncPreferences): Boolean = when (folder) {
        MediaFolder.CAMERA -> true
        MediaFolder.SCREENSHOTS -> preferences.includeScreenshots
        MediaFolder.WHATSAPP -> preferences.includeWhatsApp
        MediaFolder.DOWNLOADS -> preferences.includeDownloads
        MediaFolder.OTHER -> false
    }
}
