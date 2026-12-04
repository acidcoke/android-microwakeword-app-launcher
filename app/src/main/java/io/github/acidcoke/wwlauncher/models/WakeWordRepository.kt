package io.github.acidcoke.wwlauncher.models

import android.content.Context
import io.github.acidcoke.wwlauncher.data.AppDatabase
import io.github.acidcoke.wwlauncher.data.BindingEntity
import io.github.acidcoke.wwlauncher.data.ModelSource
import io.github.acidcoke.wwlauncher.data.WakeWordEntity
import io.github.acidcoke.wwlauncher.data.WakeWordWithBinding
import io.github.acidcoke.wwlauncher.wakeword.ModelManifest
import io.github.acidcoke.wwlauncher.wakeword.ModelValidator
import io.github.acidcoke.wwlauncher.wakeword.detect.DetectorConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Sensitivity presets (plan §12.4): the raw cutoff stays available under "Advanced". */
enum class Sensitivity(val label: String) {
    LOW("Low"), MEDIUM("Medium"), HIGH("High");

    /**
     * Cutoff for this preset. MEDIUM is the manifest's own cutoff. For the bundled words LOW and HIGH come from
     * [BUNDLED_PRESETS]; for any other word they are derived from the manifest's cutoff.
     */
    fun cutoff(manifestCutoff: Float, wakeWordId: String? = null): Float {
        bundled(wakeWordId, manifestCutoff)?.let { p ->
            return when (this) {
                LOW -> p.low
                MEDIUM -> manifestCutoff
                HIGH -> p.high
            }
        }
        return when (this) {
            LOW -> manifestCutoff + (1f - manifestCutoff) * 0.5f
            MEDIUM -> manifestCutoff
            HIGH -> (manifestCutoff - 0.1f).coerceAtLeast(0.3f)
        }
    }

    /** LOW and HIGH cutoffs of one bundled wake word. */
    data class Presets(val low: Float, val high: Float)

    companion object {
        /**
         * Per-word presets for the bundled models (plan §4.4). The words are not equally prone to false wakes:
         * the Voice Incubator measured the detector's own false wakes per hour on speech, music and dinner-party
         * audio (OHF-Voice/voice-incubator DESIGN.md, "Cutoffs" and "No VAD gate"):
         * - okay_nabu: 0.14/h at 0.5, 0.04/h at 0.69, none at 0.85. HIGH = 0.69.
         * - hey_jarvis: 0.8/h at 0.5, 0.2/h at 0.7, none at 0.95. HIGH = 0.85, between the last two.
         * - hey_mycroft: 5.1/h at 0.5, 2.7/h at 0.7, still 0.9/h at 0.95: the trigger-happy one, so its HIGH
         *   stays close to the manifest (0.90) rather than 0.1 below it.
         * Their own defaults (0.4 / 0.5 / 0.7) rely on a second check on the server; this app has none by
         * default, so MEDIUM stays the manifest's cutoff. To be confirmed on real recordings.
         */
        val BUNDLED_PRESETS = mapOf(
            "okay_nabu" to Presets(low = 0.92f, high = 0.69f),
            "hey_jarvis" to Presets(low = 0.985f, high = 0.85f),
            "hey_mycroft" to Presets(low = 0.975f, high = 0.90f),
        )

        /** The bundled presets, if they still bracket the manifest's cutoff (an updated model may move it). */
        private fun bundled(wakeWordId: String?, manifestCutoff: Float): Presets? =
            BUNDLED_PRESETS[wakeWordId]?.takeIf { it.low > manifestCutoff && it.high < manifestCutoff }

        /**
         * A bundled word's preset chosen before it had its own presets is stored as the generic rule's cutoff.
         * Returns that preset's per-word cutoff, so the choice is kept; null if nothing needs to change.
         * Never makes a word less sensitive than the user had it (hey_mycroft's High is 0.90 where the
         * generic High was 0.85): then the cutoff stays and shows as "Custom".
         */
        fun migrated(cutoff: Float, manifestCutoff: Float, wakeWordId: String): Float? {
            if (bundled(wakeWordId, manifestCutoff) == null || of(cutoff, manifestCutoff, wakeWordId) != null) return null
            val old = of(cutoff, manifestCutoff) ?: return null
            return old.cutoff(manifestCutoff, wakeWordId).takeIf { it <= cutoff }
        }

        fun of(cutoff: Float, manifestCutoff: Float, wakeWordId: String? = null): Sensitivity? =
            entries.firstOrNull { kotlin.math.abs(it.cutoff(manifestCutoff, wakeWordId) - cutoff) < 0.0005f }
    }
}

sealed interface InstallResult {
    data class Installed(val id: String) : InstallResult
    data class Invalid(val reason: String) : InstallResult

    /** A custom model with the same wake_word exists: offer to update it (plan §13.3). */
    data class SameWakeWordExists(val existing: WakeWordEntity) : InstallResult
}

class WakeWordRepository(private val context: Context, private val db: AppDatabase) {
    private val dao = db.wakeWords()
    private val customDir = File(context.filesDir, "wakewords")

    fun observeVisible(): Flow<List<WakeWordWithBinding>> = dao.observeVisible()
    fun observe(id: String): Flow<WakeWordWithBinding?> = dao.observe(id)
    suspend fun get(id: String): WakeWordEntity? = dao.get(id)
    suspend fun all(): List<WakeWordWithBinding> = dao.allWithBindings()

    fun manifestOf(w: WakeWordEntity): ModelManifest = ModelManifest.parse(w.manifestJson)

    fun detectorConfig(w: WakeWordEntity, cutoff: Float = w.cutoff) =
        DetectorConfig(cutoff.coerceIn(0.01f, 0.999f), w.windowSize.coerceIn(1, DetectorConfig.MAX_WINDOW), w.cooldownMs)

    /** Adds the models in assets/wakeword (once), keeping the user's settings on updates. */
    suspend fun syncBundled() = withContext(Dispatchers.IO) {
        val names = context.assets.list(ASSET_DIR).orEmpty().filter { it.endsWith(".json") }
        for ((index, name) in names.sorted().withIndex()) {
            val text = context.assets.open("$ASSET_DIR/$name").use { it.readBytes().decodeToString() }
            val manifest = runCatching { ModelManifest.parse(text) }.getOrNull() ?: continue
            val id = name.removeSuffix(".json")
            val source = if (id == STOP_ID) ModelSource.INTERNAL else ModelSource.BUNDLED
            val existing = dao.get(id)
            val entity = WakeWordEntity(
                id = id,
                name = manifest.wakeWord,
                phrase = manifest.wakeWord,
                source = source,
                modelPath = "asset:$ASSET_DIR/${manifest.model}",
                manifestJson = text,
                cutoff = manifest.micro.probabilityCutoff,
                windowSize = manifest.micro.slidingWindowSize,
                author = manifest.author,
                languages = manifest.trainedLanguages.joinToString(","),
                modelVersion = manifest.version,
                sortOrder = index,
                spokenAs = DEFAULT_SPOKEN_AS[id],
            )
            if (existing == null) {
                dao.upsert(entity)
            } else if (existing.manifestJson != text) {
                dao.update(existing.copy(manifestJson = text, modelPath = entity.modelPath, modelVersion = manifest.version, phrase = manifest.wakeWord))
            }
            if (existing != null) {
                Sensitivity.migrated(existing.cutoff, manifest.micro.probabilityCutoff, id)?.let { dao.setSensitivity(id, it, existing.windowSize) }
            }
        }
    }

    suspend fun modelBytes(w: WakeWordEntity): ByteArray = withContext(Dispatchers.IO) {
        if (w.modelPath.startsWith("asset:")) {
            context.assets.open(w.modelPath.removePrefix("asset:")).use { it.readBytes() }
        } else {
            File(w.modelPath).readBytes()
        }
    }

    /**
     * Validates (plan §13.2) and installs a custom model into filesDir/wakewords/<uuid>/.
     * With [replaceId], updates that model in place and keeps its bindings and sensitivity.
     */
    suspend fun install(manifestJson: String, modelBytes: ByteArray, replaceId: String? = null): InstallResult = withContext(Dispatchers.Default) {
        val valid = when (val r = ModelValidator.validate(manifestJson, modelBytes)) {
            is ModelValidator.Result.Invalid -> return@withContext InstallResult.Invalid(r.reason)
            is ModelValidator.Result.Valid -> r
        }
        val manifest = valid.manifest
        if (replaceId == null) {
            dao.findCustomByPhrase(manifest.wakeWord)?.let { return@withContext InstallResult.SameWakeWordExists(it) }
        }
        val old = replaceId?.let { dao.get(it) }
        val id = old?.id ?: ("custom-" + UUID.randomUUID().toString().take(8))
        val dir = File(customDir, id).apply { mkdirs() }
        val modelFile = File(dir, "model.tflite")
        withContext(Dispatchers.IO) {
            modelFile.writeBytes(modelBytes)
            File(dir, "manifest.json").writeText(manifestJson)
        }
        val entity = (old ?: WakeWordEntity(
            id = id,
            name = manifest.wakeWord,
            phrase = manifest.wakeWord,
            source = ModelSource.CUSTOM,
            modelPath = modelFile.absolutePath,
            manifestJson = manifestJson,
            cutoff = manifest.micro.probabilityCutoff,
            windowSize = manifest.micro.slidingWindowSize,
            enabled = false,
        )).copy(
            phrase = manifest.wakeWord,
            modelPath = modelFile.absolutePath,
            manifestJson = manifestJson,
            author = manifest.author,
            languages = manifest.trainedLanguages.joinToString(","),
            modelVersion = manifest.version,
        )
        dao.upsert(entity)
        InstallResult.Installed(id)
    }

    /** Deletes a custom model with its files; bindings go with it (cascade). */
    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        val w = dao.get(id) ?: return@withContext
        require(w.source == ModelSource.CUSTOM) { "Only custom wake words can be deleted" }
        File(customDir, id).deleteRecursively()
        dao.delete(id)
    }

    suspend fun rename(id: String, name: String) = dao.rename(id, name.trim().ifEmpty { dao.get(id)?.phrase ?: id })
    suspend fun setEnabled(id: String, enabled: Boolean) = dao.setEnabled(id, enabled)
    suspend fun update(w: WakeWordEntity) = dao.update(w)

    suspend fun setSensitivity(id: String, cutoff: Float, windowSize: Int) =
        dao.setSensitivity(id, cutoff.coerceIn(0.05f, 0.995f), windowSize.coerceIn(1, DetectorConfig.MAX_WINDOW))

    suspend fun bind(wakeWordId: String, packageName: String, activityName: String?, label: String) =
        db.bindings().bind(BindingEntity(wakeWordId = wakeWordId, packageName = packageName, activityName = activityName, label = label))

    suspend fun unbind(wakeWordId: String) = db.bindings().deleteForWakeWord(wakeWordId)

    companion object {
        const val ASSET_DIR = "wakeword"
        const val STOP_ID = "stop"

        /** Spellings of invented names that a speech recogniser lexicon can express (plan §7.4). */
        val DEFAULT_SPOKEN_AS = mapOf("okay_nabu" to "okay nah boo", "hey_mycroft" to "hey my croft")
    }
}
