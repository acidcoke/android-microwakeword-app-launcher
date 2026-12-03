package io.github.acidcoke.wwlauncher.launch

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.lifecycleScope
import io.github.acidcoke.wwlauncher.R
import io.github.acidcoke.wwlauncher.data.BindingEntity
import io.github.acidcoke.wwlauncher.data.WakeWordEntity
import io.github.acidcoke.wwlauncher.graph
import kotlinx.coroutines.launch

/**
 * A home-screen shortcut per binding (plan §12.1): an alternative trigger that needs no
 * speech, for switch and eye-tracking users. Runs the same feedback as a detection.
 */
class ShortcutActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_WAKE_WORD)
        lifecycleScope.launch {
            val binding = id?.let { graph.db.bindings().forWakeWord(it) }
            val launch = binding?.let { graph.installedApps.launchIntent(it.packageName, it.activityName) }
            if (binding == null || launch == null) {
                Toast.makeText(this@ShortcutActivity, "This shortcut's app is not available any more", Toast.LENGTH_LONG).show()
            } else {
                graph.feedback.detected(graph.settings.current(), binding.label)
                startActivity(launch)
            }
            finish()
        }
    }

    companion object {
        private const val EXTRA_WAKE_WORD = "wake_word_id"

        fun pin(context: Context, word: WakeWordEntity, binding: BindingEntity): Boolean {
            if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) return false
            val icon = context.graph.installedApps.icon(binding.packageName, binding.activityName, 192)
                ?.let { IconCompat.createWithBitmap(it) } ?: IconCompat.createWithResource(context, R.drawable.ic_mic)
            val info = ShortcutInfoCompat.Builder(context, "binding-${word.id}")
                .setShortLabel(binding.label)
                .setLongLabel("${binding.label} (${word.name})")
                .setIcon(icon)
                .setIntent(Intent(context, ShortcutActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(EXTRA_WAKE_WORD, word.id))
                .build()
            return ShortcutManagerCompat.requestPinShortcut(context, info, null)
        }
    }
}
