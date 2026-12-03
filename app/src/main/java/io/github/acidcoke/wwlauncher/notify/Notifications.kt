package io.github.acidcoke.wwlauncher.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.acidcoke.wwlauncher.R
import io.github.acidcoke.wwlauncher.launch.LaunchTarget
import io.github.acidcoke.wwlauncher.launch.LaunchTrampolineActivity
import io.github.acidcoke.wwlauncher.listening.ListenerService
import io.github.acidcoke.wwlauncher.listening.ListeningStatus
import io.github.acidcoke.wwlauncher.ui.MainActivity

class Notifications(private val context: Context) {
    private val nm = NotificationManagerCompat.from(context)

    fun createChannels() {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(CH_LISTENING, "Listening", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while wake words are active"
                    setShowBadge(false)
                },
                NotificationChannel(CH_ALERTS, "Problems", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Listening stopped, missing app, no app chosen"
                },
                NotificationChannel(CH_LAUNCH, "Opening apps", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Used to open an app when the app may not start it directly"
                    setSound(null, null)
                },
            ),
        )
    }

    private fun mainIntent(): PendingIntent = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(action: String, code: Int): PendingIntent = PendingIntent.getBroadcast(
        context, code, Intent(context, NotificationActionReceiver::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Starting a microphone service from a notification tap is allowed (user interaction). */
    private fun resumeIntent(): PendingIntent = PendingIntent.getForegroundService(
        context, 3, Intent(context, ListenerService::class.java).setAction(ListenerService.ACTION_START),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** The foreground-service notification. "Not me" appears for a while after a detection. */
    fun listening(status: ListeningStatus, recentDetection: String? = null): Notification {
        val title = when (status) {
            is ListeningStatus.Listening -> "Listening for ${status.wakeWords.joinToString(", ").ifEmpty { "wake words" }}"
            is ListeningStatus.Paused -> "Paused: ${status.reason}"
            is ListeningStatus.Error -> "Not listening: ${status.reason}"
            else -> "Wake words"
        }
        val text = recentDetection ?: when (status) {
            is ListeningStatus.Listening -> listOfNotNull(status.microphone, if (status.stopArmed) "say \"Stop\" to cancel" else null).joinToString(" · ")
            else -> null
        }
        val b = NotificationCompat.Builder(context, CH_LISTENING)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(mainIntent())
            .addAction(0, "Pause", action(NotificationActionReceiver.ACTION_PAUSE, 1))
        if (recentDetection != null) b.addAction(0, "Not me", action(NotificationActionReceiver.ACTION_NOT_ME, 2))
        return b.build()
    }

    fun updateListening(status: ListeningStatus, recentDetection: String? = null) = post(ID_LISTENING, listening(status, recentDetection))

    fun alert(title: String, text: String) = post(
        ID_ALERT,
        NotificationCompat.Builder(context, CH_ALERTS)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(mainIntent())
            .build(),
    )

    /** Fallback when listening cannot start on its own (no default-assistant role, Android 15 boot rules). */
    fun tapToResume(reason: String) = post(
        ID_RESUME,
        NotificationCompat.Builder(context, CH_ALERTS)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Tap to resume wake words")
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setAutoCancel(true)
            .setContentIntent(resumeIntent())
            .build(),
    )

    fun cancelResume() = nm.cancel(ID_RESUME)

    /**
     * Last-resort launch path: a full-screen intent opens the trampoline; where full-screen
     * intents are not allowed it becomes a heads-up notification the user can tap.
     */
    fun launchFallback(target: LaunchTarget, wakeScreen: Boolean) {
        val pi = PendingIntent.getActivity(
            context, 10, LaunchTrampolineActivity.intent(context, target, wakeScreen),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        post(
            ID_LAUNCH,
            NotificationCompat.Builder(context, CH_LAUNCH)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle("Open ${target.label}")
                .setContentText("Tap to open ${target.label}")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setTimeoutAfter(15_000)
                .build(),
        )
    }

    fun cancelLaunch() = nm.cancel(ID_LAUNCH)

    private fun post(id: Int, n: Notification) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED ||
            android.os.Build.VERSION.SDK_INT < 33
        ) {
            nm.notify(id, n)
        }
    }

    companion object {
        const val CH_LISTENING = "listening"
        const val CH_ALERTS = "alerts"
        const val CH_LAUNCH = "launch"
        const val ID_LISTENING = 1
        const val ID_ALERT = 2
        const val ID_RESUME = 3
        const val ID_LAUNCH = 4
    }
}
