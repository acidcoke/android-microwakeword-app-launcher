package io.github.acidcoke.wwlauncher.feedback

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import io.github.acidcoke.wwlauncher.data.AppSettings
import java.util.Locale

/**
 * Feedback channels, each switchable on its own (plan §12.4): a sound, vibration, a spoken
 * confirmation and a visual flash (camera torch). Also the audio ducking used while the
 * "Stop" window is open (plan §14.2).
 */
class Feedback(context: Context) {
    private val context = context.applicationContext
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: String? = null

    fun detected(s: AppSettings, appLabel: String?) {
        if (s.feedbackSound) tone(ToneGenerator.TONE_PROP_ACK)
        if (s.feedbackVibration) vibrate(longArrayOf(0, 40))
        if (s.feedbackSpeech && appLabel != null) speak("Opening $appLabel")
        if (s.feedbackFlash) flash(1)
    }

    fun cancelled(s: AppSettings, message: String = "Cancelled") {
        if (s.feedbackSound) tone(ToneGenerator.TONE_PROP_NACK)
        if (s.feedbackVibration) vibrate(longArrayOf(0, 40, 80, 40))
        if (s.feedbackSpeech) speak(message)
        if (s.feedbackFlash) flash(2)
    }

    /**
     * A detection the reject set or the verifier suppressed. Silent unless the user asked for a
     * notice (plan §12.4): feedback only follows the final verdict, so a false wake from the TV is
     * not felt. The Voice Incubator raised its cutoffs because refused wakes still lit the ring.
     */
    fun rejected(s: AppSettings) {
        if (s.feedbackOnRejection && s.feedbackVibration) vibrate(longArrayOf(0, 15))
    }

    /** Listening stopped for a reason the user must know about (plan §12.1): every enabled channel. */
    fun listeningStopped(s: AppSettings, reason: String) {
        if (s.feedbackSound) tone(ToneGenerator.TONE_SUP_ERROR)
        if (s.feedbackVibration) vibrate(longArrayOf(0, 200, 100, 200))
        if (s.feedbackSpeech) speak("Wake words stopped. $reason")
        if (s.feedbackFlash) flash(3)
    }

    fun say(s: AppSettings, text: String) {
        if (s.feedbackSpeech) speak(text)
    }

    /** Requests transient ducking focus; pass the result to [unduck]. */
    fun duck(): AudioFocusRequest? {
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener { }
            .build()
        return if (audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) req else null
    }

    fun unduck(req: AudioFocusRequest?) {
        req?.let { audioManager.abandonAudioFocusRequest(it) }
    }

    private fun tone(type: Int) {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
            tg.startTone(type, 150)
            handler.postDelayed({ tg.release() }, 400)
        }
    }

    private fun vibrate(pattern: LongArray) {
        val v = if (Build.VERSION.SDK_INT >= 31) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)
        } ?: return
        if (v.hasVibrator()) v.vibrate(VibrationEffect.createWaveform(pattern, -1))
    }

    private fun speak(text: String) {
        handler.post {
            val engine = tts
            if (engine == null) {
                pendingSpeech = text
                tts = TextToSpeech(context) { status ->
                    ttsReady = status == TextToSpeech.SUCCESS
                    if (ttsReady) {
                        tts?.language = Locale.getDefault()
                        tts?.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        pendingSpeech?.let { tts?.speak(it, TextToSpeech.QUEUE_FLUSH, null, "fb") }
                    }
                    pendingSpeech = null
                }
            } else if (ttsReady) {
                engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "fb")
            } else {
                pendingSpeech = text
            }
        }
    }

    private fun flash(times: Int) {
        val cm = context.getSystemService(CameraManager::class.java) ?: return
        val id = runCatching {
            cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
        }.getOrNull() ?: return
        for (i in 0 until times) {
            handler.postDelayed({ runCatching { cm.setTorchMode(id, true) } }, i * 300L)
            handler.postDelayed({ runCatching { cm.setTorchMode(id, false) } }, i * 300L + 150)
        }
    }
}
