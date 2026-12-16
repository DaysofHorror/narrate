package uk.bedroomcodestudios.narrate

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: swipe down, tap to start or stop recording. */
class RecordTile : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        if (RecorderService.isRecording) {
            startService(Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_STOP))
            refresh()
            return
        }
        val open = Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_AUTO_START, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this, 0, open,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        } else {
            @Suppress("DEPRECATION") startActivityAndCollapse(open)
        }
    }

    private fun refresh() {
        val tile = qsTile ?: return
        if (RecorderService.isRecording) {
            tile.state = Tile.STATE_ACTIVE
            tile.label = "Stop recording"
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.label = "Narrate"
        }
        tile.updateTile()
    }
}
