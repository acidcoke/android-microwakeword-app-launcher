package io.github.acidcoke.wwlauncher.launch

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import io.github.acidcoke.wwlauncher.access.WakeAccessibilityService
import io.github.acidcoke.wwlauncher.graph
import kotlinx.coroutines.launch

/**
 * Invisible activity that opens the target app (plan §12.2): shown over the lock screen,
 * optionally turns the screen on, asks the keyguard to go away and launches the app once
 * it has. With Smart Lock / no secure lock it is fully hands-free; with face unlock the
 * face unlocks it; with PIN/pattern/fingerprint the user has to unlock.
 */
class LaunchTrampolineActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = LaunchTarget.from(intent.extras)
        if (target == null) {
            finish()
            return
        }
        // Voice Access is how some users unlock (they speak the PIN): it must start on the lock
        // screen, so the screen always turns on and no unlock is requested first.
        val voiceAccess = target.packageName == WakeAccessibilityService.VOICE_ACCESS_PACKAGE
        val wake = voiceAccess || intent.getBooleanExtra(EXTRA_WAKE, true)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(wake)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or if (wake) WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON else 0)
        }
        graph.notifications.cancelLaunch()

        val km = getSystemService(KeyguardManager::class.java)
        if (km.isKeyguardLocked && !target.home && !voiceAccess) {
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = open(target)
                override fun onDismissCancelled() = finish()
                override fun onDismissError() = finish()
            })
        } else {
            open(target)
        }
    }

    private fun open(target: LaunchTarget) {
        val launch = if (target.home) {
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            graph.installedApps.launchIntent(target.packageName, target.activityName)
        }
        if (launch == null) {
            Toast.makeText(this, "${target.label} is not installed", Toast.LENGTH_LONG).show()
        } else {
            runCatching { startActivity(launch) }
            val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
            if (locked && target.packageName == WakeAccessibilityService.VOICE_ACCESS_PACKAGE) {
                val app = graph
                app.scope.launch {
                    if (app.settings.current().voiceAccessShortcutFallback) WakeAccessibilityService.ensureVoiceAccessListening()
                }
            }
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val EXTRA_WAKE = "wake_screen"

        fun intent(context: Context, target: LaunchTarget, wakeScreen: Boolean): Intent =
            Intent(context, LaunchTrampolineActivity::class.java)
                .putExtras(target.toBundle())
                .putExtra(EXTRA_WAKE, wakeScreen)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
    }
}
