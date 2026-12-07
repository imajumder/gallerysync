package com.galleriesync.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.galleriesync.ui.MainActivity

/**
 * Two notifications, both actionable: the cloud buffer filling up, and the
 * project being paused. Everything else is invisible on purpose - a toast per
 * photo would be worse than nothing.
 */
object Notifications {

    const val CHANNEL_ID = "sync"
    const val ID_QUOTA_WARNING = 1
    const val ID_QUOTA_PAUSED = 2

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return

        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Sync warnings",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "The cloud buffer is filling up or the project needs attention."
            },
        )
    }

    fun show(context: Context, id: Int, title: String, text: String) {
        ensureChannel(context)

        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification: Notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()

        // Best effort: on Android 13+ without POST_NOTIFICATIONS the system
        // drops it, and a missing notice must never fail a sync.
        runCatching {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(id, notification)
        }
    }

    fun cancel(context: Context, id: Int) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(id)
    }
}
