package com.galleriesync.sync

import com.galleriesync.core.AuthSession
import com.galleriesync.core.ErrorCodes
import com.galleriesync.core.ErrorInfo
import com.galleriesync.core.StoreFailure
import com.galleriesync.queue.QueueStage
import com.galleriesync.queue.QueueStore
import com.galleriesync.queue.QueuedPhoto
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * The upload rules, driven through every branch with a scripted transport and
 * an in-memory queue. No device, no server, no socket - which is exactly what
 * makes a failure like "the photo behind a refused one is hidden" cheap to test.
 */
class UploaderTest {

    private val owner = "0b7b1f4e-9a3c-4e6b-8f2d-1c5a7e9b0d31"
    private val session = AuthSession("access", "refresh", owner, Long.MAX_VALUE)

    private fun photo(
        hash: Char,
        state: String = QueueStage.PENDING,
        serverId: String? = "11111111-2222-3333-4444-555555555555",
        size: Long = 1024,
        createdAt: Long = 0,
    ) = QueuedPhoto(
        contentHash = hash.toString().repeat(64),
        objectKey = "$owner/${hash.toString().repeat(2)}/${hash.toString().repeat(64)}.jpg",
        uri = "content://media/external/images/media/${hash.code}",
        displayName = "IMG_$hash.jpg",
        mimeType = "image/jpeg",
        byteSize = size,
        capturedAtMs = createdAt,
        state = state,
        serverId = serverId,
        createdAtMs = createdAt,
    )

    private fun uploader(
        queue: FakeQueue,
        transport: ScriptedTransport,
        delays: MutableList<Long> = mutableListOf(),
        attempts: Int = UploadPolicy.MAX_ATTEMPTS,
        openStream: (String) -> InputStream? = { ByteArrayInputStream(ByteArray(1024)) },
    ) = Uploader(
        transport = transport,
        queue = queue,
        openStream = openStream,
        sleeper = { delays += it },
        attemptsPerRun = attempts,
    )

    // ------------------------------------------------------------------ policy

    @Test
    fun `the 6 MiB boundary picks raw, and one byte more picks TUS`() {
        assertEquals(UploadPolicy.Path.RAW, UploadPolicy.pathFor(6L * 1024 * 1024))
        assertEquals(UploadPolicy.Path.TUS, UploadPolicy.pathFor(6L * 1024 * 1024 + 1))
    }

    @Test
    fun `chunks cover the photo exactly, with only the last one short`() {
        val size = 13L * 1024 * 1024
        val chunks = UploadPolicy.chunks(size)
        assertEquals(0L, chunks.first().offset)
        assertEquals(size, chunks.last().offset + chunks.last().length)
        assertEquals(size, chunks.sumOf { it.length })
        assertTrue(chunks.dropLast(1).all { it.length == UploadPolicy.CHUNK })
        assertTrue(chunks.all { it.length % (256 * 1024) == 0L || it == chunks.last() })
    }

    // ---------------------------------------------------------------- outcomes

    @Test
    fun `a row without a server id is refused and never reaches the network`() = runBlocking {
        val queue = FakeQueue(listOf(photo('a', serverId = null)))
        val transport = ScriptedTransport()

        assertEquals(UploadOutcome.GAVE_UP, uploader(queue, transport).upload(session, queue.rows.values.first()))

        assertEquals(0, transport.calls)
        assertEquals(QueueStage.PENDING, queue.rows.values.first().state)
        assertEquals(ErrorCodes.STATE, queue.rows.values.first().lastError)
    }

    @Test
    fun `a small photo takes the raw path and settles`() = runBlocking {
        val queue = FakeQueue(listOf(photo('a')))
        val transport = ScriptedTransport()
        val row = queue.rows.values.first()

        assertEquals(UploadOutcome.UPLOADED, uploader(queue, transport).upload(session, row))

        assertEquals(1, transport.rawUploads)
        assertEquals(0, transport.tusUploads)
        assertEquals(1, transport.markCalls)
        assertEquals(QueueStage.UPLOADED, queue.rows[row.contentHash]!!.state)
    }

    @Test
    fun `a large photo takes the resumable path, chunk by chunk`() = runBlocking {
        val size = 13L * 1024 * 1024
        val queue = FakeQueue(listOf(photo('a', size = size)))
        val transport = ScriptedTransport()
        val row = queue.rows.values.first()

        // The bytes are big enough for two chunks, so the stream has to be too.
        val uploader = uploader(queue, transport, openStream = { ByteArrayInputStream(ByteArray(size.toInt())) })
        assertEquals(UploadOutcome.UPLOADED, uploader.upload(session, row))

        assertEquals(0, transport.rawUploads)
        assertEquals(1, transport.tusUploads)
        assertEquals(UploadPolicy.chunks(size).size, transport.chunksSent)
        assertEquals(QueueStage.UPLOADED, queue.rows[row.contentHash]!!.state)
    }

    @Test
    fun `an object already at the right size is not uploaded again`() = runBlocking {
        val queue = FakeQueue(listOf(photo('a')))
        val transport = ScriptedTransport().apply { remoteSize = 1024 }
        val row = queue.rows.values.first()

        assertEquals(UploadOutcome.ALREADY, uploader(queue, transport).upload(session, row))

        assertEquals(0, transport.rawUploads)
        assertEquals(1, transport.markCalls)
    }

    @Test
    fun `a conflict is a duplicate, and a duplicate is success`() = runBlocking {
        val queue = FakeQueue(listOf(photo('a')))
        val transport = ScriptedTransport().apply {
            failuresLeft = 1
            failure = StoreFailure(ErrorInfo(ErrorCodes.CONFLICT, retryable = false, action = "duplicate"))
        }
        val row = queue.rows.values.first()

        assertEquals(UploadOutcome.ALREADY, uploader(queue, transport).upload(session, row))
        assertEquals(QueueStage.UPLOADED, queue.rows[row.contentHash]!!.state)
    }

    @Test
    fun `mark uploaded losing the race is still success`() = runBlocking {
        val queue = FakeQueue(listOf(photo('a')))
        val transport = ScriptedTransport().apply { markResult = false }
        val row = queue.rows.values.first()

        assertEquals(UploadOutcome.UPLOADED, uploader(queue, transport).upload(session, row))
        assertEquals(QueueStage.UPLOADED, queue.rows[row.contentHash]!!.state)
    }

    @Test
    fun `capped retries hand the photo back to the scheduler`() = runBlocking {
        val queue = FakeQueue(listOf(photo('a')))
        val transport = ScriptedTransport().apply { failuresLeft = Int.MAX_VALUE }
        val delays = mutableListOf<Long>()
        val row = queue.rows.values.first()

        assertEquals(
            UploadOutcome.RETRY_LATER,
            uploader(queue, transport, delays, attempts = 3).upload(session, row),
        )

        assertEquals(3, transport.calls)
        assertEquals(2, delays.size)
        assertEquals(QueueStage.PENDING, queue.rows[row.contentHash]!!.state)
    }

    @Test
    fun `retry-after wins over the computed backoff`() = runBlocking {
        val queue = FakeQueue(listOf(photo('a')))
        val transport = ScriptedTransport().apply {
            failuresLeft = 1
            failure = StoreFailure(
                ErrorInfo(ErrorCodes.RATE_LIMITED, retryable = true, action = "retry", retryAfterMs = 30_000),
            )
        }
        val delays = mutableListOf<Long>()

        uploader(queue, transport, delays).upload(session, queue.rows.values.first())
        assertEquals(listOf(30_000L), delays)
    }

    @Test
    fun `a permanent refusal keeps the row and records why`() = runBlocking {
        val queue = FakeQueue(listOf(photo('a')))
        val transport = ScriptedTransport().apply {
            failuresLeft = Int.MAX_VALUE
            failure = StoreFailure(ErrorInfo(ErrorCodes.FORBIDDEN, retryable = false, action = "fail"))
        }
        val row = queue.rows.values.first()

        assertEquals(UploadOutcome.GAVE_UP, uploader(queue, transport).upload(session, row))
        assertEquals(QueueStage.PENDING, queue.rows[row.contentHash]!!.state)
        assertEquals(ErrorCodes.FORBIDDEN, queue.rows[row.contentHash]!!.lastError)
    }

    @Test
    fun `a refusal does not hide the photos queued behind it`() = runBlocking {
        val first = photo('a', createdAt = 1)
        val second = photo('b', createdAt = 2)
        val queue = FakeQueue(listOf(first, second))
        val transport = ScriptedTransport().apply {
            // The first photo is refused for good; the second must still go up.
            onUpload = { key ->
                if (key.contains("/${first.contentHash.take(2)}/")) {
                    throw StoreFailure(ErrorInfo(ErrorCodes.TOO_LARGE, retryable = false, action = "fail"))
                }
            }
        }

        val run = uploader(queue, transport).run(session)

        assertEquals(1, run.failed)
        assertEquals(1, run.uploaded)
        assertEquals(QueueStage.UPLOADED, queue.rows[second.contentHash]!!.state)
    }

    @Test
    fun `a burst bigger than one batch is drained in the same run`() = runBlocking {
        val photos = (1..7).map { photo(('a' + it), createdAt = it.toLong()) }
        val queue = FakeQueue(photos)
        val run = uploader(queue, ScriptedTransport()).run(session)

        assertEquals(7, run.uploaded)
        assertEquals(7, queue.rows.values.count { it.state == QueueStage.UPLOADED })
    }

    @Test
    fun `a photo that vanished locally is not retried into the void`() = runBlocking {
        val queue = FakeQueue(listOf(photo('a')))
        val transport = ScriptedTransport()
        val gone = Uploader(
            transport = transport,
            queue = queue,
            openStream = { null },
            sleeper = {},
        )

        assertEquals(UploadOutcome.GAVE_UP, gone.upload(session, queue.rows.values.first()))
        assertEquals(ErrorCodes.NOT_FOUND, queue.rows.values.first().lastError)
    }

    @Test
    fun `resumable slicing reads the right window of the stream`() {
        val stream = "0123456789".byteInputStream()
        val bytes = uploader(FakeQueue(), ScriptedTransport()).readRange({ stream }, offset = 3, length = 4)
        assertEquals("3456", String(bytes))
    }

    // ------------------------------------------------------------------- fakes

    private class FakeQueue(photos: List<QueuedPhoto> = emptyList()) : QueueStore {
        val rows = photos.associateBy { it.contentHash }.toMutableMap()

        override suspend fun insert(photo: QueuedPhoto): Boolean = rows.putIfAbsent(photo.contentHash, photo) == null
        override suspend fun pending(limit: Int) =
            rows.values.filter { it.isUploadable }.sortedBy { it.createdAtMs }.take(limit)

        override suspend fun localOnly(limit: Int) =
            rows.values.filter { it.state == QueueStage.LOCAL && it.serverId == null }.take(limit)

        override suspend fun uploaded(limit: Int) =
            rows.values.filter { it.state == QueueStage.UPLOADED }.take(limit)

        override suspend fun findByHash(contentHash: String) = rows[contentHash]
        override suspend fun attachServerRow(contentHash: String, serverId: String): Boolean {
            val row = rows[contentHash] ?: return false
            if (row.state != QueueStage.LOCAL || row.serverId != null) return false
            rows[contentHash] = row.copy(state = QueueStage.PENDING, serverId = serverId)
            return true
        }

        override suspend fun compareAndSet(contentHash: String, from: String, to: String): Boolean {
            val row = rows[contentHash] ?: return false
            if (row.state != from) return false
            rows[contentHash] = row.copy(state = to)
            return true
        }

        override suspend fun recordFailure(contentHash: String, code: String) {
            rows[contentHash]?.let { rows[contentHash] = it.copy(attempts = it.attempts + 1, lastError = code) }
        }

        override suspend fun markSkipped(contentHash: String, reason: String) {
            rows[contentHash]?.let { rows[contentHash] = it.copy(state = QueueStage.SKIPPED, skipReason = reason) }
        }

        override suspend fun markSynced(contentHash: String) {
            rows[contentHash]?.let { rows[contentHash] = it.copy(state = QueueStage.SYNCED) }
        }

        override suspend fun remove(contentHash: String) {
            rows.remove(contentHash)
        }

        override suspend fun pruneTerminalBefore(cutoffMs: Long) {
            rows.values.removeAll { it.isTerminal && it.createdAtMs < cutoffMs }
        }

        override suspend fun counts(): Map<String, Int> = rows.values.groupingBy { it.state }.eachCount()

        override suspend fun failedCount(): Int =
            rows.values.count { it.lastError != null && it.state == QueueStage.PENDING }

        override suspend fun all(limit: Int) = rows.values.sortedByDescending { it.createdAtMs }.take(limit)

        override suspend fun clearError(contentHash: String) {
            rows[contentHash]?.let { rows[contentHash] = it.copy(lastError = null) }
        }

        override suspend fun clearTerminal() {
            rows.values.removeAll { it.isTerminal }
        }
    }

    private class ScriptedTransport : PhotoTransport {
        var remoteSize: Long? = null
        var markResult = true
        var markCalls = 0
        var calls = 0
        var rawUploads = 0
        var tusUploads = 0
        var chunksSent = 0
        var failuresLeft = 0
        var failure = StoreFailure(ErrorInfo(ErrorCodes.SERVER, retryable = true, action = "retry"))
        var onUpload: (String) -> Unit = {}

        override suspend fun objectSize(session: AuthSession, objectKey: String): Long? = remoteSize

        override suspend fun uploadRaw(
            session: AuthSession,
            objectKey: String,
            open: () -> InputStream,
            byteSize: Long,
            mimeType: String,
        ) {
            calls += 1
            onUpload(objectKey)
            failIfScripted()
            open().readBytes()
            rawUploads += 1
        }

        override suspend fun uploadResumable(
            session: AuthSession,
            objectKey: String,
            byteSize: Long,
            mimeType: String,
            chunkAt: (offset: Long, length: Long) -> ByteArray,
        ) {
            calls += 1
            onUpload(objectKey)
            failIfScripted()
            for (chunk in UploadPolicy.chunks(byteSize)) {
                chunkAt(chunk.offset, chunk.length)
                chunksSent += 1
            }
            tusUploads += 1
        }

        override suspend fun markUploaded(session: AuthSession, id: String): Boolean {
            markCalls += 1
            return markResult
        }

        private fun failIfScripted() {
            if (failuresLeft > 0) {
                failuresLeft -= 1
                throw failure
            }
        }
    }
}
