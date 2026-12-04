package io.github.acidcoke.wwlauncher.clips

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
    )

    class Take(val wav: File, val meta: Meta)

    fun save(wakeWordId: String, person: String, pcm: ShortArray, peak: Float, heard: Boolean, microphone: String?, now: Long = System.currentTimeMillis()): Take {
        val folder = File(File(dir, safe(wakeWordId)), slug(person)).apply { mkdirs() }
        val wav = File(folder, "$now.wav")
        val meta = Meta(wakeWordId, displayName(person), now, peak, heard, microphone)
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

        private val json = Json { ignoreUnknownKeys = true }

        fun displayName(person: String): String = person.trim().ifEmpty { "Me" }

        /** A folder name for a person: lower-case letters, digits and dashes; never empty. */
        fun slug(person: String): String =
            displayName(person).lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "-").trim('-').take(40).ifEmpty { "me" }

        private fun safe(id: String) = id.replace(Regex("[^A-Za-z0-9_-]"), "_")
    }
}
