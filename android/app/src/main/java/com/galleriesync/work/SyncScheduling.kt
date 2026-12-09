package com.galleriesync.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.galleriesync.data.SyncPreferences
import java.util.concurrent.TimeUnit

object SyncScheduling {

    private const val UNIQUE_PERIODIC = "gallery-sync-periodic"
    private const val UNIQUE_NOW = "gallery-sync-now"
    private const val UNIQUE_SHARED = "gallery-sync-shared"

    const val KEY_SHARED_PATHS = "shared_paths"
    const val KEY_SHARED_MIMES = "shared_mimes"
    const val KEY_SHARED_NAMES = "shared_names"
    const val KEY_SHARED_CAPTURED = "shared_captured"

    /**
     * The brief's conditions: a network is always needed; "Wi-Fi only" maps to
     * UNMETERED (which also allows Ethernet), and charging is opt-in. "Battery
     * not low" is always on - a sync is never worth running the phone flat.
     */
    fun constraints(preferences: SyncPreferences): Constraints = Constraints.Builder()
        .setRequiredNetworkType(if (preferences.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresBatteryNotLow(true)
        .setRequiresCharging(preferences.onlyWhileCharging)
        .build()

    /**
     * The safety net. WorkManager refuses a period under 15 minutes, which is
     * why the content observer is the fast path and this is the one that
     * survives a killed process.
     */
    fun schedulePeriodic(context: Context, preferences: SyncPreferences) {
        val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints(preferences))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        // UPDATE, not KEEP: when the user turns "Wi-Fi only" off, the already
        // enqueued work must get the new constraint rather than keep the old one.
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            UNIQUE_PERIODIC,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    /**
     * Called on a gallery change and by "Sync now".
     *
     * REPLACE, not APPEND_OR_REPLACE and not KEEP. There is exactly one
     * one-time sync, carrying the constraints of the moment: KEEP would leave a
     * request stuck on stale constraints (a work enqueued while "Wi-Fi only"
     * was on waits for Wi-Fi even after the setting is turned off), and APPEND
     * grows an unbounded chain - each new work waits for the previous one, and
     * a chain that stalls holds every later request behind it.
     *
     * Cancelling an in-flight run is safe: the worker is idempotent, and what
     * it already uploaded is marked on the server.
     */
    fun runNow(context: Context, preferences: SyncPreferences) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints(preferences))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_NOW,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    /**
     * A photo or video shared into the app: the user pointed at one exact item,
     * so it is queued regardless of folder policy or watermark.
     */
    fun runShared(
        context: Context,
        preferences: SyncPreferences,
        items: List<SharedIntake.Item>,
        capturedAtMs: Long = System.currentTimeMillis(),
    ) {
        if (items.isEmpty()) return

        val data = workDataOf(
            KEY_SHARED_PATHS to items.map { it.path }.toTypedArray(),
            KEY_SHARED_MIMES to items.map { it.mimeType }.toTypedArray(),
            KEY_SHARED_NAMES to items.map { it.name }.toTypedArray(),
            KEY_SHARED_CAPTURED to capturedAtMs,
        )

        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints(preferences))
            .setInputData(data)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_SHARED,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    fun cancelAll(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_PERIODIC)
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NOW)
    }
}
