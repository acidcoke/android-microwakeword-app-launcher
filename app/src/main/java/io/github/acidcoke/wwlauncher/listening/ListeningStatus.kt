package io.github.acidcoke.wwlauncher.listening

import android.app.Notification
import android.app.Service

/** What the user sees in the status card, the notification and the tile. */
sealed interface ListeningStatus {
    data object Off : ListeningStatus
    data object Starting : ListeningStatus

    data class Listening(
        val wakeWords: List<String>,
        val microphone: String?,
        val echoCancellation: Boolean,
        /** The "Stop" model is running (a launch can be cancelled by voice right now). */
        val stopArmed: Boolean,
        val usingFallbackMicrophone: Boolean = false,
        /** [io.github.acidcoke.wwlauncher.audio.MicrophoneInfo.key] of the mic in use, for its fixed gain (plan §14.1). */
        val microphoneKey: String? = null,
        /** Problems that do not stop listening (a model failed to load, speech check unavailable). */
        val warnings: List<String> = emptyList(),
    ) : ListeningStatus

    data class Paused(val reason: String) : ListeningStatus

    data class Error(val reason: String, val needsTap: Boolean = false) : ListeningStatus
}

/** A service that can hold the microphone in the foreground: the assistant service or [ListenerService]. */
interface ListeningHost {
    val service: Service
    val isAssistant: Boolean
    fun goForeground(notification: Notification): Boolean
    fun leaveForeground()
}
