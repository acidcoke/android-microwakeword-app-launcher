package io.github.acidcoke.wwlauncher.ui

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.PinnableContainer
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.zIndex
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.acidcoke.wwlauncher.data.AppSettings
import io.github.acidcoke.wwlauncher.data.BindingEntity
import io.github.acidcoke.wwlauncher.data.ModelSource
import io.github.acidcoke.wwlauncher.data.WakeWordWithBinding
import io.github.acidcoke.wwlauncher.graph
import io.github.acidcoke.wwlauncher.listening.ListeningStatus
import io.github.acidcoke.wwlauncher.listening.ScoreHistory
import io.github.acidcoke.wwlauncher.models.Sensitivity
import io.github.acidcoke.wwlauncher.wakeword.ModelManifest
import io.github.acidcoke.wwlauncher.wakeword.ScoreUpdate
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class HomeViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = app.graph
    val words = graph.wakeWords.observeVisible().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val status = graph.listening.status
    val settings = graph.settings.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())
    val scores = graph.listening.scores.stateIn(viewModelScope, SharingStarted.WhileSubscribed(1000), emptyMap())

    /** The last few seconds of each word's score, for the live graph (plan §12.4). */
    val history = flow {
        // A history of its own for each collection, so nothing from before the screen was left carries over.
        val h = ScoreHistory()
        emitAll(graph.listening.scores.map { h.add(it) })
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(1000), emptyMap())

    fun setEnabled(id: String, enabled: Boolean) = viewModelScope.launch { graph.wakeWords.setEnabled(id, enabled) }
    fun start() = graph.listening.start()
    fun stop() = viewModelScope.launch { graph.listening.stop() }
    /** Drag and drop in the "By app" view: binds the wake word to [target]'s app, or unbinds it for null. */
    fun moveToApp(id: String, target: BindingEntity?) = viewModelScope.launch {
        if (target == null) graph.wakeWords.unbind(id)
        else graph.wakeWords.bind(id, target.packageName, target.activityName, target.label)
    }

    fun refreshBindings() = viewModelScope.launch { graph.installedApps.refreshMissingBindings(graph.db) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    openWakeWord: (String) -> Unit,
    openHistory: () -> Unit,
    openFalsePositives: () -> Unit,
    openSettings: () -> Unit,
    openImport: () -> Unit,
    addApp: () -> Unit,
) {
    val vm: HomeViewModel = viewModel()
    val words by vm.words.collectAsState()
    val status by vm.status.collectAsState()
    val settings by vm.settings.collectAsState()
    val scores by vm.scores.collectAsState()
    val history by vm.history.collectAsState()
    var byApp by rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    val listState = rememberLazyListState()
    val drag = remember { HandleDrag() }
    var listTop by remember { mutableFloatStateOf(0f) }
    val edge = with(LocalDensity.current) { 64.dp.toPx() }
    // Scrolls the list while a dragged wake word is held near its top or bottom edge.
    LaunchedEffect(drag.id) {
        if (drag.id == null) return@LaunchedEffect
        while (true) {
            val y = drag.pointerY
            val h = listState.layoutInfo.viewportSize.height
            val speed = when {
                y < edge -> -(edge - y) / edge * 24f
                y > h - edge -> (y - (h - edge)) / edge * 24f
                else -> 0f
            }
            if (speed != 0f) drag.scrolled += listState.scrollBy(speed)
            withFrameNanos { }
        }
    }
    val context = LocalContext.current
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumes++
        vm.refreshBindings()
        onPauseOrDispose { }
    }
    val readiness = remember(resumes) { Readiness.check(context) }
    val hasMic = remember(resumes) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { resumes++ }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Wake Word Launcher") },
                actions = {
                    IconButton(onClick = openHistory) { Icon(Icons.AutoMirrored.Filled.List, contentDescription = "Detection history") }
                    IconButton(onClick = openFalsePositives) { Icon(Icons.Default.Block, contentDescription = "False positives") }
                    IconButton(onClick = openSettings) { Icon(Icons.Default.Settings, contentDescription = "Settings") }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(onClick = openImport, icon = { Icon(Icons.Default.Add, contentDescription = null) }, text = { Text("Add wake word") })
        },
    ) { padding ->
        // "By app" groups: the app each group stands for (null binding: "No app chosen"), keyed like the list items.
        val groups = words.groupBy { it.binding?.let { b -> b.packageName to b.label } }.entries.sortedBy { it.key?.second ?: "\uffff" }
        val groupOfItem = buildMap {
            for ((app, group) in groups) {
                val g = app?.first ?: ""
                put("group-$g", g)
                group.forEach { put("g-" + it.wakeWord.id, g) }
            }
        }
        val groupTarget = groups.associate { (app, group) -> (app?.first ?: "") to group.first().binding }
        val groupOfWord = groups.flatMap { (app, group) -> group.map { it.wakeWord.id to (app?.first ?: "") } }.toMap()
        // The group under the finger while a wake word is dragged by its handle.
        val hoveredGroup = if (drag.id == null) null else {
            val y = drag.pointerY
            listState.layoutInfo.visibleItemsInfo.firstOrNull { y >= it.offset && y < it.offset + it.size }?.let { groupOfItem[it.key] }
        }
        val moveTo: (String, String) -> Unit = { id, group ->
            if (groupOfWord[id] != group && group in groupTarget) vm.moveToApp(id, groupTarget[group])
        }
        val dropColor = MaterialTheme.colorScheme.primaryContainer
        val draggedColor = MaterialTheme.colorScheme.surfaceContainerHigh
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(bottom = 96.dp),
            modifier = Modifier.padding(padding).fillMaxSize().onGloballyPositioned { listTop = it.positionInRoot().y },
        ) {
            item {
                StatusCard(
                    status = status,
                    listeningWanted = settings.listeningEnabled,
                    hasMic = hasMic,
                    onStart = { if (hasMic) vm.start() else micPermission.launch(Manifest.permission.RECORD_AUDIO) },
                    onStop = { vm.stop() },
                )
            }
            if (!readiness.allGood) {
                item { ReadinessCard(readiness) }
            }
            item {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Wake words", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    SingleChoiceSegmentedButtonRow {
                        SegmentedButton(selected = !byApp, onClick = { byApp = false }, shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text("List") }
                        SegmentedButton(selected = byApp, onClick = { byApp = true }, shape = SegmentedButtonDefaults.itemShape(1, 2)) { Text("By app") }
                    }
                }
            }
            if (byApp) {
                if (groups.size > 1) {
                    item(key = "drag-hint") { InfoText("Drag a wake word by its handle onto another app to move it there.") }
                }
                for ((app, group) in groups) {
                    val groupKey = app?.first ?: ""
                    val target = group.first().binding
                    val highlight = if (hoveredGroup == groupKey && groupOfWord[drag.id] != groupKey) {
                        Modifier.background(dropColor)
                    } else Modifier
                    item(key = "group-$groupKey") {
                        Row(Modifier.fillMaxWidth().then(highlight).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            AppIcon(app?.first, target?.activityName, 32)
                            Spacer(Modifier.width(12.dp))
                            Text(app?.second ?: "No app chosen", style = MaterialTheme.typography.titleSmall)
                        }
                    }
                    items(group, key = { "g-" + it.wakeWord.id }) { w ->
                        val id = w.wakeWord.id
                        val dragging = drag.id == id
                        // Without dragging (e.g. TalkBack): one action per other app.
                        val actions = groups.filter { (it.key?.first ?: "") != groupKey }.map { (other, _) ->
                            CustomAccessibilityAction("Move to ${other?.second ?: "No app chosen"}") { moveTo(id, other?.first ?: ""); true }
                        }
                        WakeWordRow(
                            w, settings, scores[id], history[id].orEmpty(), showApp = false,
                            onToggle = { vm.setEnabled(id, it) }, onClick = { openWakeWord(id) },
                            modifier = Modifier
                                .zIndex(if (dragging) 1f else 0f)
                                .graphicsLayer { if (dragging) translationY = drag.dy + drag.scrolled }
                                .then(if (dragging) Modifier.shadow(8.dp).background(draggedColor) else highlight)
                                .semantics { customActions = actions },
                            leading = {
                                DragHandle(
                                    name = w.wakeWord.name,
                                    onStart = { handleY -> drag.start(id, handleY - listTop) },
                                    onDrag = { drag.dy += it },
                                    onEnd = { hoveredGroup?.let { moveTo(id, it) }; drag.stop() },
                                    onCancel = { drag.stop() },
                                )
                            },
                        )
                    }
                }
                item(key = "add-app") {
                    OutlinedButton(onClick = addApp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Add app")
                    }
                }
            } else {
                items(words, key = { it.wakeWord.id }) { w ->
                    WakeWordRow(w, settings, scores[w.wakeWord.id], history[w.wakeWord.id].orEmpty(), showApp = true, onToggle = { vm.setEnabled(w.wakeWord.id, it) }, onClick = { openWakeWord(w.wakeWord.id) })
                }
            }
        }
    }
}

@Composable
private fun StatusCard(status: ListeningStatus, listeningWanted: Boolean, hasMic: Boolean, onStart: () -> Unit, onStop: () -> Unit) {
    val (title, detail) = when (status) {
        ListeningStatus.Off -> "Not listening" to "Turn listening on to use your wake words."
        ListeningStatus.Starting -> "Starting…" to null
        is ListeningStatus.Listening -> "Listening" to listOfNotNull(
            status.wakeWords.joinToString(", "),
            status.microphone?.let { "Microphone: $it" + if (status.echoCancellation) " · echo cancellation on" else "" },
            if (status.stopArmed) "Say \"Stop\" to cancel the last launch" else null,
        ).joinToString("\n")
        is ListeningStatus.Paused -> "Paused" to status.reason.replaceFirstChar { it.uppercase() }
        is ListeningStatus.Error -> "Not listening" to status.reason
    }
    val container = when (status) {
        is ListeningStatus.Listening -> MaterialTheme.colorScheme.primaryContainer
        is ListeningStatus.Error -> MaterialTheme.colorScheme.errorContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    Card(Modifier.fillMaxWidth().padding(16.dp), colors = CardDefaults.cardColors(containerColor = container)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.headlineSmall)
            if (!detail.isNullOrBlank()) Text(detail, style = MaterialTheme.typography.bodyMedium)
            if (status is ListeningStatus.Listening) status.warnings.forEach {
                Text("⚠ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (!hasMic) Text("Microphone permission is needed.", color = MaterialTheme.colorScheme.error)
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (listeningWanted && status !is ListeningStatus.Error) {
                    OutlinedButton(onClick = onStop) { Text("Stop listening") }
                } else {
                    Button(onClick = onStart) { Text(if (status is ListeningStatus.Error) "Start again" else "Start listening") }
                }
            }
        }
    }
}

@Composable
private fun WakeWordRow(
    w: WakeWordWithBinding,
    settings: AppSettings,
    score: ScoreUpdate?,
    history: List<ScoreHistory.Point>,
    showApp: Boolean,
    onToggle: (Boolean) -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
) {
    val word = w.wakeWord
    val manifestCutoff = remember(word.manifestJson) { runCatching { ModelManifest.parse(word.manifestJson).micro.probabilityCutoff }.getOrDefault(word.cutoff) }
    val sensitivity = Sensitivity.of(word.cutoff, manifestCutoff, word.id)?.label ?: "Custom"
    Column(modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 64.dp).padding(start = if (leading != null) 4.dp else 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            leading?.invoke()
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(word.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (word.source == ModelSource.CUSTOM) {
                        Spacer(Modifier.width(8.dp))
                        AssistChip(onClick = onClick, label = { Text("custom") })
                    }
                }
                if (showApp) {
                    val b = w.binding
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                        AppIcon(b?.packageName, b?.activityName, 24)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            when {
                                b == null -> "No app chosen"
                                b.missing -> "${b.label} (uninstalled)"
                                else -> b.label
                            },
                            color = if (b == null || b.missing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                Text("Sensitivity: $sensitivity", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(
                checked = word.enabled,
                onCheckedChange = onToggle,
                modifier = Modifier.semantics { stateDescription = if (word.enabled) "${word.name} on" else "${word.name} off" },
            )
        }
        if (settings.showScoreMeter && word.enabled && score != null) {
            if (history.size >= 2) ScoreGraph(history) else ScoreMeter(score.mean, score.cutoff)
        }
    }
}

/** A wake word being dragged by its handle in the "By app" view; positions are relative to the list's top. */
private class HandleDrag {
    var id by mutableStateOf<String?>(null)
        private set
    private var startY = 0f
    /** How far the finger moved, and how far the list scrolled under it, since the drag started. */
    var dy by mutableFloatStateOf(0f)
    var scrolled by mutableFloatStateOf(0f)
    val pointerY get() = startY + dy

    fun start(id: String, y: Float) {
        startY = y; dy = 0f; scrolled = 0f; this.id = id
    }

    fun stop() {
        id = null; dy = 0f; scrolled = 0f
    }
}

/** The ≡ handle: dragging it moves the row at once, no long press needed. [onStart] gets the finger's y in the window. */
@Composable
private fun DragHandle(name: String, onStart: (Float) -> Unit, onDrag: (Float) -> Unit, onEnd: () -> Unit, onCancel: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    // Keeps the dragged row composed (and its gesture alive) when the list scrolls it out of view.
    val pinnable = LocalPinnableContainer.current
    var top by remember { mutableFloatStateOf(0f) }
    var pin by remember { mutableStateOf<PinnableContainer.PinnedHandle?>(null) }
    val currentStart by androidx.compose.runtime.rememberUpdatedState(onStart)
    val currentDrag by androidx.compose.runtime.rememberUpdatedState(onDrag)
    val currentEnd by androidx.compose.runtime.rememberUpdatedState(onEnd)
    val currentCancel by androidx.compose.runtime.rememberUpdatedState(onCancel)
    Box(
        Modifier.size(48.dp)
            .onGloballyPositioned { top = it.positionInRoot().y }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        pin = pinnable?.pin()
                        currentStart(top + it.y)
                    },
                    onDrag = { change, amount -> change.consume(); currentDrag(amount.y) },
                    onDragEnd = { pin?.release(); pin = null; currentEnd() },
                    onDragCancel = { pin?.release(); pin = null; currentCancel() },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Default.DragHandle, contentDescription = "Drag $name to another app", tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
