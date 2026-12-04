package io.github.acidcoke.wwlauncher.kaldi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FstSymbolsTest {
    private fun le(size: Int, put: ByteBuffer.() -> Unit) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(put).array()
    private fun str(s: String) = le(4) { putInt(s.length) } + s.toByteArray()
    private fun long(v: Long) = le(8) { putLong(v) }

    /** An FST header (as in Vosk's small English Gr.fst) followed by an output symbol table. */
    private fun fst(words: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(le(4) { putInt(2125659606) }) // FST magic
        out.write(str("ngram")); out.write(str("standard"))
        out.write(ByteArray(36) { 0x61 }) // version, flags, properties, start, counts: here letters, as real keys can be
        out.write(le(4) { putInt(2125658996) })
        out.write(str("exp/chain_a/tdnn/lgraph/words.txt"))
        out.write(long(words.size.toLong())); out.write(long(words.size.toLong()))
        words.forEachIndexed { i, w -> out.write(str(w)); out.write(long(i.toLong())) }
        out.write(ByteArray(1000)) // the arcs
        return out.toByteArray()
    }

    @Test
    fun readsTheOutputSymbols() {
        val words = listOf("<eps>", "okay", "nah", "boo", "natalie", "[unk]")
        assertEquals(words.toSet(), FstSymbols.read(ByteArrayInputStream(fst(words))))
    }

    @Test
    fun noTableNoVocabulary() {
        assertNull(FstSymbols.read(ByteArrayInputStream(ByteArray(5000) { 7 })))
    }

    /** With a real model: VOSK_GR_FST=/path/to/vosk-model-small-en-us-0.15/graph/Gr.fst (skipped otherwise). */
    @Test
    fun readsARealSmallModel() {
        val path = System.getenv("VOSK_GR_FST") ?: return
        val words = FstSymbols.read(java.io.File(path))!!
        org.junit.Assert.assertTrue(words.size > 100_000)
        for (w in listOf("okay", "hey", "nah", "boo", "natalie", "jarvis")) org.junit.Assert.assertTrue(w, w in words)
        for (w in listOf("nabu", "dabu", "mycroft")) org.junit.Assert.assertTrue(w, w !in words)
    }
}
