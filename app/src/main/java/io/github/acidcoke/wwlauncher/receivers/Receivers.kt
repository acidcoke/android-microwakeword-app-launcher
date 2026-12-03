package io.github.acidcoke.wwlauncher.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.acidcoke.wwlauncher.assistant.AssistantService
import io.github.acidcoke.wwlauncher.graph
import kotlinx.coroutines.launch

/**
 * After a reboot: as default assistant the system rebinds [AssistantService] by itself and
 * listening resumes in onReady(). Otherwise Android 15+ forbids starting a microphone
 * service from BOOT_COMPLETED, so we offer "tap to resume" (plan §5).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val graph = context.graph
        val pending = goAsync()
        graph.scope.launch {
            try {
                if (graph.settings.current().listeningEnabled && !AssistantService.isDefaultAssistant(context)) {
                    graph.notifications.tapToResume("Wake words are paused after the restart.")
                }
            } finally {
                pending.finish()
            }
        }
    }
}

/** Flags bindings whose app was removed, so the user sees it instead of a silent failure (plan §6.1). */
class PackageReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_PACKAGE_FULLY_REMOVED) return
        val pkg = intent.data?.schemeSpecificPart ?: return
        val graph = context.graph
        val pending = goAsync()
        graph.scope.launch {
            try {
                val bindings = graph.db.bindings().forPackage(pkg)
                if (bindings.isNotEmpty()) {
                    graph.db.bindings().setMissing(pkg, true)
                    graph.notifications.alert(
                        "${bindings.first().label} was uninstalled",
                        "${bindings.size} wake word(s) opened this app. Choose another app for them.",
                    )
                }
            } finally {
                pending.finish()
            }
        }
    }
}
