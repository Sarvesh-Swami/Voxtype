package app.speaker.dictate

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile "Take a note": starts a voice note, or saves the one in progress. If VoxType's service isn't
 * running, it opens the Notes screen and starts the note from there (Android 14+ only lets the microphone service
 * start from the foreground).
 */
class NoteTileService : TileService() {

    companion object {
        fun requestUpdate(ctx: Context) {
            runCatching { requestListeningState(ctx, ComponentName(ctx, NoteTileService::class.java)) }
        }
    }

    override fun onStartListening() {
        val tile = qsTile ?: return
        tile.state = if (BubbleService.noteActive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (BubbleService.noteActive) "Save note" else "Take a note"
        tile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        android.util.Log.i("Speaker.tile", "Note tile tapped (service=${BubbleService.isRunning} note=${BubbleService.noteActive})")
        if (BubbleService.isRunning) {
            val action = if (BubbleService.noteActive) BubbleService.ACTION_NOTE_SAVE else BubbleService.ACTION_NOTE
            startService(Intent(this, BubbleService::class.java).setAction(action))
            return
        }
        val intent = Intent(this, NotesActivity::class.java)
            .putExtra(NotesActivity.EXTRA_TAKE_NOTE, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 7, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
