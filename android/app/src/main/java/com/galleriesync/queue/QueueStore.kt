package com.galleriesync.queue

/**
 * Where a queued photo is, from this phone's point of view.
 *
 * [LOCAL], [PENDING] and [UPLOADED] mirror the work still owed to the cloud.
 * [SYNCED] and [SKIPPED] are terminal local states: the first is set when the
 * server tombstone is seen (the laptop has the photo), the second when the
 * photo will never be sent (too large, unsupported, gone from the gallery).
 *
 * The local stage is separate on purpose: a row without a server id must never
 * reach the uploader (I5: the row exists before the bytes), and a distinct
 * state is the only version of that rule a crash cannot lose.
 */
object QueueStage {
    /** On this phone only. No server row, so nothing can be uploaded or marked. */
    const val LOCAL = "local"

    /** The server row exists and the bytes are not up yet. The uploader's input. */
    const val PENDING = "pending"

    /** The object exists at `object_key`; the consumer takes it from here. */
    const val UPLOADED = "uploaded"

    /** The server row is a tombstone: the laptop verified and purged it. */
    const val SYNCED = "synced"

    /** Permanently not sendable; `skipReason` says why. */
    const val SKIPPED = "skipped"
}

/**
 * One photo this phone is responsible for. `serverId` is null until §5.1 has
 * created the row, so "row exists" and "bytes uploaded" stay separable.
 */
data class QueuedPhoto(
    val contentHash: String,
    val objectKey: String,
    val uri: String,
    val displayName: String,
    val mimeType: String,
    val byteSize: Long,
    val capturedAtMs: Long,
    val state: String,
    val serverId: String? = null,
    val attempts: Int = 0,
    val lastError: String? = null,
    val skipReason: String? = null,
    val createdAtMs: Long = 0,
) {
    /** Both halves must be true: the protocol says pending, and we know the row id (§5.3). */
    val isUploadable: Boolean
        get() = state == QueueStage.PENDING && !serverId.isNullOrBlank()

    val isTerminal: Boolean
        get() = state == QueueStage.SYNCED || state == QueueStage.SKIPPED
}

/**
 * The durable queue. The interface exists so the uploader can be tested against
 * an in-memory implementation and the storage layer can change without touching
 * the sync logic.
 */
interface QueueStore {
    /** True when the row was new; false when this hash was already queued. */
    suspend fun insert(photo: QueuedPhoto): Boolean

    /** Rows the uploader may take: server row present, bytes not up, oldest first. */
    suspend fun pending(limit: Int): List<QueuedPhoto>

    /** The local stage: photos whose server row has not been created yet. */
    suspend fun localOnly(limit: Int): List<QueuedPhoto>

    /** Rows waiting for the laptop, oldest first; used for tombstone reconciliation. */
    suspend fun uploaded(limit: Int): List<QueuedPhoto>

    suspend fun findByHash(contentHash: String): QueuedPhoto?

    /**
     * §5.1 succeeded: give the row its id and move it local → pending in one
     * write, so there is no moment where a row is pending without an id.
     * False when the row had already left the local stage (duplicate attempt).
     */
    suspend fun attachServerRow(contentHash: String, serverId: String): Boolean

    /** Compare-and-set: only a row still in [from] moves. */
    suspend fun compareAndSet(contentHash: String, from: String, to: String): Boolean

    suspend fun recordFailure(contentHash: String, code: String)

    suspend fun markSkipped(contentHash: String, reason: String)

    suspend fun markSynced(contentHash: String)

    /** Forgets one row; the gallery original is untouched and the watermark stays past it. */
    suspend fun remove(contentHash: String)

    /** Drops terminal rows older than the cutoff. */
    suspend fun pruneTerminalBefore(cutoffMs: Long)

    suspend fun counts(): Map<String, Int>

    /** Rows that were attempted and refused; they stay pending so a later run can retry. */
    suspend fun failedCount(): Int

    /** Everything in the queue, newest first, for the queue manager. */
    suspend fun all(limit: Int = 200): List<QueuedPhoto>

    /** Clears a row's error so the next run tries it again from a clean state. */
    suspend fun clearError(contentHash: String)

    /** Drops finished rows (synced or skipped); the originals stay in the gallery. */
    suspend fun clearTerminal()
}
