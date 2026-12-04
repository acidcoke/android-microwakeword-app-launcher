package io.github.acidcoke.wwlauncher.models

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import io.github.acidcoke.wwlauncher.wakeword.ModelManifest
import io.github.acidcoke.wwlauncher.wakeword.ModelValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.zip.ZipInputStream

/** A manifest and its model, read from files, a zip or a URL, not yet validated. */
class ModelPackage(val manifestJson: String, val modelBytes: ByteArray)

/**
 * Reads custom wake words from the sources of plan §13.1: picked files (manifest + model
 * or a zip), "Open with" / share intents, and URLs. Imported files are untrusted input:
 * sizes are capped here and the model is fully validated before it is installed.
 */
class ModelImporter(private val context: Context) {

    suspend fun fromUris(uris: List<Uri>): ModelPackage = withContext(Dispatchers.IO) {
        val files = uris.associate { displayName(it) to it }
        val zip = files.entries.firstOrNull { it.key.endsWith(".zip", true) }
        if (zip != null) return@withContext fromZip(open(zip.value, MAX_ZIP_BYTES))
        val manifestName = ModelManifest.preferredOrder(files.keys.filter { it.endsWith(".json", true) }).firstOrNull()
        val manifestEntry = manifestName?.let { files.entries.first { e -> e.key == it } }
            ?: throw IOException("Pick the wake word's .json manifest together with its .tflite model, or a .zip with both")
        val manifestText = open(manifestEntry.value, MAX_MANIFEST_BYTES).decodeToString()
        val manifest = ModelManifest.parse(manifestText)
        val modelUri = files[manifest.model] ?: files.entries.firstOrNull { it.key.endsWith(".tflite", true) }?.value
            ?: throw IOException("The model file \"${manifest.model}\" was not picked")
        ModelPackage(manifestText, open(modelUri, ModelValidator.MAX_MODEL_BYTES + 1))
    }

    /** A single shared/opened file: a zip, or a manifest whose model must be fetched by URL. */
    suspend fun fromSharedUri(uri: Uri): ModelPackage = withContext(Dispatchers.IO) {
        val name = displayName(uri)
        val bytes = open(uri, MAX_ZIP_BYTES)
        if (name.endsWith(".json", true) || looksLikeJson(bytes)) {
            throw IOException("This is only the manifest. Open the .zip that contains the model too, or import both files from the app.")
        }
        fromZip(bytes)
    }

    fun fromZip(bytes: ByteArray): ModelPackage = parseZip(bytes)

    /** Downloads a manifest and resolves its `model` against the manifest's directory, as ESPHome does. */
    suspend fun fromUrl(url: String): ModelPackage = withContext(Dispatchers.IO) {
        val manifestUrl = normalizeUrl(url)
        val manifestBytes = fetch(manifestUrl, MAX_MANIFEST_BYTES)
        if (!looksLikeJson(manifestBytes)) {
            throw IOException("That link opens a web page, not a manifest. Link to the wake word's .json file.")
        }
        val manifestText = manifestBytes.decodeToString()
        val manifest = ModelManifest.parse(manifestText)
        val modelUrl = URI(manifestUrl).resolve(manifest.model).toString()
        ModelPackage(manifestText, fetch(modelUrl, ModelValidator.MAX_MODEL_BYTES + 1))
    }

    private fun fetch(url: String, max: Int): ByteArray {
        require(url.startsWith("https://")) { "Only https:// links are supported" }
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        try {
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode} for $url")
            return conn.inputStream.use { it.readCapped(max) }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(uri: Uri, max: Int): ByteArray =
        context.contentResolver.openInputStream(uri)?.use { it.readCapped(max) } ?: throw IOException("Cannot open $uri")

    private fun displayName(uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { return it }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: ""
    }

    private fun looksLikeJson(bytes: ByteArray) = bytes.firstOrNull { !it.toInt().toChar().isWhitespace() } == '{'.code.toByte()

    companion object {
        private const val MAX_MANIFEST_BYTES = 64 * 1024
        private const val MAX_ZIP_BYTES = 4 * 1024 * 1024

        /** GitHub page links ("/blob/") point at HTML: use the raw file instead. */
        /**
         * Tidies a typed or pasted link: trims it, adds a missing https://, turns GitHub page
         * links ("/blob/", "/raw/") into raw file links and a .tflite link into its .json.
         */
        fun normalizeUrl(input: String): String {
            var url = input.trim()
            if (!Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(url)) url = "https://$url"
            url = url.replaceFirst(Regex("^https://", RegexOption.IGNORE_CASE), "https://")
            url = url.substringBefore('#').removeSuffix("?raw=true")
            Regex("^https://(?:www\\.)?github\\.com/([^/]+)/([^/]+)/(?:blob|raw)/(.+)$").find(url)?.let { m ->
                val (owner, repo, rest) = m.destructured
                url = "https://raw.githubusercontent.com/$owner/$repo/$rest"
            }
            if (url.endsWith(".tflite", ignoreCase = true)) url = url.dropLast(".tflite".length) + ".json"
            return url
        }

    /** Finds a manifest and the model it names in a zip. */
    fun parseZip(bytes: ByteArray): ModelPackage {
        val entries = HashMap<String, ByteArray>()
        val tooLarge = HashSet<String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zin ->
            var total = 0L
            while (true) {
                val e = zin.nextEntry ?: break
                val name = e.name.substringAfterLast('/')
                // Only manifests and models are read; READMEs, images etc. are skipped unread.
                val cap = when {
                    e.isDirectory -> continue
                    name.endsWith(".json", true) -> MAX_MANIFEST_BYTES
                    name.endsWith(".tflite", true) -> ModelValidator.MAX_MODEL_BYTES
                    else -> continue
                }
                val data = try {
                    zin.readCapped(cap)
                } catch (_: IOException) {
                    tooLarge += name
                    continue
                }
                total += data.size
                if (total > MAX_ZIP_BYTES * 4) throw IOException("The zip is too large")
                entries[name] = data
            }
        }
        val manifests = ModelManifest.preferredOrder(entries.keys.filter { it.endsWith(".json", true) })
        for (manifestName in manifests) {
            val text = entries.getValue(manifestName).decodeToString()
            val manifest = runCatching { ModelManifest.parse(text) }.getOrNull() ?: continue
            val modelName = manifest.model.substringAfterLast('/')
            if (modelName in tooLarge) {
                throw IOException("The model is larger than ${ModelValidator.MAX_MODEL_BYTES / 1024} KB")
            }
            val model = entries[modelName] ?: continue
            return ModelPackage(text, model)
        }
        throw IOException("The zip does not contain a microWakeWord manifest with its model")
    }

        private fun InputStream.readCapped(max: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > max) throw IOException("The file is larger than ${max / 1024} KB")
            }
            return out.toByteArray()
        }
    }
}
