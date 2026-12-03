package io.github.acidcoke.wwlauncher.wakeword.engine

import java.io.Closeable

/** Why a model could not be loaded (codes match mww::LoadError). */
enum class LoadError(val code: Int) {
    TOO_LARGE(1),
    INVALID_MODEL(2),
    SCHEMA_VERSION(3),
    UNSUPPORTED_OP(4),
    ALLOCATION_FAILED(5),
    BAD_INPUT(6),
    BAD_OUTPUT(7),
    INVOKE_FAILED(8),
    UNKNOWN(-1),
    ;

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

data class ModelInfo(
    /** Feature frames per inference (input shape [1, stride, 40]). */
    val stride: Int,
    val inputScale: Float,
    val inputZeroPoint: Int,
    val outputScale: Float,
    val outputZeroPoint: Int,
    val arenaSize: Int,
    val arenaUsed: Int,
)

sealed interface ModelLoadResult {
    data class Success(val model: MicroWakeWordModel) : ModelLoadResult
    data class Failure(val error: LoadError, val message: String) : ModelLoadResult
}

/**
 * A streaming microWakeWord model running in TensorFlow Lite Micro. Feed it frontend
 * frames; every `stride` frames it runs once and yields one probability.
 *
 * Not thread-safe.
 */
class MicroWakeWordModel private constructor(private var handle: Long, val info: ModelInfo) : Closeable {

    /**
     * Feeds [frames] frames of [features] starting at frame [firstFrame]. For each inference
     * that runs, its raw output goes to [rawOut] and the index of the frame that completed it
     * to [frameOut]. Returns the number of inferences.
     */
    fun process(features: ShortArray, firstFrame: Int, frames: Int, rawOut: IntArray, frameOut: IntArray? = null): Int {
        check(handle != 0L) { "closed" }
        return NativeEngine.modelProcess(handle, features, firstFrame, frames, rawOut, frameOut)
    }

    /** Raw quantised output to a probability in [0, 1]. */
    fun probability(raw: Int): Float = ((raw - info.outputZeroPoint) * info.outputScale).coerceIn(0f, 1f)

    /** Clears the streaming state and any partial stride. */
    fun reset(): Boolean = handle != 0L && NativeEngine.modelReset(handle)

    override fun close() {
        if (handle != 0L) {
            NativeEngine.modelDestroy(handle)
            handle = 0L
        }
    }

    companion object {
        private val ARENA_SIZES = intArrayOf(128 * 1024, 512 * 1024)

        /** Loads (and fully validates) a model from its .tflite bytes. */
        fun load(bytes: ByteArray): ModelLoadResult {
            var last: ModelLoadResult.Failure? = null
            for (arena in ARENA_SIZES) {
                val err = IntArray(1)
                val handle = NativeEngine.modelCreate(bytes, arena, err)
                if (handle != 0L) {
                    val v = FloatArray(7)
                    NativeEngine.modelInfo(handle, v)
                    val info = ModelInfo(
                        stride = v[0].toInt(),
                        inputScale = v[1],
                        inputZeroPoint = v[2].toInt(),
                        outputScale = v[3],
                        outputZeroPoint = v[4].toInt(),
                        arenaSize = v[5].toInt(),
                        arenaUsed = v[6].toInt(),
                    )
                    return ModelLoadResult.Success(MicroWakeWordModel(handle, info))
                }
                val error = LoadError.of(err[0])
                last = ModelLoadResult.Failure(error, NativeEngine.modelLastError() ?: error.name)
                if (error != LoadError.ALLOCATION_FAILED) break
            }
            return last!!
        }

        fun loadOrThrow(bytes: ByteArray): MicroWakeWordModel = when (val r = load(bytes)) {
            is ModelLoadResult.Success -> r.model
            is ModelLoadResult.Failure -> throw IllegalArgumentException("${r.error}: ${r.message}")
        }
    }
}
