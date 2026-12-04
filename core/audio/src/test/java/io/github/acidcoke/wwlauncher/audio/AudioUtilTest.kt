package io.github.acidcoke.wwlauncher.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class AudioUtilTest {

    private fun tone(freq: Double, rate: Int, seconds: Double, amp: Double = 10000.0) =
        ShortArray((rate * seconds).toInt()) { (amp * sin(2 * PI * freq * it / rate)).toInt().toShort() }

    private fun rms(x: ShortArray, from: Int = 0, to: Int = x.size) =
        sqrt((from until to).sumOf { x[it].toDouble() * x[it] } / (to - from))

    @Test
    fun wavRoundTrip() {
        val pcm = ShortArray(1000) { (it * 37 - 5000).toShort() }
        val audio = Wav.read(Wav.encode(pcm))
        assertEquals(16000, audio.sampleRate)
        assertEquals(1, audio.channels)
        assertArrayEquals(pcm, audio.samples)
    }

    @Test
    fun resamplerKeepsPassbandAndRemovesAliases() {
        val inband = Resampler.resample(tone(1000.0, 48000, 1.0), 48000)
        assertEquals(16000, inband.size)
        assertEquals(10000 / sqrt(2.0), rms(inband, 500, 15500), 300.0)
        // 12 kHz is above the new Nyquist (8 kHz): must be filtered, not folded to 4 kHz.
        val alias = Resampler.resample(tone(12000.0, 48000, 1.0), 48000)
        assertTrue(rms(alias, 500, 15500) < 100)
    }

    @Test
    fun streamingResamplerMatchesOneShot() {
        val input = tone(440.0, 44100, 0.5)
        val oneShot = Resampler(44100).process(input)
        val r = Resampler(44100)
        val parts = ArrayList<Short>()
        var pos = 0
        while (pos < input.size) {
            val n = minOf(441, input.size - pos)
            parts += r.process(input, pos, n).toList()
            pos += n
        }
        assertEquals(oneShot.size, parts.size)
        assertTrue(oneShot.indices.all { abs(oneShot[it] - parts[it]) <= 1 })
    }

    @Test
    fun ringBufferKeepsTheTail() {
        val ring = PcmRingBuffer(100)
        ring.append(ShortArray(250) { it.toShort() })
        assertEquals(250, ring.totalSamples)
        assertArrayEquals(ShortArray(10) { (240 + it).toShort() }, ring.copyLast(10))
        // Older than the capacity is clamped away.
        assertEquals(100, ring.copyRange(0, 250).size)
        assertEquals(150.toShort(), ring.copyRange(0, 250)[0])
    }

    @Test
    fun downmixAverages() {
        assertArrayEquals(shortArrayOf(15, -5), Resampler.downmix(shortArrayOf(10, 20, -10, 0), 2))
    }

    @Test
    fun inputGainClipsAtFullScale() {
        val pcm = shortArrayOf(1000, -1000, 20000, -20000, 0)
        InputGain.apply(pcm, 4, 2f)
        assertArrayEquals(shortArrayOf(2000, -2000, Short.MAX_VALUE, Short.MIN_VALUE, 0), pcm) // the 5th is past length
    }

    @Test
    fun speechLevelIgnoresThePausesAroundIt() {
        // 0.25 s of silence, 0.5 s of a tone at -20 dBFS RMS, 0.25 s of silence.
        val amp = 32768.0 * 0.1 * kotlin.math.sqrt(2.0)
        val pcm = ShortArray(16000) { i -> if (i in 4000 until 12000) (amp * kotlin.math.sin(i * 0.3)).toInt().toShort() else 0 }
        assertEquals(-20f, InputGain.speechLevelDb(pcm)!!, 0.5f)
        assertEquals(null, InputGain.speechLevelDb(ShortArray(1000)))
    }

    @Test
    fun gainIsSuggestedOnlyWhenItMatters() {
        // Takes 12 dB below the target want about x4.
        assertEquals(4.0f, InputGain.suggest(List(5) { -32f }, currentGain = 1f)!!, 0.05f)
        // Already set: nothing new to suggest.
        assertEquals(null, InputGain.suggest(List(5) { -32f }, currentGain = 4f))
        // Loud enough: no gain, and a gain set before is suggested away.
        assertEquals(null, InputGain.suggest(List(5) { -19f }, currentGain = 1f))
        assertEquals(1f, InputGain.suggest(List(5) { -19f }, currentGain = 3f))
        // Never more than x8, and not from fewer than five takes.
        assertEquals(InputGain.MAX, InputGain.suggest(List(5) { -60f }, currentGain = 1f))
        assertEquals(null, InputGain.suggest(List(4) { -32f }, currentGain = 1f))
    }
}
