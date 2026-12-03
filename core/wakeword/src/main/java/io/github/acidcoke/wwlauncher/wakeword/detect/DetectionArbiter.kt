package io.github.acidcoke.wwlauncher.wakeword.detect

/** A wake word detection, before or after arbitration. */
data class Detection(
    val wakeWordId: String,
    /** Absolute frontend frame (10 ms) at which the detection fired. */
    val frameIndex: Long,
    val score: Float,
    val peak: Float,
    val cutoff: Float,
) {
    /** How far above its own cutoff the detection is: comparable across models. */
    val normalizedScore: Float get() = score / cutoff
}

/**
 * When several models fire within [windowFrames] of each other (similar-sounding wake
 * words), keeps only the one with the highest normalised score.
 *
 * To avoid adding latency in the common case, a detection is released at once when no
 * other active model is close to firing ([othersRising] returns false); otherwise it is
 * held until the window has passed.
 */
class DetectionArbiter(private val windowFrames: Int = 30) {
    private var pending: Detection? = null

    /**
     * @param candidates detections produced while processing the latest audio chunk
     * @param currentFrame absolute frame index after that chunk
     * @param othersRising whether any model other than the given one is near its cutoff
     */
    fun offer(
        candidates: List<Detection>,
        currentFrame: Long,
        othersRising: (String) -> Boolean,
    ): List<Detection> {
        val released = ArrayList<Detection>(1)
        for (c in candidates) {
            val p = pending
            when {
                p == null -> pending = c
                c.frameIndex - p.frameIndex > windowFrames -> {
                    // Outside the pending one's window: nothing can beat it any more.
                    released += p
                    pending = c
                }
                c.normalizedScore > p.normalizedScore -> pending = c
            }
        }
        val p = pending
        if (p != null) {
            val expired = currentFrame - p.frameIndex >= windowFrames
            if (expired || !othersRising(p.wakeWordId)) {
                released += p
                pending = null
            }
        }
        return released
    }

    fun clear() {
        pending = null
    }
}
