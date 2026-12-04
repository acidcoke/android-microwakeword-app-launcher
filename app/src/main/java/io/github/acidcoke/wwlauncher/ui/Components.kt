package io.github.acidcoke.wwlauncher.ui

import android.media.MediaPlayer
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.isSystemInDarkTheme
import io.github.acidcoke.wwlauncher.graph
import java.io.File

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme(primary = Color(0xFF81C784))
        else -> lightColorScheme(primary = Color(0xFF2E7D32))
    }
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
fun SectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 8.dp),
    )
}

/** A full-width row with a switch; the whole row is the touch target (≥ 48 dp). */
@Composable
fun SwitchRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit, subtitle: String? = null, enabled: Boolean = true) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** App icon of a binding, or a placeholder. Decorative: the label is always shown next to it. */
@Composable
fun AppIcon(packageName: String?, activityName: String?, size: Int = 40) {
    val context = LocalContext.current
    val bitmap = remember(packageName, activityName) {
        packageName?.let { context.graph.installedApps.icon(it, activityName) }
    }
    if (bitmap != null) {
        Image(bitmap.asImageBitmap(), contentDescription = null, modifier = Modifier.size(size.dp))
    } else {
        Icon(Icons.Default.Android, contentDescription = null, modifier = Modifier.size(size.dp))
    }
}

/**
 * Live score for the meter: shown as text (percent of the cutoff) as well as a bar, so it
 * does not rely on colour alone (plan §12.4).
 */
@Composable
fun ScoreGraph(points: List<io.github.acidcoke.wwlauncher.listening.ScoreHistory.Point>) {
    val last = points.lastOrNull() ?: return
    val peak = points.maxOf { it.mean }
    val text = "Score ${(last.mean * 100).toInt()}%, highest in the last few seconds ${(peak * 100).toInt()}% (fires above ${(last.cutoff * 100).toInt()}%)"
    val line = MaterialTheme.colorScheme.primary
    val cutoffColor = MaterialTheme.colorScheme.outline
    val hit = MaterialTheme.colorScheme.error
    Column(Modifier.fillMaxWidth().semantics { contentDescription = text }) {
        androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(48.dp).padding(vertical = 4.dp)) {
            val step = size.width / (io.github.acidcoke.wwlauncher.listening.ScoreHistory.CAPACITY - 1)
            val x0 = size.width - (points.size - 1) * step
            fun y(v: Float) = size.height * (1f - v.coerceIn(0f, 1f))
            drawLine(cutoffColor, androidx.compose.ui.geometry.Offset(0f, y(last.cutoff)), androidx.compose.ui.geometry.Offset(size.width, y(last.cutoff)),
                strokeWidth = 2f, pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(8f, 8f)))
            for (i in 1 until points.size) {
                drawLine(line, androidx.compose.ui.geometry.Offset(x0 + (i - 1) * step, y(points[i - 1].mean)),
                    androidx.compose.ui.geometry.Offset(x0 + i * step, y(points[i].mean)), strokeWidth = 3f)
            }
            points.forEachIndexed { i, p -> if (p.aboveCutoff) drawCircle(hit, radius = 5f, center = androidx.compose.ui.geometry.Offset(x0 + i * step, y(p.mean))) }
        }
        Text(text, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
fun ScoreMeter(mean: Float, cutoff: Float) {
    val fraction = (mean / cutoff).coerceIn(0f, 1f)
    val text = "Score ${(mean * 100).toInt()}% (fires above ${(cutoff * 100).toInt()}%)"
    Column(Modifier.fillMaxWidth().semantics { contentDescription = text }) {
        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        Text(text, style = MaterialTheme.typography.labelSmall)
    }
}

object ClipPlayer {
    private var player: MediaPlayer? = null

    fun play(path: String?) {
        stop()
        val f = path?.let { File(it) }?.takeIf { it.isFile } ?: return
        player = MediaPlayer().apply {
            setDataSource(f.absolutePath)
            setOnCompletionListener { stop() }
            prepare()
            start()
        }
    }

    fun stop() {
        player?.runCatching { stop(); release() }
        player = null
    }
}

@Composable
fun ConfirmDialog(title: String, text: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = { onConfirm(); onDismiss() }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun TextInputDialog(title: String, initial: String, label: String, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value = value, onValueChange = { value = it }, label = { Text(label) }, singleLine = true) },
        confirmButton = { TextButton(onClick = { onDone(value); onDismiss() }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun InfoText(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier.padding(horizontal = 16.dp, vertical = 4.dp))
}

@Composable
fun ButtonRow(content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}
