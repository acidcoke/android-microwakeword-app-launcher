package io.github.acidcoke.wwlauncher.wakeword

import java.util.Random
import kotlin.math.roundToInt

/**
 * Seeded low-level Gaussian noise. Feeding a few seconds of it into a fresh frontend primes
 * the noise-reduction filter (HA feeds 4 s, sigma 25): without it a wake word spoken right
 * after start is often missed.
 */
object WarmupNoise {
    const val DEFAULT_SECONDS = 4f
    const val DEFAULT_SIGMA = 25.0
    private const val SEED = 0x6d7777L

    fun pcm(seconds: Float = DEFAULT_SECONDS, sigma: Double = DEFAULT_SIGMA, seed: Long = SEED): ShortArray {
        val rnd = Random(seed)
        val n = (seconds * 16000).roundToInt()
        return ShortArray(n) { (rnd.nextGaussian() * sigma).roundToInt().coerceIn(-32768, 32767).toShort() }
    }
}
