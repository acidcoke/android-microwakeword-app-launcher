package io.github.acidcoke.wwlauncher.kaldi

/** One recognised word with Kaldi's confidence. */
data class RecognizedWord(val word: String, val confidence: Float)

/** Outcome of the speech-recognition check on a detection (plan §7.4). */
data class VerifyOutcome(
    val decision: Decision,
    val text: String,
    /** The false-positive phrase that was heard, when rejected. */
    val matchedPhrase: String? = null,
    val confidence: Float = 0f,
) {
    enum class Decision { ACCEPT, REJECT }
}

/**
 * The decision rule, separate from Vosk so it can be unit tested.
 *
 * - A typed false-positive phrase heard with average confidence ≥ [minConfidence] → reject.
 * - The wake word, `[unk]`, nothing, or low confidence → accept (never block the user's
 *   own wake word on a doubtful result).
 * - Strict mode: accept only when the wake word phrase itself was recognised.
 */
object PhraseMatcher {
    const val UNKNOWN = "[unk]"

    fun normalize(text: String): String =
        text.lowercase().replace(Regex("[^\\p{L}\\p{N}' ]+"), " ").replace(Regex("\\s+"), " ").trim()

    /** Grammar for Vosk: allowed phrases plus [UNKNOWN], as a JSON array. */
    fun grammarJson(phrases: Collection<String>): String {
        val all = (phrases.map(::normalize).filter { it.isNotEmpty() } + UNKNOWN).distinct()
        return all.joinToString(",", "[", "]") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" }
    }

    fun decide(
        words: List<RecognizedWord>,
        falsePhrases: Collection<String>,
        wakePhrase: String?,
        minConfidence: Float,
        strict: Boolean,
    ): VerifyOutcome {
        val tokens = words.map { it.copy(word = normalize(it.word)) }.filter { it.word.isNotEmpty() }
        val text = tokens.joinToString(" ") { it.word }
        for (phrase in falsePhrases.map(::normalize).filter { it.isNotEmpty() }.sortedByDescending { it.length }) {
            val match = find(tokens, phrase.split(" ")) ?: continue
            val conf = match.map { it.confidence }.average().toFloat()
            if (conf >= minConfidence) return VerifyOutcome(VerifyOutcome.Decision.REJECT, text, phrase, conf)
        }
        if (strict) {
            val wake = wakePhrase?.let(::normalize)?.takeIf { it.isNotEmpty() }
            val match = wake?.let { find(tokens, it.split(" ")) }
            val conf = match?.map { it.confidence }?.average()?.toFloat() ?: 0f
            return if (match != null && conf >= minConfidence) {
                VerifyOutcome(VerifyOutcome.Decision.ACCEPT, text, confidence = conf)
            } else {
                VerifyOutcome(VerifyOutcome.Decision.REJECT, text, confidence = conf)
            }
        }
        return VerifyOutcome(VerifyOutcome.Decision.ACCEPT, text)
    }

    private fun find(tokens: List<RecognizedWord>, phrase: List<String>): List<RecognizedWord>? {
        if (phrase.isEmpty() || tokens.size < phrase.size) return null
        for (start in 0..tokens.size - phrase.size) {
            if (phrase.indices.all { tokens[start + it].word == phrase[it] }) return tokens.subList(start, start + phrase.size)
        }
        return null
    }
}
