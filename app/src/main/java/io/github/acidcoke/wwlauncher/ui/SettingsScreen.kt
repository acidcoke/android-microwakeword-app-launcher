package io.github.acidcoke.wwlauncher.ui

import android.annotation.SuppressLint
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.acidcoke.wwlauncher.access.WakeAccessibilityService
import io.github.acidcoke.wwlauncher.assistant.AssistantService
import io.github.acidcoke.wwlauncher.audio.MicrophoneInfo
import io.github.acidcoke.wwlauncher.audio.Microphones
import io.github.acidcoke.wwlauncher.data.AppSettings
import io.github.acidcoke.wwlauncher.data.LaunchMethod
import io.github.acidcoke.wwlauncher.graph
import io.github.acidcoke.wwlauncher.kaldi.RemoteKaldiModel
import io.github.acidcoke.wwlauncher.verify.VerifierStatus
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SettingsViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = app.graph
    val settings = graph.settings.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())
    val verifier = graph.verification.status
    val kaldiModels = graph.db.kaldiModels().observeAll().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    var remoteModels by mutableStateOf<List<RemoteKaldiModel>?>(null)
        private set
    var download by mutableStateOf<String?>(null)
        private set
    var message by mutableStateOf<String?>(null)
    var storageBytes by mutableStateOf(0L)
    var takesBytes by mutableStateOf(0L)
        private set

    fun update(transform: (AppSettings) -> AppSettings) = viewModelScope.launch { graph.settings.update(transform) }

    fun refreshStorage() {
        storageBytes = graph.clips.cappedBytes()
        takesBytes = graph.clips.usageBytes() - storageBytes
    }

    fun loadRemoteModels() = viewModelScope.launch {
        remoteModels = null
        remoteModels = try {
            graph.verification.store.available()
        } catch (e: Exception) {
            message = if (e is java.net.UnknownHostException) {
                "Could not reach alphacephei.com. Check that the phone is online and that no DNS filter, VPN or ad blocker " +
                    "blocks it, and that this app may use the network. You can also download the model zip in the browser " +
                    "and install it with \"Import zip\"."
            } else {
                "Could not load the model list: ${e.message}"
            }
            emptyList()
        }
    }

    val downloadProgress = graph.verification.downloadProgress
    val downloadResult = graph.verification.downloadResult

    fun downloadModel(m: RemoteKaldiModel) = graph.verification.startDownload(m)

    fun consumeDownloadResult() = graph.verification.consumeDownloadResult()

    fun importModel(uri: Uri, language: String) = viewModelScope.launch {
        download = "Installing…"
        try {
            getApplication<Application>().contentResolver.openInputStream(uri)?.use { graph.verification.import(it, language) }
            message = "Speech model installed."
        } catch (e: Exception) {
            message = "Import failed: ${e.message}"
        } finally {
            download = null
        }
    }

    fun deleteModel(language: String) = viewModelScope.launch { graph.verification.deleteModel(language) }

    fun export(uri: Uri) = viewModelScope.launch {
        val names = graph.wakeWords.all().associate { it.wakeWord.id to it.wakeWord.name }
        val n = getApplication<Application>().contentResolver.openOutputStream(uri)?.use { graph.clips.export(it, null, names) } ?: 0
        message = "Exported $n clips."
    }

    fun deleteAllRecordings() = viewModelScope.launch {
        graph.clips.deleteAllRecordings()
        refreshStorage()
    }

    /** Stores the new retention / storage limit first, then cleans up with exactly those values. */
    fun updateAndCleanup(transform: (AppSettings) -> AppSettings) = viewModelScope.launch {
        graph.settings.update(transform)
        cleanupWith(graph.settings.current())
    }

    private suspend fun cleanupWith(s: AppSettings) {
        val r = graph.clips.cleanup(s.detectionRetentionDays, s.storageCapMb)
        refreshStorage()
        if (r.overCap) message = "Recordings are close to the storage limit. Kept false-positive clips are never deleted automatically: export and delete them."
    }
}

@SuppressLint("BatteryLife")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(back: () -> Unit) {
    val vm: SettingsViewModel = viewModel()
    val s by vm.settings.collectAsState()
    val verifier by vm.verifier.collectAsState()
    val kaldiModels by vm.kaldiModels.collectAsState()
    val downloadProgress by vm.downloadProgress.collectAsState()
    val downloadResult by vm.downloadResult.collectAsState()
    LaunchedEffect(downloadResult) {
        downloadResult?.let { vm.message = it; vm.consumeDownloadResult() }
    }
    val context = LocalContext.current
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumes++
        vm.refreshStorage()
        onPauseOrDispose { }
    }
    val mics = remember(resumes) { Microphones.list(context) }
    val isAssistant = remember(resumes) { AssistantService.isDefaultAssistant(context) }
    val overlay = remember(resumes) { Settings.canDrawOverlays(context) }
    val a11y = remember(resumes) { WakeAccessibilityService.isEnabled(context) }
    val batteryExempt = remember(resumes) { context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName) }
    var confirmDelete by remember { mutableStateOf(false) }
    var pickLanguage by remember { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri -> uri?.let { vm.export(it) } }
    val importZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.importModel(it, context.graph.verification.languageOf(s)) }
    }
    fun open(intent: Intent) = runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure { Toast.makeText(context, "This setting is not available on this device", Toast.LENGTH_LONG).show() }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Settings") },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
        )
    }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())) {
            ReadinessCard(remember(resumes) { Readiness.check(context) })
            SectionHeader("Hands-free and lock screen")
            InfoText(if (isAssistant) "This app is the default assistant: listening resumes by itself after a restart." else "Not the default assistant: after a restart you will be asked to tap to resume.")
            ButtonRow {
                OutlinedButton(onClick = { open(AssistantService.roleSettingsIntent()) }) { Text("Assistant settings") }
                OutlinedButton(onClick = { open(AssistantService.defaultAppsSettingsIntent()) }) { Text("Default apps") }
            }
            SwitchRow("Wake the screen on detection", s.wakeScreen, { v -> vm.update { it.copy(wakeScreen = v) } })
            InfoText("From the lock screen, apps open without a touch when Smart Lock (trusted device or place) keeps the phone unlocked, or with face unlock. With only a PIN, pattern or fingerprint you have to unlock.")
            InfoText("To enter a PIN by voice, turn on two settings in Voice Access: \"Activate on lock screen\" and, under the screen wake-up listening behaviour, \"always start listening\". Keep \"Wake the screen on detection\" on here: then a wake word turns the screen on, Voice Access starts, you say the words shown on the PIN pad, and the app opens.")
            Text("How apps are opened", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            RadioRow("Automatic (best available)", s.launchMethod == LaunchMethod.AUTO) { vm.update { it.copy(launchMethod = LaunchMethod.AUTO) } }
            RadioRow("Assistant session", s.launchMethod == LaunchMethod.ASSISTANT) { vm.update { it.copy(launchMethod = LaunchMethod.ASSISTANT) } }
            RadioRow("Display over other apps" + if (!overlay) " (permission needed)" else "", s.launchMethod == LaunchMethod.OVERLAY) {
                vm.update { it.copy(launchMethod = LaunchMethod.OVERLAY) }
            }
            RadioRow("Notification", s.launchMethod == LaunchMethod.NOTIFICATION) { vm.update { it.copy(launchMethod = LaunchMethod.NOTIFICATION) } }
            ButtonRow {
                if (!overlay) OutlinedButton(onClick = { open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))) }) { Text("Allow overlay") }
                if (Build.VERSION.SDK_INT >= 34) {
                    OutlinedButton(onClick = { open(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${context.packageName}"))) }) { Text("Full-screen alerts") }
                }
            }

            SectionHeader("Battery")
            InfoText(if (batteryExempt) "Battery optimisation is off for this app." else "Battery optimisation can stop listening. Turn it off for this app.")
            ButtonRow {
                if (!batteryExempt) OutlinedButton(onClick = { open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))) }) { Text("Turn off optimisation") }
                OutlinedButton(onClick = { open(Intent(Intent.ACTION_VIEW, Uri.parse("https://dontkillmyapp.com/${Build.MANUFACTURER.lowercase()}"))) }) { Text("Phone maker tips") }
            }

            SectionHeader("Microphone")
            RadioRow("Automatic", s.microphoneKey == null) { vm.update { it.copy(microphoneKey = null) } }
            mics.forEach { m ->
                RadioRow("${m.productName.ifEmpty { m.kind.label }} (${m.kind.label})", s.microphoneKey == m.key) { vm.update { it.copy(microphoneKey = m.key) } }
            }
            val chosen = mics.firstOrNull { it.key == s.microphoneKey }
            if (chosen?.kind == MicrophoneInfo.Kind.BLUETOOTH_SCO) {
                InfoText("Classic Bluetooth headsets switch to their call profile while listening: music sounds worse, the headset battery drains faster and audio is often narrowband, which lowers detection. BLE Audio and USB microphones do not have this problem.")
            }
            InfoText("If the chosen microphone disconnects, the built-in one is used until it is back.")
            SwitchRow("Use the \"voice recognition\" source", s.audioSource == "VOICE_RECOGNITION", { v -> vm.update { it.copy(audioSource = if (v) "VOICE_RECOGNITION" else "MIC") } },
                subtitle = "Off: the plain microphone source. Never uses a source that would silence Voice Access.")
            Text("Echo cancellation (removes the phone's own playback)", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            listOf("AUTO" to "Automatic", "ON" to "On", "OFF" to "Off").forEach { (v, label) ->
                RadioRow(label, s.echoCancellation == v) { vm.update { it.copy(echoCancellation = v) } }
            }
            SwitchRow("Noise suppression", s.noiseSuppression, { v -> vm.update { it.copy(noiseSuppression = v) } })

            SectionHeader("Say \"Stop\" to cancel (English)")
            SwitchRow("Say \"Stop\" to cancel a launch", s.stopEnabled, { v -> vm.update { it.copy(stopEnabled = v) } },
                subtitle = "Returns to the home screen and marks the detection as a false positive.")
            LabeledSlider("Time to say \"Stop\"", s.stopWindowSeconds.toFloat(), 3f..20f, { "${it.toInt()} s" }, steps = 16) { v -> vm.update { it.copy(stopWindowSeconds = v.toInt()) } }
            SwitchRow("Lower media volume meanwhile", s.duckDuringStopWindow, { v -> vm.update { it.copy(duckDuringStopWindow = v) } })

            SectionHeader("Feedback")
            SwitchRow("Sound", s.feedbackSound, { v -> vm.update { it.copy(feedbackSound = v) } })
            SwitchRow("Vibration", s.feedbackVibration, { v -> vm.update { it.copy(feedbackVibration = v) } })
            SwitchRow("Spoken confirmation", s.feedbackSpeech, { v -> vm.update { it.copy(feedbackSpeech = v) } }, subtitle = "\"Opening Spotify\"")
            SwitchRow("Flash (camera light)", s.feedbackFlash, { v -> vm.update { it.copy(feedbackFlash = v) } })
            SwitchRow(
                "Vibrate when a detection is rejected", s.feedbackOnRejection, { v -> vm.update { it.copy(feedbackOnRejection = v) } },
                subtitle = "A short buzz when a false positive was caught. Off: nothing happens until a launch is certain.",
            )
            SwitchRow("Ignore detections while a screen reader speaks", s.ignoreDuringAccessibilitySpeech, { v -> vm.update { it.copy(ignoreDuringAccessibilitySpeech = v) } })
            SwitchRow("Show live score meter", s.showScoreMeter, { v -> vm.update { it.copy(showScoreMeter = v) } })

            SectionHeader("When to listen")
            SwitchRow("Only while charging", s.onlyWhileCharging, { v -> vm.update { it.copy(onlyWhileCharging = v) } })
            SwitchRow("Only while the screen is on", s.onlyWhileScreenOn, { v -> vm.update { it.copy(onlyWhileScreenOn = v) } })
            SwitchRow("Pause during calls", s.pauseDuringCalls, { v -> vm.update { it.copy(pauseDuringCalls = v) } })
            SwitchRow("Quiet hours", s.quietHoursEnabled, { v -> vm.update { it.copy(quietHoursEnabled = v) } })
            if (s.quietHoursEnabled) {
                LabeledSlider("Quiet from", s.quietHoursStartMinute / 60f, 0f..23f, { "%02d:00".format(it.toInt()) }, steps = 22) { v -> vm.update { it.copy(quietHoursStartMinute = v.toInt() * 60) } }
                LabeledSlider("Quiet until", s.quietHoursEndMinute / 60f, 0f..23f, { "%02d:00".format(it.toInt()) }, steps = 22) { v -> vm.update { it.copy(quietHoursEndMinute = v.toInt() * 60) } }
            }
            SwitchRow("Separate sensitivity while media plays", s.mediaSensitivityEnabled, { v -> vm.update { it.copy(mediaSensitivityEnabled = v) } },
                subtitle = "Set it per wake word under Advanced. Wake words always stay active over music.")

            SectionHeader("Recordings")
            SwitchRow("Keep recordings of detections", s.saveClips && s.recordingConsent, { v -> vm.update { it.copy(saveClips = v, recordingConsent = v || it.recordingConsent) } },
                subtitle = "Stored only on this device, for review and for improving models. False triggers are kept until you delete them.")
            LabeledSlider("Delete ordinary detections after", s.detectionRetentionDays.toFloat(), 1f..60f, { "${it.toInt()} days" }) { v -> vm.updateAndCleanup { it.copy(detectionRetentionDays = v.toInt()) } }
            LabeledSlider("Storage limit", s.storageCapMb.toFloat(), 50f..1000f, { "${it.toInt()} MB" }) { v -> vm.updateAndCleanup { it.copy(storageCapMb = v.toInt()) } }
            InfoText(
                "Using ${vm.storageBytes / 1_000_000} MB." +
                    if (vm.takesBytes > 0) " Practice takes use ${vm.takesBytes / 1_000_000} MB more; they do not count toward the limit." else "",
            )
            ButtonRow {
                OutlinedButton(onClick = { export.launch("wakeword-training.zip") }) { Text("Export for training") }
                OutlinedButton(onClick = { confirmDelete = true }) { Text("Delete all") }
            }
            InfoText("The export is a zip with positives/ and negatives/ (16 kHz WAV) and metadata.csv, for the microWakeWord training notebook.")

            SectionHeader("Speech recognition (Vosk)")
            InfoText("Two optional checks with a Kaldi (Vosk) model, run only when a wake word fires. Either one needs a 40–50 MB download.")
            SwitchRow("Reject typed false-positive phrases", s.verificationEnabled, { v -> vm.update { it.copy(verificationEnabled = v) } },
                subtitle = "Rejects a detection when the recogniser hears one of the phrases typed in the false-positive list.")
            SwitchRow("Verify the wake word", s.strictVerification, { v -> vm.update { it.copy(strictVerification = v) } },
                subtitle = "Accepts a detection only when the recogniser hears the wake word itself. Can reject some real detections.")
            if (s.usesSpeechModel) {
                val language = context.graph.verification.languageOf(s)
                val installed = kaldiModels.firstOrNull { it.language == language }
                InfoText(
                    when (val v = verifier) {
                        VerifierStatus.Off -> "Off"
                        VerifierStatus.Loading -> "Loading the speech model…"
                        is VerifierStatus.Ready -> "Ready (${v.language})"
                        is VerifierStatus.MissingModel -> "No speech model for \"${v.language}\" yet. Until there is one, detections are accepted without the check."
                        is VerifierStatus.Failed -> "The speech model failed to load: ${v.message}. Detections are accepted without the check."
                    },
                )
                InfoText("Language: $language" + (installed?.let { " · installed (${it.sizeBytes / 1_000_000} MB)" } ?: ""))
                (vm.download ?: downloadProgress)?.let {
                    Text(it, modifier = Modifier.padding(horizontal = 16.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp))
                }
                ButtonRow {
                    OutlinedButton(onClick = { pickLanguage = true; vm.loadRemoteModels() }, enabled = downloadProgress == null) { Text("Download model") }
                    OutlinedButton(onClick = { importZip.launch(arrayOf("application/zip")) }) { Text("Import zip") }
                    if (installed != null) OutlinedButton(onClick = { vm.deleteModel(language) }) { Text("Delete") }
                }
                LabeledSlider("Minimum confidence to reject", s.verificationConfidence, 0.3f..0.95f, { "%.2f".format(it) }) { v -> vm.update { it.copy(verificationConfidence = v) } }
            }

            SectionHeader("Voice Access")
            InfoText(if (a11y) "The accessibility service is on." else "Needs this app's accessibility service (Settings → Accessibility).")
            SwitchRow(
                "Start Voice Access with the accessibility shortcut",
                s.voiceAccessShortcutFallback,
                { v -> vm.update { it.copy(voiceAccessShortcutFallback = v) } },
                enabled = a11y && Build.VERSION.SDK_INT >= 30,
                subtitle = "If a wake word opens Voice Access on the lock screen and it does not start listening within 1.5 s, " +
                    "this presses the accessibility shortcut. Turn on only if that shortcut is assigned to Voice Access alone " +
                    "(Settings → Accessibility → Voice Access → shortcut), and allow the shortcut on the lock screen.",
            )
            SwitchRow("Pause Voice Access by saying \"Stop\"", s.voiceAccessStop, { v -> vm.update { it.copy(voiceAccessStop = v) } }, enabled = a11y,
                subtitle = "While Voice Access listens, \"Stop\" clicks its pause button. Depends on Voice Access's screen layout.")
            ButtonRow { OutlinedButton(onClick = { open(WakeAccessibilityService.settingsIntent()) }) { Text("Accessibility settings") } }
            InfoText("To start Voice Access by wake word, bind a wake word to the Voice Access app.")
            androidx.compose.foundation.layout.Spacer(Modifier.padding(32.dp))
        }
    }
    if (confirmDelete) {
        ConfirmDialog("Delete all recordings?", "Every clip and the detection history are deleted from this device.", "Delete",
            onConfirm = { vm.deleteAllRecordings() }, onDismiss = { confirmDelete = false })
    }
    vm.message?.let { m ->
        AlertDialog(onDismissRequest = { vm.message = null }, confirmButton = { TextButton(onClick = { vm.message = null }) { Text("OK") } }, text = { Text(m) })
    }
    if (pickLanguage) {
        // The configured language (by default the phone's) first, so it is seen without
        // scrolling; the list is long and does not show that it scrolls.
        val language = context.graph.verification.languageOf(s)
        val models = vm.remoteModels?.sortedBy { m ->
            when {
                m.lang == language -> 0
                m.lang.substringBefore('-') == language.substringBefore('-') -> 1
                else -> 2
            }
        }
        AlertDialog(
            onDismissRequest = { pickLanguage = false },
            title = { Text("Speech model language") },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                    if (models == null) Text("Loading…") else if (models.isEmpty()) Text("No models available.")
                    else Text("Scroll for more languages.", style = MaterialTheme.typography.bodySmall)
                    models?.forEach { m ->
                        TextButton(onClick = { pickLanguage = false; vm.downloadModel(m) }) {
                            Text("${m.lang_text.ifEmpty { m.lang }} · ${m.size_text}")
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { pickLanguage = false }) { Text("Cancel") } },
        )
    }
    LaunchedEffect(Unit) { vm.refreshStorage() }
}

@Composable
fun RadioRow(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = selected, onClick = onSelect, role = Role.RadioButton).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, modifier = Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyLarge)
    }
}
