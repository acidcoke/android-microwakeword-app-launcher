package io.github.acidcoke.wwlauncher.wakeword

import io.github.acidcoke.wwlauncher.wakeword.detect.Detection
import io.github.acidcoke.wwlauncher.wakeword.detect.DetectionArbiter
import io.github.acidcoke.wwlauncher.wakeword.detect.DetectorConfig
import io.github.acidcoke.wwlauncher.wakeword.detect.SlidingWindowDetector
import io.github.acidcoke.wwlauncher.wakeword.engine.MicroFrontend
import io.github.acidcoke.wwlauncher.wakeword.engine.MicroWakeWordModel
import java.io.Closeable

/** One inference result, for the live score meter. */
data class ScoreUpdate(
    val wakeWordId: String,
    val probability: Float,
    val mean: Float,
    val cutoff: Float,
    val frameIndex: Long,
)

/**
 * Runs N wake word models on one audio stream. The frontend runs once per chunk and every
 * active model consumes the same features (plan §3). Detections of models in the same
 * [group][addModel] go through one [DetectionArbiter].
 *
 * All methods are synchronised: [process] runs on the audio thread, configuration changes
 * may come from any thread.
 */
class WakeWordEngine(historySeconds: Int = 6) : Closeable {

    private class Slot(
        val id: String,
        val model: MicroWakeWordModel,
        val detector: SlidingWindowDetector,
        val group: String,
        var active: Boolean,
        val trace: ProbabilityTrace,
    )

    private val frontend = MicroFrontend()
    private val slots = LinkedHashMap<String, Slot>()
    private val arbiters = HashMap<String, DetectionArbiter>()
    private var scratch = ShortArray(0)
    private var rawOut = IntArray(0)
    private var frameOut = IntArray(0)
    private var closed = false

    /** Real-audio features of the last [historySeconds] seconds (for reject-set matching). */
    val history = FeatureRingBuffer(historySeconds * FRAMES_PER_SECOND)

    /** Called for every inference of every active model, on the audio thread. */
    @Volatile
    var scoreListener: ((ScoreUpdate) -> Unit)? = null

    @get:Synchronized
    val frameCount: Long get() = history.totalFrames

    /** Adds a model (the engine takes ownership and closes it on removal). */
    @Synchronized
    fun addModel(id: String, model: MicroWakeWordModel, config: DetectorConfig, group: String = GROUP_WAKE, active: Boolean = true) {
        removeModel(id)
        val slot = Slot(id, model, SlidingWindowDetector(config), group, false, ProbabilityTrace(TRACE_INFERENCES))
        slots[id] = slot
        if (active) activate(slot)
    }

    @Synchronized
    fun removeModel(id: String) {
        slots.remove(id)?.model?.close()
    }

    @Synchronized
    fun ids(): Set<String> = slots.keys.toSet()

    @Synchronized
    fun isActive(id: String): Boolean = slots[id]?.active == true

    @Synchronized
    fun setConfig(id: String, config: DetectorConfig) {
        slots[id]?.detector?.config = config
    }

    /**
     * Switches a model on or off without unloading it. Switching on primes its streaming
     * state with the last two seconds of real features, so it can fire right away.
     */
    @Synchronized
    fun setActive(id: String, active: Boolean) {
        val slot = slots[id] ?: return
        if (active && !slot.active) activate(slot) else if (!active) slot.active = false
    }

    private fun activate(slot: Slot) {
        slot.model.reset()
        slot.detector.reset()
        slot.trace.clear()
        val catchUp = history.copyLast(CATCH_UP_FRAMES)
        if (catchUp.frames > 0) {
            ensureOut(catchUp.frames)
            val n = slot.model.process(catchUp.data, 0, catchUp.frames, rawOut, frameOut)
            slot.detector.suppress(n)
            val base = history.totalFrames - catchUp.frames
            for (i in 0 until n) {
                val p = slot.model.probability(rawOut[i])
                slot.trace.add(base + frameOut[i], p)
                slot.detector.onProbability(p, base + frameOut[i])
            }
        }
        slot.active = true
    }

    /**
     * Primes the frontend's noise estimate and every model's state with seeded noise,
     * faster than real time. Call once after creating the engine and adding models.
     */
    @Synchronized
    fun warmUp(pcm: ShortArray = WarmupNoise.pcm()) {
        val frames = MicroFrontend.maxFramesFor(pcm.size)
        val features = ShortArray(frames * FeatureMatrix.CHANNELS)
        val n = frontend.process(pcm, 0, pcm.size, features, frames)
        ensureOut(n)
        for (slot in slots.values) {
            slot.model.reset()
            slot.model.process(features, 0, n, rawOut, frameOut)
            slot.detector.reset()
        }
    }

    /** Feeds 16 kHz mono PCM16 audio. Returns the detections released by the arbiters. */
    @Synchronized
    fun process(pcm: ShortArray, offset: Int = 0, length: Int = pcm.size - offset): List<Detection> {
        check(!closed) { "closed" }
        val maxFrames = MicroFrontend.maxFramesFor(length)
        if (scratch.size < maxFrames * FeatureMatrix.CHANNELS) scratch = ShortArray(maxFrames * FeatureMatrix.CHANNELS)
        val n = frontend.process(pcm, offset, length, scratch, maxFrames)
        if (n == 0) return emptyList()
        val base = history.totalFrames
        history.append(scratch, n)
        ensureOut(n)

        val listener = scoreListener
        var hits: MutableMap<String, MutableList<Detection>>? = null
        for (slot in slots.values) {
            if (!slot.active) continue
            val count = slot.model.process(scratch, 0, n, rawOut, frameOut)
            for (i in 0 until count) {
                val frame = base + frameOut[i]
                val p = slot.model.probability(rawOut[i])
                slot.trace.add(frame, p)
                val hit = slot.detector.onProbability(p, frame)
                val cutoff = slot.detector.config.cutoff
                listener?.invoke(ScoreUpdate(slot.id, p, slot.detector.currentMean, cutoff, frame))
                if (hit != null) {
                    if (hits == null) hits = HashMap()
                    hits.getOrPut(slot.group) { ArrayList(1) } +=
                        Detection(slot.id, hit.frameIndex, hit.score, hit.peak, cutoff)
                }
            }
        }

        val now = history.totalFrames
        var released: MutableList<Detection>? = null
        val groups = if (hits == null) arbiters.keys.toList() else (arbiters.keys + hits.keys).distinct()
        for (group in groups) {
            val arbiter = arbiters.getOrPut(group) { DetectionArbiter(ARBITER_WINDOW_FRAMES) }
            val out = arbiter.offer(hits?.get(group).orEmpty(), now) { id -> othersRising(group, id) }
            if (out.isNotEmpty()) {
                if (released == null) released = ArrayList(1)
                released += out
            }
        }
        return released ?: emptyList()
    }

    private fun othersRising(group: String, id: String): Boolean = slots.values.any {
        it.active && it.group == group && it.id != id && it.detector.currentMean >= RISING_FRACTION * it.detector.config.cutoff
    }

    /** Recent (frame, probability) pairs of one model, oldest first. */
    @Synchronized
    fun trace(id: String): ProbabilityTrace.Snapshot? = slots[id]?.trace?.snapshot()

    /** Current window mean of a model (0 when inactive). */
    @Synchronized
    fun currentMean(id: String): Float = slots[id]?.takeIf { it.active }?.detector?.currentMean ?: 0f

    private fun ensureOut(frames: Int) {
        if (rawOut.size < frames + 2) {
            rawOut = IntArray(frames + 2)
            frameOut = IntArray(frames + 2)
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        slots.values.forEach { it.model.close() }
        slots.clear()
        frontend.close()
    }

    companion object {
        const val FRAMES_PER_SECOND = 100
        const val GROUP_WAKE = "wake"
        const val GROUP_INTERNAL = "internal"
        private const val CATCH_UP_FRAMES = 200
        private const val TRACE_INFERENCES = 200
        private const val ARBITER_WINDOW_FRAMES = 30
        private const val RISING_FRACTION = 0.5f
    }
}

/** Ring of the last inferences of one model. */
class ProbabilityTrace(private val capacity: Int) {
    private val frames = LongArray(capacity)
    private val values = FloatArray(capacity)
    private var head = 0
    private var size = 0

    fun add(frame: Long, probability: Float) {
        frames[head] = frame
        values[head] = probability
        head = (head + 1) % capacity
        if (size < capacity) size++
    }

    fun clear() {
        head = 0
        size = 0
    }

    fun snapshot(): Snapshot {
        val f = LongArray(size)
        val v = FloatArray(size)
        for (i in 0 until size) {
            val idx = (head - size + i + capacity) % capacity
            f[i] = frames[idx]
            v[i] = values[idx]
        }
        return Snapshot(f, v)
    }

    class Snapshot(val frames: LongArray, val probabilities: FloatArray)
}
