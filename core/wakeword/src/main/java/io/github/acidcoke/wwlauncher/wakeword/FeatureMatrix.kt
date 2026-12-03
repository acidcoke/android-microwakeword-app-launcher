package io.github.acidcoke.wwlauncher.wakeword

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream

/** Row-major frontend features: [frames] rows of 40 uint16 values. */
class FeatureMatrix(val frames: Int, val data: ShortArray) {
    init {
        require(data.size == frames * CHANNELS) { "expected ${frames * CHANNELS} values, got ${data.size}" }
    }

    operator fun get(frame: Int, channel: Int): Int = data[frame * CHANNELS + channel].toInt() and 0xFFFF

    /** Frames [start, end), clamped to the matrix. */
    fun slice(start: Int, end: Int): FeatureMatrix {
        val s = start.coerceIn(0, frames)
        val e = end.coerceIn(s, frames)
        return FeatureMatrix(e - s, data.copyOfRange(s * CHANNELS, e * CHANNELS))
    }

    /** The [count] frames that end at [endFrame] (inclusive). */
    fun window(endFrame: Int, count: Int): FeatureMatrix = slice(endFrame + 1 - count, endFrame + 1)

    fun writeTo(out: OutputStream) {
        val d = DataOutputStream(out)
        d.writeInt(MAGIC)
        d.writeInt(frames)
        for (v in data) d.writeShort(v.toInt())
        d.flush()
    }

    override fun equals(other: Any?): Boolean =
        other is FeatureMatrix && other.frames == frames && other.data.contentEquals(data)

    override fun hashCode(): Int = 31 * frames + data.contentHashCode()

    companion object {
        const val CHANNELS = 40
        private const val MAGIC = 0x4D575746 // "MWWF"

        fun readFrom(input: InputStream): FeatureMatrix {
            val d = DataInputStream(input)
            require(d.readInt() == MAGIC) { "not a feature file" }
            val frames = d.readInt()
            require(frames in 0..100_000) { "bad frame count $frames" }
            val data = ShortArray(frames * CHANNELS) { d.readShort() }
            return FeatureMatrix(frames, data)
        }
    }
}
