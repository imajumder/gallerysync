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
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import androidx.media3.common.MediaItem as Media3Item

/**
 * Re-encodes one video so it fits the Free plan's 50 MB upload ceiling: H.264
 * video at the resolution and bitrate [VideoCompressionPolicy] chose, AAC audio.
 *
 * The output is a temporary file in the cache directory. The original in the
 * gallery is only ever read - the app never edits it (invariant I1). Progress
 * and a skip action are shown while it runs.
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

    /** The compressed file, or null if encoding failed or the user skipped it. */
    suspend fun compress(
        uri: String,
        target: VideoCompressionPolicy.Target,
        displayName: String,
    ): File? = withContext(Dispatchers.Main) {
        val directory = File(context.cacheDir, DIRECTORY).apply { mkdirs() }
        val output = File(directory, "video-${System.currentTimeMillis()}.mp4")
        val completion = CompletableDeferred<File?>()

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
                    completion.complete(output)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException,
                ) {
                    output.delete()
                    completion.complete(null)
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

        CompressionNotice.skipRequested.set(false)
        CompressionNotice.show(context, displayName)

        try {
            coroutineScope {
                val watcher = launch {
                    val holder = ProgressHolder()
                    while (isActive) {
                        if (CompressionNotice.skipRequested.get()) {
                            transformer.cancel()
                            completion.complete(null)
                            break
                        }
                        if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                            CompressionNotice.progress(context, displayName, holder.progress)
                        }
                        delay(400)
                    }
                }

                try {
                    transformer.start(edited, output.absolutePath)
                    completion.await()
                } catch (cancel: CancellationException) {
                    transformer.cancel()
                    throw cancel
                } finally {
                    watcher.cancel()
                }
            }
        } finally {
            CompressionNotice.dismiss(context)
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
