package io.github.acidcoke.wwlauncher.kaldi

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream

/**
 * The words of a Vosk model whose lexicon is not in a `words.txt`: the small models keep it only as
 * the output symbol table of `graph/Gr.fst`. Without it, phrases with words the model cannot
 * recognise could not be marked (plan §7.4).
 *
 * OpenFST writes a symbol table as: int32 magic, string name, int64 available key, int64 size, then
 * `size` × (string symbol, int64 key); strings are an int32 length and the bytes, all little-endian.
 * The table follows the FST header, so only its first [SEARCH_BYTES] are searched for the magic.
 */
object FstSymbols {
    private const val MAGIC = 2125658996 // 0x7EB2FB74
    private const val SEARCH_BYTES = 64 * 1024
    private const val MAX_SYMBOLS = 5_000_000L
    private const val MAX_SYMBOL_BYTES = 1024

    fun read(file: File): Set<String>? = runCatching { file.inputStream().use { read(it) } }.getOrNull()

    /** The symbols of the first symbol table in [input], or null if there is none. */
    fun read(input: InputStream): Set<String>? {
        val stream = BufferedInputStream(input, 1 shl 16)
        stream.mark(SEARCH_BYTES + 4)
        val head = ByteArray(SEARCH_BYTES)
        var n = 0
        while (n < head.size) {
            val r = stream.read(head, n, head.size - n)
            if (r < 0) break
            n += r
        }
        val at = (0..n - 4).firstOrNull { leInt(head, it) == MAGIC } ?: return null
        stream.reset()
        val data = DataInputStream(stream)
        data.skipBytes(at + 4) // not InputStream.skipNBytes: API 33
        readString(data) // the table's name
        data.readLeLong() // available key
        val size = data.readLeLong()
        if (size !in 0..MAX_SYMBOLS) return null
        val out = HashSet<String>(size.toInt() * 2)
        repeat(size.toInt()) {
            out += readString(data)
            data.readLeLong() // key
        }
        return out
    }

    private fun readString(data: DataInputStream): String {
        val len = data.readLeInt()
        require(len in 0..MAX_SYMBOL_BYTES) { "Not a symbol table" }
        val bytes = ByteArray(len)
        data.readFully(bytes)
        return bytes.decodeToString()
    }

    private fun leInt(b: ByteArray, i: Int) =
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8) or ((b[i + 2].toInt() and 0xFF) shl 16) or (b[i + 3].toInt() shl 24)

    private fun DataInputStream.readLeInt(): Int = Integer.reverseBytes(readInt())
    private fun DataInputStream.readLeLong(): Long = java.lang.Long.reverseBytes(readLong())
}
