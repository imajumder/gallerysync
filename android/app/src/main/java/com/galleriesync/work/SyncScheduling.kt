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
import com.galleriesync.data.SyncPreferences
import java.util.concurrent.TimeUnit

object SyncScheduling {

    private const val UNIQUE_PERIODIC = "gallery-sync-periodic"
    private const val UNIQUE_NOW = "gallery-sync-now"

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
     * Called on a gallery change. APPEND_OR_REPLACE rather than KEEP: a photo
     * taken during a run is not in that run's scan, and dropping the request
     * would leave it to the 15-minute net - the difference between the
     * one-minute promise and a quarter of an hour.
     */
    fun runNow(context: Context, preferences: SyncPreferences) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints(preferences))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_NOW,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request,
        )
    }

    fun cancelAll(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_PERIODIC)
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NOW)
    }
}
