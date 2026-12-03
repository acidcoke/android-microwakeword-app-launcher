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
        if (!(micro.probabilityCutoff > 0f && micro.probabilityCutoff < 1f)) {
            add("probability_cutoff must be between 0 and 1")
        }
        if (micro.slidingWindowSize !in 1..100) add("sliding_window_size must be between 1 and 100")
        if (micro.featureStepSize != SUPPORTED_STEP_MS) {
            add("feature_step_size ${micro.featureStepSize} ms is not supported (only $SUPPORTED_STEP_MS ms)")
        }
    }

    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        const val SUPPORTED_STEP_MS = 10

        val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            prettyPrint = true
            encodeDefaults = true
        }

        /** Parses a manifest; throws [IllegalArgumentException] with a readable reason. */
        fun parse(text: String): ModelManifest {
            val manifest = try {
                json.decodeFromString(serializer(), text)
            } catch (e: Exception) {
                throw IllegalArgumentException("Not a microWakeWord manifest: ${e.message?.lineSequence()?.firstOrNull()}", e)
            }
            val problems = manifest.problems()
            require(problems.isEmpty()) { problems.joinToString("; ") }
            return manifest
        }
    }
}
