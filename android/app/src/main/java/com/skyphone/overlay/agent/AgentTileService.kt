package com.skyphone.overlay.agent

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile so the user can trigger voice control from anywhere in one swipe + tap. */
class AgentTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (AgentService.state.value.running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (AgentService.state.value.running) {
            AgentService.start(this, AgentService.ACTION_STOP_TASK)
        } else {
            AgentService.start(this, AgentService.ACTION_VOICE)
        }
    }
}
