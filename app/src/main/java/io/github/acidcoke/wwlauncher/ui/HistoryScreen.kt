package io.github.acidcoke.wwlauncher.ui

import android.app.Application
import android.widget.Toast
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.acidcoke.wwlauncher.data.DetectionEntity
import io.github.acidcoke.wwlauncher.data.DetectionOutcome
import io.github.acidcoke.wwlauncher.graph
import io.github.acidcoke.wwlauncher.models.WakeWordRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

class HistoryViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = app.graph
    val items = combine(graph.db.detections().observeRecent(), graph.db.wakeWords().observeAll()) { d, w ->
        val names = w.associate { it.id to it.name }
        d.map { it to (names[it.wakeWordId] ?: it.wakeWordId) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun flag(id: Long, done: (String?) -> Unit) = viewModelScope.launch { done(graph.falsePositives.flagDetection(id)?.warning) }
    fun pin(d: DetectionEntity) = viewModelScope.launch { graph.db.detections().setPinned(d.id, !d.pinned) }
    fun deleteAll() = viewModelScope.launch { graph.clips.deleteAllRecordings() }

    fun export(uri: android.net.Uri, done: (Int) -> Unit) = viewModelScope.launch {
        val names = graph.wakeWords.all().associate { it.wakeWord.id to it.wakeWord.name }
        val count = getApplication<Application>().contentResolver.openOutputStream(uri)?.use { graph.clips.export(it, null, names) } ?: 0
        done(count)
    }
}

fun outcomeLabel(o: DetectionOutcome): String = when (o) {
    DetectionOutcome.LAUNCHED -> "Opened"
    DetectionOutcome.NO_BINDING -> "No app chosen"
    DetectionOutcome.APP_MISSING -> "App uninstalled"
    DetectionOutcome.LAUNCH_FAILED -> "Could not open"
    DetectionOutcome.REJECTED_REJECT_SET -> "Ignored: known false trigger"
    DetectionOutcome.REJECTED_VERIFIER -> "Ignored: speech check"
    DetectionOutcome.IGNORED_ACCESSIBILITY_SPEECH -> "Ignored: screen reader was speaking"
    DetectionOutcome.FLAGGED -> "Not me (false positive)"
    DetectionOutcome.STOP -> "\"Stop\""
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(back: () -> Unit) {
    val vm: HistoryViewModel = viewModel()
    val items by vm.items.collectAsState()
    val context = LocalContext.current
    var confirmDelete by remember { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) vm.export(uri) { n -> Toast.makeText(context, "Exported $n clips", Toast.LENGTH_LONG).show() }
    }
    val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("History") },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
            actions = {
                TextButton(onClick = { export.launch("wakeword-training.zip") }) { Text("Export") }
                TextButton(onClick = { confirmDelete = true }) { Text("Delete all") }
            },
        )
    }) { padding ->
        if (items.isEmpty()) {
            InfoText("No detections yet.", Modifier.padding(padding))
            return@Scaffold
        }
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            items(items, key = { it.first.id }) { (d, name) ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(
                        if (d.wakeWordId == WakeWordRepository.STOP_ID) "Stop" else name,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text("${fmt.format(Date(d.ts))} · ${outcomeLabel(d.outcome)}", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Score ${(d.score * 100).toInt()}% (cutoff ${(d.cutoff * 100).toInt()}%, peak ${(d.peakScore * 100).toInt()}%)" +
                            (d.detail?.let { " · $it" } ?: "") + if (d.pinned) " · kept as sample" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row {
                        if (d.clipPath != null) TextButton(onClick = { ClipPlayer.play(d.clipPath) }) { Text("Play") }
                        if (d.wakeWordId != WakeWordRepository.STOP_ID && d.outcome != DetectionOutcome.FLAGGED) {
                            TextButton(onClick = {
                                vm.flag(d.id) { warning ->
                                    Toast.makeText(context, warning ?: "Added to the false-positive list", Toast.LENGTH_LONG).show()
                                }
                            }) { Text("Not me") }
                            TextButton(onClick = { vm.pin(d) }) { Text(if (d.pinned) "Unpin" else "Keep") }
                        }
                    }
                }
                HorizontalDivider()
            }
        }
    }
    if (confirmDelete) {
        ConfirmDialog(
            "Delete all recordings?", "Every clip and the detection history are deleted from this device. The false-positive list stays.",
            "Delete", onConfirm = { vm.deleteAll() }, onDismiss = { confirmDelete = false },
        )
    }
}
