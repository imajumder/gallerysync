package com.galleriesync.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.galleriesync.ui.MainActivity

/**
 * Notifications split by purpose, so the user can silence one without losing
 * the others in the system settings: the cloud buffer and the project's health
 * are their own channels, and the compression progress is deliberately low
 * importance (silent).
 */
object Notifications {

    const val CHANNEL_QUOTA = "quota"
    const val CHANNEL_ERRORS = "errors"

    const val ID_QUOTA_WARNING = 1
    const val ID_QUOTA_PAUSED = 2

    fun show(
        context: Context,
        id: Int,
        title: String,
        text: String,
        channel: String = CHANNEL_ERRORS,
    ) {
        ensureChannel(context, channel)

        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification: Notification = Notification.Builder(context, channel)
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

    private fun ensureChannel(context: Context, id: String) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(id) != null) return

        val (name, importance) = when (id) {
            CHANNEL_QUOTA -> "Cloud buffer" to NotificationManager.IMPORTANCE_DEFAULT
            else -> "Sync problems" to NotificationManager.IMPORTANCE_DEFAULT
        }

        manager.createNotificationChannel(NotificationChannel(id, name, importance))
    }
}
