package io.github.acidcoke.wwlauncher.wakeword

import io.github.acidcoke.wwlauncher.wakeword.engine.LoadError
import io.github.acidcoke.wwlauncher.wakeword.engine.MicroWakeWordModel
import io.github.acidcoke.wwlauncher.wakeword.engine.ModelLoadResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ModelValidatorTest {

    @Test
    fun bundledModelsAreValid() {
        for (name in TestData.modelNames) {
            val r = ModelValidator.validate(File(TestData.modelsDir, "$name.json").readText(), TestData.modelBytes(name))
            assertTrue("$name: $r", r is ModelValidator.Result.Valid)
            r as ModelValidator.Result.Valid
            assertEquals(3, r.stride)
            assertTrue(r.noisePeak < r.manifest.micro.probabilityCutoff)
        }
    }

    @Test
    fun garbageIsRejectedWithReason() {
        val r = MicroWakeWordModel.load(ByteArray(1000) { it.toByte() })
        assertTrue(r is ModelLoadResult.Failure)
        assertEquals(LoadError.INVALID_MODEL, (r as ModelLoadResult.Failure).error)
    }

    @Test
    fun truncatedModelIsRejected() {
        val bytes = TestData.modelBytes("alexa")
        val r = MicroWakeWordModel.load(bytes.copyOf(bytes.size / 2))
        assertTrue(r is ModelLoadResult.Failure)
    }

    @Test
    fun manifestProblemsAreReported() {
        val bad = """{"type":"openwakeword","wake_word":"x","model":"x.tflite","micro":{"probability_cutoff":1.5,"sliding_window_size":5,"feature_step_size":20}}"""
        val r = ModelValidator.validate(bad, TestData.modelBytes("alexa"))
        assertTrue(r is ModelValidator.Result.Invalid)
        val reason = (r as ModelValidator.Result.Invalid).reason
        assertTrue(reason, "micro" in reason && "probability_cutoff" in reason && "feature_step_size" in reason)
    }

    @Test
    fun v1ManifestDefaultsTo10ms() {
        val m = ModelManifest.parse("""{"type":"micro","wake_word":"Hi","model":"hi.tflite","micro":{"probability_cutoff":0.5,"sliding_window_size":5}}""")
        assertEquals(10, m.micro.featureStepSize)
        assertEquals(m, ModelManifest.parse(m.toJson()))
    }
}
