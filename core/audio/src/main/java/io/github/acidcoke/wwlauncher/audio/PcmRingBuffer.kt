package io.github.acidcoke.wwlauncher.audio

/**
 * The last [capacity] samples of the 16 kHz stream, addressed by absolute sample index.
 * Detections save clips from here (plan §7: about 3 s before and 1 s after the peak).
 * Thread-safe.
 */
class PcmRingBuffer(val capacity: Int) {
    private val data = ShortArray(capacity)

    @get:Synchronized
    var totalSamples: Long = 0
        private set

    @Synchronized
    fun append(src: ShortArray, offset: Int = 0, length: Int = src.size - offset) {
        var remaining = length
        var srcPos = offset
        while (remaining > 0) {
            val slot = (totalSamples % capacity).toInt()
            val n = minOf(remaining, capacity - slot)
            System.arraycopy(src, srcPos, data, slot, n)
            srcPos += n
            remaining -= n
            totalSamples += n
        }
    }

    /** Samples [start, end) in absolute indices, clamped to what is still buffered. */
    @Synchronized
    fun copyRange(start: Long, end: Long): ShortArray {
        val oldest = maxOf(0L, totalSamples - capacity)
        val s = maxOf(start, oldest)
        val e = minOf(end, totalSamples)
        if (e <= s) return ShortArray(0)
        val out = ShortArray((e - s).toInt())
        for (i in out.indices) out[i] = data[((s + i) % capacity).toInt()]
        return out
    }

    fun copyLast(samples: Int): ShortArray {
        val total = totalSamples
        return copyRange(total - samples, total)
    }
}
