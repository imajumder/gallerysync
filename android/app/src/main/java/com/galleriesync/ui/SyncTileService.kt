package com.galleriesync.ui

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.galleriesync.GallerySyncApp
import com.galleriesync.work.SyncScheduling

/**
 * The Quick Settings tile: one tap to sync, or to resume when the user has
 * paused or snoozed. It never starts a long-lived service - it just hands work
 * to WorkManager, like the app does.
 */
class SyncTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()

        val app = application as GallerySyncApp
        qsTile?.apply {
            state = if (app.setup.isHeld()) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            label = "GallerySync"
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()

        val app = application as GallerySyncApp
        if (app.setup.isHeld()) {
            app.setup.paused = false
            app.setup.snoozedUntilMs = 0
        } else {
            SyncScheduling.runNow(this, app.settings.load())
        }

        qsTile?.apply {
            state = if (app.setup.isHeld()) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            updateTile()
        }
    }
}
