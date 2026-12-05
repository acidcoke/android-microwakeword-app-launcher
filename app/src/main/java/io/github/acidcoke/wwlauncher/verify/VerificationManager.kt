package io.github.acidcoke.wwlauncher.verify

import android.content.Context
import android.util.Log
import io.github.acidcoke.wwlauncher.data.AppDatabase
import io.github.acidcoke.wwlauncher.data.AppSettings
import io.github.acidcoke.wwlauncher.data.KaldiModelEntity
import io.github.acidcoke.wwlauncher.data.SettingsRepository
import io.github.acidcoke.wwlauncher.data.WakeWordEntity
import io.github.acidcoke.wwlauncher.fp.FalsePositiveRepository
import io.github.acidcoke.wwlauncher.kaldi.KaldiModelStore
import io.github.acidcoke.wwlauncher.kaldi.KaldiVerifier
import io.github.acidcoke.wwlauncher.kaldi.RemoteKaldiModel
import io.github.acidcoke.wwlauncher.kaldi.VerifyOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.Locale

sealed interface VerifierStatus {
    data object Off : VerifierStatus
    data class MissingModel(val language: String) : VerifierStatus
    data object Loading : VerifierStatus
    data class Ready(val language: String) : VerifierStatus
    data class Failed(val message: String) : VerifierStatus
}

/**
 * The optional Kaldi check (plan §7.4). Off by default; then nothing is downloaded or
 * loaded. If it is on but the model is missing or fails, detections are accepted
 * without the check and the status shows a warning: it never blocks the wake word.
 */
class VerificationManager(
    private val context: Context,
    private val db: AppDatabase,
    private val settings: SettingsRepository,
    private val falsePositives: FalsePositiveRepository,
) {
    val store = KaldiModelStore(File(context.filesDir, "kaldi"))
    private val mutex = Mutex()
    private var verifier: KaldiVerifier? = null
    private var loadedLanguage: String? = null

    private val _status = MutableStateFlow<VerifierStatus>(VerifierStatus.Off)
    val status: StateFlow<VerifierStatus> = _status

    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _downloadProgress = MutableStateFlow<String?>(null)
    val downloadProgress: StateFlow<String?> = _downloadProgress
    private val _downloadResult = MutableStateFlow<String?>(null)
    val downloadResult: StateFlow<String?> = _downloadResult

    fun languageOf(s: AppSettings): String = s.verificationLanguage.ifEmpty { KaldiModelStore.languageFor(Locale.getDefault()) }

    /** Loads (once) the model for the configured language; null when unavailable. */
    suspend fun ensureLoaded(s: AppSettings): KaldiVerifier? = mutex.withLock {
        if (!s.usesSpeechModel) {
            unloadLocked()
            _status.value = VerifierStatus.Off
            return null
        }
        val language = languageOf(s)
        verifier?.let { if (loadedLanguage == language) return it }
        unloadLocked()
        val entity = db.kaldiModels().get(language)
        val dir = entity?.path?.let { File(it) }?.takeIf { KaldiVerifier.isModelDir(it) }
        if (dir == null) {
            _status.value = VerifierStatus.MissingModel(language)
            return null
        }
        _status.value = VerifierStatus.Loading
        return withContext(Dispatchers.IO) {
            try {
                KaldiVerifier(dir).also {
                    verifier = it
                    loadedLanguage = language
                    _status.value = VerifierStatus.Ready(language)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "loading Vosk model failed", t)
                _status.value = VerifierStatus.Failed(t.message ?: "Could not load the speech model")
                null
            }
        }
    }

    /**
     * Checks a detection's audio. Returns null when the check could not run (the detection
     * is then accepted).
     */
    suspend fun verify(word: WakeWordEntity, pcm: ShortArray, s: AppSettings): VerifyOutcome? {
        if (ensureLoaded(s) == null) return null
        val phrases = if (s.verificationEnabled) falsePositives.typedPhrases(word.id) else emptyList()
        if (phrases.isEmpty() && !s.strictVerification) return null
        val wakePhrase = word.spokenAs?.takeIf { it.isNotBlank() } ?: word.phrase
        return withContext(Dispatchers.Default) {
            // Read the verifier under the lock: it may have been closed (model deleted or
            // replaced) since ensureLoaded(), and a closed native model must never be used.
            mutex.withLock {
                val v = verifier ?: return@withLock null
                runCatching { v.verify(pcm, phrases, wakePhrase, s.verificationConfidence, s.strictVerification) }.getOrNull()
            }
        }
    }

    /** Recognises a short test recording against [phrases] (the typed-phrase test button). */
    suspend fun recognize(pcm: ShortArray, phrases: List<String>, s: AppSettings): String? {
        if (ensureLoaded(s) == null) return null
        return withContext(Dispatchers.Default) {
            mutex.withLock {
                val v = verifier ?: return@withLock null
                runCatching { v.recognize(pcm, phrases).joinToString(" ") { it.word } }.getOrNull()
            }
        }
    }

    /** Words of [phrase] the loaded model cannot recognise (empty if unknown or not loaded). */
    suspend fun unknownWords(phrase: String, s: AppSettings): List<String> = ensureLoaded(s)?.unknownWords(phrase).orEmpty()

    /**
     * Downloads [model] in a process-wide scope, so leaving the settings screen does not
     * cancel it. Progress is in [downloadProgress], the outcome in [downloadResult].
     */
    fun startDownload(model: RemoteKaldiModel) {
        if (_downloadProgress.value != null) return
        _downloadProgress.value = "Downloading ${model.name}…"
        downloadScope.launch {
            try {
                settings.update { it.copy(verificationLanguage = model.lang) }
                var lastMb = -1L
                download(model) { done, total ->
                    val mb = done / 1_000_000
                    if (mb != lastMb) {
                        lastMb = mb
                        _downloadProgress.value = "Downloading ${model.name}: $mb / ${total / 1_000_000} MB"
                    }
                }
                _downloadResult.value = "Speech model installed."
            } catch (e: Exception) {
                Log.w(TAG, "speech model download failed", e)
                _downloadResult.value = if (e is java.net.UnknownHostException) {
                    "Download failed: could not reach ${java.net.URI(model.url).host}. Check the connection, DNS filter or VPN, " +
                        "or download ${model.url} in the browser and use \"Import zip\"."
                } else {
                    "Download failed: ${e.message ?: e.javaClass.simpleName}"
                }
            } finally {
                _downloadProgress.value = null
            }
        }
    }

    fun consumeDownloadResult() {
        _downloadResult.value = null
    }

    suspend fun download(model: RemoteKaldiModel, progress: (Long, Long) -> Unit) {
        val dir = store.download(model, progress)
        db.kaldiModels().upsert(KaldiModelEntity(model.lang, dir.absolutePath, model.version.ifEmpty { model.name }, store.sizeOf(model.lang)))
        reloadNext()
    }

    suspend fun import(zip: InputStream, language: String) {
        val dir = withContext(Dispatchers.IO) { store.install(zip, language) }
        db.kaldiModels().upsert(KaldiModelEntity(language, dir.absolutePath, "imported", store.sizeOf(language)))
        reloadNext()
    }

    suspend fun deleteModel(language: String) {
        mutex.withLock { if (loadedLanguage == language) unloadLocked() }
        withContext(Dispatchers.IO) { store.delete(language) }
        db.kaldiModels().delete(language)
        _status.value = VerifierStatus.MissingModel(language)
    }

    suspend fun unload() = mutex.withLock { unloadLocked() }

    private suspend fun reloadNext() {
        mutex.withLock { unloadLocked() }
        ensureLoaded(settings.current())
    }

    private fun unloadLocked() {
        verifier?.close()
        verifier = null
        loadedLanguage = null
    }

    companion object {
        private const val TAG = "Verification"
    }
}
