package io.github.acidcoke.wwlauncher.wakeword

/** The last [capacityFrames] frontend frames, addressed by absolute frame index. */
class FeatureRingBuffer(val capacityFrames: Int) {
    private val data = ShortArray(capacityFrames * FeatureMatrix.CHANNELS)

    /** Frames appended since creation. The newest frame has index totalFrames - 1. */
    var totalFrames: Long = 0
        private set

    val size: Int get() = minOf(totalFrames, capacityFrames.toLong()).toInt()

    fun append(src: ShortArray, frames: Int) {
        val ch = FeatureMatrix.CHANNELS
        for (i in 0 until frames) {
            val slot = ((totalFrames + i) % capacityFrames).toInt()
            System.arraycopy(src, i * ch, data, slot * ch, ch)
        }
        totalFrames += frames
    }

    /** Up to [frames] frames ending at absolute frame [endFrame] (inclusive). */
    fun copyEndingAt(endFrame: Long, frames: Int): FeatureMatrix {
        val newest = totalFrames - 1
        val oldest = totalFrames - size
        val end = minOf(endFrame, newest)
        val start = maxOf(end - frames + 1, oldest)
        if (end < start) return FeatureMatrix(0, ShortArray(0))
        val n = (end - start + 1).toInt()
        val ch = FeatureMatrix.CHANNELS
        val out = ShortArray(n * ch)
        for (i in 0 until n) {
            val slot = ((start + i) % capacityFrames).toInt()
            System.arraycopy(data, slot * ch, out, i * ch, ch)
        }
        return FeatureMatrix(n, out)
    }

    fun copyLast(frames: Int): FeatureMatrix = copyEndingAt(totalFrames - 1, frames)
}
