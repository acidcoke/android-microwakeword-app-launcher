package io.github.acidcoke.wwlauncher.wakeword.fp

import io.github.acidcoke.wwlauncher.wakeword.FeatureMatrix
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Features prepared for DTW: training units, smoothed, background floor removed. */
class PreparedFeatures(val frames: Int, val data: FloatArray)

/**
 * Dynamic time warping over 40-dimensional frontend features (plan §7, step 3).
 *
 * Background-only frames fluctuate a lot from frame to frame (noise reduction leaves a
 * random residue), more than two different words differ. Comparing them raw makes the
 * distance depend on the room noise rather than on the sound. So each clip is first
 * [prepared][prepare]: converted to training units (× 10/256), smoothed over 5 frames, and
 * each channel's 40th percentile (its background level in this clip) is subtracted and
 * clamped at zero. Measured on the golden clips (see RejectSetTest): replays of a clip at
 * other volumes and noise levels moved from ≤ 18 to ≤ 10, different phrases stay ≥ 13.
 *
 * The distance is the best path cost over the combined length (n + m). A Sakoe-Chiba band
 * keeps it O(n · band): well under a millisecond for 100-frame windows.
 */
object FeatureDtw {
    private const val SCALE = 0.0390625f
    const val SMOOTHING_FRAMES = 5
    const val FLOOR_PERCENTILE = 40

    fun prepare(m: FeatureMatrix, smoothing: Int = SMOOTHING_FRAMES, floorPercentile: Int = FLOOR_PERCENTILE): PreparedFeatures {
        val n = m.frames
        val ch = FeatureMatrix.CHANNELS
        val out = FloatArray(n * ch)
        if (n == 0) return PreparedFeatures(0, out)
        val half = smoothing / 2
        val column = FloatArray(n)
        for (c in 0 until ch) {
            // Moving average (window shrinks at the edges).
            var sum = 0f
            var lo = 0
            var hi = -1
            for (i in 0 until n) {
                val wantLo = max(0, i - half)
                val wantHi = min(n - 1, i + half)
                while (hi < wantHi) { hi++; sum += m[hi, c] * SCALE }
                while (lo < wantLo) { sum -= m[lo, c] * SCALE; lo++ }
                column[i] = sum / (hi - lo + 1)
            }
            val floor = percentile(column.copyOf(), floorPercentile)
            for (i in 0 until n) out[i * ch + c] = max(0f, column[i] - floor)
        }
        return PreparedFeatures(n, out)
    }

    private fun percentile(values: FloatArray, q: Int): Float {
        values.sort()
        val pos = q / 100f * (values.size - 1)
        val i = pos.toInt()
        val frac = pos - i
        return if (i + 1 < values.size) values[i] + (values[i + 1] - values[i]) * frac else values[i]
    }

    fun distance(a: FeatureMatrix, b: FeatureMatrix): Float = distance(prepare(a), prepare(b))

    fun distance(a: PreparedFeatures, b: PreparedFeatures, bandFraction: Float = 0.25f): Float {
        val n = a.frames
        val m = b.frames
        if (n == 0 || m == 0) return Float.POSITIVE_INFINITY
        val band = max(abs(n - m), (max(n, m) * bandFraction).toInt()) + 1
        val inf = Float.POSITIVE_INFINITY
        var prev = FloatArray(m + 1) { inf }
        var cur = FloatArray(m + 1) { inf }
        prev[0] = 0f
        for (i in 1..n) {
            cur.fill(inf)
            val center = (i.toLong() * m / n).toInt()
            val jStart = max(1, center - band)
            val jEnd = min(m, center + band)
            for (j in jStart..jEnd) {
                val cost = frameDistance(a.data, i - 1, b.data, j - 1)
                cur[j] = cost + min(prev[j - 1], min(prev[j], cur[j - 1]))
            }
            val t = prev
            prev = cur
            cur = t
        }
        return prev[m] / (n + m)
    }

    private fun frameDistance(a: FloatArray, i: Int, b: FloatArray, j: Int): Float {
        var sum = 0f
        val ai = i * FeatureMatrix.CHANNELS
        val bj = j * FeatureMatrix.CHANNELS
        for (c in 0 until FeatureMatrix.CHANNELS) {
            val d = a[ai + c] - b[bj + c]
            sum += d * d
        }
        return sqrt(sum)
    }
}
