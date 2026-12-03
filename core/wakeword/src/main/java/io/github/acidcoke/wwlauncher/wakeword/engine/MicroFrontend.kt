package io.github.acidcoke.wwlauncher.wakeword.engine

import io.github.acidcoke.wwlauncher.wakeword.FeatureMatrix
import java.io.Closeable

/**
 * The TFLite Micro audio frontend with ESPHome's microWakeWord settings: 30 ms window,
 * 10 ms step, 40 channels, noise reduction, PCAN and log scale. Output values are the raw
 * uint16 features (stored in a ShortArray, read them with `toInt() and 0xFFFF`).
 *
 * Not thread-safe.
 */
class MicroFrontend(val stepMs: Int = DEFAULT_STEP_MS) : Closeable {
    private var handle: Long = NativeEngine.frontendCreate(stepMs)

    init {
        check(handle != 0L) { "Could not create the audio frontend" }
    }

    /**
     * Consumes [length] samples (16 kHz mono PCM16) and writes every completed feature frame
     * to [out], 40 values per frame. Returns the number of frames produced (frames that do
     * not fit in [out] are dropped).
     */
    fun process(
        samples: ShortArray,
        offset: Int = 0,
        length: Int = samples.size - offset,
        out: ShortArray,
        maxFrames: Int = out.size / FEATURE_SIZE,
    ): Int {
        check(handle != 0L) { "closed" }
        return NativeEngine.frontendProcess(handle, samples, offset, length, out, maxFrames)
    }

    fun reset() {
        if (handle != 0L) NativeEngine.frontendReset(handle)
    }

    override fun close() {
        if (handle != 0L) {
            NativeEngine.frontendDestroy(handle)
            handle = 0L
        }
    }

    companion object {
        const val FEATURE_SIZE = 40
        const val SAMPLE_RATE = 16000
        const val DEFAULT_STEP_MS = 10
        const val SAMPLES_PER_STEP = SAMPLE_RATE * DEFAULT_STEP_MS / 1000

        /** Maximum number of frames [length] samples can produce. */
        fun maxFramesFor(length: Int): Int = length / SAMPLES_PER_STEP + 2

        /** Features of a whole clip, computed with a fresh frontend. */
        fun computeFeatures(pcm: ShortArray): FeatureMatrix = MicroFrontend().use { f ->
            val out = ShortArray(maxFramesFor(pcm.size) * FEATURE_SIZE)
            val frames = f.process(pcm, 0, pcm.size, out)
            FeatureMatrix(frames, out.copyOf(frames * FEATURE_SIZE))
        }
    }
}
