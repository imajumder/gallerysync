package com.galleriesync.ui

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer

/**
 * The scanner without a camera: a QR is generated, turned into the same luma
 * frame CameraX delivers, and must decode back to the exact pairing payload.
 */
class QrDecodingTest {

    private val payload = """{"v":1,"url":"https://abcdefgh.supabase.co","key":"sb_publishable_test","email":"user@example.com"}"""

    @Test
    fun `a generated QR decodes back to its text`() {
        val size = 240
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, size, size)

        val luminance = ByteArray(size * size) { index ->
            val x = index % size
            val y = index / size
            (if (matrix[x, y]) 0 else 255).toByte()
        }

        assertEquals(payload, QrDecoding.decode(luminance, size, size))
    }

    @Test
    fun `a blank frame decodes to null`() {
        assertNull(QrDecoding.decode(ByteArray(240 * 240) { 255.toByte() }, 240, 240))
    }

    @Test
    fun `a padded row stride is compacted to the frame width`() {
        // Two pixels wide, but each row is padded to four bytes.
        val buffer = ByteBuffer.wrap(
            byteArrayOf(10, 20, 0, 0, 30, 40, 0, 0),
        )
        val data = QrDecoding.luminance(buffer, rowStride = 4, pixelStride = 1, width = 2, height = 2)
        assertEquals(listOf<Byte>(10, 20, 30, 40), data.toList())
    }
}
