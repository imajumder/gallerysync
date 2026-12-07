package com.galleriesync.media

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore

/**
 * The content-URI trigger: any change under `MediaStore.Images` asks for a
 * sync. The observer is only a hint - the watermark decides what is actually
 * new - so duplicate callbacks cost nothing and a missed one is caught by the
 * periodic safety net.
 *
 * Saving one photo fires several callbacks. The first schedules a run a moment
 * later and the rest are dropped while it is pending, so a burst is one sync
 * request rather than a chain; the deadline is deliberately not pushed back by
 * later callbacks, or continuous camera use would postpone the run forever.
 */
class PhotoObserver(context: Context, private val onPhotoChanged: () -> Unit) {

    private val resolver = context.applicationContext.contentResolver
    private val handler = Handler(Looper.getMainLooper())
    private var registered = false
    private var scheduled = false

    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (scheduled) return
            scheduled = true
            handler.postDelayed(
                {
                    scheduled = false
                    onPhotoChanged()
                },
                DEBOUNCE_MS,
            )
        }
    }

    fun start() {
        if (registered) return
        resolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer)
        registered = true
    }

    fun stop() {
        if (!registered) return
        handler.removeCallbacksAndMessages(null)
        scheduled = false
        resolver.unregisterContentObserver(observer)
        registered = false
    }

    private companion object {
        /** Long enough to swallow one save's callbacks, short enough to stay under a minute. */
        const val DEBOUNCE_MS = 1_500L
    }
}
