package io.github.acidcoke.wwlauncher.ui

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.acidcoke.wwlauncher.apps.AppEntry
import io.github.acidcoke.wwlauncher.data.WakeWordWithBinding
import io.github.acidcoke.wwlauncher.graph
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class AppPickerViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = app.graph
    val apps = MutableStateFlow<List<AppEntry>?>(null)

    init {
        viewModelScope.launch { apps.value = graph.installedApps.list() }
    }

    val words = graph.wakeWords.observeVisible().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun bind(wakeWordId: String, entry: AppEntry, done: () -> Unit) = bindAll(setOf(wakeWordId), entry, done)

    /** Binds each wake word to [entry]; a wake word bound to another app moves (one app per wake word). */
    fun bindAll(wakeWordIds: Set<String>, entry: AppEntry, done: () -> Unit) = viewModelScope.launch {
        for (id in wakeWordIds) graph.wakeWords.bind(id, entry.packageName, entry.activityName, entry.label)
        done()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppPickerScreen(wakeWordId: String?, back: () -> Unit) {
    val vm: AppPickerViewModel = viewModel()
    val apps by vm.apps.collectAsState()
    val words by vm.words.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    // Without a wake word (adding an app from the "By app" view), the wake words are chosen after the app.
    var chosen by remember { mutableStateOf<AppEntry?>(null) }
    chosen?.let { app ->
        ChooseWakeWordsDialog(
            app = app,
            words = words,
            onConfirm = { ids -> chosen = null; vm.bindAll(ids, app, back) },
            onDismiss = { chosen = null },
        )
    }
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Choose an app") },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
        )
    }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Search apps") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(16.dp),
            )
            val list = apps
            if (list == null) {
                InfoText("Loading apps…")
                return@Column
            }
            val filtered = list.filter { query.isBlank() || it.label.contains(query, true) || it.packageName.contains(query, true) }
            LazyColumn {
                items(filtered, key = { it.packageName + "/" + it.activityName }) { app ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable { if (wakeWordId != null) vm.bind(wakeWordId, app, back) else chosen = app }.padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppIcon(app.packageName, app.activityName)
                        Spacer(Modifier.width(16.dp))
                        Column {
                            Text(app.label, style = MaterialTheme.typography.bodyLarge)
                            Text(app.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChooseWakeWordsDialog(
    app: AppEntry,
    words: List<WakeWordWithBinding>,
    onConfirm: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    // Wake words already opening this app start ticked; unticking one here does not unbind it.
    val alreadyHere = words.filter { it.binding?.packageName == app.packageName && it.binding?.activityName == app.activityName }
        .map { it.wakeWord.id }.toSet()
    var selected by remember(app) { mutableStateOf(alreadyHere) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Wake words for ${app.label}") },
        text = {
            if (words.isEmpty()) {
                Text("There are no wake words yet. Add one first.")
            } else {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    for (w in words) {
                        val id = w.wakeWord.id
                        val toggle = { selected = if (id in selected) selected - id else selected + id }
                        Row(Modifier.fillMaxWidth().clickable(onClick = toggle), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = id in selected, onCheckedChange = { toggle() })
                            Column {
                                Text(w.wakeWord.name, style = MaterialTheme.typography.bodyLarge)
                                val b = w.binding
                                if (b != null && id !in alreadyHere) {
                                    Text(
                                        if (id in selected) "Moves from ${b.label}" else "Opens ${b.label}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = (selected - alreadyHere).isNotEmpty(), onClick = { onConfirm(selected - alreadyHere) }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
