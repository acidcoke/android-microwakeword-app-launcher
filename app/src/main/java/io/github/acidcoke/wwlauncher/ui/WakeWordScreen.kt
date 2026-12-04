package io.github.acidcoke.wwlauncher.ui

import android.app.Application
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.acidcoke.wwlauncher.data.AppSettings
import io.github.acidcoke.wwlauncher.data.ModelSource
import io.github.acidcoke.wwlauncher.data.WakeWordEntity
import io.github.acidcoke.wwlauncher.graph
import io.github.acidcoke.wwlauncher.launch.ShortcutActivity
import io.github.acidcoke.wwlauncher.listening.PracticeSession
import io.github.acidcoke.wwlauncher.models.Sensitivity
import io.github.acidcoke.wwlauncher.models.TtsSelfTest
import io.github.acidcoke.wwlauncher.wakeword.ModelManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class WakeWordViewModel(app: Application, val id: String) : AndroidViewModel(app) {
    private val graph = app.graph
    val word = graph.wakeWords.observe(id).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val settings = graph.settings.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())
    val falsePositiveCount = graph.falsePositives.observe()
        .map { list -> list.count { it.entry.enabled && (it.wakeWordIds == null || id in it.wakeWordIds!!) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    fun update(transform: (WakeWordEntity) -> WakeWordEntity) = viewModelScope.launch {
        graph.wakeWords.get(id)?.let { graph.wakeWords.update(transform(it)) }
    }

    fun rename(name: String) = viewModelScope.launch { graph.wakeWords.rename(id, name) }

    /** Result of the synthetic-speech check (plan §13.2): null before it ran; "" while it runs. */
    var selfTest by mutableStateOf<String?>(null)
        private set

    fun runSelfTest() = viewModelScope.launch {
        val w = graph.wakeWords.get(id) ?: return@launch
        selfTest = ""
        selfTest = runCatching { TtsSelfTest(getApplication(), graph.wakeWords).run(w).message() }
            .getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it else "The check failed: ${it.message}" }
    }

    fun unbind() = viewModelScope.launch { graph.wakeWords.unbind(id) }
    fun delete(done: () -> Unit) = viewModelScope.launch {
        graph.wakeWords.delete(id)
        // Its practice takes go with it: they would be exported under a wake word that no longer exists.
        withContext(Dispatchers.IO) { graph.clips.takes.deleteWakeWord(id) }
        done()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WakeWordScreen(id: String, back: () -> Unit, pickApp: () -> Unit, openFalsePositives: () -> Unit, openPractice: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as Application
    val vm: WakeWordViewModel = viewModel(key = "ww-$id") { WakeWordViewModel(app, id) }
    val data by vm.word.collectAsState()
    val settings by vm.settings.collectAsState()
    val fpCount by vm.falsePositiveCount.collectAsState()
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    val w = data?.wakeWord
    val binding = data?.binding

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(w?.name ?: "") },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
            actions = { TextButton(onClick = { renaming = true }) { Text("Rename") } },
        )
    }) { padding ->
        if (w == null) return@Scaffold
        val manifest = remember(w.manifestJson) { runCatching { ModelManifest.parse(w.manifestJson) }.getOrNull() }
        val manifestCutoff = manifest?.micro?.probabilityCutoff ?: w.cutoff
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())) {
            InfoText("Phrase: \"${w.phrase}\"" + (w.author?.let { " · by $it" } ?: "") +
                (w.languages.takeIf { it.isNotBlank() }?.let { " · languages: $it" } ?: "") +
                if (w.source == ModelSource.CUSTOM) " · custom model" else "")
            SwitchRow("Listen for this wake word", w.enabled, { on -> vm.update { it.copy(enabled = on) } })

            SectionHeader("App")
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                AppIcon(binding?.packageName, binding?.activityName)
                Spacer(Modifier.width(12.dp))
                Text(
                    when {
                        binding == null -> "No app chosen yet"
                        binding.missing -> "${binding.label} (uninstalled: choose another app)"
                        else -> binding.label
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (binding == null || binding.missing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }
            ButtonRow {
                Button(onClick = pickApp) { Text(if (binding == null) "Choose app" else "Change app") }
                if (binding != null) {
                    OutlinedButton(onClick = { vm.unbind() }) { Text("Remove") }
                    OutlinedButton(onClick = {
                        if (!ShortcutActivity.pin(context, w, binding)) Toast.makeText(context, "Your launcher does not support shortcuts", Toast.LENGTH_LONG).show()
                    }) { Text("Home screen") }
                }
            }

            SectionHeader("Sensitivity")
            val preset = Sensitivity.of(w.cutoff, manifestCutoff, w.id)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Sensitivity.entries.forEachIndexed { i, s ->
                    SegmentedButton(
                        selected = preset == s,
                        onClick = { vm.update { it.copy(cutoff = s.cutoff(manifestCutoff, w.id), windowSize = manifest?.micro?.slidingWindowSize ?: it.windowSize) } },
                        shape = SegmentedButtonDefaults.itemShape(i, Sensitivity.entries.size),
                    ) { Text(s.label) }
                }
            }
            InfoText(
                "High catches more (and more false triggers); Low triggers less often. " +
                    "Current cutoff ${"%.3f".format(w.cutoff)} (model default ${"%.3f".format(manifestCutoff)}).",
            )
            ButtonRow {
                OutlinedButton(onClick = openPractice) { Text("Practice") }
                TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Hide advanced" else "Advanced") }
            }
            if (advanced) {
                LabeledSlider("Probability cutoff", w.cutoff, 0.3f..0.995f, { "%.3f".format(it) }) { v -> vm.update { it.copy(cutoff = v) } }
                LabeledSlider("Sliding window (inferences)", w.windowSize.toFloat(), 1f..20f, { it.toInt().toString() }, steps = 18) { v -> vm.update { it.copy(windowSize = v.toInt()) } }
                LabeledSlider("Cooldown after a detection", w.cooldownMs / 1000f, 0.5f..10f, { "%.1f s".format(it) }) { v -> vm.update { it.copy(cooldownMs = (v * 1000).toInt()) } }
                if (settings.mediaSensitivityEnabled) {
                    SwitchRow("Separate cutoff while media plays", w.mediaCutoff != null, { on -> vm.update { it.copy(mediaCutoff = if (on) it.cutoff else null) } })
                    w.mediaCutoff?.let { mc ->
                        LabeledSlider("Cutoff while media plays", mc, 0.3f..0.995f, { "%.3f".format(it) }) { v -> vm.update { it.copy(mediaCutoff = v) } }
                    }
                }
            }

            SectionHeader("Synthetic speech check")
            InfoText("Says \"${TtsSelfTest.spokenText(w)}\" with this phone's text-to-speech voices and counts how often the model hears it.")
            when (val r = vm.selfTest) {
                "" -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp))
                null -> {}
                else -> InfoText(r)
            }
            ButtonRow { OutlinedButton(enabled = vm.selfTest != "", onClick = { vm.runSelfTest() }) { Text("Check with synthetic speech") } }

            SectionHeader("False positives")
            InfoText(
                if (fpCount == 0) "The false-positive list has nothing for this wake word yet."
                else "$fpCount entr${if (fpCount == 1) "y" else "ies"} in the false-positive list for this wake word (including ones for all wake words).",
            )
            ButtonRow { OutlinedButton(onClick = openFalsePositives) { Text("Manage false positives") } }

            if (settings.verificationEnabled) {
                SectionHeader("Speech check")
                SwitchRow("Check detections with speech recognition", w.verifyEnabled, { on -> vm.update { it.copy(verifyEnabled = on) } })
                var spoken by remember(w.id) { mutableStateOf(w.spokenAs ?: "") }
                OutlinedTextField(
                    value = spoken,
                    onValueChange = { spoken = it },
                    label = { Text("Spoken as (for the recogniser)") },
                    supportingText = { Text("Spell invented names with ordinary words, e.g. \"okay nah boo\".") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                ButtonRow { OutlinedButton(onClick = { vm.update { it.copy(spokenAs = spoken.trim().ifEmpty { null }) } }) { Text("Save") } }
            }

            if (w.source == ModelSource.CUSTOM) {
                SectionHeader("Custom model")
                InfoText("To update this model, import a newer version with the same wake word: its app and sensitivity are kept.")
                ButtonRow { OutlinedButton(onClick = { deleting = true }) { Text("Delete wake word") } }
            }
            Spacer(Modifier.padding(32.dp))
        }
    }
    if (renaming && w != null) TextInputDialog("Rename", w.name, "Name", onDone = { vm.rename(it) }, onDismiss = { renaming = false })
    if (deleting && w != null) {
        ConfirmDialog("Delete ${w.name}?", "The model, its app binding and its settings are removed.", "Delete", onConfirm = { vm.delete(back) }, onDismiss = { deleting = false })
    }
}

@Composable
fun LabeledSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    format: (Float) -> String,
    steps: Int = 0,
    onDone: (Float) -> Unit,
) {
    var v by remember(value) { mutableFloatStateOf(value) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text("$label: ${format(v)}", style = MaterialTheme.typography.bodyMedium)
        Slider(
            value = v,
            onValueChange = { v = it },
            onValueChangeFinished = { onDone(v) },
            valueRange = range,
            steps = steps,
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}

class PracticeViewModel(app: Application, val id: String) : AndroidViewModel(app) {
    private val graph = app.graph
    val word = graph.wakeWords.observe(id).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val status = graph.listening.status
    val settings = graph.settings.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())
    var session by mutableStateOf<PracticeSession?>(null)
        private set

    /** Practice takes kept for this wake word, by person (plan §7.3). */
    var takes by mutableStateOf<Map<String, Int>>(emptyMap())
        private set

    init {
        viewModelScope.launch {
            while (true) {
                takes = withContext(Dispatchers.IO) { graph.clips.takes.countByPerson(id) }
                delay(2000)
            }
        }
    }

    fun begin(cutoff: Float) {
        val s = PracticeSession(id, cutoff)
        graph.listening.practice = s
        session = s
    }

    /** Gain suggested for [micKey] from its takes (plan §14.1); null if none. */
    var suggestedGain by mutableStateOf<Float?>(null)
        private set

    private var gainJob: kotlinx.coroutines.Job? = null

    /** Only the newest request may set the suggestion: an older one would know an older gain. */
    fun refreshGain(micKey: String?, current: Float) {
        gainJob?.cancel()
        gainJob = viewModelScope.launch {
            suggestedGain = micKey?.let { withContext(Dispatchers.IO) { graph.clips.takes.suggestedGain(it, current) } }
        }
    }

    fun setGain(micKey: String, gain: Float) = viewModelScope.launch {
        gainJob?.cancel()
        suggestedGain = null
        graph.settings.update { s -> s.copy(micGains = if (gain == 1f) s.micGains - micKey else s.micGains + (micKey to gain)) }
    }

    /** Takes from now on are kept under [person] (the runtime reads the name when it saves a take). */
    fun setPerson(person: String) = viewModelScope.launch {
        graph.settings.update { it.copy(practicePerson = person.trim()) }
    }

    /** Deletes [person]'s takes of this wake word. */
    fun deleteTakes(person: String) = viewModelScope.launch {
        withContext(Dispatchers.IO) { graph.clips.takes.deletePerson(id, person) }
        takes = withContext(Dispatchers.IO) { graph.clips.takes.countByPerson(id) }
    }

    fun end() {
        if (graph.listening.practice === session) graph.listening.practice = null
        session = null
    }

    fun enableAndStart() = viewModelScope.launch {
        graph.wakeWords.setEnabled(id, true)
        graph.listening.start()
    }

    fun applyCutoff(cutoff: Float) = viewModelScope.launch {
        graph.wakeWords.get(id)?.let { graph.wakeWords.update(it.copy(cutoff = cutoff)) }
    }

    override fun onCleared() = end()
}

/** "Say your wake word 10 times" (plan §12.4): detection rate and a suggested sensitivity. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PracticeScreen(id: String, back: () -> Unit) {
    val app = LocalContext.current.applicationContext as Application
    val vm: PracticeViewModel = viewModel(key = "practice-$id") { PracticeViewModel(app, id) }
    val data by vm.word.collectAsState()
    val status by vm.status.collectAsState()
    val w = data?.wakeWord
    val listening = status is io.github.acidcoke.wwlauncher.listening.ListeningStatus.Listening

    val settings by vm.settings.collectAsState()

    // The session lives in the ListeningController, so it carries over to a restarted runtime.
    LaunchedEffect(w?.id) {
        if (w != null && vm.session == null) vm.begin(w.cutoff)
    }
    DisposableEffect(Unit) { onDispose { vm.end() } }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Practice: ${w?.name ?: ""}") },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
        )
    }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (w == null) return@Column
            if (!listening || !w.enabled) {
                Text("Practice uses live listening. Turn this wake word on and start listening.")
                Button(onClick = { vm.enableAndStart() }) { Text("Turn on and start") }
                return@Column
            }
            val session = vm.session ?: return@Column
            val state by session.state.collectAsState()
            Text("Say \"${w.phrase}\" 10 times, with a short pause after each. Apps are not opened while you practise.", style = MaterialTheme.typography.bodyLarge)
            Text(if (state.speaking) "Hearing you…" else "Waiting for you to speak", style = MaterialTheme.typography.titleMedium)
            Text(
                "Attempts: ${state.attempts.size} · detected: ${state.detections} · rate: ${(state.detectionRate * 100).toInt()}%",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { contentDescription = "Attempts ${state.attempts.size}, detected ${state.detections}" },
            )
            state.attempts.forEachIndexed { i, peak ->
                Text("Attempt ${i + 1}: score ${(peak * 100).toInt()}% (cutoff ${(w.cutoff * 100).toInt()}%)" + if (peak > w.cutoff) " ✓" else " ✗")
            }
            if (state.attempts.size >= 5) {
                val suggested = session.suggestedCutoff()
                if (suggested != null && kotlin.math.abs(suggested - w.cutoff) > 0.01f) {
                    val more = suggested < w.cutoff
                    Text(
                        if (more) "Some attempts were missed. A cutoff of ${"%.2f".format(suggested)} would have caught about 9 of 10."
                        else "Your attempts score well above the cutoff. You could raise it to ${"%.2f".format(suggested)} to reduce false triggers.",
                    )
                    Button(onClick = { vm.applyCutoff(suggested) }) { Text("Use ${"%.2f".format(suggested)}") }
                } else {
                    Text("The current sensitivity suits your voice.")
                }
            }
            OutlinedButton(onClick = { vm.end(); vm.begin(w.cutoff) }) { Text("Start over") }

            Text("Training takes", style = MaterialTheme.typography.titleMedium)
            if (!settings.recordingConsent || !settings.saveClips) {
                Text("Your tries are not kept: recordings are turned off in Settings.")
            } else {
                var person by remember(settings.practicePerson) { mutableStateOf(settings.practicePerson) }
                OutlinedTextField(
                    value = person,
                    onValueChange = { person = it },
                    label = { Text("Who is speaking") },
                    supportingText = { Text("Each try is kept as a take for training a better model. Record a few from everyone in the household.") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (person.trim() != settings.practicePerson) {
                    Button(onClick = { vm.setPerson(person) }) { Text("Use this name") }
                }
                val target = io.github.acidcoke.wwlauncher.clips.TakeStore.TARGET_TAKES
                if (vm.takes.isEmpty()) Text("No takes kept yet.")
                var deletingTakes by remember { mutableStateOf<String?>(null) }
                vm.takes.forEach { (name, n) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("$name: $n take${if (n == 1) "" else "s"}" + if (n < target) " (about $target is a good number)" else " ✓", modifier = Modifier.weight(1f))
                        TextButton(onClick = { deletingTakes = name }) { Text("Delete") }
                    }
                }
                Text("Only tries the model came near are kept, so remarks between tries are left out.", style = MaterialTheme.typography.bodySmall)
                deletingTakes?.let { name ->
                    AlertDialog(
                        onDismissRequest = { deletingTakes = null },
                        title = { Text("Delete $name's takes?") },
                        text = { Text("Their recordings of \"${w.phrase}\" are deleted from this phone.") },
                        confirmButton = { TextButton(onClick = { vm.deleteTakes(name); deletingTakes = null }) { Text("Delete") } },
                        dismissButton = { TextButton(onClick = { deletingTakes = null }) { Text("Cancel") } },
                    )
                }
                Text("Takes are included in the training export (Settings → Recordings), under positives/.", style = MaterialTheme.typography.bodySmall)

                val micKey = (status as? io.github.acidcoke.wwlauncher.listening.ListeningStatus.Listening)?.microphoneKey
                val micName = (status as? io.github.acidcoke.wwlauncher.listening.ListeningStatus.Listening)?.microphone ?: "this microphone"
                if (micKey != null) {
                    val current = settings.micGains[micKey] ?: 1f
                    val takeCount = vm.takes.values.sum()
                    LaunchedEffect(micKey, current, takeCount) { vm.refreshGain(micKey, current) }
                    Text("Microphone level", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (current == 1f) "No extra gain on $micName."
                        else "$micName is boosted ×${"%.1f".format(current)} (+${"%.0f".format(io.github.acidcoke.wwlauncher.audio.InputGain.toDb(current))} dB).",
                    )
                    vm.suggestedGain?.let { g ->
                        Text(
                            if (g > current) "Your takes reach this phone quietly. A fixed gain of ×${"%.1f".format(g)} would bring them to the level wake word models expect."
                            else "Your takes are loud enough: ${if (g == 1f) "no gain is needed" else "×${"%.1f".format(g)} is enough"}.",
                        )
                        Button(onClick = { vm.setGain(micKey, g) }) { Text(if (g == 1f) "Remove the gain" else "Use ×${"%.1f".format(g)}") }
                    }
                    if (vm.suggestedGain == null && current != 1f) OutlinedButton(onClick = { vm.setGain(micKey, 1f) }) { Text("Reset") }
                    if (vm.suggestedGain == null && current == 1f) {
                        Text("After ${io.github.acidcoke.wwlauncher.audio.InputGain.MIN_TAKES} takes through this microphone, a fixed gain is suggested if your voice reaches it quietly.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
