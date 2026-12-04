package io.github.acidcoke.wwlauncher.audio

import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A fixed input gain per microphone (plan §14.1), measured once from practice takes. Not an AGC:
 * the frontend's PCAN already adapts, and automatic gain changes the features. The Voice
 * Incubator found a fixed scalar alone took one quiet channel from 31% to 74% of wake words,
 * and a fixed gain on the echo-cancelled channel beat the auto-gain one (18/20 against 11/20).
 * Only boosts: a loud mic is left alone.
 */
object InputGain {
    const val MIN = 1f
    const val MAX = 8f

    /** Where a take's loud frames should sit (90th percentile of 20 ms frame levels), in dBFS. */
    const val TARGET_DB = -20f

    /** Below this boost a suggestion is not worth making (about 3.5 dB). */
    const val MIN_SUGGESTION = 1.5f

    /** Takes needed before a gain is suggested. */
    const val MIN_TAKES = 5

    private const val FRAME = 320

    /** Multiplies [length] samples of [pcm] by [gain] in place, clipping at full scale. */
    fun apply(pcm: ShortArray, length: Int, gain: Float) {
        if (gain == 1f) return
        for (i in 0 until length) {
            pcm[i] = (pcm[i] * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    /**
     * The speech level of a take: the 90th percentile of its 20 ms frames' RMS in dBFS (the
     * Voice Incubator's `levels`), so pauses and the audio kept around the speech do not count.
     * Null for less than 10 frames.
     */
    fun speechLevelDb(pcm: ShortArray): Float? {
        val frames = pcm.size / FRAME
        if (frames < 10) return null
        val db = FloatArray(frames) { f ->
            var sum = 0.0
            for (i in f * FRAME until (f + 1) * FRAME) sum += pcm[i].toDouble() * pcm[i]
            (20 * log10(sqrt(sum / FRAME) / 32768.0 + 1e-9)).toFloat()
        }
        db.sort()
        return db[(frames * 0.9).toInt().coerceAtMost(frames - 1)]
    }

    /**
     * The gain to suggest for one mic from its takes' [rawLevelsDb] (speech levels before any gain),
     * or null when there are too few takes or [currentGain] is already right. A boost below
     * [MIN_SUGGESTION] is not worth it, so then the suggestion is 1 (no gain).
     */
    fun suggest(rawLevelsDb: List<Float>, currentGain: Float): Float? {
        if (rawLevelsDb.size < MIN_TAKES) return null
        val median = rawLevelsDb.sorted()[rawLevelsDb.size / 2]
        val gain = 10f.pow((TARGET_DB - median) / 20f).coerceIn(MIN, MAX)
        // Round to a tenth, so the value shown is the value used.
        val rounded = ((gain * 10).roundToInt() / 10f).let { if (it < MIN_SUGGESTION) MIN else it }
        return rounded.takeIf { kotlin.math.abs(it - currentGain) >= 0.25f }
    }

    fun toDb(gain: Float): Float = 20f * log10(gain)
}
