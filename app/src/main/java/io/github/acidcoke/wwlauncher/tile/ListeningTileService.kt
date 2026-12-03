package io.github.acidcoke.wwlauncher.tile

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.acidcoke.wwlauncher.graph
import io.github.acidcoke.wwlauncher.listening.ListeningStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Quick Settings tile: turn listening on/off without speech (plan §12.1). */
class ListeningTileService : TileService() {
    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s
        s.launch { graph.listening.status.collect { render(it) } }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        graph.listening.toggle()
    }

    private fun render(status: ListeningStatus) {
        val tile = qsTile ?: return
        tile.state = when (status) {
            is ListeningStatus.Listening, ListeningStatus.Starting -> Tile.STATE_ACTIVE
            is ListeningStatus.Paused -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when (status) {
                is ListeningStatus.Listening -> "Listening"
                is ListeningStatus.Paused -> "Paused"
                is ListeningStatus.Error -> "Stopped"
                ListeningStatus.Starting -> "Starting"
                ListeningStatus.Off -> "Off"
            }
        }
        tile.updateTile()
    }
}
