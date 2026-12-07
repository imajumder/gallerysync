package com.galleriesync

import android.app.Application
import com.galleriesync.data.CredentialStore
import com.galleriesync.data.RunLog
import com.galleriesync.data.SessionStore
import com.galleriesync.data.SetupStore
import com.galleriesync.data.SettingsStore
import com.galleriesync.data.WatermarkStore
import com.galleriesync.media.AccessLevel
import com.galleriesync.media.MediaStoreSource
import com.galleriesync.media.PhotoObserver
import com.galleriesync.queue.QueueDatabase
import com.galleriesync.queue.QueueStore
import com.galleriesync.queue.RoomQueueStore
import com.galleriesync.work.SyncScheduling

/**
 * Process-wide wiring. WorkManager can start this without any activity, so
 * everything the worker needs is created here rather than in a screen.
 */
class GallerySyncApp : Application() {

    lateinit var queue: QueueStore
        private set

    lateinit var credentials: CredentialStore
        private set

    lateinit var session: SessionStore
        private set

    lateinit var watermark: WatermarkStore
        private set

    lateinit var runLog: RunLog
        private set

    lateinit var setup: SetupStore
        private set

    lateinit var settings: SettingsStore
        private set

    private var observer: PhotoObserver? = null

    override fun onCreate() {
        super.onCreate()

        queue = RoomQueueStore(QueueDatabase.get(this).queue())
        credentials = CredentialStore(this)
        session = SessionStore(this)
        watermark = WatermarkStore(this)
        runLog = RunLog(this)
        setup = SetupStore(this)
        settings = SettingsStore(this)

        startSyncIfReady()
    }

    /**
     * Starts the trigger only when there is something to trigger: a configured
     * project and a library the app may read. Called at start-up and again after
     * the setup screens, so granting access starts syncing without a restart.
     */
    fun startSyncIfReady(): Boolean {
        if (credentials.load()?.isComplete != true) return false
        if (MediaStoreSource(this).accessLevel() == AccessLevel.NONE) return false

        val preferences = settings.load()
        SyncScheduling.schedulePeriodic(this, preferences)

        if (observer == null) {
            observer = PhotoObserver(this) { SyncScheduling.runNow(this, settings.load()) }
                .also { it.start() }
        }
        return true
    }

    /** Used when the project changes: the old project's session and watermark are meaningless. */
    fun forgetProject() {
        observer?.stop()
        observer = null
        session.clear()
        watermark.clear()
    }
}
