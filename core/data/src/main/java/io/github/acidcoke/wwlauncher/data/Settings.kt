package io.github.acidcoke.wwlauncher.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Global settings (DataStore). Per-wake-word settings live in Room. */
@Serializable
data class AppSettings(
    /** The user wants listening on (restored after reboot / service restarts). */
    val listeningEnabled: Boolean = false,
    val onboardingDone: Boolean = false,
    /** First-run consent to keep recordings of detections on the device (plan §7.3). */
    val recordingConsent: Boolean = false,

    // Microphone (plan §14)
    val microphoneKey: String? = null,
    val audioSource: String = "VOICE_RECOGNITION",
    val echoCancellation: String = "AUTO",
    val noiseSuppression: Boolean = false,
    /** Fixed input gain per microphone key (plan §14.1), measured from practice takes; absent = 1. */
    val micGains: Map<String, Float> = emptyMap(),

    // Launching (plan §5, §12.2)
    val launchMethod: LaunchMethod = LaunchMethod.AUTO,
    val wakeScreen: Boolean = true,

    // Spoken "Stop" (plan §7.1)
    val stopEnabled: Boolean = true,
    val stopWindowSeconds: Int = 8,
    val duckDuringStopWindow: Boolean = true,

    // Feedback (plan §12.4)
    val feedbackSound: Boolean = true,
    val feedbackVibration: Boolean = true,
    val feedbackSpeech: Boolean = false,
    val feedbackFlash: Boolean = false,
    /** A short vibration when a detection is rejected (reject set / verification). Off: no feedback before the final verdict. */
    val feedbackOnRejection: Boolean = false,
    val ignoreDuringAccessibilitySpeech: Boolean = true,

    // Conditions (plan §2)
    val onlyWhileCharging: Boolean = false,
    val onlyWhileScreenOn: Boolean = false,
    val pauseDuringCalls: Boolean = true,
    val quietHoursEnabled: Boolean = false,
    val quietHoursStartMinute: Int = 22 * 60,
    val quietHoursEndMinute: Int = 7 * 60,
    val mediaSensitivityEnabled: Boolean = false,

    // Recordings (plan §7.3)
    val saveClips: Boolean = true,
    val detectionRetentionDays: Int = 7,
    val storageCapMb: Int = 200,
    /** Whose practice takes are being recorded (plan §7.3); empty = "Me". */
    val practicePerson: String = "",

    // Speech recognition with Vosk (plan §7.4): two checks, each off by default
    /** Reject a detection when a typed false-positive phrase is heard. */
    val verificationEnabled: Boolean = false,
    val verificationLanguage: String = "",
    /** Verify the wake word: accept a detection only when the wake word itself is heard. */
    val strictVerification: Boolean = false,
    val verificationConfidence: Float = 0.6f,
    val unloadVerifierWhenIdle: Boolean = false,
    /** Version of the suggested near-miss phrases already added to the list (plan §4.4). */
    val suggestedPhrasesVersion: Int = 0,

    // Voice Access control (plan §12.5), opt-in
    val voiceAccessStop: Boolean = false,
    /**
     * If Voice Access does not start after being opened on the lock screen, trigger the
     * accessibility shortcut. Only safe when that shortcut is assigned to Voice Access alone.
     */
    val voiceAccessShortcutFallback: Boolean = false,

    // Debug
    val showScoreMeter: Boolean = false,
) {
    /** Either speech check is on, so the Vosk model is needed. */
    val usesSpeechModel: Boolean get() = verificationEnabled || strictVerification
}

enum class LaunchMethod {
    /** Default assistant session if we hold the role, else overlay, else notification. */
    AUTO,
    ASSISTANT,
    OVERLAY,
    NOTIFICATION,
}

private val Context.settingsStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * Settings stored as one JSON document: new fields get their defaults, unknown ones are
 * ignored, so updates never need a migration.
 */
class SettingsRepository(context: Context) {
    private val store = context.applicationContext.settingsStore
    private val key = stringPreferencesKey("settings_json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val settings: Flow<AppSettings> = store.data.map { prefs -> decode(prefs[key]) }

    suspend fun current(): AppSettings = settings.first()

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        store.edit { prefs -> prefs[key] = json.encodeToString(AppSettings.serializer(), transform(decode(prefs[key]))) }
    }

    private fun decode(text: String?): AppSettings =
        text?.let { runCatching { json.decodeFromString(AppSettings.serializer(), it) }.getOrNull() } ?: AppSettings()
}
