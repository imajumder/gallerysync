package com.galleriesync.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoCompressionPolicyTest {

    private val mb = 1024L * 1024

    @Test
    fun `a small clip is sent unchanged`() {
        assertEquals(
            VideoCompressionPolicy.Decision.SendAsIs,
            VideoCompressionPolicy.decide(20 * mb, durationMs = 10_000, sourceWidth = 1920, sourceHeight = 1080),
        )
    }

    @Test
    fun `a one-minute 1080p clip gets a 1080p target`() {
        val decision = VideoCompressionPolicy.decide(200 * mb, 60_000, 1920, 1080)
        assertTrue(decision is VideoCompressionPolicy.Decision.Compress)
        val target = (decision as VideoCompressionPolicy.Decision.Compress).target

        // 42 MB * 8 / 60 s - 128 kbps audio = ~5.4 Mbps, comfortably 1080p.
        assertEquals(1920, target.width)
        assertEquals(1080, target.height)
        assertTrue(target.bitrate in 5_000_000..6_000_000)
    }

    @Test
    fun `a long clip falls back to a smaller frame`() {
        val decision = VideoCompressionPolicy.decide(300 * mb, durationMs = 8 * 60_000, sourceWidth = 3840, sourceHeight = 2160)
        val target = (decision as VideoCompressionPolicy.Decision.Compress).target

        // 42 MB * 8 / 480 s = 700 kbps, minus audio -> the 480p tier.
        assertEquals(854, target.width)
        assertTrue(target.height < 854)
        assertTrue(target.bitrate >= VideoCompressionPolicy.MIN_VIDEO_BITRATE)
    }

    @Test
    fun `a portrait clip keeps its orientation`() {
        val decision = VideoCompressionPolicy.decide(200 * mb, 60_000, 1080, 1920)
        val target = (decision as VideoCompressionPolicy.Decision.Compress).target
        assertTrue(target.height > target.width)
    }

    @Test
    fun `dimensions are even, because H264 refuses odd frames`() {
        val decision = VideoCompressionPolicy.decide(100 * mb, 30_000, 1921, 1081)
        val target = (decision as VideoCompressionPolicy.Decision.Compress).target
        assertEquals(0, target.width % 2)
        assertEquals(0, target.height % 2)
    }

    @Test
    fun `a short source is never upscaled`() {
        val decision = VideoCompressionPolicy.decide(100 * mb, 30_000, 640, 480)
        val target = (decision as VideoCompressionPolicy.Decision.Compress).target
        assertEquals(640, target.width)
        assertEquals(480, target.height)
    }

    @Test
    fun `too long, unknown duration and absurd size are all skipped`() {
        assertEquals(
            VideoCompressionPolicy.Decision.Skip,
            VideoCompressionPolicy.decide(200 * mb, durationMs = 20 * 60_000, 1920, 1080),
        )
        assertEquals(
            VideoCompressionPolicy.Decision.Skip,
            VideoCompressionPolicy.decide(200 * mb, durationMs = 0, 1920, 1080),
        )
        assertEquals(
            VideoCompressionPolicy.Decision.Skip,
            VideoCompressionPolicy.decide(3L * 1024 * mb, 60_000, 1920, 1080),
        )
    }
}
