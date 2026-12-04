package io.github.acidcoke.wwlauncher.kaldi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream

/** A downloadable Vosk model from alphacephei.com/vosk/models/model-list.json. */
@Serializable
data class RemoteKaldiModel(
    val lang: String,
    val lang_text: String = "",
    val name: String,
    val url: String,
    val md5: String? = null,
    val size: Long = 0,
    val size_text: String = "",
    val type: String = "",
    val obsolete: String = "false",
    val version: String = "",
)

/**
 * Downloads (or imports) Vosk models into `filesDir/kaldi/<language>/`. Models are never
 * bundled: about 40–50 MB per language, fetched only when the user turns verification on.
 */
class KaldiModelStore(private val root: File) {

    fun dirFor(language: String) = File(root, language)

    suspend fun available(): List<RemoteKaldiModel> = withContext(Dispatchers.IO) {
        val conn = URL(MODEL_LIST_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        val text = try {
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
            conn.inputStream.use { it.readBytes().decodeToString() }
        } finally {
            conn.disconnect()
        }
        json.decodeFromString<List<RemoteKaldiModel>>(text)
            .filter { it.type == "small" && it.obsolete == "false" }
            .sortedBy { it.lang_text.ifEmpty { it.lang } }
    }

    /** Downloads, checks the MD5 and unpacks. Returns the model directory. */
    suspend fun download(model: RemoteKaldiModel, progress: (Long, Long) -> Unit): File = withContext(Dispatchers.IO) {
        root.mkdirs()
        val zip = File(root, "${model.name}.zip.part")
        val digest = MessageDigest.getInstance("MD5")
        val conn = URL(model.url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        try {
            if (conn.responseCode != 200) throw IOException("Download failed: HTTP ${conn.responseCode}")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: model.size
            conn.inputStream.use { input ->
                zip.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        done += n
                        progress(done, total)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        val md5 = digest.digest().joinToString("") { "%02x".format(it) }
        if (model.md5 != null && !model.md5.equals(md5, ignoreCase = true)) {
            zip.delete()
            throw IOException("The downloaded model is corrupt (checksum mismatch)")
        }
        try {
            zip.inputStream().use { install(it, model.lang) }
        } finally {
            zip.delete()
        }
    }

    /** Unpacks a model zip (downloaded or picked by the user) for [language]. */
    fun install(zip: InputStream, language: String): File {
        val target = dirFor(language)
        val staging = File(root, "$language.staging")
        staging.deleteRecursively()
        staging.mkdirs()
        ZipInputStream(zip.buffered()).use { zin ->
            while (true) {
                val entry = zin.nextEntry ?: break
                val out = File(staging, entry.name)
                if (!out.canonicalPath.startsWith(staging.canonicalPath + File.separator)) {
                    throw IOException("Invalid zip entry ${entry.name}")
                }
                if (entry.isDirectory) out.mkdirs() else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zin.copyTo(it) }
                }
            }
        }
        val modelRoot = findModelRoot(staging) ?: run {
            staging.deleteRecursively()
            throw IOException("The zip does not contain a Vosk model")
        }
        target.deleteRecursively()
        if (!modelRoot.renameTo(target)) {
            modelRoot.copyRecursively(target, overwrite = true)
        }
        staging.deleteRecursively()
        return target
    }

    fun delete(language: String) = dirFor(language).deleteRecursively()

    fun sizeOf(language: String): Long = dirFor(language).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun findModelRoot(dir: File): File? =
        dir.walkTopDown().maxDepth(3).firstOrNull { it.isDirectory && KaldiVerifier.isModelDir(it) }

    companion object {
        const val MODEL_LIST_URL = "https://alphacephei.com/vosk/models/model-list.json"
        private val json = Json { ignoreUnknownKeys = true }

        /** Vosk language code for a locale ("en" → "en-us", "de" → "de"). */
        fun languageFor(locale: Locale): String = when (locale.language) {
            "en" -> when (locale.country) { "GB" -> "en-gb"; "IN" -> "en-in"; else -> "en-us" }
            "zh" -> "cn"
            "uk" -> "ua"
            else -> locale.language
        }
    }
}
