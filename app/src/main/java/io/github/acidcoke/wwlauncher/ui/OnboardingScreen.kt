package io.github.acidcoke.wwlauncher.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.acidcoke.wwlauncher.assistant.AssistantService
import io.github.acidcoke.wwlauncher.graph
import kotlinx.coroutines.launch

/**
 * First run: the prominent disclosure for an always-on microphone, permissions, recordings
 * consent (plan §7.3), the default-assistant role, battery and lock-screen guidance.
 */
@SuppressLint("BatteryLife")
@Composable
fun OnboardingScreen(onDone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by rememberSaveable { mutableIntStateOf(0) }
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumes++
        onPauseOrDispose { }
    }
    val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { resumes++; step++ }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { resumes++; step++ }
    val hasMic = remember(resumes) { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED }
    val isAssistant = remember(resumes) { AssistantService.isDefaultAssistant(context) }
    fun open(i: Intent) = runCatching { context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }

    Scaffold { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (step) {
                0 -> {
                    Text("Wake Word Launcher", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        "Say a wake word and an app of your choice opens: hands-free, also from the lock screen.\n\n" +
                            "To do this, the app listens to the microphone all the time while listening is on, also in the background " +
                            "and while the screen is off. Everything is processed on this phone. Audio is never sent anywhere, and the " +
                            "app has no account and no analytics. A notification is always shown while it listens.",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Button(onClick = { step++ }) { Text("Continue") }
                }
                1 -> {
                    Text("Microphone", style = MaterialTheme.typography.headlineSmall)
                    Text("The microphone permission is needed to hear wake words.", style = MaterialTheme.typography.bodyLarge)
                    if (hasMic) {
                        Text("Granted.")
                        Button(onClick = { step++ }) { Text("Continue") }
                    } else {
                        Button(onClick = { mic.launch(Manifest.permission.RECORD_AUDIO) }) { Text("Allow microphone") }
                    }
                }
                2 -> {
                    Text("Notifications", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "The listening notification has Pause and \"Not me\" buttons, and the app tells you when listening stops.",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (Build.VERSION.SDK_INT >= 33) {
                        Button(onClick = { notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("Allow notifications") }
                    } else {
                        Button(onClick = { step++ }) { Text("Continue") }
                    }
                    TextButton(onClick = { step++ }) { Text("Skip") }
                }
                3 -> {
                    Text("Recordings", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "When a wake word fires, the app can keep a 4-second recording around it. You can play them back in the " +
                            "history, mark false triggers (\"Not me\"), and export them to improve a model. Recordings of false " +
                            "triggers are stored on this device until you delete them; other recordings are deleted after 7 days. " +
                            "They never leave the device unless you export them.",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { scope.launch { context.graph.settings.update { it.copy(recordingConsent = true, saveClips = true) }; step++ } }) { Text("Keep recordings") }
                        OutlinedButton(onClick = { scope.launch { context.graph.settings.update { it.copy(recordingConsent = false, saveClips = false) }; step++ } }) { Text("Don't record") }
                    }
                }
                4 -> {
                    Text("Fully hands-free", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "Make this app the default digital assistant. Then Android keeps it running, listening comes back by itself " +
                            "after a restart, and it may open apps from the background and over the lock screen. Without it you will " +
                            "need to tap a notification after every restart.\n\n" +
                            "In the settings page, choose \"Wake Word Launcher\" as the digital assistant app.",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (isAssistant) Text("Done: this app is the default assistant.")
                    Button(onClick = { open(AssistantService.roleSettingsIntent()) }) { Text("Open assistant settings") }
                    TextButton(onClick = { step++ }) { Text(if (isAssistant) "Continue" else "Skip for now") }
                }
                5 -> {
                    Text("Keep it running", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "Battery optimisation and some phone makers' app killers can stop listening. Allow the app to run in the " +
                            "background, and check the tips for your phone.",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Button(onClick = { open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))) }) {
                        Text("Turn off battery optimisation")
                    }
                    OutlinedButton(onClick = { open(Intent(Intent.ACTION_VIEW, Uri.parse("https://dontkillmyapp.com/${Build.MANUFACTURER.lowercase()}"))) }) {
                        Text("Tips for ${Build.MANUFACTURER}")
                    }
                    TextButton(onClick = { step++ }) { Text("Continue") }
                }
                else -> {
                    Text("From the lock screen", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "Detection works while the phone is locked. To open the app without touching the phone:\n" +
                            "• Smart Lock (a trusted Bluetooth device or place) keeps it unlocked, or\n" +
                            "• face unlock unlocks it when you look at it.\n" +
                            "With only a PIN, pattern or fingerprint, Android asks you to unlock first.\n\n" +
                            "To enter a PIN by voice, turn on two settings in Voice Access: \"Activate on lock screen\" and, under the screen wake-up listening behaviour, \"always start listening\". Keep \"Wake the screen on detection\" on here: then a wake word turns the screen on, Voice Access starts, you say the words shown on the PIN pad, and the app opens.\n\n" +
                            "Say \"Stop\" within a few seconds to cancel a launch that you did not want.",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Button(onClick = {
                        scope.launch {
                            context.graph.settings.update { it.copy(onboardingDone = true) }
                            onDone()
                        }
                    }) { Text("Start") }
                }
            }
        }
    }
}
