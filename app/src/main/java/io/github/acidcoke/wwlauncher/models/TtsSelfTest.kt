package io.github.acidcoke.wwlauncher.models

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import io.github.acidcoke.wwlauncher.audio.Wav
import io.github.acidcoke.wwlauncher.data.WakeWordEntity
import io.github.acidcoke.wwlauncher.wakeword.ModelAnalysis
import io.github.acidcoke.wwlauncher.wakeword.engine.MicroWakeWordModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Outcome of [TtsSelfTest]: how many synthetic takes of its own phrase the model heard. */
data class SelfTestResult(val heard: Int, val total: Int, val language: String, val spoken: String = "") {
    /** What the wake word's page shows. Only ever a warning, never a reason to reject the model. */
    fun message(): String = when {
        total == 0 -> "No text-to-speech voice for \"$language\" is installed on this phone, so the model could not be tried."
        heard == total -> "It heard \"$spoken\" in all $total synthetic takes at the current cutoff."
        else -> "It heard \"$spoken\" in $heard of $total synthetic takes at the current cutoff. " +
            "Synthetic voices are only a rough guide (some never reach a good model's cutoff): " +
            "try it with your own voice in Practice before changing anything."
    }
}

/**
 * Says a wake word's phrase with the phone's text-to-speech voices and runs each take through
 * its model (plan §13.2), as the Voice Incubator's check_wake_words.py does with Piper.
 * Up to [TAKES] takes: different voices of the model's language where installed, else the
 * default voice at other speeds and pitches.
 */
class TtsSelfTest(private val context: Context, private val wakeWords: WakeWordRepository) {

    suspend fun run(w: WakeWordEntity): SelfTestResult {
        val language = runCatching { wakeWords.manifestOf(w).trainedLanguages.firstOrNull() }.getOrNull()
            ?.substringBefore('_')?.substringBefore('-')?.ifBlank { null } ?: "en"
        val spoken = spokenText(w)
        val dir = withContext(Dispatchers.IO) { File(context.cacheDir, "selftest-${UUID.randomUUID()}").apply { mkdirs() } }
        try {
            val clips = synthesize(spoken, Locale(language), dir)
            if (clips.isEmpty()) return SelfTestResult(0, 0, language, spoken)
            val bytes = wakeWords.modelBytes(w)
            val config = wakeWords.detectorConfig(w)
            val heard = withContext(Dispatchers.Default) {
                MicroWakeWordModel.loadOrThrow(bytes).use { model ->
                    clips.count { pcm -> ModelAnalysis.analyze(model, pcm, config).detected }
                }
            }
            return SelfTestResult(heard, clips.size, language, spoken)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { dir.deleteRecursively() }
        }
    }

    private class Take(val voice: Voice?, val rate: Float, val pitch: Float)

    /** 16 kHz mono takes of [text]; takes the engine fails to make are left out. */
    private suspend fun synthesize(text: String, locale: Locale, dir: File): List<ShortArray> {
        val ready = CompletableDeferred<Boolean>()
        val tts = withContext(Dispatchers.Main) { TextToSpeech(context) { ready.complete(it == TextToSpeech.SUCCESS) } }
        try {
            if (withTimeoutOrNull(INIT_TIMEOUT_MS) { ready.await() } != true) return emptyList()
            val pending = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String) {}
                override fun onDone(utteranceId: String) { pending.remove(utteranceId)?.complete(true) }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String) { pending.remove(utteranceId)?.complete(false) }
                override fun onError(utteranceId: String, errorCode: Int) { pending.remove(utteranceId)?.complete(false) }
            })
            val voices = runCatching { tts.voices }.getOrNull().orEmpty()
                .filter { it.locale.language == locale.language && !it.isNetworkConnectionRequired }
                .filter { TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty() }
                .sortedBy { it.name }
            if (voices.isEmpty() && tts.isLanguageAvailable(locale) < TextToSpeech.LANG_AVAILABLE) return emptyList()
            val out = ArrayList<ShortArray>()
            for ((i, take) in takes(voices).withIndex()) {
                if (take.voice != null) tts.voice = take.voice else tts.language = locale
                tts.setSpeechRate(take.rate)
                tts.setPitch(take.pitch)
                val file = File(dir, "take$i.wav")
                val id = "selftest-$i"
                val done = CompletableDeferred<Boolean>().also { pending[id] = it }
                if (tts.synthesizeToFile(text, Bundle(), file, id) != TextToSpeech.SUCCESS) {
                    pending.remove(id)
                    continue
                }
                if (withTimeoutOrNull(TAKE_TIMEOUT_MS) { done.await() } != true) continue
                withContext(Dispatchers.IO) { runCatching { Wav.read(file).toMono16k() }.getOrNull() }?.takeIf { it.isNotEmpty() }?.let { out += it }
            }
            return out
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { tts.shutdown() }
        }
    }

    /** Several voices at normal speed where there are some, topped up with the first voice at other speeds and pitches. */
    private fun takes(voices: List<Voice>): List<Take> {
        val byVoice = voices.take(TAKES).map { Take(it, 1f, 1f) }
        val first = voices.firstOrNull()
        // The first variant is the normal speed and pitch, which the first voice already has.
        val variants = VARIANTS.drop(if (first != null) 1 else 0).map { (rate, pitch) -> Take(first, rate, pitch) }
        return (byVoice + variants).take(TAKES)
    }

    companion object {
        const val TAKES = 6

        /**
         * Spellings text-to-speech engines say the way the bundled models were trained: "Okay Nabu" is
         * often read "nay-bu" (the synthetic golden clip also needed "Okay Naboo").
         */
        private val TTS_SPELLING = mapOf("okay_nabu" to "Okay Naboo")

        /** What is said: a known spelling, else the word's "spoken as", else its phrase. */
        fun spokenText(w: WakeWordEntity): String = TTS_SPELLING[w.id] ?: w.spokenAs?.takeIf { it.isNotBlank() } ?: w.phrase
        private val VARIANTS = listOf(1f to 1f, 0.85f to 1f, 1.15f to 1f, 1f to 0.85f, 1f to 1.15f, 0.9f to 1.1f)
        private const val INIT_TIMEOUT_MS = 10_000L
        private const val TAKE_TIMEOUT_MS = 15_000L
    }
}
