package io.github.acidcoke.wwlauncher.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.acidcoke.wwlauncher.data.WakeWordEntity
import io.github.acidcoke.wwlauncher.graph
import io.github.acidcoke.wwlauncher.models.InstallResult
import io.github.acidcoke.wwlauncher.models.ModelImporter
import io.github.acidcoke.wwlauncher.models.ModelPackage
import kotlinx.coroutines.launch

class ImportViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = app.graph
    private val importer = ModelImporter(app)
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
    var conflict by mutableStateOf<Pair<WakeWordEntity, ModelPackage>?>(null)
    var installedId by mutableStateOf<String?>(null)

    private fun run(read: suspend () -> ModelPackage) = viewModelScope.launch {
        busy = true
        error = null
        try {
            install(read(), null)
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
        } finally {
            busy = false
        }
    }

    private suspend fun install(p: ModelPackage, replaceId: String?) {
        when (val r = graph.wakeWords.install(p.manifestJson, p.modelBytes, replaceId)) {
            is InstallResult.Installed -> installedId = r.id
            is InstallResult.Invalid -> error = r.reason
            is InstallResult.SameWakeWordExists -> conflict = r.existing to p
        }
    }

    fun fromUris(uris: List<Uri>) = run { importer.fromUris(uris) }
    fun fromShared(uri: Uri) = run { importer.fromSharedUri(uri) }
    fun fromUrl(url: String) = run { importer.fromUrl(url) }

    fun replace() = viewModelScope.launch {
        val (existing, p) = conflict ?: return@launch
        conflict = null
        busy = true
        try {
            install(p, existing.id)
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
        } finally {
            busy = false
        }
    }
}

/** Custom wake words (plan §13): files, zip, URL or "Open with", validated before install. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImportScreen(sharedUri: Uri?, onShareHandled: () -> Unit, back: () -> Unit, installed: (String) -> Unit) {
    val vm: ImportViewModel = viewModel()
    val context = LocalContext.current
    var url by rememberSaveable { mutableStateOf("") }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) vm.fromUris(uris) }
    LaunchedEffect(sharedUri) {
        if (sharedUri != null) {
            vm.fromShared(sharedUri)
            onShareHandled()
        }
    }
    LaunchedEffect(vm.installedId) { vm.installedId?.let { installed(it) } }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Add a wake word") },
            navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
        )
    }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "Install a microWakeWord model: its .json manifest and .tflite file (pick both), a .zip with both, or a link to the " +
                    "manifest. Models are checked before they are installed.",
                style = MaterialTheme.typography.bodyLarge,
            )
            Button(onClick = { pick.launch(arrayOf("application/json", "application/zip", "application/octet-stream", "*/*")) }, enabled = !vm.busy) {
                Text("Pick files")
            }
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("Manifest link (https://…/name.json)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(onClick = { vm.fromUrl(url) }, enabled = !vm.busy && url.startsWith("https://")) { Text("Download") }
            if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            vm.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text("Where to get models", style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/esphome/micro-wake-word-models"))) }) {
                Text("ESPHome model collection")
            }
            TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/kahrendt/microWakeWord"))) }) {
                Text("Train your own (microWakeWord)")
            }
            Text("Your exported recordings (History → Export) can be used as extra training data.", style = MaterialTheme.typography.bodySmall)
        }
    }
    vm.conflict?.let { (existing, _) ->
        AlertDialog(
            onDismissRequest = { vm.conflict = null },
            title = { Text("Update \"${existing.name}\"?") },
            text = { Text("A custom wake word with the same phrase is installed. Update it to this model? Its app and sensitivity are kept.") },
            confirmButton = { TextButton(onClick = { vm.replace() }) { Text("Update") } },
            dismissButton = { TextButton(onClick = { vm.conflict = null }) { Text("Cancel") } },
        )
    }
}
