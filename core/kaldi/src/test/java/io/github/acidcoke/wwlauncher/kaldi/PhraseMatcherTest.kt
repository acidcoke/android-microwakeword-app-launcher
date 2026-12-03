package io.github.acidcoke.wwlauncher.kaldi

import io.github.acidcoke.wwlauncher.kaldi.VerifyOutcome.Decision.ACCEPT
import io.github.acidcoke.wwlauncher.kaldi.VerifyOutcome.Decision.REJECT
import org.junit.Assert.assertEquals
import org.junit.Test

class PhraseMatcherTest {
    private fun words(vararg w: Pair<String, Float>) = w.map { RecognizedWord(it.first, it.second) }

    @Test
    fun grammarIncludesUnknownAndIsNormalised() {
        assertEquals("""["okay no problem","okay nah boo","[unk]"]""", PhraseMatcher.grammarJson(listOf("Okay, no problem!", "okay  nah boo")))
    }

    @Test
    fun confidentFalsePhraseIsRejected() {
        val r = PhraseMatcher.decide(words("okay" to 0.9f, "no" to 0.8f, "problem" to 0.95f), listOf("okay no problem"), "okay nah boo", 0.6f, false)
        assertEquals(REJECT, r.decision)
        assertEquals("okay no problem", r.matchedPhrase)
    }

    @Test
    fun lowConfidenceIsAccepted() {
        val r = PhraseMatcher.decide(words("okay" to 0.4f, "no" to 0.3f, "problem" to 0.5f), listOf("okay no problem"), null, 0.6f, false)
        assertEquals(ACCEPT, r.decision)
    }

    @Test
    fun wakeWordAndUnknownAreAccepted() {
        assertEquals(ACCEPT, PhraseMatcher.decide(words("okay" to 1f, "nah" to 1f, "boo" to 1f), listOf("okay no problem"), "okay nah boo", 0.6f, false).decision)
        assertEquals(ACCEPT, PhraseMatcher.decide(words("[unk]" to 1f), listOf("okay no problem"), null, 0.6f, false).decision)
        assertEquals(ACCEPT, PhraseMatcher.decide(emptyList(), listOf("okay no problem"), null, 0.6f, false).decision)
    }

    @Test
    fun strictModeNeedsTheWakePhrase() {
        assertEquals(REJECT, PhraseMatcher.decide(words("[unk]" to 1f), emptyList(), "hey jarvis", 0.6f, true).decision)
        assertEquals(ACCEPT, PhraseMatcher.decide(words("hey" to 0.9f, "jarvis" to 0.9f), emptyList(), "hey jarvis", 0.6f, true).decision)
    }

    @Test
    fun phraseInsideLongerResultIsFound() {
        val r = PhraseMatcher.decide(words("[unk]" to 1f, "okay" to 0.9f, "no" to 0.9f, "problem" to 0.9f), listOf("okay no problem"), null, 0.6f, false)
        assertEquals(REJECT, r.decision)
    }

    @Test
    fun parsesVoskResult() {
        val w = KaldiVerifier.parse("""{"result":[{"conf":0.97,"end":1.1,"start":0.5,"word":"okay"}],"text":"okay"}""")
        assertEquals(listOf(RecognizedWord("okay", 0.97f)), w)
    }
}
