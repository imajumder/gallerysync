package com.galleriesync.queue

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * The phone's mirror of the work it owes the server, plus the content URI of the
 * bytes still on this phone. The URI is the only device-specific column;
 * everything else is protocol state.
 */
@Entity(
    tableName = "queue_photos",
    indices = [Index(value = ["state"])],
)
data class QueueEntity(
    @PrimaryKey @ColumnInfo(name = "content_hash") val contentHash: String,
    @ColumnInfo(name = "object_key") val objectKey: String,
    @ColumnInfo(name = "uri") val uri: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "mime_type") val mimeType: String,
    @ColumnInfo(name = "byte_size") val byteSize: Long,
    @ColumnInfo(name = "captured_at_ms") val capturedAtMs: Long,
    @ColumnInfo(name = "state") val state: String,
    @ColumnInfo(name = "server_id") val serverId: String? = null,
    @ColumnInfo(name = "attempts") val attempts: Int = 0,
    @ColumnInfo(name = "last_error") val lastError: String? = null,
    @ColumnInfo(name = "skip_reason") val skipReason: String? = null,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
) {
    fun toDomain() = QueuedPhoto(
        contentHash = contentHash,
        objectKey = objectKey,
        uri = uri,
        displayName = displayName,
        mimeType = mimeType,
        byteSize = byteSize,
        capturedAtMs = capturedAtMs,
        state = state,
        serverId = serverId,
        attempts = attempts,
        lastError = lastError,
        skipReason = skipReason,
        createdAtMs = createdAtMs,
    )
}

data class StateCount(
    @ColumnInfo(name = "state") val state: String,
    @ColumnInfo(name = "total") val total: Int,
)

@Dao
interface QueueDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: QueueEntity): Long

    /**
     * The uploader's work list. Both conditions are required: the server row
     * exists and this phone knows its id. `state = 'pending'` alone would let a
     * local row be uploaded before §5.1.
     */
    @Query(
        "SELECT * FROM queue_photos WHERE state = 'pending' AND server_id IS NOT NULL " +
            "ORDER BY created_at_ms ASC LIMIT :limit",
    )
    suspend fun uploadable(limit: Int): List<QueueEntity>

    @Query(
        "SELECT * FROM queue_photos WHERE state = 'local' AND server_id IS NULL " +
            "ORDER BY created_at_ms ASC LIMIT :limit",
    )
    suspend fun localOnly(limit: Int): List<QueueEntity>

    @Query(
        "SELECT * FROM queue_photos WHERE state = 'uploaded' " +
            "ORDER BY created_at_ms ASC LIMIT :limit",
    )
    suspend fun uploaded(limit: Int): List<QueueEntity>

    @Query("SELECT * FROM queue_photos WHERE content_hash = :contentHash LIMIT 1")
    suspend fun byHash(contentHash: String): QueueEntity?

    @Query(
        "UPDATE queue_photos SET server_id = :serverId, state = 'pending' " +
            "WHERE content_hash = :contentHash AND state = 'local' AND server_id IS NULL",
    )
    suspend fun attachServerRow(contentHash: String, serverId: String): Int

    @Query("UPDATE queue_photos SET state = :to WHERE content_hash = :contentHash AND state = :from")
    suspend fun compareAndSet(contentHash: String, from: String, to: String): Int

    @Query(
        "UPDATE queue_photos SET attempts = attempts + 1, last_error = :code " +
            "WHERE content_hash = :contentHash",
    )
    suspend fun recordFailure(contentHash: String, code: String)

    @Query(
        "UPDATE queue_photos SET state = 'skipped', skip_reason = :reason, last_error = :reason " +
            "WHERE content_hash = :contentHash",
    )
    suspend fun markSkipped(contentHash: String, reason: String)

    // The error belonged to an earlier attempt; a synced row must not keep showing it.
    @Query("UPDATE queue_photos SET state = 'synced', last_error = NULL WHERE content_hash = :contentHash")
    suspend fun markSynced(contentHash: String)

    @Query("DELETE FROM queue_photos WHERE content_hash = :contentHash")
    suspend fun remove(contentHash: String)

    @Query("DELETE FROM queue_photos WHERE state IN ('synced', 'skipped') AND created_at_ms < :cutoffMs")
    suspend fun pruneTerminalBefore(cutoffMs: Long): Int

    @Query("SELECT state, COUNT(*) AS total FROM queue_photos GROUP BY state")
    suspend fun counts(): List<StateCount>

    /** Rows that were attempted and refused, so the status screen can say how many are stuck. */
    @Query("SELECT COUNT(*) FROM queue_photos WHERE last_error IS NOT NULL AND state = 'pending'")
    suspend fun failedCount(): Int

    @Query("SELECT * FROM queue_photos ORDER BY created_at_ms DESC LIMIT :limit")
    suspend fun all(limit: Int): List<QueueEntity>

    @Query("UPDATE queue_photos SET last_error = NULL WHERE content_hash = :contentHash")
    suspend fun clearError(contentHash: String)

    @Query("DELETE FROM queue_photos WHERE state IN ('synced', 'skipped')")
    suspend fun clearTerminal(): Int
}

@Database(entities = [QueueEntity::class], version = 1, exportSchema = false)
abstract class QueueDatabase : RoomDatabase() {
    abstract fun queue(): QueueDao

    companion object {
        @Volatile
        private var instance: QueueDatabase? = null

        fun get(context: Context): QueueDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    QueueDatabase::class.java,
                    "gallery-sync-queue.db",
                ).build().also { instance = it }
            }
    }
}

/** Room-backed [QueueStore]. Every state write is a compare-and-set. */
class RoomQueueStore(private val dao: QueueDao) : QueueStore {

    override suspend fun insert(photo: QueuedPhoto): Boolean = dao.insert(
        QueueEntity(
            contentHash = photo.contentHash,
            objectKey = photo.objectKey,
            uri = photo.uri,
            displayName = photo.displayName,
            mimeType = photo.mimeType,
            byteSize = photo.byteSize,
            capturedAtMs = photo.capturedAtMs,
            state = photo.state,
            serverId = photo.serverId,
            attempts = photo.attempts,
            lastError = photo.lastError,
            skipReason = photo.skipReason,
            createdAtMs = photo.createdAtMs,
        ),
    ) != -1L

    override suspend fun pending(limit: Int) = dao.uploadable(limit).map(QueueEntity::toDomain)

    override suspend fun localOnly(limit: Int) = dao.localOnly(limit).map(QueueEntity::toDomain)

    override suspend fun uploaded(limit: Int) = dao.uploaded(limit).map(QueueEntity::toDomain)

    override suspend fun findByHash(contentHash: String) = dao.byHash(contentHash)?.toDomain()

    override suspend fun attachServerRow(contentHash: String, serverId: String) =
        dao.attachServerRow(contentHash, serverId) > 0

    override suspend fun compareAndSet(contentHash: String, from: String, to: String) =
        dao.compareAndSet(contentHash, from, to) > 0

    override suspend fun recordFailure(contentHash: String, code: String) =
        dao.recordFailure(contentHash, code)

    override suspend fun markSkipped(contentHash: String, reason: String) =
        dao.markSkipped(contentHash, reason)

    override suspend fun markSynced(contentHash: String) = dao.markSynced(contentHash)

    override suspend fun remove(contentHash: String) = dao.remove(contentHash)

    override suspend fun pruneTerminalBefore(cutoffMs: Long) {
        dao.pruneTerminalBefore(cutoffMs)
    }

    override suspend fun counts(): Map<String, Int> = dao.counts().associate { it.state to it.total }

    override suspend fun failedCount(): Int = dao.failedCount()

    override suspend fun all(limit: Int) = dao.all(limit).map(QueueEntity::toDomain)

    override suspend fun clearError(contentHash: String) = dao.clearError(contentHash)

    override suspend fun clearTerminal() {
        dao.clearTerminal()
    }
}
