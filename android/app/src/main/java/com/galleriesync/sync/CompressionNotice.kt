package com.galleriesync.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import com.galleriesync.ui.MainActivity
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The visible half of a multi-minute transcode: an ongoing notification with a
 * progress bar and a "Skip video" action. Skipping only sets a flag the
 * compressor checks - the original video in the gallery is never touched.
 */
object CompressionNotice {

    const val ACTION_SKIP = "com.galleriesync.SKIP_COMPRESSION"
    private const val CHANNEL_ID = "compression"
    private const val ID = 10

    val skipRequested = AtomicBoolean(false)

    fun show(context: Context, name: String) {
        val manager = manager(context)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Video compression", NotificationManager.IMPORTANCE_LOW),
            )
        }
        manager.notify(ID, builder(context, name, percent = 0, indeterminate = true).build())
    }

    fun progress(context: Context, name: String, percent: Int) {
        manager(context).notify(ID, builder(context, name, percent, indeterminate = false).build())
    }

    fun dismiss(context: Context) {
        manager(context).cancel(ID)
    }

    private fun manager(context: Context) =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun builder(
        context: Context,
        name: String,
        percent: Int,
        indeterminate: Boolean,
    ): Notification.Builder {
        val skip = PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION_SKIP).setPackage(context.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Compressing $name")
            .setContentText("Making it fit the 50 MB upload limit")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent, indeterminate)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel),
                    "Skip video",
                    skip,
                ).build(),
            )
    }
}

/** The notification's action: stops the transcode in progress, not the sync. */
class SkipCompressionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == CompressionNotice.ACTION_SKIP) {
            CompressionNotice.skipRequested.set(true)
        }
    }
}
