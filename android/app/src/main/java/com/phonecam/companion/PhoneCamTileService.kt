package com.phonecam.companion

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile reflecting live PhoneCam Companion state.
 * Stops the running service directly; opens MainActivity when starting so
 * Android 14/15 foreground camera/microphone service launch rules are respected.
 */
class PhoneCamTileService : TileService() {

    private val stateListener: (CompanionService.ServiceState) -> Unit = { state ->
        updateTile(state)
    }

    override fun onStartListening() {
        super.onStartListening()
        CompanionService.addListener(stateListener)
        updateTile(CompanionService.currentState)
    }

    override fun onStopListening() {
        CompanionService.removeListener(stateListener)
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val state = CompanionService.currentState
        if (state.running) {
            val stopIntent = Intent(this, CompanionService::class.java).apply {
                action = CompanionService.ACTION_STOP
            }
            try {
                startService(stopIntent)
            } catch (_: IllegalStateException) {
                stopService(Intent(this, CompanionService::class.java))
            }
            qsTile?.let { tile ->
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = getString(R.string.tile_state_off)
                tile.updateTile()
            }
        } else {
            val launchIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    REQUEST_LAUNCH_APP,
                    launchIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                startActivityAndCollapseLegacy(launchIntent)
            }
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun startActivityAndCollapseLegacy(intent: Intent) {
        startActivityAndCollapse(intent)
    }

    private fun updateTile(state: CompanionService.ServiceState) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.tile_label)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_notification)

        val subtitle = when {
            state.streaming && state.streamHeight > 0 ->
                getString(R.string.tile_state_live_res, state.streamHeight)
            state.streaming -> getString(R.string.tile_state_live)
            state.running -> getString(R.string.tile_state_listening)
            else -> getString(R.string.tile_state_off)
        }

        tile.state = if (state.running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = subtitle
        tile.contentDescription = "${getString(R.string.tile_label)}, $subtitle"
        tile.updateTile()
    }

    companion object {
        private const val REQUEST_LAUNCH_APP = 42101
    }
}
