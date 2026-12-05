package io.github.acidcoke.wwlauncher.wakeword

import io.github.acidcoke.wwlauncher.wakeword.engine.MicroWakeWordModel
import io.github.acidcoke.wwlauncher.wakeword.fp.FeatureDtw
import io.github.acidcoke.wwlauncher.wakeword.fp.RejectEntry
import io.github.acidcoke.wwlauncher.wakeword.fp.RejectSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RejectSetTest {

    /** Reject-set window of a clip, anchored where [model] fires (or peaks). */
    private fun window(model: String, pcm: ShortArray): FeatureMatrix =
        MicroWakeWordModel.loadOrThrow(TestData.modelBytes(model)).use {
            ModelAnalysis.analyze(it, pcm, TestData.config(model)).anchorWindow()
        }

    @Test
    fun identicalClipHasZeroDistance() {
        val w = window("alexa", TestData.clip("alexa"))
        assertEquals(0f, FeatureDtw.distance(w, w), 1e-6f)
    }

    @Test
    fun thresholdSeparatesReplaysFromOtherSounds() {
        val names = listOf("alexa", "hey_jarvis", "hey_mycroft", "okay_nabu", "stop")
        val replay = mutableListOf<Float>()
        val different = mutableListOf<Float>()
        for (name in names) {
            val original = window(name, TestData.clip(name))
            // A "replay": quieter and with different background noise.
            for ((gain, sigma) in listOf(0.5f to 60.0, 0.25f to 30.0, 1.0f to 120.0)) {
                val r = TestData.withNoise(TestData.scaled(TestData.clip(name), gain), sigma, seed = 5L + name.length)
                replay += FeatureDtw.distance(original, window(name, r))
            }
            for (other in names + listOf("neg_okay_no_problem", "neg_hey_there", "neg_weather")) {
                if (other == name) continue
                different += FeatureDtw.distance(original, window(name, TestData.clip(other)))
            }
        }
        println("replay distances:    min=%.3f max=%.3f".format(replay.min(), replay.max()))
        println("different distances: min=%.3f max=%.3f".format(different.min(), different.max()))
        assertTrue("replays must be under the default threshold: ${replay.max()}", replay.max() < RejectSet.DEFAULT_THRESHOLD)
        assertTrue("other sounds must be over it: ${different.min()}", different.min() > RejectSet.DEFAULT_THRESHOLD)
    }

    @Test
    fun rejectSetMatchesOnlyItsWakeWords() {
        val fp = window("hey_mycroft", TestData.clip("alexa"))
        val set = RejectSet(listOf(RejectEntry(1, setOf("hey_mycroft"), fp, RejectSet.DEFAULT_THRESHOLD)))
        val replay = window("hey_mycroft", TestData.withNoise(TestData.scaled(TestData.clip("alexa"), 0.6f), 50.0, 3))
        assertNotNull(set.match("hey_mycroft", replay))
        assertNull(set.match("alexa", replay))
        assertNull(set.match("hey_mycroft", window("hey_mycroft", TestData.clip("hey_mycroft"))))
    }

    @Test
    fun explicitOnlySkipsEntriesForAllWakeWords() {
        val fp = window("stop", TestData.clip("alexa"))
        val replay = window("stop", TestData.withNoise(TestData.scaled(TestData.clip("alexa"), 0.6f), 50.0, 3))
        val forAll = RejectSet(listOf(RejectEntry(1, null, fp, RejectSet.DEFAULT_THRESHOLD)))
        assertNotNull(forAll.match("stop", replay))
        assertNull(forAll.match("stop", replay, explicitOnly = true))
        val forStop = RejectSet(listOf(RejectEntry(2, setOf("stop"), fp, RejectSet.DEFAULT_THRESHOLD)))
        assertNotNull(forStop.match("stop", replay, explicitOnly = true))
    }

    @Test
    fun calibrationKeepsTruePositivesOutside() {
        val tp = window("hey_mycroft", TestData.clip("hey_mycroft"))
        val fp = window("hey_mycroft", TestData.clip("alexa"))
        val t = RejectSet.calibrate(fp, listOf(tp))
        assertTrue(t <= RejectSet.DEFAULT_THRESHOLD)
        assertTrue(FeatureDtw.distance(fp, tp) > t)
        // An entry that *is* the wake word conflicts with the true positives.
        assertTrue(RejectSet.conflictsWithTruePositives(tp, listOf(tp)))
    }
}
