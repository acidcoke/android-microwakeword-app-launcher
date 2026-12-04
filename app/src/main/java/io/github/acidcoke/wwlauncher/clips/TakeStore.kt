package io.github.acidcoke.wwlauncher.clips

import io.github.acidcoke.wwlauncher.audio.InputGain
import io.github.acidcoke.wwlauncher.audio.Wav
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Practice takes (plan §7.3, §12.4): a person saying a wake word's phrase, kept as training
 * positives. A model trained on a few takes from everyone in a household hears all of them;
 * many from one person help almost only that person (micro-wake-word and the Voice Incubator:
 * about 25 each from four people matched the shipped okay_nabu).
 *
 * Layout: `<dir>/<wake word id>/<person slug>/<timestamp>.wav` and a `.json` beside each with
 * [Meta]. Files, not database rows: they are training data, read only by the export.
 */
class TakeStore(val dir: File) {

    @Serializable
    data class Meta(
        val wakeWordId: String,
        val person: String,
        val ts: Long,
        /** Highest sliding-window mean the model reached on this take. */
        val peak: Float,
        /** Whether the model detected it at the cutoff of the time. */
        val heard: Boolean,
        val microphone: String? = null,
        /** The microphone's key (plan §14.1) and the fixed gain that was applied to this take. */
        val micKey: String? = null,
        val gain: Float = 1f,
    )

    class Take(val wav: File, val meta: Meta)

    fun save(
        wakeWordId: String,
        person: String,
        pcm: ShortArray,
        peak: Float,
        heard: Boolean,
        microphone: String?,
        micKey: String? = null,
        gain: Float = 1f,
        now: Long = System.currentTimeMillis(),
    ): Take {
        val folder = File(File(dir, safe(wakeWordId)), slug(person)).apply { mkdirs() }
        val wav = File(folder, "$now.wav")
        val meta = Meta(wakeWordId, displayName(person), now, peak, heard, microphone, micKey, gain)
        Wav.write(wav, pcm)
        File(folder, "$now.json").writeText(json.encodeToString(Meta.serializer(), meta))
        prune(folder)
        return Take(wav, meta)
    }

    /** Every take, oldest first; takes whose metadata is missing or broken are skipped. */
    fun all(wakeWordId: String? = null): List<Take> =
        dir.walkTopDown().filter { it.isFile && it.name.endsWith(".wav") }.mapNotNull { wav ->
            val meta = runCatching { json.decodeFromString(Meta.serializer(), File(wav.path.removeSuffix(".wav") + ".json").readText()) }.getOrNull()
            meta?.takeIf { wakeWordId == null || it.wakeWordId == wakeWordId }?.let { Take(wav, it) }
        }.sortedBy { it.meta.ts }.toList()

    /** Takes per person for one wake word, for the practice screen. */
    fun countByPerson(wakeWordId: String): Map<String, Int> = all(wakeWordId).groupingBy { it.meta.person }.eachCount()

    /**
     * A fixed gain for microphone [micKey] from its takes (plan §14.1), or null when there are
     * too few or [currentGain] is fine. Reads the newest takes of every wake word, each brought back
     * to its level before the gain it was recorded with.
     */
    fun suggestedGain(micKey: String, currentGain: Float): Float? {
        val takes = all().filter { it.meta.micKey == micKey }.takeLast(GAIN_TAKES)
        if (takes.isEmpty()) return null
        val levels = takes.mapNotNull { t ->
            runCatching { Wav.read(t.wav).toMono16k() }.getOrNull()?.let { InputGain.speechLevelDb(it) }?.let { it - InputGain.toDb(t.meta.gain) }
        }
        return InputGain.suggest(levels, currentGain)
    }

    /** Deletes [person]'s takes of one wake word. */
    fun deletePerson(wakeWordId: String, person: String) {
        all(wakeWordId).filter { it.meta.person == person }.forEach { t ->
            t.wav.delete()
            File(t.wav.path.removeSuffix(".wav") + ".json").delete()
        }
    }

    /** Deletes every take of a wake word (when the wake word is deleted). */
    fun deleteWakeWord(wakeWordId: String) {
        File(dir, safe(wakeWordId)).deleteRecursively()
    }

    fun deleteAll() {
        dir.deleteRecursively()
    }

    /** Keeps the newest [MAX_TAKES] of one person for one wake word. */
    private fun prune(folder: File) {
        val wavs = folder.listFiles { f -> f.name.endsWith(".wav") }.orEmpty().sortedBy { it.name.removeSuffix(".wav").toLongOrNull() ?: 0L }
        for (old in wavs.dropLast(MAX_TAKES)) {
            old.delete()
            File(old.path.removeSuffix(".wav") + ".json").delete()
        }
    }

    companion object {
        /** A take count worth suggesting to each person (Voice Incubator: 25 each from four people ≈ shipped model). */
        const val TARGET_TAKES = 25

        /** Per person and wake word; the oldest go (as the Voice Incubator does). */
        const val MAX_TAKES = 160

        /** Newest takes of one mic a gain suggestion is based on. */
        private const val GAIN_TAKES = 20

        private val json = Json { ignoreUnknownKeys = true }

        fun displayName(person: String): String = person.trim().ifEmpty { "Me" }

        /** A folder name for a person: lower-case letters, digits and dashes; never empty. */
        fun slug(person: String): String =
            displayName(person).lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "-").trim('-').take(40).ifEmpty { "me" }

        private fun safe(id: String) = id.replace(Regex("[^A-Za-z0-9_-]"), "_")
    }
}
