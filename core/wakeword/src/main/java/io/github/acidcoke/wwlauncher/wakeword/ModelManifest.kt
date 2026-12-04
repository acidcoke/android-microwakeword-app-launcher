package io.github.acidcoke.wwlauncher.wakeword

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** ESPHome microWakeWord manifest (the `.json` next to a `.tflite`). */
@Serializable
data class ModelManifest(
    val type: String,
    @SerialName("wake_word") val wakeWord: String,
    val author: String? = null,
    val website: String? = null,
    val model: String,
    @SerialName("trained_languages") val trainedLanguages: List<String> = emptyList(),
    val version: Int = 1,
    val micro: MicroSettings,
) {
    @Serializable
    data class MicroSettings(
        @SerialName("probability_cutoff") val probabilityCutoff: Float,
        @SerialName("sliding_window_size") val slidingWindowSize: Int,
        /** Absent in v1 manifests, which always used 10 ms. */
        @SerialName("feature_step_size") val featureStepSize: Int = 10,
        @SerialName("tensor_arena_size") val tensorArenaSize: Int? = null,
        @SerialName("minimum_esphome_version") val minimumEsphomeVersion: String? = null,
    )

    /** Problems that make the manifest unusable, empty if it is fine. */
    fun problems(): List<String> = buildList {
        if (type != "micro") add("Manifest type is \"$type\", expected \"micro\"")
        if (wakeWord.isBlank()) add("The wake_word field is empty")
        if (model.isBlank()) add("The model field is empty")
        if (!(micro.probabilityCutoff > 0f && micro.probabilityCutoff <= 1f)) {
            add("probability_cutoff must be above 0 and at most 1")
        }
        if (micro.slidingWindowSize !in 1..100) add("sliding_window_size must be between 1 and 100")
        if (micro.featureStepSize != SUPPORTED_STEP_MS) {
            add("feature_step_size ${micro.featureStepSize} ms is not supported (only $SUPPORTED_STEP_MS ms)")
        }
    }

    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        const val SUPPORTED_STEP_MS = 10

        /**
         * The highest cutoff a model runs at. The detector fires when the window's mean is *above* the
         * cutoff, so a manifest's 1.0 would never fire; such models are run at this instead, as the
         * Voice Incubator does (one catalog model heard nothing at 1.0 and all its test clips at 0.99).
         */
        const val MAX_CUTOFF = 0.99f

        val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            prettyPrint = true
            encodeDefaults = true
        }

        /**
         * Parses a manifest; throws [IllegalArgumentException] with a readable reason.
         * A cutoff above [MAX_CUTOFF] comes back as [MAX_CUTOFF].
         */
        fun parse(text: String): ModelManifest {
            val manifest = try {
                json.decodeFromString(serializer(), text)
            } catch (e: Exception) {
                throw IllegalArgumentException("Not a microWakeWord manifest: ${e.message?.lineSequence()?.firstOrNull()}", e)
            }
            val problems = manifest.problems()
            require(problems.isEmpty()) { problems.joinToString("; ") }
            if (manifest.micro.probabilityCutoff <= MAX_CUTOFF) return manifest
            return manifest.copy(micro = manifest.micro.copy(probabilityCutoff = MAX_CUTOFF))
        }

        /**
         * Orders candidate manifest file names so the result does not depend on zip or picker order.
         * Tater's catalog ships `x.esphome.json` beside `x.json` with the same content: the plain one comes first.
         */
        fun preferredOrder(names: Collection<String>): List<String> =
            names.sortedWith(compareBy<String>({ it.endsWith(".esphome.json", ignoreCase = true) }, { it.lowercase() }))
    }
}
