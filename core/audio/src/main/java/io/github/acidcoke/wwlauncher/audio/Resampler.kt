package io.github.acidcoke.wwlauncher.audio

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Streaming band-limited resampler (windowed-sinc interpolation, Blackman window).
 *
 * Used when a device refuses to record at 16 kHz (HA falls back to 44.1 kHz and downsamples)
 * and for imported audio. The low-pass cutoff sits at 90 % of the lower Nyquist frequency,
 * so the top bands the models use (up to 7.5 kHz) survive 44.1/48 kHz → 16 kHz.
 */
class Resampler(val inRate: Int, val outRate: Int = 16000) {
    private val step = inRate.toDouble() / outRate
    private val cutoff = 0.45 * min(1.0, outRate.toDouble() / inRate) // cycles per input sample
    private val halfTaps = ceil(ZERO_CROSSINGS / (2 * cutoff)).toInt()

    private var buf = FloatArray(4096)
    private var bufStart = 0L   // absolute index of buf[0]
    private var bufLen = 0
    private var nextOut = 0.0   // absolute input position of the next output sample

    val isPassthrough: Boolean get() = inRate == outRate

    fun process(input: ShortArray, offset: Int = 0, length: Int = input.size - offset): ShortArray {
        if (isPassthrough) return input.copyOfRange(offset, offset + length)
        append(input, offset, length)
        val end = bufStart + bufLen
        val out = ShortArray(((end - nextOut) / step).toInt().coerceAtLeast(0) + 1)
        var n = 0
        while (floor(nextOut).toLong() + halfTaps < end) {
            out[n++] = sample(nextOut).roundToInt().coerceIn(-32768, 32767).toShort()
            nextOut += step
        }
        compact()
        return if (n == out.size) out else out.copyOf(n)
    }

    private fun sample(t: Double): Double {
        val center = floor(t).toLong()
        var acc = 0.0
        for (k in center - halfTaps + 1..center + halfTaps) {
            val idx = k - bufStart
            if (idx < 0 || idx >= bufLen) continue
            acc += buf[idx.toInt()] * kernel(t - k)
        }
        return acc
    }

    private fun kernel(d: Double): Double {
        val x = 2 * cutoff * d
        val sinc = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)
        val w = d / halfTaps
        if (w <= -1.0 || w >= 1.0) return 0.0
        val blackman = 0.42 + 0.5 * cos(PI * w) + 0.08 * cos(2 * PI * w)
        return 2 * cutoff * sinc * blackman
    }

    private fun append(input: ShortArray, offset: Int, length: Int) {
        if (bufLen + length > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, bufLen + length))
        for (i in 0 until length) buf[bufLen + i] = input[offset + i].toFloat()
        bufLen += length
    }

    private fun compact() {
        val keepFrom = floor(nextOut).toLong() - halfTaps
        val drop = (keepFrom - bufStart).coerceIn(0, bufLen.toLong()).toInt()
        if (drop > 0) {
            System.arraycopy(buf, drop, buf, 0, bufLen - drop)
            bufLen -= drop
            bufStart += drop
        }
    }

    companion object {
        private const val ZERO_CROSSINGS = 8

        fun resample(pcm: ShortArray, inRate: Int, outRate: Int = 16000): ShortArray {
            if (inRate == outRate) return pcm
            val r = Resampler(inRate, outRate)
            val a = r.process(pcm)
            // Flush the filter tail with silence.
            val b = r.process(ShortArray(r.halfTaps * 2))
            val expected = (pcm.size.toLong() * outRate / inRate).toInt()
            return (a + b).copyOf(expected)
        }

        fun downmix(interleaved: ShortArray, channels: Int): ShortArray {
            if (channels == 1) return interleaved
            val n = interleaved.size / channels
            return ShortArray(n) { i ->
                var sum = 0
                for (c in 0 until channels) sum += interleaved[i * channels + c]
                (sum / channels).toShort()
            }
        }
    }
}
