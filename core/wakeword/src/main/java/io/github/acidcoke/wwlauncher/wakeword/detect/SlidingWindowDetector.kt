package io.github.acidcoke.wwlauncher.wakeword.detect

/**
 * Detection settings of one wake word. They can be swapped at runtime (sensitivity slider)
 * without rebuilding the model.
 */
data class DetectorConfig(
    /** Fire when the mean of the last [windowSize] probabilities is above this. */
    val cutoff: Float,
    val windowSize: Int,
    /** No second detection for this long after one. */
    val cooldownMs: Int = DEFAULT_COOLDOWN_MS,
) {
    init {
        require(cutoff > 0f && cutoff < 1f) { "cutoff must be in (0, 1)" }
        require(windowSize in 1..MAX_WINDOW) { "windowSize must be in 1..$MAX_WINDOW" }
        require(cooldownMs >= 0) { "cooldownMs must be >= 0" }
    }

    companion object {
        const val MAX_WINDOW = 100
        const val DEFAULT_COOLDOWN_MS = 2000
    }
}

data class DetectorHit(
    /** Mean probability over the window when it fired. */
    val score: Float,
    /** Highest single probability in that window. */
    val peak: Float,
    val frameIndex: Long,
)

/**
 * The detection rule of ESPHome / pymicro-wakeword: average the last `windowSize`
 * probabilities and fire when the average is above the cutoff. On top of that:
 *
 * - **Lockout:** after [reset], the window must first fill with fresh inferences.
 * - **Cooldown:** no second detection for `cooldownMs` after one (HA skips 2 s of audio).
 * - **Re-arm:** after a detection the mean must drop to the cutoff or below once before
 *   the next detection, so one long utterance cannot fire twice.
 *
 * The model itself keeps running through the cooldown. With a shared frontend there is no
 * audio to skip, and the streaming state stays primed by real audio rather than being
 * zeroed (HA zeroes it and then needs a 100-inference lockout to recover).
 */
class SlidingWindowDetector(config: DetectorConfig, private val framesPerSecond: Int = 100) {
    @Volatile
    var config: DetectorConfig = config
        set(value) {
            field = value
            count = count.coerceAtMost(value.windowSize)
        }

    private val ring = FloatArray(DetectorConfig.MAX_WINDOW)
    private var head = 0
    private var count = 0
    private var cooldownUntilFrame = Long.MIN_VALUE
    private var armed = true
    private var lockout = 0

    /** Mean of the current window (0 until the window is full). */
    var currentMean: Float = 0f
        private set

    /** Latest single probability. */
    var currentProbability: Float = 0f
        private set

    fun reset() {
        head = 0
        count = 0
        currentMean = 0f
        currentProbability = 0f
        armed = true
        lockout = 0
        cooldownUntilFrame = Long.MIN_VALUE
    }

    /** Ignore detections for the next [inferences] inferences (used while catching up). */
    fun suppress(inferences: Int) {
        lockout = maxOf(lockout, inferences)
    }

    /** Feeds one inference result. Returns a hit when the wake word is detected. */
    fun onProbability(probability: Float, frameIndex: Long): DetectorHit? {
        val cfg = config
        val window = cfg.windowSize
        ring[head] = probability
        head = (head + 1) % DetectorConfig.MAX_WINDOW
        if (count < window) count++
        currentProbability = probability

        if (count < window) {
            currentMean = 0f
            if (lockout > 0) lockout--
            return null
        }
        var sum = 0f
        var peak = 0f
        for (i in 1..window) {
            val v = ring[(head - i + DetectorConfig.MAX_WINDOW) % DetectorConfig.MAX_WINDOW]
            sum += v
            if (v > peak) peak = v
        }
        val mean = sum / window
        currentMean = mean

        if (mean <= cfg.cutoff) armed = true
        if (lockout > 0) {
            lockout--
            return null
        }
        if (!armed || frameIndex < cooldownUntilFrame || mean <= cfg.cutoff) return null

        armed = false
        cooldownUntilFrame = frameIndex + cfg.cooldownMs.toLong() * framesPerSecond / 1000
        return DetectorHit(score = mean, peak = peak, frameIndex = frameIndex)
    }
}
