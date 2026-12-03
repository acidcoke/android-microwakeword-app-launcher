package io.github.acidcoke.wwlauncher.wakeword

import io.github.acidcoke.wwlauncher.wakeword.detect.Detection
import io.github.acidcoke.wwlauncher.wakeword.detect.DetectionArbiter
import io.github.acidcoke.wwlauncher.wakeword.detect.DetectorConfig
import io.github.acidcoke.wwlauncher.wakeword.detect.SlidingWindowDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectionLogicTest {

    private fun feed(d: SlidingWindowDetector, probs: List<Float>, startFrame: Long = 0): List<Long> =
        probs.mapIndexedNotNull { i, p -> d.onProbability(p, startFrame + i * 3L)?.frameIndex }

    @Test
    fun firesWhenWindowMeanExceedsCutoff() {
        val d = SlidingWindowDetector(DetectorConfig(cutoff = 0.5f, windowSize = 3))
        assertEquals(emptyList<Long>(), feed(d, listOf(0.9f, 0.9f)))         // window not full
        assertNotNull(d.onProbability(0.9f, 6))
    }

    @Test
    fun meanEqualToCutoffDoesNotFire() {
        val d = SlidingWindowDetector(DetectorConfig(cutoff = 0.5f, windowSize = 2))
        assertTrue(feed(d, listOf(0.5f, 0.5f, 0.5f)).isEmpty())
    }

    @Test
    fun cooldownAndRearm() {
        val d = SlidingWindowDetector(DetectorConfig(cutoff = 0.5f, windowSize = 1, cooldownMs = 100))
        assertNotNull(d.onProbability(0.9f, 0))
        // Still high: not re-armed, and in cooldown.
        assertNull(d.onProbability(0.9f, 3))
        // After the cooldown but never dropped below: still not re-armed.
        assertNull(d.onProbability(0.9f, 20))
        assertNull(d.onProbability(0.1f, 23))
        assertNotNull(d.onProbability(0.9f, 26))
    }

    @Test
    fun suppressSkipsInferences() {
        val d = SlidingWindowDetector(DetectorConfig(cutoff = 0.5f, windowSize = 1))
        d.suppress(2)
        assertNull(d.onProbability(0.9f, 0))
        assertNull(d.onProbability(0.1f, 3))
        assertNotNull(d.onProbability(0.9f, 6))
    }

    @Test
    fun configCanChangeAtRuntime() {
        val d = SlidingWindowDetector(DetectorConfig(cutoff = 0.95f, windowSize = 1))
        assertNull(d.onProbability(0.9f, 0))
        d.config = DetectorConfig(cutoff = 0.8f, windowSize = 1)
        assertNotNull(d.onProbability(0.9f, 3))
    }

    private fun det(id: String, frame: Long, score: Float, cutoff: Float = 0.5f) = Detection(id, frame, score, score, cutoff)

    @Test
    fun arbiterReleasesAtOnceWhenNoOtherModelIsRising() {
        val a = DetectionArbiter(30)
        assertEquals(listOf("a"), a.offer(listOf(det("a", 100, 0.9f)), 101) { false }.map { it.wakeWordId })
    }

    @Test
    fun arbiterKeepsHighestNormalisedScoreWithinWindow() {
        val a = DetectionArbiter(30)
        assertTrue(a.offer(listOf(det("a", 100, 0.6f)), 101) { true }.isEmpty())
        assertTrue(a.offer(listOf(det("b", 110, 0.95f, cutoff = 0.9f)), 111) { true }.isEmpty())
        // a: 1.2x its cutoff, b: 1.06x -> a wins once the window has passed.
        assertEquals(listOf("a"), a.offer(emptyList(), 131) { true }.map { it.wakeWordId })
        assertTrue(a.offer(emptyList(), 200) { true }.isEmpty())
    }

    @Test
    fun arbiterReleasesEveryCandidateOutsideTheWindow() {
        val a = DetectionArbiter(30)
        val out = a.offer(listOf(det("a", 0, 0.9f), det("b", 50, 0.9f), det("c", 100, 0.9f)), 101) { false }
        assertEquals(listOf("a", "b", "c"), out.map { it.wakeWordId })
    }
}
