package com.galleriesync.sync

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.media3.common.MimeTypes
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import androidx.media3.common.MediaItem as Media3Item

/**
 * Re-encodes one video so it fits the Free plan's 50 MB upload ceiling: H.264
 * video at the resolution and bitrate [VideoCompressionPolicy] chose, AAC audio.
 *
 * The output is a temporary file in the cache directory. The original in the
 * gallery is only ever read - the app never edits it (invariant I1).
 */
class VideoCompressor(private val context: Context) {

    data class Metadata(val durationMs: Long, val width: Int, val height: Int)

    /** Null when the file cannot be read as video at all. */
    fun metadata(uri: String): Metadata? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, Uri.parse(uri))
            Metadata(
                durationMs = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0,
                width = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0,
                height = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0,
            )
        } catch (exception: Exception) {
            null
        } finally {
            retriever.release()
        }
    }

    /** The compressed file, or null if encoding failed (the caller then skips the video). */
    suspend fun compress(uri: String, target: VideoCompressionPolicy.Target): File? =
        withContext(Dispatchers.Main) {
            val directory = File(context.cacheDir, DIRECTORY).apply { mkdirs() }
            val output = File(directory, "video-${System.currentTimeMillis()}.mp4")

            suspendCancellableCoroutine { continuation ->
                val encoderFactory = DefaultEncoderFactory.Builder(context)
                    .setRequestedVideoEncoderSettings(
                        VideoEncoderSettings.Builder()
                            .setBitrate(target.bitrate)
                            .build(),
                    )
                    .build()

                val transformer = Transformer.Builder(context)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setEncoderFactory(encoderFactory)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            if (continuation.isActive) continuation.resume(output)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException,
                        ) {
                            output.delete()
                            if (continuation.isActive) continuation.resume(null)
                        }
                    })
                    .build()

                // The encoder settings carry the bitrate; the frame size is a
                // presentation effect applied to the decoded frames.
                val edited = EditedMediaItem.Builder(Media3Item.fromUri(Uri.parse(uri)))
                    .setEffects(
                        Effects(
                            listOf(),
                            listOf(
                                Presentation.createForWidthAndHeight(
                                    target.width,
                                    target.height,
                                    Presentation.LAYOUT_SCALE_TO_FIT,
                                ),
                            ),
                        ),
                    )
                    .build()

                continuation.invokeOnCancellation { transformer.cancel() }
                transformer.start(edited, output.absolutePath)
            }
        }

    /**
     * Deletes leftovers: a transcode cancelled by WorkManager's run limit, or a
     * file whose row was pruned, would otherwise fill the cache forever.
     */
    fun prune(maxAgeMs: Long = 24 * 60 * 60 * 1000L) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        File(context.cacheDir, DIRECTORY).listFiles()
            ?.filter { it.lastModified() < cutoff }
            ?.forEach { it.delete() }
    }

    companion object {
        private const val DIRECTORY = "compressed"
    }
}
