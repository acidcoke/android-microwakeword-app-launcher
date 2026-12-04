package io.github.acidcoke.wwlauncher

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import io.github.acidcoke.wwlauncher.apps.InstalledApps
import io.github.acidcoke.wwlauncher.clips.ClipStore
import io.github.acidcoke.wwlauncher.data.AppDatabase
import io.github.acidcoke.wwlauncher.data.SettingsRepository
import io.github.acidcoke.wwlauncher.feedback.Feedback
import io.github.acidcoke.wwlauncher.fp.FalsePositiveRepository
import io.github.acidcoke.wwlauncher.fp.SuggestedPhrases
import io.github.acidcoke.wwlauncher.launch.AppLauncher
import io.github.acidcoke.wwlauncher.listening.ConditionMonitor
import io.github.acidcoke.wwlauncher.listening.ListeningController
import io.github.acidcoke.wwlauncher.models.WakeWordRepository
import io.github.acidcoke.wwlauncher.notify.Notifications
import io.github.acidcoke.wwlauncher.verify.VerificationManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class WakeWordApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        graph.notifications.createChannels()
        registerActivityLifecycleCallbacks(ForegroundTracker)
        graph.scope.launch {
            graph.wakeWords.syncBundled()
            if (graph.settings.current().suggestedPhrasesVersion < SuggestedPhrases.VERSION) {
                graph.falsePositives.addSuggestedPhrases()
                graph.settings.update { it.copy(suggestedPhrasesVersion = SuggestedPhrases.VERSION) }
            }
            graph.installedApps.refreshMissingBindings(graph.db)
            val s = graph.settings.current()
            graph.clips.cleanup(s.detectionRetentionDays, s.storageCapMb)
        }
    }

    /** Whether one of our activities is visible: then a plain startActivity is allowed. */
    object ForegroundTracker : ActivityLifecycleCallbacks {
        @Volatile var startedActivities = 0
            private set

        val isForeground: Boolean get() = startedActivities > 0

        override fun onActivityStarted(activity: Activity) { startedActivities++ }
        override fun onActivityStopped(activity: Activity) { startedActivities-- }
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }
}

/** Manual dependency graph (one per process). */
class AppGraph(val app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val db: AppDatabase = AppDatabase.create(app)
    val settings = SettingsRepository(app)
    val wakeWords = WakeWordRepository(app, db)
    val installedApps = InstalledApps(app)
    val clips = ClipStore(app, db)
    val falsePositives = FalsePositiveRepository(app, db, wakeWords, clips)
    val verification = VerificationManager(app, db, settings, falsePositives)
    val feedback = Feedback(app)
    val notifications = Notifications(app)
    val launcher = AppLauncher(app)
    val conditions = ConditionMonitor(app)
    val listening = ListeningController(app, this)
}

val Context.graph: AppGraph get() = (applicationContext as WakeWordApp).graph
