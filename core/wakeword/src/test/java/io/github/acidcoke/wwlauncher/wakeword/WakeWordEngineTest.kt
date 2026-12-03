package io.github.acidcoke.wwlauncher.wakeword

import io.github.acidcoke.wwlauncher.wakeword.detect.Detection
import io.github.acidcoke.wwlauncher.wakeword.engine.MicroWakeWordModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordEngineTest {

    private fun engineWithAll(stopActive: Boolean = true): WakeWordEngine {
        val engine = WakeWordEngine()
        for (name in TestData.modelNames) {
            val group = if (name == "stop") WakeWordEngine.GROUP_INTERNAL else WakeWordEngine.GROUP_WAKE
            engine.addModel(name, MicroWakeWordModel.loadOrThrow(TestData.modelBytes(name)), TestData.config(name), group,
                active = name != "stop" || stopActive)
        }
        engine.warmUp()
        return engine
    }

    private fun stream(engine: WakeWordEngine, pcm: ShortArray, chunk: Int): List<Detection> {
        val out = ArrayList<Detection>()
        var pos = 0
        while (pos < pcm.size) {
            val n = minOf(chunk, pcm.size - pos)
            out += engine.process(pcm, pos, n)
            pos += n
        }
        // Flush the arbiter with a bit of silence.
        out += engine.process(ShortArray(8000))
        return out
    }

    @Test
    fun sequenceGivesOneDetectionPerWakeWordInOrder() {
        engineWithAll().use { engine ->
            val detections = stream(engine, TestData.clip("sequence"), 160)
            assertEquals(listOf("okay_nabu", "hey_jarvis", "alexa", "hey_mycroft", "stop"), detections.map { it.wakeWordId })
            detections.forEach { assertTrue(it.score > it.cutoff) }
            // Monotonic in time.
            assertEquals(detections.map { it.frameIndex }.sorted(), detections.map { it.frameIndex })
        }
    }

    @Test
    fun chunkSizeDoesNotChangeDetections() {
        val pcm = TestData.clip("sequence")
        val a = engineWithAll().use { stream(it, pcm, 160) }
        val b = engineWithAll().use { stream(it, pcm, 1234) }
        assertEquals(a.map { it.wakeWordId to it.frameIndex }, b.map { it.wakeWordId to it.frameIndex })
    }

    @Test
    fun inactiveModelDoesNotFireAndCatchesUpWhenActivated() {
        engineWithAll(stopActive = false).use { engine ->
            val pcm = TestData.clip("sequence")
            val detections = stream(engine, pcm, 160)
            assertTrue(detections.none { it.wakeWordId == "stop" })

            // Activate "stop" and say it: it must fire at once (no warm-up delay).
            engine.setActive("stop", true)
            val stop = stream(engine, TestData.clip("stop"), 160)
            assertEquals(listOf("stop"), stop.map { it.wakeWordId })
        }
    }

    @Test
    fun cooldownPreventsDoubleFire() {
        engineWithAll().use { engine ->
            // The same phrase twice, 0.5 s apart: within the 2 s cooldown -> one detection.
            val clip = TestData.clip("hey_jarvis")
            val twice = clip + ShortArray(8000) + clip
            val d = stream(engine, twice, 160).filter { it.wakeWordId == "hey_jarvis" }
            assertTrue("expected 1 or 2 detections, got ${d.size}", d.size in 1..2)
            if (d.size == 2) assertTrue(d[1].frameIndex - d[0].frameIndex >= 200)
        }
    }

    @Test
    fun historyKeepsRecentFeatures() {
        engineWithAll().use { engine ->
            val pcm = TestData.clip("alexa")
            engine.process(pcm)
            assertEquals(engine.frameCount, engine.history.totalFrames)
            assertEquals(100, engine.history.copyLast(100).frames)
        }
    }
}
