package io.github.acidcoke.wwlauncher.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import io.github.acidcoke.wwlauncher.audio.AudioCapture
import io.github.acidcoke.wwlauncher.audio.AudioDecoder
import io.github.acidcoke.wwlauncher.audio.CaptureConfig
import io.github.acidcoke.wwlauncher.audio.CaptureState
import io.github.acidcoke.wwlauncher.data.AppSettings
import io.github.acidcoke.wwlauncher.data.FalsePositiveSource
import io.github.acidcoke.wwlauncher.data.FalsePositiveWithTargets
import io.github.acidcoke.wwlauncher.fp.SuggestedPhrases
import io.github.acidcoke.wwlauncher.fp.TriggerTest
import io.github.acidcoke.wwlauncher.graph
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Records a few seconds with the selected microphone: from the running listener if possible. */
object OneShotRecorder {
    suspend fun record(context: Context, settings: AppSettings, millis: Int): ShortArray {
        context.graph.listening.runtime?.takeIf { it.isCapturing }?.let { return it.recordFromMicrophone(millis) }
        val samples = ShortArray(16 * millis)
        val filled = AtomicInteger(0)
        val capture = AudioCapture(context, object : AudioCapture.Listener {
            override fun onAudio(pcm: ShortArray, length: Int) {
                val pos = filled.get()
                val n = minOf(length, samples.size - pos)
                if (n > 0) {
                    System.arraycopy(pcm, 0, samples, pos, n)
                    filled.addAndGet(n)
                }
            }
            override fun onStateChanged(state: CaptureState) {}
        })
        withContext(Dispatchers.Default) {
            capture.start(CaptureConfig(preferredDeviceKey = settings.microphoneKey))
            var waited = 0
            while (filled.get() < samples.size && waited < millis + 3000) {
                delay(50)
                waited += 50
            }
            capture.stop()
        }
        return samples.copyOf(filled.get())
    }
}

class FalsePositivesViewModel(app: Application, private val wakeWordId: String?) : AndroidViewModel(app) {
    private val graph = app.graph
    val settings = graph.settings.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())
    val entries = combine(graph.falsePositives.observe(), graph.db.wakeWords().observeAll()) { list, words ->
        val names = words.associate { it.id to it.name }
        list.filter { wakeWordId == null || it.wakeWordIds == null || wakeWordId in it.wakeWordIds!! }
            .map { it to (it.wakeWordIds?.joinToString(", ") { id -> names[id] ?: id } ?: "All wake words") }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * Words of each typed entry the speech model does not know (plan §7.4): such a phrase can never
     * be heard. Empty while verification is off or no model is loaded.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val unknownWords = combine(entries, settings) { list, s -> list to s }
        .mapLatest { (list, s) ->
            if (!s.verificationEnabled) return@mapLatest emptyMap()
            list.mapNotNull { (fp, _) ->
                val text = fp.entry.text?.takeIf { fp.entry.source == FalsePositiveSource.TYPED } ?: return@mapNotNull null
                graph.verification.unknownWords(text, s).takeIf { it.isNotEmpty() }?.let { fp.entry.id to it }
            }.toMap()
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    var busy by mutableStateOf<String?>(null)
        private set
    var message by mutableStateOf<String?>(null)
    var testResult by mutableStateOf<List<TriggerTest>?>(null)

    private fun targets(all: Boolean): Set<String>? = if (all || wakeWordId == null) null else setOf(wakeWordId)

    fun record(label: String, all: Boolean) = viewModelScope.launch {
        busy = "Recording 5 seconds… make the sound now"
        try {
            val pcm = OneShotRecorder.record(getApplication(), settings.value, 5000)
            busy = "Analysing…"
            val r = graph.falsePositives.addAudio(label.ifBlank { "Recorded sound" }, FalsePositiveSource.RECORDED, pcm, targets(all))
            message = r.warning ?: "Added. Test it to see whether it would trigger."
        } catch (e: Exception) {
            message = "Could not record: ${e.message}"
        } finally {
            busy = null
        }
    }

    fun import(uri: Uri, label: String, all: Boolean) = viewModelScope.launch {
        busy = "Importing…"
        try {
            val pcm = withContext(Dispatchers.IO) { AudioDecoder.decode(getApplication(), uri, maxSeconds = 10) }
            val r = graph.falsePositives.addAudio(label.ifBlank { "Imported sound" }, FalsePositiveSource.IMPORTED, pcm, targets(all))
            message = r.warning ?: "Added."
        } catch (e: Exception) {
            message = "Could not import: ${e.message}"
        } finally {
            busy = null
        }
    }

    fun addTyped(text: String, all: Boolean) = viewModelScope.launch {
        try {
            val s = settings.value
            graph.falsePositives.addTyped(text, graph.verification.languageOf(s), targets(all))
            val unknown = if (s.verificationEnabled) graph.verification.unknownWords(text, s) else emptyList()
            message = when {
                !s.verificationEnabled -> "Saved. Typed phrases need \"Reject typed false-positive phrases\" turned on in Settings."
                unknown.isNotEmpty() -> "Saved, but the speech model does not know: ${unknown.joinToString()}. Respell them with words that sound the same."
                else -> "Saved."
            }
        } catch (e: Exception) {
            message = e.message
        }
    }

    fun test(id: Long) = viewModelScope.launch {
        busy = "Testing…"
        testResult = graph.falsePositives.test(id)
        busy = null
    }

    fun testTyped(text: String) = viewModelScope.launch {
        busy = "Say \"$text\" now (4 seconds)…"
        val s = settings.value
        val pcm = OneShotRecorder.record(getApplication(), s, 4000)
        val heard = graph.verification.recognize(pcm, listOf(text), s)
        message = when {
            heard == null -> "The speech model is not available. Turn on a speech check and download a model in Settings."
            heard.contains(io.github.acidcoke.wwlauncher.kaldi.PhraseMatcher.normalize(text)) -> "Recognised: \"$heard\" ✓"
            else -> "Heard \"${heard.ifEmpty { "nothing" }}\": not recognised"
        }
        busy = null
    }

    fun setEnabled(id: Long, on: Boolean) = viewModelScope.launch { graph.falsePositives.setEnabled(id, on) }
    fun rename(id: Long, label: String) = viewModelScope.launch { graph.falsePositives.rename(id, label) }
    fun delete(id: Long) = viewModelScope.launch { graph.falsePositives.delete(id) }
}

private enum class AddKind { RECORD, IMPORT, TYPED }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FalsePositivesScreen(wakeWordId: String?, back: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as Application
    val vm: FalsePositivesViewModel = viewModel(key = "fp-$wakeWordId") { FalsePositivesViewModel(app, wakeWordId) }
    val entries by vm.entries.collectAsState()
    val settings by vm.settings.collectAsState()
    val unknown by vm.unknownWords.collectAsState()
    var adding by remember { mutableStateOf<AddKind?>(null) }
    var pendingImport by remember { mutableStateOf<Uri?>(null) }
    var renaming by remember { mutableStateOf<FalsePositiveWithTargets?>(null) }
    var deleting by remember { mutableStateOf<FalsePositiveWithTargets?>(null) }
    val pickAudio = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pendingImport = uri
            adding = AddKind.IMPORT
        }
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(if (wakeWordId == null) "False positives" else "False positives (this wake word)") },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
        )
    }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            InfoText(
                "Sounds and phrases that set off a wake word by mistake. Recorded and imported sounds are compared with every detection " +
                    "and suppress it when they match. Typed phrases are checked by speech recognition (if turned on in Settings). " +
                    "Everything in the list is used; remove an entry to stop using it.",
            )
            ButtonRow {
                OutlinedButton(onClick = { adding = AddKind.RECORD }) { Text("Record") }
                OutlinedButton(onClick = { pickAudio.launch(arrayOf("audio/*")) }) { Text("Import audio") }
                OutlinedButton(onClick = { adding = AddKind.TYPED }) { Text("Type phrase") }
            }
            vm.busy?.let {
                Text(it, modifier = Modifier.padding(horizontal = 16.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp))
            }
            // Suggested phrases that are still off are folded away, so the user's own entries come first.
            val (suggestedOff, own) = entries.partition { (fp, _) -> !fp.entry.enabled && SuggestedPhrases.isSuggested(fp.entry.label, fp.entry.text) }
            var showSuggested by remember { mutableStateOf(false) }
            LazyColumn(Modifier.fillMaxSize()) {
                val entryItem: @Composable (FalsePositiveWithTargets, String) -> Unit = { fp, targets ->
                    val e = fp.entry
                    val typedDisabled = e.source == FalsePositiveSource.TYPED && !settings.verificationEnabled
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(e.label, style = MaterialTheme.typography.titleMedium, color = if (typedDisabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                                Text("${e.source.name.lowercase().replaceFirstChar { it.uppercase() }} · $targets", style = MaterialTheme.typography.bodySmall)
                                if (typedDisabled) Text("Needs \"Reject typed false-positive phrases\" turned on in Settings", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                unknown[e.id]?.let { words ->
                                    Text(
                                        "The speech model does not know: ${words.joinToString()}. This phrase can never be heard; respell it.",
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                                    )
                                }
                                if (!e.enabled && SuggestedPhrases.isSuggested(e.label, e.text)) {
                                    Text("Test it with your voice before adding it: it can also catch your wake word.", style = MaterialTheme.typography.bodySmall)
                                } else if (!e.enabled) {
                                    Text("Not used", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                        Row {
                            if (e.audioPath != null) {
                                TextButton(onClick = { ClipPlayer.play(e.audioPath) }) { Text("Play") }
                                TextButton(onClick = { vm.test(e.id) }) { Text("Test") }
                            }
                            if (e.source == FalsePositiveSource.TYPED) TextButton(onClick = { vm.testTyped(e.text.orEmpty()) }) { Text("Test") }
                            val suggested = SuggestedPhrases.isSuggested(e.label, e.text)
                            when {
                                // A suggestion: added to the list, or taken out of it again (back to the suggestions).
                                suggested && !e.enabled -> TextButton(onClick = { vm.setEnabled(e.id, true) }) { Text("Add") }
                                suggested -> TextButton(onClick = { vm.setEnabled(e.id, false) }) { Text("Remove") }
                                else -> {
                                    // Entries switched off by an earlier version can be used again.
                                    if (!e.enabled) TextButton(onClick = { vm.setEnabled(e.id, true) }) { Text("Use again") }
                                    TextButton(onClick = { renaming = fp }) { Text("Rename") }
                                    TextButton(onClick = { deleting = fp }) { Text("Remove") }
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                }
                items(own, key = { it.first.entry.id }) { (fp, targets) -> entryItem(fp, targets) }
                if (suggestedOff.isNotEmpty()) {
                    item(key = "suggested-header") {
                        TextButton(onClick = { showSuggested = !showSuggested }, modifier = Modifier.padding(horizontal = 8.dp)) {
                            Text((if (showSuggested) "Hide" else "Show") + " ${suggestedOff.size} suggested phrases to add")
                        }
                    }
                    if (showSuggested) items(suggestedOff, key = { it.first.entry.id }) { (fp, targets) -> entryItem(fp, targets) }
                }
            }
        }
    }

    adding?.let { kind ->
        AddDialog(kind, wakeWordId != null, onDismiss = { adding = null; pendingImport = null }) { text, all ->
            when (kind) {
                AddKind.RECORD -> vm.record(text, all)
                AddKind.IMPORT -> pendingImport?.let { vm.import(it, text, all) }
                AddKind.TYPED -> vm.addTyped(text, all)
            }
        }
    }
    vm.message?.let { m ->
        AlertDialog(onDismissRequest = { vm.message = null }, confirmButton = { TextButton(onClick = { vm.message = null }) { Text("OK") } }, text = { Text(m) })
    }
    vm.testResult?.let { results ->
        AlertDialog(
            onDismissRequest = { vm.testResult = null },
            confirmButton = { TextButton(onClick = { vm.testResult = null }) { Text("OK") } },
            title = { Text("Would it trigger?") },
            text = {
                Column {
                    if (results.isEmpty()) Text("No wake word to test against.")
                    results.forEach { r ->
                        Text("${r.wakeWordName}: peak ${(r.peakScore * 100).toInt()}% vs cutoff ${(r.cutoff * 100).toInt()}% → " + if (r.wouldTrigger) "yes" else "no")
                    }
                }
            },
        )
    }
    renaming?.let { fp -> TextInputDialog("Rename", fp.entry.label, "Label", onDone = { vm.rename(fp.entry.id, it) }, onDismiss = { renaming = null }) }
    deleting?.let { fp -> ConfirmDialog("Remove \"${fp.entry.label}\"?", "It is deleted and will no longer suppress detections.", "Remove", onConfirm = { vm.delete(fp.entry.id) }, onDismiss = { deleting = null }) }
}

@Composable
private fun AddDialog(kind: AddKind, forOneWakeWord: Boolean, onDismiss: () -> Unit, onAdd: (String, Boolean) -> Unit) {
    var text by remember { mutableStateOf("") }
    var all by remember { mutableStateOf(!forOneWakeWord) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                when (kind) {
                    AddKind.RECORD -> "Record a false trigger"
                    AddKind.IMPORT -> "Import a sound"
                    AddKind.TYPED -> "Type a phrase"
                },
            )
        },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(if (kind == AddKind.TYPED) "Phrase, e.g. okay no problem" else "Label, e.g. TV jingle") },
                    singleLine = true,
                )
                if (kind == AddKind.RECORD) Text("Recording starts when you tap Add and lasts 5 seconds.", style = MaterialTheme.typography.bodySmall)
                if (forOneWakeWord) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = all, onCheckedChange = { all = it })
                        Text("Apply to all wake words")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = kind != AddKind.TYPED || text.isNotBlank(), onClick = { onAdd(text, all); onDismiss() }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
