package io.github.acidcoke.wwlauncher.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat

/** Microphone settings (plan §14). */
data class CaptureConfig(
    val source: Source = Source.VOICE_RECOGNITION,
    /** [MicrophoneInfo.key] of the preferred input, or null for automatic. */
    val preferredDeviceKey: String? = null,
    val echoCancellation: EchoMode = EchoMode.AUTO,
    val noiseSuppression: Boolean = false,
) {
    /**
     * VOICE_RECOGNITION: unprocessed, tuned for recognisers, not privacy-sensitive (never
     * silences Voice Access). MIC: what HA uses. VOICE_COMMUNICATION is deliberately absent:
     * it is privacy-sensitive and would silence other apps (plan §14.2).
     */
    enum class Source(val audioSource: Int) {
        VOICE_RECOGNITION(MediaRecorder.AudioSource.VOICE_RECOGNITION),
        MIC(MediaRecorder.AudioSource.MIC),
    }

    enum class EchoMode { AUTO, ON, OFF }
}

/** What the capture is doing right now. */
sealed interface CaptureState {
    data object Stopped : CaptureState
    data object Starting : CaptureState

    data class Running(
        val device: MicrophoneInfo?,
        val deviceSampleRate: Int,
        val echoCancellation: Boolean,
        val noiseSuppression: Boolean,
        /** The preferred microphone is gone and the built-in one is used instead. */
        val usingFallback: Boolean,
    ) : CaptureState

    /** Another app has the microphone; we receive silence (plan §12.3: yield, never fight). */
    data class Silenced(val running: Running) : CaptureState

    data class Failed(val reason: String) : CaptureState
}

/**
 * Captures 16 kHz mono PCM16 on a dedicated thread and hands it over in 20 ms chunks.
 *
 * - Falls back to 48 / 44.1 kHz and resamples when 16 kHz is refused.
 * - Applies the preferred input with setPreferredDevice, follows plug/unplug, falls back
 *   to the built-in microphone and switches back (plan §14.1).
 * - Attaches AcousticEchoCanceler (and optionally NoiseSuppressor), and makes sure AGC is
 *   off: PCAN in the frontend does gain control already.
 * - Reports when the platform silences us because another app captures (Android 10+).
 */
class AudioCapture(
    context: Context,
    private val listener: Listener,
) {
    interface Listener {
        /** Called on the capture thread with [length] samples of 16 kHz mono audio. */
        fun onAudio(pcm: ShortArray, length: Int)
        fun onStateChanged(state: CaptureState)
    }

    private val context = context.applicationContext
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var config = CaptureConfig()
    @Volatile private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var record: AudioRecord? = null
    @Volatile private var runningState: CaptureState.Running? = null
    @Volatile private var silenced = false
    @Volatile var state: CaptureState = CaptureState.Stopped
        private set
    private var scoEnabled = false
    @Volatile private var recordingSince = Long.MAX_VALUE
    private val effects = mutableListOf<android.media.audiofx.AudioEffect>()

    /** False once stopped, or after giving up on repeated errors. */
    val isRunning: Boolean get() = running

    fun start(config: CaptureConfig) {
        stop()
        this.config = config
        running = true
        setState(CaptureState.Starting)
        thread = Thread({ loop() }, "wakeword-capture").apply { start() }
    }

    fun stop() {
        running = false
        thread?.let { t ->
            record?.let { r -> runCatching { r.stop() } }
            t.join(2000)
        }
        thread = null
        if (state !is CaptureState.Failed) setState(CaptureState.Stopped)
    }

    /** Applies a new preferred device / source without the caller restarting everything. */
    fun reconfigure(config: CaptureConfig) {
        if (!running) return
        val old = this.config
        if (old.source != config.source || old.echoCancellation != config.echoCancellation ||
            old.noiseSuppression != config.noiseSuppression
        ) {
            start(config)
        } else {
            this.config = config
            record?.let { applyPreferredDevice(it) }
        }
    }

    private fun setState(s: CaptureState) {
        state = s
        listener.onStateChanged(s)
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var failures = 0
        while (running) {
            val error = runOnce()
            if (!running) break
            if (error != null) {
                // A session that recorded for a while was healthy: start counting afresh.
                if (System.currentTimeMillis() - recordingSince > HEALTHY_MS) failures = 0
                recordingSince = Long.MAX_VALUE
                failures++
                Log.w(TAG, "capture failed ($failures): $error")
                setState(CaptureState.Failed(error))
                if (failures >= MAX_RETRIES) break
                try {
                    Thread.sleep(RETRY_DELAY_MS * failures)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        running = false
    }

    /** One recording session; returns an error message, or null when stopped normally. */
    @SuppressLint("MissingPermission")
    private fun runOnce(): String? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            running = false
            return "Microphone permission is not granted"
        }
        val cfg = config
        val (rec, rate) = openRecord(cfg) ?: return "The microphone could not be opened"
        record = rec
        val resampler = if (rate == SAMPLE_RATE) null else Resampler(rate, SAMPLE_RATE)
        attachEffects(rec, cfg)
        applyPreferredDevice(rec)
        val recordingCallback = registerRecordingCallback(rec)
        val deviceCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) { record?.let { applyPreferredDevice(it) } }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) { record?.let { applyPreferredDevice(it) } }
        }
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        try {
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) return "Recording did not start (microphone in use?)"
            recordingSince = System.currentTimeMillis()
            publishRunning(rec, rate)
            val chunk = rate * CHUNK_MS / 1000
            val buffer = ShortArray(chunk)
            while (running) {
                val n = rec.read(buffer, 0, chunk, AudioRecord.READ_BLOCKING)
                if (n < 0) return "Microphone read error $n"
                if (n == 0) continue
                if (resampler == null) {
                    listener.onAudio(buffer, n)
                } else {
                    val out = resampler.process(buffer, 0, n)
                    if (out.isNotEmpty()) listener.onAudio(out, out.size)
                }
            }
            return null
        } catch (e: Exception) {
            return e.message ?: e.javaClass.simpleName
        } finally {
            audioManager.unregisterAudioDeviceCallback(deviceCallback)
            recordingCallback?.let { audioManager.unregisterAudioRecordingCallback(it) }
            releaseEffects()
            runCatching { rec.stop() }
            rec.release()
            record = null
            runningState = null
            if (scoEnabled) {
                Microphones.disableSco(context)
                scoEnabled = false
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openRecord(cfg: CaptureConfig): Pair<AudioRecord, Int>? {
        for (rate in intArrayOf(SAMPLE_RATE, 48000, 44100)) {
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) continue
            val size = maxOf(min, rate * 2 / 2) // at least 0.5 s
            val rec = try {
                AudioRecord.Builder()
                    .setAudioSource(cfg.source.audioSource)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build(),
                    )
                    .setBufferSizeInBytes(size)
                    .build()
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord at $rate Hz failed", e)
                null
            }
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) return rec to rate
            rec?.release()
        }
        return null
    }

    private fun attachEffects(rec: AudioRecord, cfg: CaptureConfig) {
        val session = rec.audioSessionId
        val wantAec = when (cfg.echoCancellation) {
            CaptureConfig.EchoMode.OFF -> false
            CaptureConfig.EchoMode.ON, CaptureConfig.EchoMode.AUTO -> true
        }
        if (wantAec && AcousticEchoCanceler.isAvailable()) {
            AcousticEchoCanceler.create(session)?.let { it.enabled = true; effects += it }
        }
        if (cfg.noiseSuppression && NoiseSuppressor.isAvailable()) {
            NoiseSuppressor.create(session)?.let { it.enabled = true; effects += it }
        }
        if (AutomaticGainControl.isAvailable()) {
            AutomaticGainControl.create(session)?.let { it.enabled = false; effects += it }
        }
    }

    private fun releaseEffects() {
        effects.forEach { runCatching { it.release() } }
        effects.clear()
    }

    /** Applies (or re-applies after plug/unplug) the preferred input device. */
    private fun applyPreferredDevice(rec: AudioRecord) {
        val key = config.preferredDeviceKey
        val wanted = Microphones.find(context, key)
        val target = wanted ?: if (key != null) Microphones.builtIn(context) else null
        if (wanted != null && MicrophoneInfo.of(wanted).needsSco && !scoEnabled) {
            scoEnabled = Microphones.enableSco(context, wanted)
        } else if ((wanted == null || !MicrophoneInfo.of(wanted).needsSco) && scoEnabled) {
            Microphones.disableSco(context)
            scoEnabled = false
        }
        rec.preferredDevice = target
        if (state is CaptureState.Running || state is CaptureState.Silenced) publishRunning(rec, rec.sampleRate)
    }

    private fun publishRunning(rec: AudioRecord, rate: Int) {
        val routed = rec.routedDevice?.let { MicrophoneInfo.of(it) }
        val key = config.preferredDeviceKey
        val r = CaptureState.Running(
            device = routed,
            deviceSampleRate = rate,
            echoCancellation = effects.any { it is AcousticEchoCanceler && it.enabled },
            noiseSuppression = effects.any { it is NoiseSuppressor && it.enabled },
            usingFallback = key != null && Microphones.find(context, key) == null,
        )
        runningState = r
        setState(if (silenced) CaptureState.Silenced(r) else r)
    }

    private fun registerRecordingCallback(rec: AudioRecord): AudioManager.AudioRecordingCallback? {
        if (Build.VERSION.SDK_INT < 29) return null
        val session = rec.audioSessionId
        val cb = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                val mine = configs.firstOrNull { it.clientAudioSessionId == session } ?: return
                val nowSilenced = mine.isClientSilenced
                if (nowSilenced != silenced) {
                    silenced = nowSilenced
                    runningState?.let { setState(if (nowSilenced) CaptureState.Silenced(it) else it) }
                }
            }
        }
        audioManager.registerAudioRecordingCallback(cb, mainHandler)
        return cb
    }

    companion object {
        private const val TAG = "AudioCapture"
        const val SAMPLE_RATE = 16000
        const val CHUNK_MS = 20
        private const val MAX_RETRIES = 5
        private const val RETRY_DELAY_MS = 1000L
        private const val HEALTHY_MS = 60_000L
    }
}
