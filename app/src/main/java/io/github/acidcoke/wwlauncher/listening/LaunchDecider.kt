package io.github.acidcoke.wwlauncher.listening

import io.github.acidcoke.wwlauncher.data.BindingEntity
import io.github.acidcoke.wwlauncher.launch.LaunchTarget

sealed interface LaunchDecision {
    /** The wake word has no app: tell the user instead of failing silently. */
    data object NoBinding : LaunchDecision

    /** The bound app was uninstalled. */
    data class AppMissing(val binding: BindingEntity) : LaunchDecision

    /** Another wake word just opened the same app (plan §6.1: launch it only once). */
    data class Duplicate(val binding: BindingEntity) : LaunchDecision

    data class Launch(val target: LaunchTarget) : LaunchDecision
}

/**
 * Binding resolution for one detection (plan §6.1): wake word id → binding → launch target.
 * Pure logic, so the binding tests of plan §10 run on the JVM.
 */
class LaunchDecider(private val sameAppWindowMs: Long = 2000) {
    private var lastPackage: String? = null
    private var lastTime = 0L

    fun decide(binding: BindingEntity?, isLaunchable: (packageName: String, activityName: String?) -> Boolean, now: Long): LaunchDecision {
        if (binding == null) return LaunchDecision.NoBinding
        if (binding.packageName == lastPackage && now - lastTime < sameAppWindowMs) return LaunchDecision.Duplicate(binding)
        if (!isLaunchable(binding.packageName, binding.activityName)) return LaunchDecision.AppMissing(binding)
        return LaunchDecision.Launch(LaunchTarget(binding.packageName, binding.activityName, binding.label))
    }

    /** Records a launch, for the same-app check. */
    fun launched(packageName: String, now: Long) {
        lastPackage = packageName
        lastTime = now
    }

    fun reset() {
        lastPackage = null
    }
}
