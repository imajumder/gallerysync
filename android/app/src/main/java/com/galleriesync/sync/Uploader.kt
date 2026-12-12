package com.galleriesync.sync

import com.galleriesync.core.AuthSession
import com.galleriesync.core.ErrorClassifier
import com.galleriesync.core.ErrorCodes
import com.galleriesync.core.ErrorInfo
import com.galleriesync.core.MAX_BYTE_SIZE
import com.galleriesync.core.Mime
import com.galleriesync.core.StoreFailure
import com.galleriesync.queue.QueueStage
import com.galleriesync.queue.QueueStore
import com.galleriesync.queue.QueuedPhoto
import kotlinx.coroutines.delay
import java.io.IOException
import java.io.InputStream

/**
 * The arithmetic and the rules of §5.2, apart from the networking so they can
 * be tested without a device, a server or a socket.
 */
object UploadPolicy {
    /** At or below this, one raw POST; above it, the resumable path (§5.2). */
    const val RAW_LIMIT = 6L * 1024 * 1024

    /** TUS chunk size: 6 MiB is also a multiple of the 256 KiB the endpoint requires. */
    const val CHUNK = 6L * 1024 * 1024

    /** Tries inside one work run, then the scheduler gets it back (§7). */
    const val MAX_ATTEMPTS = 6

    enum class Path { RAW, TUS }

    data class Chunk(val offset: Long, val length: Long)

    fun pathFor(byteSize: Long): Path = if (byteSize <= RAW_LIMIT) Path.RAW else Path.TUS

    /** Contiguous chunks covering `0 until byteSize`; only the last may be short. */
    fun chunks(byteSize: Long): List<Chunk> {
        require(byteSize in 1..MAX_BYTE_SIZE) { "byte_size $byteSize is outside 1..$MAX_BYTE_SIZE" }
        val out = mutableListOf<Chunk>()
        var offset = 0L
        while (offset < byteSize) {
            val length = minOf(CHUNK, byteSize - offset)
            out += Chunk(offset, length)
            offset += length
        }
        return out
    }

    /**
     * §5.6: the object at the right key already has the right size, so the bytes
     * are up and only §5.3 is left. This is the repair path after a kill between
     * upload and mark.
     */
    fun alreadyUploaded(remoteSize: Long?, expectedSize: Long): Boolean =
        remoteSize != null && remoteSize == expectedSize

    /** §2: refuse locally what the protocol would refuse, before any network call. */
    fun isSendable(photo: QueuedPhoto): Boolean =
        Mime.isSupported(photo.mimeType) && photo.byteSize in 1..MAX_BYTE_SIZE
}

/**
 * The four operations the uploader needs. [SupabaseApi] is a concrete HTTP
 * client, so this seam is what lets the upload rules run against a scripted
 * failure instead of a live project.
 */
interface PhotoTransport {
    /** `content-length` of the object, or null when it is absent (§5.6). */
    suspend fun objectSize(session: AuthSession, objectKey: String): Long?

    /** §5.2 raw: one POST of the whole body, streamed from [open]. */
    suspend fun uploadRaw(
        session: AuthSession,
        objectKey: String,
        open: () -> InputStream,
        byteSize: Long,
        mimeType: String,
    )

    /** §5.2 resumable: chunks pulled one at a time; complete only when the object exists. */
    suspend fun uploadResumable(
        session: AuthSession,
        objectKey: String,
        byteSize: Long,
        mimeType: String,
        chunkAt: (offset: Long, length: Long) -> ByteArray,
    )

    /** §5.3 compare-and-set; false means the row was no longer pending, which is not a failure. */
    suspend fun markUploaded(session: AuthSession, id: String): Boolean
}

/** [PhotoTransport] over the real project: the only place §5.2's wire shapes are chosen. */
class SupabasePhotoTransport(private val api: SupabaseApi) : PhotoTransport {

    override suspend fun objectSize(session: AuthSession, objectKey: String): Long? =
        api.objectSize(session, objectKey)

    override suspend fun markUploaded(session: AuthSession, id: String): Boolean =
        api.markUploaded(session, id)

    override suspend fun uploadRaw(
        session: AuthSession,
        objectKey: String,
        open: () -> InputStream,
        byteSize: Long,
        mimeType: String,
    ) = api.uploadObject(session, objectKey, open, byteSize, mimeType)

    override suspend fun uploadResumable(
        session: AuthSession,
        objectKey: String,
        byteSize: Long,
        mimeType: String,
        chunkAt: (offset: Long, length: Long) -> ByteArray,
    ) {
        val location = api.startResumable(session, objectKey, byteSize, mimeType)

        // A fresh upload URL starts at 0; anything else would be a protocol surprise.
        var cursor = api.resumableOffset(session, location) ?: 0L

        for (chunk in UploadPolicy.chunks(byteSize)) {
            if (chunk.offset + chunk.length <= cursor) continue
            val bytes = chunkAt(chunk.offset, chunk.length)
            if (bytes.size.toLong() != chunk.length) {
                throw StoreFailure(
                    ErrorInfo(ErrorCodes.HASH_MISMATCH, retryable = false, action = "fail"),
                    detail = "read ${bytes.size} of ${chunk.length} bytes at offset ${chunk.offset}",
                )
            }
            cursor = api.sendChunk(session, location, chunk.offset, bytes)
        }

        // §5.2: the row may only become `uploaded` when the whole object is there.
        val size = api.objectSize(session, objectKey)
        if (size != byteSize) {
            throw StoreFailure(
                ErrorInfo(ErrorCodes.SERVER, retryable = true, action = "retry"),
                detail = "resumable upload finished, but the object is ${size ?: "absent"} bytes",
            )
        }
    }
}

enum class UploadOutcome {
    /** The bytes went up now and the row is `uploaded`. */
    UPLOADED,

    /** The object (or the row) was already there: duplicate is the success path. */
    ALREADY,

    /** This photo will not get better by retrying now; the row stays and the UI explains. */
    GAVE_UP,

    /** Out of tries for this run; hand the photo back to the scheduler with the queue. */
    RETRY_LATER,
}

data class UploadRun(
    val uploaded: Int = 0,
    val alreadyPresent: Int = 0,
    val failed: Int = 0,
    val retryLater: Boolean = false,
)

/**
 * §5.2 + §5.3 for the rows this phone has queued. Every step is idempotent: the
 * object's presence is re-checked before each attempt, the row moves with a
 * compare-and-set, and running out of attempts is a handback, not a failure.
 */
class Uploader(
    private val transport: PhotoTransport,
    private val queue: QueueStore,
    private val openStream: (String) -> InputStream?,
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val attemptsPerRun: Int = UploadPolicy.MAX_ATTEMPTS,
    /** Called once a photo's bytes are safely in the bucket; the worker deletes a compressed copy here. */
    private val onUploaded: suspend (QueuedPhoto) -> Unit = {},
) {

    /**
     * Drains the queue in [BATCH]-sized reads up to [budget] photos. A burst of
     * ten photos is a normal camera roll, not an error: stopping at one batch
     * would leave the rest waiting for the 15-minute safety net.
     */
    suspend fun run(session: AuthSession, budget: Int = BUDGET): UploadRun {
        var run = UploadRun()
        var handled = 0

        SyncProgress.begin(total = queue.pending(budget).size)
        try {
            return drain(session, budget, run, handled)
        } finally {
            SyncProgress.end()
        }
    }

    private suspend fun drain(session: AuthSession, budget: Int, start: UploadRun, startHandled: Int): UploadRun {
        var run = start
        var handled = startHandled

        // A photo refused permanently keeps its `pending` state on purpose (the
        // UI explains it), so the queue would hand the same row back on the next
        // read. Remembering what this run already saw is what makes "at most
        // once per run" true.
        val considered = mutableSetOf<String>()

        while (handled < budget) {
            val batch = queue.pending(budget)
                .filterNot { it.contentHash in considered }
                .take(minOf(BATCH, budget - handled))
            if (batch.isEmpty()) break

            for (photo in batch) {
                considered += photo.contentHash
                handled += 1
                SyncProgress.next(photo.displayName)
                run = when (upload(session, photo)) {
                    UploadOutcome.UPLOADED -> run.copy(uploaded = run.uploaded + 1)
                    UploadOutcome.ALREADY -> run.copy(alreadyPresent = run.alreadyPresent + 1)
                    UploadOutcome.GAVE_UP -> run.copy(failed = run.failed + 1)
                    // The queue is oldest-first and a network failure hits the next
                    // photo too, so there is nothing to gain by pushing on.
                    UploadOutcome.RETRY_LATER ->
                        return run.copy(failed = run.failed + 1, retryLater = true)
                }
            }
        }

        return run
    }

    suspend fun upload(session: AuthSession, photo: QueuedPhoto): UploadOutcome {
        // The local stage is not uploadable: without a server row there is no id
        // for §5.3, and the bytes would have no row - what I5 forbids.
        if (!photo.isUploadable) {
            queue.recordFailure(photo.contentHash, ErrorCodes.STATE)
            return UploadOutcome.GAVE_UP
        }

        if (!UploadPolicy.isSendable(photo)) {
            queue.markSkipped(photo.contentHash, "unsupported")
            return UploadOutcome.GAVE_UP
        }

        var attempt = 0
        while (true) {
            attempt += 1
            try {
                // §5.6 first, every attempt: an earlier run may have sent the bytes
                // and died before §5.3, and re-sending 8 MiB to learn that wastes
                // both the battery and the egress allowance.
                if (UploadPolicy.alreadyUploaded(transport.objectSize(session, photo.objectKey), photo.byteSize)) {
                    return settle(session, photo, sentNow = false)
                }

                send(session, photo)
                return settle(session, photo, sentNow = true)
            } catch (failure: StoreFailure) {
                // §7: a conflict is a duplicate, and a duplicate is success.
                if (failure.info.code == ErrorCodes.CONFLICT) return settle(session, photo, sentNow = false)

                queue.recordFailure(photo.contentHash, failure.info.code)

                // Auth problems are the run's to solve (refresh once), not this
                // photo's: retrying here would only burn attempts.
                if (failure.info.code in AUTH_CODES) throw failure
                if (!failure.info.retryable) return UploadOutcome.GAVE_UP
                if (attempt >= attemptsPerRun) return UploadOutcome.RETRY_LATER
                sleeper(ErrorClassifier.backoffMs(attempt, failure.info.retryAfterMs))
            }
        }
    }

    /**
     * §5.3, then the local compare-and-set. A `200 []` from the server means
     * another attempt already advanced the row - the same state, same result.
     */
    private suspend fun settle(session: AuthSession, photo: QueuedPhoto, sentNow: Boolean): UploadOutcome {
        val id = photo.serverId ?: return UploadOutcome.GAVE_UP

        try {
            transport.markUploaded(session, id)
        } catch (failure: StoreFailure) {
            queue.recordFailure(photo.contentHash, failure.info.code)
            if (failure.info.code in AUTH_CODES) throw failure
            return if (failure.info.retryable) UploadOutcome.RETRY_LATER else UploadOutcome.GAVE_UP
        }

        queue.compareAndSet(photo.contentHash, QueueStage.PENDING, QueueStage.UPLOADED)
        onUploaded(photo)
        return if (sentNow) UploadOutcome.UPLOADED else UploadOutcome.ALREADY
    }

    private suspend fun send(session: AuthSession, photo: QueuedPhoto) {
        val open = {
            openStream(photo.uri) ?: throw StoreFailure(
                ErrorInfo(ErrorCodes.NOT_FOUND, retryable = false, action = "repair"),
                detail = "the photo is no longer readable: ${photo.uri}",
            )
        }

        when (UploadPolicy.pathFor(photo.byteSize)) {
            UploadPolicy.Path.RAW ->
                transport.uploadRaw(session, photo.objectKey, open, photo.byteSize, photo.mimeType)

            UploadPolicy.Path.TUS ->
                transport.uploadResumable(session, photo.objectKey, photo.byteSize, photo.mimeType) { offset, length ->
                    readRange(open, offset, length)
                }
        }
    }

    /**
     * One chunk out of a content URI. Streams are not seekable, so each chunk
     * re-opens the photo and skips to its offset; at most nine chunks fit in the
     * 50 MiB ceiling, so that stays cheap.
     */
    internal fun readRange(open: () -> InputStream, offset: Long, length: Long): ByteArray {
        open().use { stream ->
            var skipped = 0L
            while (skipped < offset) {
                val step = stream.skip(offset - skipped)
                if (step > 0) {
                    skipped += step
                } else if (stream.read() < 0) {
                    throw IOException("photo ended at $skipped bytes, wanted offset $offset")
                } else {
                    skipped += 1
                }
            }

            val out = ByteArray(length.toInt())
            var filled = 0
            while (filled < out.size) {
                val read = stream.read(out, filled, out.size - filled)
                if (read < 0) throw IOException("photo ended $filled bytes into a chunk of $length")
                filled += read
            }
            return out
        }
    }

    companion object {
        /** Photos pulled from the queue at a time. */
        const val BATCH = 4

        /** Photos per run; the same ceiling the scan uses, so a burst clears in one run. */
        const val BUDGET = 20

        private val AUTH_CODES =
            setOf(ErrorCodes.AUTH_EXPIRED, ErrorCodes.AUTH_INVALID, ErrorCodes.AUTH_MISSING)
    }
}
