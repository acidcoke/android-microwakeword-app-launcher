package io.github.acidcoke.wwlauncher.launch

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowManager
import io.github.acidcoke.wwlauncher.WakeWordApp
import io.github.acidcoke.wwlauncher.access.WakeAccessibilityService
import io.github.acidcoke.wwlauncher.assistant.AssistantService
import io.github.acidcoke.wwlauncher.data.AppSettings
import io.github.acidcoke.wwlauncher.data.LaunchMethod
import io.github.acidcoke.wwlauncher.graph

/** What to open: an app's launcher activity, or the home screen (the "Stop" undo). */
data class LaunchTarget(val packageName: String, val activityName: String?, val label: String, val home: Boolean = false) {
    fun toBundle() = Bundle().apply {
        putString(K_PKG, packageName)
        putString(K_ACTIVITY, activityName)
        putString(K_LABEL, label)
        putBoolean(K_HOME, home)
    }

    companion object {
        private const val K_PKG = "target_package"
        private const val K_ACTIVITY = "target_activity"
        private const val K_LABEL = "target_label"
        private const val K_HOME = "target_home"

        val HOME = LaunchTarget("", null, "Home", home = true)

        fun from(b: Bundle?): LaunchTarget? {
            if (b == null || !b.containsKey(K_PKG)) return null
            return LaunchTarget(b.getString(K_PKG).orEmpty(), b.getString(K_ACTIVITY), b.getString(K_LABEL).orEmpty(), b.getBoolean(K_HOME))
        }
    }
}

enum class LaunchPath { FOREGROUND, ASSISTANT, ACCESSIBILITY, OVERLAY, NOTIFICATION }

/**
 * Opens apps from the background (plan §5). Android 10+ blocks activity starts from a
 * service, so the paths are, best first:
 *
 * 1. The app is visible: start directly.
 * 2. Default assistant: showSession() → the session starts the trampoline (always allowed).
 * 3. Our accessibility service is on: it may start activities (bound by the system).
 * 4. "Display over other apps": a 1-px overlay window makes the start allowed (Android 15
 *    requires the overlay to be visible).
 * 5. A full-screen-intent notification (or a heads-up the user taps).
 *
 * Every path goes through [LaunchTrampolineActivity], which handles the lock screen.
 */
class AppLauncher(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())

    fun launch(target: LaunchTarget, s: AppSettings): LaunchPath {
        if (target.packageName == WakeAccessibilityService.VOICE_ACCESS_PACKAGE) launchVoiceAccess(target, s)?.let { return it }
        val intent = LaunchTrampolineActivity.intent(context, target, s.wakeScreen)
        if (WakeWordApp.ForegroundTracker.isForeground && tryStart { context.startActivity(intent) }) return LaunchPath.FOREGROUND

        val method = s.launchMethod
        if ((method == LaunchMethod.AUTO || method == LaunchMethod.ASSISTANT) && AssistantService.launch(target, s.wakeScreen)) {
            return LaunchPath.ASSISTANT
        }
        if (method == LaunchMethod.AUTO && WakeAccessibilityService.startActivity(intent)) return LaunchPath.ACCESSIBILITY
        if ((method == LaunchMethod.AUTO || method == LaunchMethod.OVERLAY) && Settings.canDrawOverlays(context)) {
            startWithOverlay(intent)
            return LaunchPath.OVERLAY
        }
        context.graph.notifications.launchFallback(target, s.wakeScreen)
        return LaunchPath.NOTIFICATION
    }

    /**
     * Voice Access is started directly from the background, without the trampoline: no
     * lock-screen activity, no screen-on, no unlock request. Voice Access itself handles the
     * lock screen (this is how the user's Dicio fork does it, and it works there). Returns null
     * when no background start is allowed, so the normal fallbacks apply.
     */
    private fun launchVoiceAccess(target: LaunchTarget, s: AppSettings): LaunchPath? {
        val intent = context.graph.installedApps.launchIntent(target.packageName, null)?.apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        } ?: return null
        val path = when {
            WakeWordApp.ForegroundTracker.isForeground && tryStart { context.startActivity(intent) } -> LaunchPath.FOREGROUND
            AssistantService.instance?.let { a -> tryStart { a.startActivity(intent) } } == true -> LaunchPath.ASSISTANT
            WakeAccessibilityService.startActivity(intent) -> LaunchPath.ACCESSIBILITY
            Settings.canDrawOverlays(context) -> {
                startWithOverlay(intent)
                LaunchPath.OVERLAY
            }
            else -> return null
        }
        val locked = context.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
        if (locked && s.voiceAccessShortcutFallback) WakeAccessibilityService.ensureVoiceAccessListening()
        return path
    }

    /** "Undo" for a launch: go back to the home screen. */
    fun goHome(s: AppSettings): LaunchPath = launch(LaunchTarget.HOME, s.copy(wakeScreen = false))

    private fun tryStart(block: () -> Unit): Boolean = try {
        block()
        true
    } catch (e: Exception) {
        Log.w(TAG, "start failed", e)
        false
    }

    private fun startWithOverlay(intent: Intent) {
        main.post {
            val wm = context.getSystemService(WindowManager::class.java)
            val view = View(context)
            val lp = WindowManager.LayoutParams(
                1, 1,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            )
            val added = runCatching { wm.addView(view, lp) }.isSuccess
            main.postDelayed({
                if (!tryStart { context.startActivity(intent) }) {
                    LaunchTarget.from(intent.extras)?.let { context.graph.notifications.launchFallback(it, true) }
                }
            }, if (added) 60 else 0)
            if (added) main.postDelayed({ runCatching { wm.removeView(view) } }, 2000)
        }
    }

    companion object {
        private const val TAG = "AppLauncher"
    }
}
