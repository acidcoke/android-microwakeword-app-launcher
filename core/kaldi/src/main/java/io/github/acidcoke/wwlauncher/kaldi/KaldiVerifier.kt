package io.github.acidcoke.wwlauncher.kaldi

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.vosk.Model
import org.vosk.Recognizer
import java.io.Closeable
import java.io.File

/**
 * Vosk (Kaldi) recogniser restricted to a fixed list of phrases (plan §7.4): the same idea
 * as OHF's Speech-to-Phrase. Runs only when a wake word fires, on the ring-buffer audio
 * around the detection.
 */
class KaldiVerifier(val modelDir: File) : Closeable {
    private val model = Model(modelDir.absolutePath)

    /**
     * Words the model knows: its `words.txt`, or for the small models (which have none) the symbol
     * table of `graph/Gr.fst`. Null if neither is readable; then no phrase is marked or filtered.
     */
    val vocabulary: Set<String>? = listOf("graph/words.txt", "words.txt")
        .map { File(modelDir, it) }
        .firstOrNull { it.isFile }
        ?.useLines { lines -> lines.map { it.substringBefore(' ') }.filter { it.isNotEmpty() }.toHashSet() }
        ?: File(modelDir, "graph/Gr.fst").takeIf { it.isFile }?.let { FstSymbols.read(it) }?.takeIf { it.isNotEmpty() }

    /** Words of [phrase] that are missing from the lexicon (they cannot be recognised). */
    fun unknownWords(phrase: String): List<String> {
        val vocab = vocabulary ?: return emptyList()
        return PhraseMatcher.normalize(phrase).split(" ").filter { it.isNotEmpty() && it !in vocab }
    }

    /** Recognises [pcm] (16 kHz mono) against [phrases] and `[unk]`. */
    fun recognize(pcm: ShortArray, phrases: Collection<String>): List<RecognizedWord> {
        val usable = phrases.filter { unknownWords(it).isEmpty() }
        Recognizer(model, 16000f, PhraseMatcher.grammarJson(usable)).use { rec ->
            rec.setWords(true)
            rec.acceptWaveForm(pcm, pcm.size)
            return parse(rec.finalResult)
        }
    }

    fun verify(
        pcm: ShortArray,
        falsePhrases: Collection<String>,
        wakePhrase: String?,
        minConfidence: Float,
        strict: Boolean,
    ): VerifyOutcome {
        val wake = wakePhrase?.takeIf { unknownWords(it).isEmpty() }
        val words = recognize(pcm, falsePhrases + listOfNotNull(wake))
        // Strict mode needs to hear the wake phrase. If the model cannot recognise it (words
        // missing from its lexicon), strict would reject every real detection: never block the
        // user's own wake word on that, fall back to the normal rule.
        return PhraseMatcher.decide(words, falsePhrases, wake, minConfidence, strict && wake != null)
    }

    override fun close() = model.close()

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(result: String): List<RecognizedWord> {
            val obj = runCatching { json.parseToJsonElement(result).jsonObject }.getOrNull() ?: return emptyList()
            val words = obj["result"]?.jsonArray ?: return emptyList()
            return words.mapNotNull { w ->
                val o = w.jsonObject
                val word = o["word"]?.jsonPrimitive?.content ?: return@mapNotNull null
                RecognizedWord(word, o["conf"]?.jsonPrimitive?.float ?: 0f)
            }
        }

        /** A directory that looks like an unpacked Vosk model. */
        fun isModelDir(dir: File): Boolean =
            File(dir, "am").isDirectory && (File(dir, "conf").isDirectory || File(dir, "graph").isDirectory)
    }
}
