package io.github.acidcoke.wwlauncher.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.acidcoke.wwlauncher.access.WakeAccessibilityService
import io.github.acidcoke.wwlauncher.assistant.AssistantService
import io.github.acidcoke.wwlauncher.launch.LaunchPath

/** One permission or setting the lock-screen flow depends on. */
data class ReadinessItem(
    val title: String,
    val granted: Boolean,
    /** Needed for anything to work (otherwise one of several alternatives). */
    val required: Boolean,
    val explanation: String,
    val fix: (() -> Intent)?,
)

data class Readiness(val items: List<ReadinessItem>, val launchPath: LaunchPath, val fullScreenAllowed: Boolean) {
    val missingRequired: List<ReadinessItem> get() = items.filter { it.required && !it.granted }

    /** Apps can only open from the lock screen through a heads-up notification the user must tap. */
    val launchesNeedTap: Boolean get() = launchPath == LaunchPath.NOTIFICATION && !fullScreenAllowed

    val allGood: Boolean get() = missingRequired.isEmpty() && launchPath != LaunchPath.NOTIFICATION

    companion object {
        /** The path AppLauncher (method "Automatic") would take from the background. */
        fun bestPath(assistant: Boolean, accessibility: Boolean, overlay: Boolean): LaunchPath = when {
            assistant -> LaunchPath.ASSISTANT
            accessibility -> LaunchPath.ACCESSIBILITY
            overlay -> LaunchPath.OVERLAY
            else -> LaunchPath.NOTIFICATION
        }

        fun check(context: Context): Readiness {
            val pkgUri = Uri.parse("package:${context.packageName}")
            fun appDetails() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
            val mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val notifications = NotificationManagerCompat.from(context).areNotificationsEnabled()
            val assistant = AssistantService.isDefaultAssistant(context)
            val a11yEnabled = WakeAccessibilityService.isEnabled(context)
            val a11yRunning = WakeAccessibilityService.instance != null
            val overlay = Settings.canDrawOverlays(context)
            val fullScreen = if (Build.VERSION.SDK_INT >= 34) {
                context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()
            } else true
            val battery = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
            val sideloadNote = if (Build.VERSION.SDK_INT >= 33) {
                " If the switch is greyed out (app installed from an APK): App info → ⋮ menu → \"Allow restricted settings\", then try again."
            } else ""

            val items = listOf(
                ReadinessItem("Microphone", mic, true, "Needed to hear wake words.", ::appDetails),
                ReadinessItem("Notifications", notifications, true,
                    "Shows that the app is listening, \"Not me\", and tells you when listening stops.", ::appDetails),
                ReadinessItem("Default digital assistant", assistant, false,
                    "Best way: opens apps from the background and over the lock screen, and listening resumes by itself after a restart.",
                ) { AssistantService.roleSettingsIntent() },
                ReadinessItem("Accessibility service", a11yEnabled && a11yRunning, false,
                    "Opens apps from the background, Voice Access control, accessibility button." +
                        (if (a11yEnabled && !a11yRunning) " It is switched on but not running: switch it off and on again." else "") + sideloadNote,
                ) { WakeAccessibilityService.settingsIntent() },
                ReadinessItem("Display over other apps", overlay, false,
                    "Fallback way to open apps from the background.",
                ) { Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri) },
                ReadinessItem("Full-screen notifications", fullScreen, false,
                    "Last resort: without it, and without the three above, you have to tap a notification to open the app.",
                ) { if (Build.VERSION.SDK_INT >= 34) Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkgUri) else appDetails() },
                ReadinessItem("Battery optimisation off", battery, false,
                    "Otherwise Android may stop listening in the background.",
                ) { Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri) },
            )
            return Readiness(items, bestPath(assistant, a11yEnabled && a11yRunning, overlay), fullScreen)
        }
    }
}

fun LaunchPath.describe(): String = when (this) {
    LaunchPath.ASSISTANT -> "the default-assistant session"
    LaunchPath.ACCESSIBILITY -> "the accessibility service"
    LaunchPath.OVERLAY -> "the overlay window"
    LaunchPath.NOTIFICATION -> "a notification"
    LaunchPath.FOREGROUND -> "the open app"
}

/** Checklist of what the lock-screen flow needs, with a button to fix each missing item. */
@Composable
fun ReadinessCard(readiness: Readiness, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val container = if (readiness.missingRequired.isNotEmpty() || readiness.launchesNeedTap) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    Card(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), colors = CardDefaults.cardColors(containerColor = container)) {
        Column(Modifier.padding(16.dp)) {
            Text("Opening apps from the lock screen", style = MaterialTheme.typography.titleMedium)
            Text(
                when {
                    readiness.launchesNeedTap -> "Not possible hands-free yet: apps would only open after you tap a notification. Allow one of the ways below."
                    readiness.launchPath == LaunchPath.NOTIFICATION -> "Apps open through a full-screen notification. A way marked as better below is more reliable."
                    else -> "Apps open through ${readiness.launchPath.describe()}."
                },
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
            )
            readiness.items.forEach { item ->
                val state = if (item.granted) "allowed" else "missing"
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { contentDescription = "${item.title}: $state" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text((if (item.granted) "✓ " else "✗ ") + item.title + if (item.required) "" else " (optional)",
                            style = MaterialTheme.typography.bodyLarge)
                        if (!item.granted) Text(item.explanation, style = MaterialTheme.typography.bodySmall)
                    }
                    if (!item.granted && item.fix != null) {
                        TextButton(onClick = {
                            runCatching { context.startActivity(item.fix.invoke().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                .onFailure { Toast.makeText(context, "This setting is not available on this device", Toast.LENGTH_LONG).show() }
                        }) { Text("Fix") }
                    }
                }
            }
            Text(
                "For Voice Access users: in Voice Access settings turn on \"Activate on lock screen\". " +
                    "Bind a wake word to Voice Access to start it on the lock screen and say your PIN.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}
