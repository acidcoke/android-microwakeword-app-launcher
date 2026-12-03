package io.github.acidcoke.wwlauncher.listening

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import io.github.acidcoke.wwlauncher.graph
import io.github.acidcoke.wwlauncher.notify.Notifications

/**
 * Foreground service (type microphone) that hosts listening when the app is not the
 * default assistant. Android 14+ only allows starting it while the app is visible or from
 * a user action (notification, tile), so after a reboot the user gets a "tap to resume"
 * notification instead (plan §5).
 */
class ListenerService : Service(), ListeningHost {

    override val service: Service get() = this
    override val isAssistant: Boolean get() = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService() requires startForeground() within a few seconds, always.
        if (!goForeground(graph.notifications.listening(ListeningStatus.Starting))) {
            graph.listening.onHostRefused("Android did not allow listening to start in the background.")
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                graph.listening.detachHost(this)
                stopSelf()
            }
            else -> graph.listening.attachHost(this)
        }
        return START_STICKY
    }

    override fun goForeground(notification: Notification): Boolean = try {
        ServiceCompat.startForeground(
            this, Notifications.ID_LISTENING, notification,
            if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
        )
        true
    } catch (e: Exception) {
        Log.w(TAG, "startForeground failed", e)
        false
    }

    override fun leaveForeground() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        graph.listening.detachHost(this)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ListenerService"
        const val ACTION_START = "io.github.acidcoke.wwlauncher.START"
        const val ACTION_STOP = "io.github.acidcoke.wwlauncher.STOP"
    }
}
