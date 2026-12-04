package io.github.acidcoke.wwlauncher.access

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.acidcoke.wwlauncher.graph
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Optional, opt-in accessibility service (plan §12.5):
 *
 * - Detects when Voice Access is listening (its overlay window is present), so "Stop" can
 *   run exactly then.
 * - Pauses Voice Access by clicking its own pause/stop control. There is no public API for
 *   this; it depends on Voice Access's UI staying the same.
 * - The accessibility button / shortcut turns listening on and off.
 * - As an accessibility service it may also start activities from the background, which
 *   makes it a reliable launch path when the app is not the default assistant.
 */
class WakeAccessibilityService : AccessibilityService() {

    private var buttonCallback: AccessibilityButtonController.AccessibilityButtonCallback? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val cb = object : AccessibilityButtonController.AccessibilityButtonCallback() {
            override fun onClicked(controller: AccessibilityButtonController) {
                graph.listening.toggle()
            }
        }
        accessibilityButtonController.registerAccessibilityButtonCallback(cb)
        buttonCallback = cb
        refreshVoiceAccess()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        refreshVoiceAccess()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        buttonCallback?.let { accessibilityButtonController.unregisterAccessibilityButtonCallback(it) }
        if (instance === this) instance = null
        _voiceAccessActive.value = false
        super.onDestroy()
    }

    private fun voiceAccessWindows(): List<AccessibilityWindowInfo> = runCatching {
        windows.filter { w -> w.root?.packageName?.toString() == VOICE_ACCESS_PACKAGE }
    }.getOrDefault(emptyList())

    internal fun refreshVoiceAccess() {
        val active = voiceAccessWindows().any { it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
        if (_voiceAccessActive.value != active) _voiceAccessActive.value = active
    }

    /** Clicks Voice Access's own pause / stop control. */
    fun clickVoiceAccessPause(): Boolean {
        for (w in voiceAccessWindows()) {
            val root = w.root ?: continue
            val node = findPauseControl(root) ?: continue
            var target: AccessibilityNodeInfo? = node
            while (target != null && !target.isClickable) target = target.parent
            if (target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return true
        }
        return false
    }

    private fun findPauseControl(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue += root
        var visited = 0
        while (queue.isNotEmpty() && visited < 500) {
            val n = queue.removeFirst()
            visited++
            val label = listOfNotNull(n.contentDescription, n.text).joinToString(" ").lowercase()
            if (PAUSE_LABELS.any { it in label }) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue += it }
        }
        return null
    }

    companion object {
        private const val TAG = "WakeA11y"
        const val VOICE_ACCESS_PACKAGE = "com.google.android.apps.accessibility.voiceaccess"
        private val PAUSE_LABELS = listOf("pause voice access", "stop voice access", "stop listening", "pause", "turn off voice access")

        @Volatile
        var instance: WakeAccessibilityService? = null
            private set

        private val _voiceAccessActive = MutableStateFlow(false)
        val voiceAccessActive: StateFlow<Boolean> = _voiceAccessActive

        fun startActivity(intent: Intent): Boolean {
            val s = instance ?: return false
            return try {
                s.startActivity(intent)
                true
            } catch (e: Exception) {
                Log.w(TAG, "startActivity failed", e)
                false
            }
        }

        fun pauseVoiceAccess(): Boolean = instance?.clickVoiceAccessPause() == true

        /**
         * Voice Access opened from the lock screen does not always start listening (its launcher
         * activity cannot show over the keyguard). If it is not listening after [delayMs], press
         * the accessibility shortcut, which the user has assigned to Voice Access. It toggles,
         * so it is only pressed while Voice Access is not active.
         */
        fun ensureVoiceAccessListening(delayMs: Long = 1500): Boolean {
            val s = instance ?: return false
            if (android.os.Build.VERSION.SDK_INT < 30) return false
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                s.refreshVoiceAccess()
                if (!_voiceAccessActive.value) {
                    val ok = s.performGlobalAction(GLOBAL_ACTION_ACCESSIBILITY_SHORTCUT)
                    Log.i(TAG, "Voice Access not listening: accessibility shortcut pressed ($ok)")
                }
            }, delayMs)
            return true
        }

        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return enabled.split(':').any { it.startsWith(context.packageName + "/") }
        }

        fun settingsIntent(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
