package io.github.acidcoke.wwlauncher.wakeword

import io.github.acidcoke.wwlauncher.wakeword.detect.DetectorConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object TestData {
    val modelsDir = File(System.getProperty("mww.models") ?: error("mww.models not set"))

    val modelNames = listOf("alexa", "hey_jarvis", "hey_mycroft", "okay_nabu", "stop")
    val clipNames = listOf(
        "alexa", "hey_jarvis", "hey_mycroft", "okay_nabu", "stop",
        "neg_okay_no_problem", "neg_weather", "neg_hey_there", "sequence",
    )

    fun modelBytes(name: String): ByteArray = File(modelsDir, "$name.tflite").readBytes()

    fun manifest(name: String): ModelManifest = ModelManifest.parse(File(modelsDir, "$name.json").readText())

    fun config(name: String): DetectorConfig = manifest(name).micro.let { DetectorConfig(it.probabilityCutoff, it.slidingWindowSize) }

    fun resource(path: String): ByteArray =
        TestData::class.java.getResourceAsStream("/$path")?.use { it.readBytes() } ?: error("missing resource $path")

    fun clip(name: String): ShortArray = readWav(resource("golden/$name.wav"))

    val reference: JsonObject by lazy {
        Json.parseToJsonElement(resource("golden/reference.json").decodeToString()).jsonObject
    }

    /** PCM16 mono 16 kHz WAV reader for test clips. */
    fun readWav(bytes: ByteArray): ShortArray {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE")
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val len = b.getInt(pos + 4)
            if (id == "data") {
                val n = len / 2
                return ShortArray(n) { b.getShort(pos + 8 + 2 * it) }
            }
            pos += 8 + len + (len and 1)
        }
        error("no data chunk")
    }

    fun scaled(pcm: ShortArray, gain: Float): ShortArray =
        ShortArray(pcm.size) { (pcm[it] * gain).toInt().coerceIn(-32768, 32767).toShort() }

    fun withNoise(pcm: ShortArray, sigma: Double, seed: Long): ShortArray {
        val noise = WarmupNoise.pcm(pcm.size / 16000f + 0.01f, sigma, seed)
        return ShortArray(pcm.size) { (pcm[it] + noise[it]).coerceIn(-32768, 32767).toShort() }
    }
}
