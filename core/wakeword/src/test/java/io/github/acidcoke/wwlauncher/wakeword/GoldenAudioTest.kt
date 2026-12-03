package io.github.acidcoke.wwlauncher.wakeword

import io.github.acidcoke.wwlauncher.wakeword.engine.MicroFrontend
import io.github.acidcoke.wwlauncher.wakeword.engine.MicroWakeWordModel
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 0 acceptance: the app's native engine against the Python references computed by
 * tools/golden/reference.py.
 *
 * - Frontend features: identical to pymicro-features, value for value.
 * - Model outputs: identical to the TFLite Micro Python runtime (same runtime family).
 * - Detections: identical to pymicro-wakeword (full TFLite), whose int8 kernels round
 *   slightly differently, so single outputs may differ but detections must not.
 */
class GoldenAudioTest {

    private fun runModel(name: String, clip: String): Pair<IntArray, IntArray> {
        val features = MicroFrontend.computeFeatures(TestData.clip(clip))
        MicroWakeWordModel.loadOrThrow(TestData.modelBytes(name)).use { model ->
            val raw = IntArray(features.frames)
            val idx = IntArray(features.frames)
            val n = model.process(features.data, 0, features.frames, raw, idx)
            return raw.copyOf(n) to idx.copyOf(n)
        }
    }

    private fun ints(name: String, clip: String, key: String): IntArray =
        TestData.reference[name]!!.jsonObject[clip]!!.jsonObject[key]!!.jsonArray.map { it.jsonPrimitive.int }.toIntArray()

    /** pymicro-wakeword's rule: mean of the last `window` outputs (÷256) above the cutoff. */
    private fun detections(raw: IntArray, name: String): List<Int> {
        val m = TestData.manifest(name).micro
        val w = m.slidingWindowSize
        return (w - 1 until raw.size).filter { i ->
            (i - w + 1..i).sumOf { raw[it] } / w.toDouble() / 256.0 > m.probabilityCutoff
        }
    }

    @Test
    fun frontendMatchesPymicroFeatures() {
        val expected = kotlinx.serialization.json.Json.parseToJsonElement(
            TestData.resource("golden/reference_features_okay_nabu.json").decodeToString(),
        ).jsonArray.flatMap { row -> row.jsonArray.map { it.jsonPrimitive.int } }
        val features = MicroFrontend.computeFeatures(TestData.clip("okay_nabu"))
        val actual = features.data.map { it.toInt() and 0xFFFF }
        assertEquals(expected.size, actual.size)
        assertEquals(expected, actual)
    }

    @Test
    fun outputsMatchTfliteMicroExactly() {
        for (name in TestData.modelNames) for (clip in TestData.clipNames) {
            val (raw, idx) = runModel(name, clip)
            assertArrayEquals("$name/$clip raw", ints(name, clip, "raw_tflm"), raw)
            assertArrayEquals("$name/$clip frames", ints(name, clip, "frame"), idx)
        }
    }

    @Test
    fun detectionsMatchFullTflite() {
        for (name in TestData.modelNames) for (clip in TestData.clipNames) {
            val (raw, _) = runModel(name, clip)
            assertEquals("$name/$clip", detections(ints(name, clip, "raw"), name), detections(raw, name))
        }
    }

    @Test
    fun everyModelDetectsItsOwnPhraseAndNoNegative() {
        for (name in TestData.modelNames) {
            assertTrue("$name should detect its phrase", detections(runModel(name, name).first, name).isNotEmpty())
            for (neg in listOf("neg_okay_no_problem", "neg_weather", "neg_hey_there")) {
                assertTrue("$name fired on $neg", detections(runModel(name, neg).first, name).isEmpty())
            }
        }
    }

    @Test
    fun frontendIsIndependentOfChunkSize() {
        val pcm = TestData.clip("hey_jarvis")
        val whole = MicroFrontend.computeFeatures(pcm)
        MicroFrontend().use { f ->
            val out = ShortArray(MicroFrontend.maxFramesFor(pcm.size) * 40)
            var frames = 0
            var pos = 0
            val sizes = intArrayOf(1, 77, 160, 333, 1024, 4000)
            var k = 0
            while (pos < pcm.size) {
                val len = minOf(sizes[k++ % sizes.size], pcm.size - pos)
                val tmp = ShortArray(MicroFrontend.maxFramesFor(len) * 40)
                val n = f.process(pcm, pos, len, tmp)
                tmp.copyInto(out, frames * 40, 0, n * 40)
                frames += n
                pos += len
            }
            assertEquals(whole.frames, frames)
            assertArrayEquals(whole.data, out.copyOf(frames * 40))
        }
    }
}
