package io.github.acidcoke.wwlauncher.apps

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.util.LruCache
import androidx.core.graphics.drawable.toBitmap
import io.github.acidcoke.wwlauncher.data.AppDatabase
import io.github.acidcoke.wwlauncher.data.BindingEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** A launcher activity the user can bind a wake word to. */
data class AppEntry(val packageName: String, val activityName: String, val label: String)

/**
 * Launcher apps (ACTION_MAIN / CATEGORY_LAUNCHER, visible through the manifest's
 * <queries>, no QUERY_ALL_PACKAGES).
 */
class InstalledApps(private val context: Context) {
    private val pm = context.packageManager
    private val icons = LruCache<String, Bitmap>(128)

    suspend fun list(): List<AppEntry> = withContext(Dispatchers.IO) {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        pm.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName != context.packageName }
            .map { AppEntry(it.activityInfo.packageName, it.activityInfo.name, it.loadLabel(pm).toString()) }
            .distinctBy { it.packageName to it.activityName }
            .sortedBy { it.label.lowercase() }
    }

    fun icon(packageName: String, activityName: String? = null, sizePx: Int = 96): Bitmap? {
        val key = "$packageName/$activityName"
        icons.get(key)?.let { return it }
        val drawable = runCatching {
            if (activityName != null) pm.getActivityIcon(ComponentName(packageName, activityName)) else pm.getApplicationIcon(packageName)
        }.getOrNull() ?: return null
        return drawable.toBitmap(sizePx, sizePx).also { icons.put(key, it) }
    }

    /** The intent that opens a binding's app, or null if it is gone. */
    fun launchIntent(packageName: String, activityName: String?): Intent? {
        if (activityName != null) {
            val explicit = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(ComponentName(packageName, activityName))
            if (pm.resolveActivity(explicit, 0) != null) return explicit.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return pm.getLaunchIntentForPackage(packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun isInstalled(packageName: String): Boolean = try {
        pm.getPackageInfo(packageName, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /** Flags bindings whose app was uninstalled (and clears the flag when it is back). */
    suspend fun refreshMissingBindings(db: AppDatabase) {
        val bindings: List<BindingEntity> = db.bindings().observeAll().first()
        for (pkg in bindings.map { it.packageName }.distinct()) {
            db.bindings().setMissing(pkg, launchIntent(pkg, null) == null)
        }
    }
}
