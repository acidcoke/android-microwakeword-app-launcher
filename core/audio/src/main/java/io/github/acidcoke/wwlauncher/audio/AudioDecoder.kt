package io.github.acidcoke.wwlauncher.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.IOException
import java.nio.ByteOrder

/**
 * Decodes an audio file (WAV, MP3, OGG, M4A/AAC, FLAC, ... whatever the platform codecs
 * handle) to 16 kHz mono PCM16, for imported false-positive entries (plan §7.2).
 */
object AudioDecoder {

    fun decode(context: Context, uri: Uri, maxSeconds: Int = 30): ShortArray {
        // Plain WAV files are read directly (no codec round trip, exact samples).
        context.contentResolver.openInputStream(uri)?.use { input ->
            val head = ByteArray(12)
            if (input.read(head) == 12 && String(head, 0, 4) == "RIFF" && String(head, 8, 4) == "WAVE") {
                val bytes = head + input.readBytes()
                return Wav.read(bytes).toMono16k().let { if (it.size > maxSeconds * 16000) it.copyOf(maxSeconds * 16000) else it }
            }
        }
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            return decodeWith(extractor, maxSeconds)
        } finally {
            extractor.release()
        }
    }

    private fun decodeWith(extractor: MediaExtractor, maxSeconds: Int): ShortArray {
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: throw IOException("The file has no audio track")
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var floatPcm = false
        val out = ShortArrayBuilder()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        try {
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buffer = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        floatPcm = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }
                    outIdx >= 0 -> {
                        val buffer = codec.getOutputBuffer(outIdx)!!.order(ByteOrder.LITTLE_ENDIAN)
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        if (floatPcm) {
                            val fb = buffer.asFloatBuffer()
                            while (fb.hasRemaining()) out.add((fb.get().coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                        } else {
                            val sb = buffer.asShortBuffer()
                            while (sb.hasRemaining()) out.add(sb.get())
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        if (out.size >= maxSeconds.toLong() * rate * channels) outputDone = true
                    }
                }
            }
        } finally {
            codec.stop()
            codec.release()
        }
        return Resampler.resample(Resampler.downmix(out.toArray(), channels), rate, 16000)
    }

    private class ShortArrayBuilder {
        private var data = ShortArray(16000)
        var size = 0
            private set

        fun add(v: Short) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = v
        }

        fun toArray(): ShortArray = data.copyOf(size)
    }
}
