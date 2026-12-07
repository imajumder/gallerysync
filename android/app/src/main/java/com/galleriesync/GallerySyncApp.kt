package com.galleriesync

import android.app.Application

/** Process-wide wiring. WorkManager can start this without any activity, so the
 *  stores the worker needs are created here rather than in a screen. */
class GallerySyncApp : Application()
