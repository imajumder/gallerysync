package com.galleriesync.sync

/**
 * What to do with a video before it is queued. Pure arithmetic on purpose:
 * the decision (send as-is, transcode to what, or skip) is the part that is
 * easy to get wrong, so it is tested without a codec.
 */
object VideoCompressionPolicy {

    /** The Free plan refuses a single upload over 50 MB; aim below it with headroom. */
    const val TARGET_BYTES = 42L * 1024 * 1024

    /** Below this, sending the original is cheaper than minutes of encoding. */
    const val COMPRESS_ABOVE_BYTES = 45L * 1024 * 1024

    /** Longer than this and the transcode would outlive a WorkManager run. */
    const val MAX_DURATION_MS = 10 * 60 * 1000L

    /** A source this big is not a phone clip any more; compressing it would take forever. */
    const val MAX_SOURCE_BYTES = 2L * 1024 * 1024 * 1024

    const val AUDIO_BITRATE = 128_000
    const val MIN_VIDEO_BITRATE = 400_000

    /** Long edge per quality tier, from the bitrate the size budget allows. */
    private const val LONG_EDGE_1080 = 1920
    private const val LONG_EDGE_720 = 1280
    private const val LONG_EDGE_480 = 854

    data class Target(val width: Int, val height: Int, val bitrate: Int)

    sealed interface Decision {
        /** Small enough: upload it unchanged. */
        data object SendAsIs : Decision

        /** Too long or too big to reach the ceiling without destroying it. */
        data object Skip : Decision

        data class Compress(val target: Target) : Decision
    }

    fun decide(
        sourceBytes: Long,
        durationMs: Long,
        sourceWidth: Int,
        sourceHeight: Int,
    ): Decision {
        if (sourceBytes <= COMPRESS_ABOVE_BYTES) return Decision.SendAsIs
        if (sourceBytes > MAX_SOURCE_BYTES) return Decision.Skip
        if (durationMs <= 0 || durationMs > MAX_DURATION_MS) return Decision.Skip
        if (sourceWidth <= 0 || sourceHeight <= 0) return Decision.Skip

        // bits available for the whole clip, minus what the audio track takes.
        val totalBits = TARGET_BYTES * 8
        val bitrate = ((totalBits * 1000) / durationMs - AUDIO_BITRATE).toInt()
        if (bitrate < MIN_VIDEO_BITRATE) return Decision.Skip

        val longEdge = when {
            bitrate >= 4_000_000 -> LONG_EDGE_1080
            bitrate >= 1_500_000 -> LONG_EDGE_720
            else -> LONG_EDGE_480
        }

        val (width, height) = fit(sourceWidth, sourceHeight, longEdge)
        return Decision.Compress(Target(width, height, bitrate))
    }

    /**
     * Scales the source down to [longEdge] on its long side, never up, and
     * rounds to even numbers - H.264 encoders reject odd dimensions.
     */
    private fun fit(width: Int, height: Int, longEdge: Int): Pair<Int, Int> {
        val sourceLong = maxOf(width, height)
        val scale = if (sourceLong <= longEdge) 1.0 else longEdge.toDouble() / sourceLong

        fun even(value: Int): Int = ((value * scale).toInt().coerceAtLeast(2)) and 1.inv()
        return even(width) to even(height)
    }
}
