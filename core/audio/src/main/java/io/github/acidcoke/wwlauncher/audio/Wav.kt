package io.github.acidcoke.wwlauncher.audio

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** RIFF/WAVE reading and writing. Clips are stored as 16 kHz mono PCM16 (microWakeWord's training format). */
object Wav {
    class Audio(val sampleRate: Int, val channels: Int, /** Interleaved PCM16. */ val samples: ShortArray) {
        val durationMs: Long get() = if (sampleRate == 0 || channels == 0) 0 else samples.size * 1000L / (sampleRate * channels)

        /** Downmixed to mono and resampled to 16 kHz. */
        fun toMono16k(): ShortArray = Resampler.resample(Resampler.downmix(samples, channels), sampleRate, 16000)
    }

    fun encode(pcm: ShortArray, sampleRate: Int = 16000, channels: Int = 1): ByteArray =
        ByteArrayOutputStream(44 + pcm.size * 2).also { write(it, pcm, sampleRate, channels) }.toByteArray()

    fun write(file: File, pcm: ShortArray, sampleRate: Int = 16000) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.outputStream().buffered().use { write(it, pcm, sampleRate) }
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    fun write(out: OutputStream, pcm: ShortArray, sampleRate: Int = 16000, channels: Int = 1) {
        val dataBytes = pcm.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort())
        header.putInt(sampleRate).putInt(sampleRate * channels * 2).putShort((channels * 2).toShort()).putShort(16)
        header.put("data".toByteArray()).putInt(dataBytes)
        out.write(header.array())
        val body = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        body.asShortBuffer().put(pcm)
        out.write(body.array())
        out.flush()
    }

    fun read(file: File): Audio = read(file.readBytes())

    /** Reads PCM 8/16/24/32-bit integer and 32-bit float WAV files. */
    fun read(bytes: ByteArray): Audio {
        require(bytes.size >= 12 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") { "Not a WAV file" }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var format = -1
        var channels = 0
        var rate = 0
        var bits = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val len = b.getInt(pos + 4).toLong() and 0xFFFFFFFFL
            val body = pos + 8
            when (id) {
                "fmt " -> {
                    format = b.getShort(body).toInt() and 0xFFFF
                    channels = b.getShort(body + 2).toInt()
                    rate = b.getInt(body + 4)
                    bits = b.getShort(body + 14).toInt()
                    if (format == 0xFFFE && len >= 26) format = b.getShort(body + 24).toInt() and 0xFFFF
                }
                "data" -> {
                    require(format == 1 || format == 3) { "Unsupported WAV encoding $format" }
                    require(channels in 1..8 && rate in 4000..192000) { "Unsupported WAV format" }
                    val avail = minOf(len, (bytes.size - body).toLong()).toInt()
                    return Audio(rate, channels, decode(b, body, avail, format, bits))
                }
            }
            pos = (body + len + (len and 1)).toInt()
        }
        throw IllegalArgumentException("WAV file has no audio data")
    }

    private fun decode(b: ByteBuffer, start: Int, length: Int, format: Int, bits: Int): ShortArray {
        val bytesPer = bits / 8
        require(bytesPer in 1..4) { "Unsupported bit depth $bits" }
        val n = length / bytesPer
        return ShortArray(n) { i ->
            val p = start + i * bytesPer
            when {
                format == 3 && bits == 32 -> (b.getFloat(p).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                bits == 16 -> b.getShort(p)
                bits == 8 -> (((b.get(p).toInt() and 0xFF) - 128) shl 8).toShort()
                bits == 24 -> ((b.get(p + 2).toInt() shl 8) or (b.get(p + 1).toInt() and 0xFF)).toShort()
                bits == 32 -> (b.getInt(p) shr 16).toShort()
                else -> throw IllegalArgumentException("Unsupported WAV encoding")
            }
        }
    }
}
