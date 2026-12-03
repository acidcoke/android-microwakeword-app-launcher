package io.github.acidcoke.wwlauncher.wakeword

import io.github.acidcoke.wwlauncher.wakeword.detect.DetectorConfig
import io.github.acidcoke.wwlauncher.wakeword.engine.MicroFrontend
import io.github.acidcoke.wwlauncher.wakeword.engine.MicroWakeWordModel
import io.github.acidcoke.wwlauncher.wakeword.engine.ModelLoadResult

/**
 * Offline runs of a model over a clip: the "would trigger?" test of a false-positive entry,
 * practice mode, the DTW anchor of imported audio and the noise check of new models.
 */
object ModelAnalysis {

    class Result(
        /** Features of the clip (without the warm-up noise). */
        val features: FeatureMatrix,
        /** Probability of each inference and the clip frame that completed it. */
        val probabilities: FloatArray,
        val frames: IntArray,
        /** Highest sliding-window mean, and the clip frame where it was reached. */
        val peakMean: Float,
        val peakFrame: Int,
        /** Frame of the first detection, or -1. */
        val firstDetectionFrame: Int,
        val detections: Int,
    ) {
        val detected: Boolean get() = firstDetectionFrame >= 0

        /** Where to anchor the reject-set window: the first detection, else the peak. */
        val anchorFrame: Int get() = if (detected) firstDetectionFrame else peakFrame

        /** The reject-set features of this clip. */
        fun anchorWindow(frames: Int = io.github.acidcoke.wwlauncher.wakeword.fp.RejectSet.WINDOW_FRAMES): FeatureMatrix =
            features.window(anchorFrame, frames)
    }

    /**
     * Runs [model] over [pcm] after [warmUpSeconds] of seeded noise (so the frontend is in
     * the same primed state as during live listening), followed by half a second of noise
     * so a detection right at the end still completes.
     */
    fun analyze(
        model: MicroWakeWordModel,
        pcm: ShortArray,
        config: DetectorConfig,
        warmUpSeconds: Float = 2f,
    ): Result {
        val warm = WarmupNoise.pcm(warmUpSeconds)
        val tail = WarmupNoise.pcm(0.5f, seed = 7L)
        val all = ShortArray(warm.size + pcm.size + tail.size)
        warm.copyInto(all)
        pcm.copyInto(all, warm.size)
        tail.copyInto(all, warm.size + pcm.size)

        val features = MicroFrontend.computeFeatures(all)
        val skip = MicroFrontend.computeFeatures(warm).frames
        model.reset()
        val raw = IntArray(features.frames + 2)
        val idx = IntArray(features.frames + 2)
        val count = model.process(features.data, 0, features.frames, raw, idx)

        val detector = io.github.acidcoke.wwlauncher.wakeword.detect.SlidingWindowDetector(config.copy(cooldownMs = 1000))
        val probs = ArrayList<Float>()
        val frames = ArrayList<Int>()
        var peakMean = 0f
        var peakFrame = -1
        var first = -1
        var detections = 0
        for (i in 0 until count) {
            val p = model.probability(raw[i])
            val hit = detector.onProbability(p, idx[i].toLong())
            if (idx[i] < skip) continue
            val clipFrame = idx[i] - skip
            probs += p
            frames += clipFrame
            if (detector.currentMean > peakMean) {
                peakMean = detector.currentMean
                peakFrame = clipFrame
            }
            if (hit != null) {
                detections++
                if (first < 0) first = clipFrame
            }
        }
        val clip = features.slice(skip, features.frames)
        if (peakFrame < 0) peakFrame = (clip.frames - 1).coerceAtLeast(0)
        return Result(clip, probs.toFloatArray(), frames.toIntArray(), peakMean, peakFrame.coerceAtMost(clip.frames - 1).coerceAtLeast(0), first, detections)
    }
}

/** Validation of a model before it is installed (plan §13.2). */
object ModelValidator {
    const val MAX_MODEL_BYTES = 1024 * 1024

    sealed interface Result {
        data class Valid(val manifest: ModelManifest, val stride: Int, val arenaUsed: Int, val noisePeak: Float) : Result
        data class Invalid(val reason: String) : Result
    }

    fun validate(manifestJson: String, modelBytes: ByteArray): Result {
        val manifest = try {
            ModelManifest.parse(manifestJson)
        } catch (e: IllegalArgumentException) {
            return Result.Invalid(e.message ?: "Invalid manifest")
        }
        if (modelBytes.size > MAX_MODEL_BYTES) {
            return Result.Invalid("The model is ${modelBytes.size / 1024} KB; the limit is ${MAX_MODEL_BYTES / 1024} KB")
        }
        val model = when (val r = MicroWakeWordModel.load(modelBytes)) {
            is ModelLoadResult.Failure -> return Result.Invalid(r.message)
            is ModelLoadResult.Success -> r.model
        }
        model.use {
            val config = DetectorConfig(manifest.micro.probabilityCutoff, manifest.micro.slidingWindowSize)
            var worst = 0f
            // Sanity check: two seconds of quiet and of loud noise must not trigger it.
            for (sigma in doubleArrayOf(25.0, 2000.0)) {
                val noise = WarmupNoise.pcm(2f, sigma, seed = 99L)
                val r = ModelAnalysis.analyze(model, noise, config)
                worst = maxOf(worst, r.peakMean)
                if (r.detected) {
                    return Result.Invalid("The model detects \"${manifest.wakeWord}\" in plain noise; it would trigger constantly")
                }
            }
            return Result.Valid(manifest, model.info.stride, model.info.arenaUsed, worst)
        }
    }
}
