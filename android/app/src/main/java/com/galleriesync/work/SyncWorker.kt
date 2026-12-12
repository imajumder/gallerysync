package com.galleriesync.work

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.galleriesync.GallerySyncApp
import com.galleriesync.core.AuthSession
import com.galleriesync.core.ErrorCodes
import com.galleriesync.core.MAX_BYTE_SIZE
import com.galleriesync.core.Mime
import com.galleriesync.core.NewPhoto
import com.galleriesync.core.Protocol
import com.galleriesync.core.ProtocolViolation
import com.galleriesync.core.StoreFailure
import com.galleriesync.data.ConnectionSettings
import com.galleriesync.data.RunLog
import com.galleriesync.data.Watermark
import com.galleriesync.media.AccessLevel
import com.galleriesync.media.MediaItem
import com.galleriesync.media.MediaScanner
import com.galleriesync.media.MediaStoreSource
import com.galleriesync.notify.Notifications
import com.galleriesync.queue.QueueStage
import com.galleriesync.queue.QueuedPhoto
import com.galleriesync.sync.SessionProvider
import com.galleriesync.sync.SupabaseApi
import com.galleriesync.sync.SupabasePhotoTransport
import com.galleriesync.sync.Uploader
import com.galleriesync.sync.VideoCompressionPolicy
import com.galleriesync.sync.VideoCompressor
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant

/**
 * One sync run, in two halves that are allowed to fail independently:
 *
 * 1. **Queue** - repair local rows without a server row, then find images newer
 *    than the watermark, hash them, insert them in the local stage and create
 *    the server row (§5.1). The row comes first, so no object exists without one.
 * 2. **Upload** - send the bytes for every queued row whose server row exists
 *    (§5.2) and mark it `uploaded` (§5.3).
 *
 * The order matters for duration, not correctness: a run with time for only
 * the first half still leaves the phone able to finish later - offline, after a
 * reboot, or after WorkManager throttles it. The upload half runs even when the
 * scan finds nothing, because that is exactly the interrupted case.
 */
class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    private val compressor by lazy { VideoCompressor(applicationContext) }

    private data class Outcome(
        val result: Result,
        val uploaded: Int = 0,
        val failed: Int = 0,
        val skipped: Int = 0,
        val code: String? = null,
        val retried: Boolean = false,
    )

    private enum class Capture { CAPTURED, SKIPPED, STOP }

    private data class CaptureStats(val skipped: Int = 0)

    override suspend fun doWork(): Result {
        val app = applicationContext as? GallerySyncApp
            ?: return Result.failure().also { Log.w(TAG, "not running inside GallerySyncApp") }
        val settings = app.credentials.load()
            ?: return Result.success().also { Log.i(TAG, "no project configured; nothing to do") }

        val source = MediaStoreSource(applicationContext)
        val access = source.accessLevel()
        if (access == AccessLevel.NONE) {
            return Result.success().also { Log.i(TAG, "no photo access; nothing to do") }
        }

        // Automatic runs respect the user's hold (pause or snooze) and the
        // battery floor. An explicit share or pick is always honoured.
        val explicit = inputData.getStringArray(SyncScheduling.KEY_SHARED_PATHS) != null
        if (!explicit) {
            if (app.setup.isHeld()) {
                return Result.success().also { Log.i(TAG, "sync is paused or snoozed") }
            }
            if (batteryPercent() < app.settings.load().batteryFloor) {
                return Result.success().also { Log.i(TAG, "battery below the floor") }
            }
        }

        Log.i(TAG, "run starting (photo access: $access)")

        val api = SupabaseApi(settings.projectUrl, settings.publishableKey)
        val outcome = try {
            runWithSession(api, settings, app, source)
        } catch (failure: StoreFailure) {
            Outcome(failure.toResult(), code = failure.info.code, retried = failure.info.retryable)
        } catch (io: IOException) {
            Outcome(Result.retry(), code = ErrorCodes.UNREACHABLE, retried = true)
        } catch (protocol: ProtocolViolation) {
            Outcome(Result.failure(), code = protocol.code)
        } finally {
            api.close()
        }

        app.runLog.record(
            RunLog.Entry(
                finishedAtMs = System.currentTimeMillis(),
                uploaded = outcome.uploaded,
                failed = outcome.failed,
                skipped = outcome.skipped,
                code = outcome.code,
                retried = outcome.retried,
            ),
        )
        Log.i(TAG, "run finished: ${outcome.result} ${outcome.uploaded} uploaded, ${outcome.failed} failed, code=${outcome.code}")
        return outcome.result
    }

    /**
     * §4: a 401 is retried once after a refresh. The run is idempotent, so
     * repeating it after the session is renewed is safe: rows are deduped by
     * hash, uploads re-check the object, and the watermark only moves forward.
     */
    private suspend fun runWithSession(
        api: SupabaseApi,
        settings: ConnectionSettings,
        app: GallerySyncApp,
        source: MediaStoreSource,
    ): Outcome {
        val provider = SessionProvider(api, settings, app.session)
        var session = provider.session()

        try {
            return runOnce(api, session, app, settings, source)
        } catch (failure: StoreFailure) {
            if (failure.info.code != ErrorCodes.AUTH_EXPIRED) throw failure
            session = provider.renewAfterUnauthorized()
            return runOnce(api, session, app, settings, source)
        }
    }

    private suspend fun runOnce(
        api: SupabaseApi,
        session: AuthSession,
        app: GallerySyncApp,
        settings: ConnectionSettings,
        source: MediaStoreSource,
    ): Outcome {
        var captureRetry = false
        var code: String? = null
        var stats = CaptureStats()

        try {
            stats = capturePhase(api, session, app, settings, source)
        } catch (failure: StoreFailure) {
            code = failure.info.code
            if (!failure.info.retryable) {
                return Outcome(failure.toResult(), code = code)
            }
            captureRetry = true
        }

        keepAliveIfDue(api, session, app)

        // The quota guard: the bucket is a buffer, and a laptop that has not
        // synced is the normal way it fills. Warn at 70 %, stop uploading at
        // 90 % so the space is left for what is already queued to drain.
        val usage = usagePhase(api, session, app)
        val quota = usage?.let(Quota::levelFor) ?: Quota.Level.OK
        val quotaPaused = quota == Quota.Level.PAUSE
        if (quotaPaused) {
            code = code ?: ErrorCodes.STORAGE_QUOTA
            Notifications.show(
                applicationContext,
                Notifications.ID_QUOTA_PAUSED,
                "Cloud buffer almost full",
                "${Quota.percent(usage!!)}% of the free 1 GB is used and uploads are paused. " +
                    "Open GallerySync on the laptop so it can download and clear them.",
                channel = Notifications.CHANNEL_QUOTA,
            )
        } else if (quota == Quota.Level.WARN) {
            Notifications.show(
                applicationContext,
                Notifications.ID_QUOTA_WARNING,
                "Cloud buffer is filling up",
                "${Quota.percent(usage!!)}% of the free 1 GB is used. The laptop has not synced in a while.",
                channel = Notifications.CHANNEL_QUOTA,
            )
        }

        val uploads = if (quotaPaused) {
            com.galleriesync.sync.UploadRun()
        } else {
            Uploader(
                transport = SupabasePhotoTransport(api),
                queue = app.queue,
                openStream = ::openStream,
                onUploaded = ::deleteTemporaryCopy,
            ).run(session)
        }

        // A row the laptop has purged is done here too: it leaves the counts
        // and, after the retention window, the table.
        reconcilePhase(api, session, app)

        val retry = captureRetry || uploads.retryLater
        return Outcome(
            result = if (retry) Result.retry() else Result.success(),
            uploaded = uploads.uploaded + uploads.alreadyPresent,
            failed = uploads.failed,
            skipped = stats.skipped,
            code = code,
            retried = retry,
        )
    }

    /** The producer half of §5: repair, then everything new since the watermark. */
    private suspend fun capturePhase(
        api: SupabaseApi,
        session: AuthSession,
        app: GallerySyncApp,
        settings: ConnectionSettings,
        source: MediaStoreSource,
    ): CaptureStats {
        // A row can be stuck in the local stage: the app died between insert and
        // §5.1, or the row was refused permanently. Repair it first, or it would
        // never get a server row and never upload.
        for (row in app.queue.localOnly(REPAIR_LIMIT)) {
            val created = createServerRow(api, session, settings, row) ?: continue
            app.queue.attachServerRow(row.contentHash, created)
        }

        // A cancelled transcode or a pruned row can leave a compressed copy behind.
        compressor.prune()
        pruneSharedCopies()

        // Shared or picked photos and videos: explicit intent, so neither the
        // folder policy nor the watermark applies - the user pointed at these.
        val sharedPaths = inputData.getStringArray(SyncScheduling.KEY_SHARED_PATHS).orEmpty()
        val sharedMimes = inputData.getStringArray(SyncScheduling.KEY_SHARED_MIMES).orEmpty()
        val sharedNames = inputData.getStringArray(SyncScheduling.KEY_SHARED_NAMES).orEmpty()
        val capturedAtMs = inputData.getLong(SyncScheduling.KEY_SHARED_CAPTURED, System.currentTimeMillis())

        sharedPaths.forEachIndexed { index, path ->
            val file = File(android.net.Uri.parse(path).path!!)
            if (!file.exists()) return@forEachIndexed

            capture(
                api, session, app, settings,
                MediaItem(
                    id = 0,
                    uri = path,
                    dateAddedSeconds = capturedAtMs / 1000,
                    displayName = sharedNames.getOrNull(index) ?: file.name,
                    mimeType = sharedMimes.getOrNull(index) ?: "image/jpeg",
                    sizeBytes = file.length(),
                ),
            )
        }

        val preferences = app.settings.load()
        var skipped = 0

        // First run: only media taken after setup syncs, unless backfill was
        // asked for. The watermark starts at the library's current end, so the
        // existing camera roll is not uploaded by surprise.
        val imageWatermark = app.watermark.get()
        if (!app.watermark.isInitialized() && !preferences.backfillBeforeSetup) {
            source.newest()?.let { app.watermark.set(it) }
        } else {
            skipped += captureBatch(
                api, session, app, settings,
                imageWatermark,
                source.images(imageWatermark, preferences),
            ) { app.watermark.set(it) }
        }

        // Videos are a separate table with a separate id space, hence their own
        // watermark; and video access is a separate permission on Android 13+.
        if (preferences.includeVideos && source.canReadVideos()) {
            val videoWatermark = app.watermark.getVideo()
            if (!app.watermark.isVideoInitialized() && !preferences.backfillBeforeSetup) {
                source.newestVideo()?.let { app.watermark.setVideo(it) }
            } else {
                skipped += captureBatch(
                    api, session, app, settings,
                    videoWatermark,
                    source.videos(videoWatermark, preferences),
                    byId = true,
                ) { app.watermark.setVideo(it) }
            }
        }

        return CaptureStats(skipped = skipped)
    }

    /**
     * One kind of media: take up to [ITEMS_PER_RUN] newer than the watermark,
     * queue them, and move the watermark only past what was handled. An item
     * that stopped the run is retried next time rather than dropped.
     */
    private suspend fun captureBatch(
        api: SupabaseApi,
        session: AuthSession,
        app: GallerySyncApp,
        settings: ConnectionSettings,
        watermark: Watermark,
        items: List<MediaItem>,
        byId: Boolean = false,
        saveWatermark: (Watermark) -> Unit,
    ): Int {
        val scan = MediaScanner.select(items, watermark, ITEMS_PER_RUN, byId = byId)
        if (scan.newItems.isEmpty()) return 0

        var lastDone: MediaItem? = null
        var skipped = 0

        for (item in scan.newItems) {
            when (capture(api, session, app, settings, item)) {
                Capture.CAPTURED -> lastDone = item
                Capture.SKIPPED -> {
                    skipped += 1
                    lastDone = item
                }
                Capture.STOP -> break
            }
        }

        lastDone?.let { saveWatermark(Watermark(it.dateAddedSeconds, it.id)) }
        return skipped
    }

    private suspend fun capture(
        api: SupabaseApi,
        session: AuthSession,
        app: GallerySyncApp,
        settings: ConnectionSettings,
        item: MediaItem,
    ): Capture {
        if (!Mime.isSupported(item.mimeType)) return Capture.SKIPPED

        val prepared = prepare(item) ?: return Capture.SKIPPED
        val digest = digestOf(prepared.uri) ?: return Capture.SKIPPED
        val known = app.queue.findByHash(digest.hash)
        if (known?.serverId != null) return Capture.CAPTURED
        if (known != null && known.isTerminal) return Capture.CAPTURED

        val objectKey = Protocol.objectKey(session.userId, digest.hash, prepared.mimeType)
        if (known == null) {
            app.queue.insert(
                QueuedPhoto(
                    contentHash = digest.hash,
                    objectKey = objectKey,
                    uri = prepared.uri,
                    displayName = item.displayName,
                    mimeType = prepared.mimeType,
                    byteSize = digest.byteSize,
                    capturedAtMs = item.dateAddedSeconds * 1000,
                    state = QueueStage.LOCAL,
                    createdAtMs = System.currentTimeMillis(),
                ),
            )
        }

        val local = known ?: app.queue.findByHash(digest.hash) ?: return Capture.STOP

        return try {
            val id = createServerRow(api, session, settings, local) ?: return Capture.STOP
            app.queue.attachServerRow(digest.hash, id)
            Capture.CAPTURED
        } catch (failure: StoreFailure) {
            app.queue.recordFailure(digest.hash, failure.info.code)
            if (failure.info.retryable) throw failure
            // A permanent refusal for one photo keeps its local row (so the
            // status screen can explain it) and must not block the queue.
            Capture.SKIPPED
        }
    }

    /** §5.1, or null when the row could not be confirmed. Duplicates resolve to the existing id. */
    private suspend fun createServerRow(
        api: SupabaseApi,
        session: AuthSession,
        settings: ConnectionSettings,
        row: QueuedPhoto,
    ): String? {
        val created = api.createRow(
            session,
            NewPhoto(
                contentHash = row.contentHash,
                byteSize = row.byteSize,
                mimeType = row.mimeType,
                objectKey = row.objectKey,
                originalFilename = row.displayName.take(200),
                capturedAt = Instant.ofEpochMilli(row.capturedAtMs).toString(),
                deviceId = settings.deviceId,
            ),
        )
        return created?.id ?: api.findByHash(session, row.contentHash)?.id
    }

    /**
     * Reads the bucket's usage and remembers it for the status screen. A
     * non-auth failure is not fatal: uploading matters more than the meter.
     */
    private suspend fun usagePhase(api: SupabaseApi, session: AuthSession, app: GallerySyncApp): Long? =
        try {
            api.usageBytes(session).also {
                app.setup.lastUsageBytes = it
                app.setup.lastUsageAtMs = System.currentTimeMillis()
            }
        } catch (failure: StoreFailure) {
            if (failure.info.code in AUTH_CODES) throw failure
            null
        }

    /**
     * Settles the local mirror against the server's tombstones: an `uploaded`
     * row the laptop has purged becomes `synced`, and terminal rows older than
     * the retention window are dropped. Bounded per run - this is hygiene, not
     * the sync itself.
     */
    private suspend fun reconcilePhase(api: SupabaseApi, session: AuthSession, app: GallerySyncApp) {
        val rows = app.queue.uploaded(RECONCILE_LIMIT)
        if (rows.isNotEmpty()) {
            val purged = api.purgedHashes(session, rows.map { it.contentHash })
            purged.forEach { app.queue.markSynced(it) }
        }

        app.queue.pruneTerminalBefore(System.currentTimeMillis() - TERMINAL_RETENTION_MS)
    }

    /** §5.10: one tiny query per 12 hours is enough to keep a Free project awake. */
    private suspend fun keepAliveIfDue(api: SupabaseApi, session: AuthSession, app: GallerySyncApp) {
        val now = System.currentTimeMillis()
        if (now - app.setup.lastKeepAliveMs < KEEP_ALIVE_INTERVAL_MS) return

        try {
            api.keepAlive(session)
            app.setup.lastKeepAliveMs = now
        } catch (failure: StoreFailure) {
            // Best effort: the run has real work to report, and a paused project
            // surfaces from the request that actually matters.
        }
    }

    /** What will actually be hashed and queued: the gallery item, or its compressed copy. */
    private data class Prepared(val uri: String, val mimeType: String)

    /**
     * A video that would not fit the upload ceiling is transcoded first, so the
     * queue row is created for the bytes that will really be sent (the row's
     * hash and key are immutable). Null means the item is skipped: too long to
     * compress, or the encoder failed.
     */
    private suspend fun prepare(item: MediaItem): Prepared? {
        if (!item.mimeType.startsWith("video/") || item.sizeBytes <= VideoCompressionPolicy.COMPRESS_ABOVE_BYTES) {
            return Prepared(item.uri, item.mimeType)
        }

        val metadata = compressor.metadata(item.uri) ?: return Prepared(item.uri, item.mimeType)
        return when (val decision = VideoCompressionPolicy.decide(
            item.sizeBytes, metadata.durationMs, metadata.width, metadata.height,
        )) {
            VideoCompressionPolicy.Decision.SendAsIs -> Prepared(item.uri, item.mimeType)
            VideoCompressionPolicy.Decision.Skip -> null
            is VideoCompressionPolicy.Decision.Compress -> {
                val output = compressor.compress(item.uri, decision.target, item.displayName) ?: return null
                Log.i(TAG, "compressed ${item.displayName} to ${output.length()} bytes")
                Prepared("file://${output.absolutePath}", "video/mp4")
            }
        }
    }

    /** The compressed copy exists only until its bytes are safely in the bucket. */
    private fun deleteTemporaryCopy(photo: QueuedPhoto) {
        if (!photo.uri.startsWith("file:")) return
        runCatching { File(android.net.Uri.parse(photo.uri).path!!).delete() }
    }

    /** Shared copies are cache too: anything unclaimed after a day is dropped. */
    private fun pruneSharedCopies() {
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        File(applicationContext.cacheDir, "shared").listFiles()
            ?.filter { it.lastModified() < cutoff }
            ?.forEach { it.delete() }
    }

    /** Streams the media once: the hash is the identity, so it must be of the exact bytes. */
    private fun digestOf(uri: String): Digest? {
        val stream = openStream(uri) ?: return null

        stream.use {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var total = 0L

            while (true) {
                val read = it.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_BYTE_SIZE) return null
                digest.update(buffer, 0, read)
            }

            if (total <= 0) return null
            val hex = buildString {
                for (byte in digest.digest()) append("%02x".format(byte))
            }
            return Digest(hex, total)
        }
    }

    private fun batteryPercent(): Int {
        val manager = applicationContext.getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
        return manager?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
    }

    private fun openStream(uri: String): InputStream? = runCatching {
        val parsed = android.net.Uri.parse(uri)
        // A compressed copy is a plain file in the cache, not a content URI.
        if (parsed.scheme == "file") {
            File(parsed.path!!).inputStream()
        } else {
            applicationContext.contentResolver.openInputStream(parsed)
        }
    }.getOrNull()

    private fun StoreFailure.toResult(): Result = when {
        info.code == ErrorCodes.AUTH_INVALID ||
            info.code == ErrorCodes.AUTH_MISSING ||
            info.code == ErrorCodes.CONFIG -> Result.failure()

        info.retryable -> Result.retry()
        else -> Result.failure()
    }

    private data class Digest(val hash: String, val byteSize: Long)

    private companion object {
        const val TAG = "GallerySync"
        const val ITEMS_PER_RUN = 20
        const val REPAIR_LIMIT = 10
        const val RECONCILE_LIMIT = 100
        const val KEEP_ALIVE_INTERVAL_MS = 12 * 60 * 60 * 1000L
        const val TERMINAL_RETENTION_MS = 30L * 24 * 60 * 60 * 1000

        val AUTH_CODES =
            setOf(ErrorCodes.AUTH_EXPIRED, ErrorCodes.AUTH_INVALID, ErrorCodes.AUTH_MISSING)
    }
}
