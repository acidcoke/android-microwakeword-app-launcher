package io.github.acidcoke.wwlauncher.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.acidcoke.wwlauncher.graph
import kotlinx.coroutines.launch

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val graph = context.graph
        val pending = goAsync()
        graph.scope.launch {
            try {
                when (intent.action) {
                    ACTION_PAUSE -> graph.listening.stop()
                    ACTION_NOT_ME -> graph.listening.notMe()
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_PAUSE = "io.github.acidcoke.wwlauncher.PAUSE"
        const val ACTION_NOT_ME = "io.github.acidcoke.wwlauncher.NOT_ME"
    }
}
