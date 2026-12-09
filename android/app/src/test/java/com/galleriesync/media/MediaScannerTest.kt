package com.galleriesync.media

import com.galleriesync.core.MAX_BYTE_SIZE
import com.galleriesync.data.SyncPreferences
import com.galleriesync.data.Watermark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaScannerTest {

    private fun item(id: Long, date: Long, size: Long = 1024, mime: String = "image/jpeg") = MediaItem(
        id = id,
        uri = "content://media/external/images/media/$id",
        dateAddedSeconds = date,
        displayName = "IMG_$id.jpg",
        mimeType = mime,
        sizeBytes = size,
    )

    @Test
    fun `nothing newer than the watermark means nothing to do`() {
        val result = MediaScanner.select(listOf(item(1, 100), item(2, 100)), Watermark(100, 2))
        assertTrue(result.newItems.isEmpty())
        assertEquals(Watermark(100, 2), result.watermark)
    }

    @Test
    fun `a burst in the same second is ordered by id and never skipped`() {
        val items = listOf(item(9, 100), item(3, 100), item(5, 100))
        val first = MediaScanner.select(items, Watermark(0, 0), limit = 2)
        assertEquals(listOf(3L, 5L), first.newItems.map { it.id })
        assertEquals(Watermark(100, 5), first.watermark)

        // The rest are still newer than the watermark the first pass left.
        val second = MediaScanner.select(items, first.watermark, limit = 2)
        assertEquals(listOf(9L), second.newItems.map { it.id })
    }

    @Test
    fun `the limit leaves the remainder for the next pass`() {
        val items = (1L..10L).map { item(it, it) }
        val result = MediaScanner.select(items, Watermark(), limit = 4)
        assertEquals(4, result.newItems.size)
        assertEquals(Watermark(4, 4), result.watermark)
    }

    @Test
    fun `a zero limit scans nothing and does not move the watermark`() {
        val result = MediaScanner.select(listOf(item(1, 1)), Watermark(), limit = 0)
        assertTrue(result.newItems.isEmpty())
        assertEquals(Watermark(), result.watermark)
    }

    @Test
    fun `syncable means a supported type inside the 50 MiB ceiling`() {
        assertTrue(MediaScanner.isSyncable(item(1, 1)))
        assertNull(MediaScanner.whyNotSyncable(item(1, 1)))

        assertEquals("too-large", MediaScanner.whyNotSyncable(item(2, 1, size = MAX_BYTE_SIZE + 1)))
        assertEquals("unsupported-type", MediaScanner.whyNotSyncable(item(3, 1, mime = "image/gif")))
        assertEquals("empty", MediaScanner.whyNotSyncable(item(4, 1, size = 0)))
        // Protocol v2: videos are supported, under the same 50 MiB ceiling.
        assertTrue(MediaScanner.isSyncable(item(5, 1, mime = "video/mp4")))
    }

    @Test
    fun `folders follow the brief's default and toggles`() {
        assertEquals(MediaFolder.CAMERA, MediaFolders.classify("DCIM/Camera/"))
        assertEquals(MediaFolder.SCREENSHOTS, MediaFolders.classify("DCIM/Screenshots/"))
        assertEquals(MediaFolder.SCREENSHOTS, MediaFolders.classify("Pictures/Screenshots/"))
        assertEquals(MediaFolder.WHATSAPP, MediaFolders.classify("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/"))
        assertEquals(MediaFolder.DOWNLOADS, MediaFolders.classify("Download/"))
        assertEquals(MediaFolder.OTHER, MediaFolders.classify("Pictures/Instagram/"))
        // Android 9 and below cannot say: including is safer than dropping everything.
        assertEquals(MediaFolder.CAMERA, MediaFolders.classify(null))

        val defaults = SyncPreferences()
        assertTrue(MediaFolders.isIncluded(MediaFolder.CAMERA, defaults))
        assertFalse(MediaFolders.isIncluded(MediaFolder.SCREENSHOTS, defaults))
        assertFalse(MediaFolders.isIncluded(MediaFolder.WHATSAPP, defaults))
        assertFalse(MediaFolders.isIncluded(MediaFolder.DOWNLOADS, defaults))
        assertFalse(MediaFolders.isIncluded(MediaFolder.OTHER, defaults))

        val optedIn = defaults.copy(includeScreenshots = true, includeWhatsApp = true, includeDownloads = true)
        assertTrue(MediaFolders.isIncluded(MediaFolder.SCREENSHOTS, optedIn))
        assertTrue(MediaFolders.isIncluded(MediaFolder.WHATSAPP, optedIn))
        assertTrue(MediaFolders.isIncluded(MediaFolder.DOWNLOADS, optedIn))
    }

    @Test
    fun `video selection is id-based even when the device reports no dates`() {
        // Samsung returns NULL DATE_ADDED for video rows; MediaStore ids still grow.
        val items = listOf(item(10, 0), item(3, 0), item(7, 0))
        val result = MediaScanner.select(items, Watermark(0, 5), limit = 10, byId = true)
        assertEquals(listOf(7L, 10L), result.newItems.map { it.id })
        assertEquals(Watermark(0, 10), result.watermark)
    }

    @Test
    fun `watermark comparison is lexicographic on date then id`() {
        val items = listOf(item(1, 50), item(2, 51), item(3, 51), item(4, 52))
        val result = MediaScanner.select(items, Watermark(51, 2))
        assertEquals(listOf(3L, 4L), result.newItems.map { it.id })
    }
}
