package io.github.acidcoke.wwlauncher.assistant

import android.app.Notification
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.app.role.RoleManager
import android.util.Log
import androidx.core.app.ServiceCompat
import io.github.acidcoke.wwlauncher.graph
import io.github.acidcoke.wwlauncher.launch.LaunchTarget
import io.github.acidcoke.wwlauncher.launch.LaunchTrampolineActivity
import io.github.acidcoke.wwlauncher.listening.ListeningHost
import io.github.acidcoke.wwlauncher.notify.Notifications
import io.github.acidcoke.wwlauncher.ui.MainActivity

/**
 * The default-assistant path (plan §5, as the Home Assistant app does it): the system binds
 * this service by itself after boot and unlock, keeps it alive, and lets it open a session
 * (showSession) from the background, which is how detections open apps.
 */
class AssistantService : VoiceInteractionService(), ListeningHost {

    override val service: Service get() = this
    override val isAssistant: Boolean get() = true

    override fun onReady() {
        super.onReady()
        instance = this
        graph.listening.onAssistantReady(this)
    }

    override fun onShutdown() {
        graph.listening.onAssistantGone(this)
        instance = null
        super.onShutdown()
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
    }

    companion object {
        private const val TAG = "AssistantService"
        const val ARG_WAKE = "wake_screen"

        @Volatile
        var instance: AssistantService? = null
            private set

        /** Opens [target] through an assistant session. False when we are not the active assistant. */
        fun launch(target: LaunchTarget, wakeScreen: Boolean): Boolean {
            val s = instance ?: return false
            return try {
                s.showSession(target.toBundle().apply { putBoolean(ARG_WAKE, wakeScreen) }, 0)
                true
            } catch (e: Exception) {
                Log.w(TAG, "showSession failed", e)
                false
            }
        }

        /** Whether this app holds the default digital assistant role. */
        fun isDefaultAssistant(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= 29) {
                val rm = context.getSystemService(RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) return rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)
            }
            val current = Settings.Secure.getString(context.contentResolver, "voice_interaction_service") ?: return false
            return ComponentName.unflattenFromString(current)?.packageName == context.packageName
        }

        /** The assistant role cannot be requested with a dialog: send the user to the settings page. */
        fun roleSettingsIntent(): Intent = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun defaultAppsSettingsIntent(): Intent = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

class AssistantSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AssistantSession(this)
}

/**
 * An invisible session. Started by a detection it opens the trampoline (which deals with
 * the lock screen and starts the app); started by the user (long-press home / assist
 * gesture) it opens this app.
 */
class AssistantSession(context: Context) : VoiceInteractionSession(context) {

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 29) setUiEnabled(false)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val target = LaunchTarget.from(args)
        val intent = if (target != null) {
            LaunchTrampolineActivity.intent(context, target, args?.getBoolean(AssistantService.ARG_WAKE, true) ?: true)
        } else {
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startAssistantActivity(intent)
        } catch (e: Exception) {
            Log.w("AssistantSession", "startAssistantActivity failed, trying startActivity", e)
            runCatching { context.startActivity(intent) }
        }
        hide()
    }
}

/** Required by the voice-interaction declaration; this app does no speech-to-text. */
class AssistantRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        runCatching { listener?.error(SpeechRecognizer.ERROR_CLIENT) }
    }

    override fun onCancel(listener: Callback?) {}
    override fun onStopListening(listener: Callback?) {}
}
