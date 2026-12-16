package dev.valnook.app.capture

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import dev.valnook.app.R

/**
 * "Bill from screen" in Quick Settings. It does one thing when tapped and has nothing to turn on, so it never looks
 * on. A locked phone asks to be unlocked first: there is no page below to take a picture of.
 */
class CaptureTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.state = Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun(::open) else open()
    }

    // The older call is the only one before Android 14, which refuses it.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun open() {
        val intent = CaptureActivity.intent(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        else @Suppress("DEPRECATION") startActivityAndCollapse(intent)
    }
}

/** Has the system ask whether to add the tile, and says how to add it by hand when it cannot. [context] is the page's. */
internal fun requestCaptureTile(context: Context) {
    context.getSystemService(StatusBarManager::class.java).requestAddTileService(
        ComponentName(context, CaptureTileService::class.java), context.getString(R.string.capture_tile),
        Icon.createWithResource(context, R.drawable.ic_tile_capture), context.mainExecutor) { result ->
        val message = when (result) {
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> R.string.capture_tile_added
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> R.string.capture_tile_there
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> null
            else -> R.string.capture_tile_by_hand
        }
        if (message != null) Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }
}
