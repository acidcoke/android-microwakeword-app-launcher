package io.github.acidcoke.wwlauncher.wakeword.engine

/**
 * JNI entry points of libmicrowakeword (see src/main/cpp/mww_jni.cc). The methods are
 * registered in JNI_OnLoad. On the JVM (unit tests) the system property
 * `mww.nativeLib` points at a host build of the same library.
 */
internal object NativeEngine {
    init {
        val override = System.getProperty("mww.nativeLib")
        if (override != null) System.load(override) else System.loadLibrary("microwakeword")
    }

    @JvmStatic external fun frontendCreate(stepMs: Int): Long
    @JvmStatic external fun frontendDestroy(handle: Long)
    @JvmStatic external fun frontendReset(handle: Long)
    @JvmStatic external fun frontendProcess(
        handle: Long, samples: ShortArray, offset: Int, length: Int, out: ShortArray, maxFrames: Int,
    ): Int

    @JvmStatic external fun modelCreate(model: ByteArray, arenaSize: Int, errorOut: IntArray): Long
    @JvmStatic external fun modelLastError(): String?
    @JvmStatic external fun modelDestroy(handle: Long)
    @JvmStatic external fun modelReset(handle: Long): Boolean
    @JvmStatic external fun modelInfo(handle: Long, out: FloatArray)
    @JvmStatic external fun modelProcess(
        handle: Long, features: ShortArray, firstFrame: Int, frames: Int, rawOut: IntArray, frameOut: IntArray?,
    ): Int
}
