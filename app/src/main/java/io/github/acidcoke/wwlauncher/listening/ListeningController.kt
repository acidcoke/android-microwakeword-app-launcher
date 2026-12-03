package io.github.acidcoke.wwlauncher.listening

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.acidcoke.wwlauncher.AppGraph
import io.github.acidcoke.wwlauncher.assistant.AssistantService
import io.github.acidcoke.wwlauncher.wakeword.ScoreUpdate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Decides where listening runs and owns the [WakeWordRuntime]:
 *
 * - When the app is the default assistant, the system-bound [AssistantService] hosts it
 *   (hands-free after reboot, background launches through sessions).
 * - Otherwise [ListenerService], started from the UI, the tile or a notification.
 *
 * All state changes happen on the main thread.
 */
class ListeningController(private val app: Application, private val graph: AppGraph) {
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _status = MutableStateFlow<ListeningStatus>(ListeningStatus.Off)
    val status: StateFlow<ListeningStatus> = _status

    private val runtimeFlow = MutableStateFlow<WakeWordRuntime?>(null)

    /** Live scores for the meter (empty when not listening). */
    @OptIn(ExperimentalCoroutinesApi::class)
    val scores: Flow<Map<String, ScoreUpdate>> = runtimeFlow.flatMapLatest { it?.scores ?: flowOf(emptyMap()) }

    val runtime: WakeWordRuntime? get() = runtimeFlow.value

    /**
     * The practice session, if the practice screen is open. Kept here, not in the runtime, so
     * it survives a restart of listening or a switch of host (a new runtime picks it up).
     */
    @Volatile
    var practice: PracticeSession? = null
        set(value) {
            field = value
            runtimeFlow.value?.practice = value
        }

    private var host: ListeningHost? = null
    private var assistant: AssistantService? = null
    private var recentDetection: String? = null

    /** User turned listening on (UI, tile, accessibility button). */
    fun start() {
        main.launch {
            graph.settings.update { it.copy(listeningEnabled = true) }
            val rt = runtimeFlow.value
            if (rt != null) rt.restartCapture() else ensureRunning()
        }
    }

    /** User turned listening off. */
    suspend fun stop() {
        graph.settings.update { it.copy(listeningEnabled = false) }
        withContext(Dispatchers.Main) {
            teardown()
            app.stopService(Intent(app, ListenerService::class.java))
            _status.value = ListeningStatus.Off
            graph.notifications.cancelResume()
        }
    }

    fun toggle() {
        main.launch { if (graph.settings.current().listeningEnabled) stop() else start() }
    }

    /** Starts listening in the best available host if the user wants it on. */
    fun ensureRunning() {
        main.launch {
            if (!graph.settings.current().listeningEnabled || runtimeFlow.value != null) return@launch
            val a = assistant
            if (a != null) {
                attachHost(a)
                return@launch
            }
            try {
                ContextCompat.startForegroundService(app, Intent(app, ListenerService::class.java).setAction(ListenerService.ACTION_START))
            } catch (e: Exception) {
                // ForegroundServiceStartNotAllowedException: we are in the background.
                Log.w(TAG, "cannot start the listener service", e)
                onHostRefused("Listening could not start in the background.")
            }
        }
    }

    fun attachHost(h: ListeningHost) {
        main.launch {
            if (host === h && runtimeFlow.value != null) return@launch
            if (!h.isAssistant && assistant != null) {
                // The assistant is the better host; let the plain service go.
                h.leaveForeground()
                assistant?.let { attachHost(it) }
                return@launch
            }
            if (host != null && host !== h) teardown()
            host = h
            _status.value = ListeningStatus.Starting
            if (!h.goForeground(graph.notifications.listening(ListeningStatus.Starting))) {
                host = null
                onHostRefused("Android did not allow the microphone to start in the background.")
                return@launch
            }
            graph.notifications.cancelResume()
            val rt = WakeWordRuntime(
                context = h.service,
                graph = graph,
                onStatus = { s -> main.launch { onRuntimeStatus(s) } },
                onDetectionText = { text -> main.launch { recentDetection = text; graph.notifications.updateListening(_status.value, text) } },
            )
            rt.practice = practice
            runtimeFlow.value = rt
            rt.start()
        }
    }

    fun detachHost(h: ListeningHost) {
        main.launch { if (host === h) teardown() }
    }

    fun onHostRefused(reason: String) {
        main.launch {
            if (_status.value !is ListeningStatus.Error) graph.feedback.listeningStopped(graph.settings.current(), reason)
            _status.value = ListeningStatus.Error(reason, needsTap = true)
            graph.notifications.tapToResume("$reason Tap to start listening again. Making this app the default assistant avoids this.")
        }
    }

    fun onAssistantReady(a: AssistantService) {
        assistant = a
        main.launch {
            if (!graph.settings.current().listeningEnabled) return@launch
            val old = host
            if (old != null && !old.isAssistant) {
                teardown()
            }
            attachHost(a)
        }
    }

    fun onAssistantGone(a: AssistantService) {
        main.launch {
            if (assistant === a) assistant = null
            if (host === a) {
                teardown()
                ensureRunning()
            }
        }
    }

    /** "Not me": undo the last launch if it was just now, and flag it as a false positive. */
    suspend fun notMe() {
        val rt = runtimeFlow.value
        if (rt != null) rt.notMe() else Unit
        withContext(Dispatchers.Main) {
            recentDetection = null
            graph.notifications.updateListening(_status.value, null)
        }
    }

    private fun teardown() {
        runtimeFlow.value?.stop()
        runtimeFlow.value = null
        host?.leaveForeground()
        host = null
        recentDetection = null
    }

    private suspend fun onRuntimeStatus(s: ListeningStatus) {
        val previous = _status.value
        _status.value = s
        if (host != null) graph.notifications.updateListening(s, recentDetection)
        if (s is ListeningStatus.Error && previous !is ListeningStatus.Error) {
            graph.feedback.listeningStopped(graph.settings.current(), s.reason)
            graph.notifications.alert("Wake words stopped", s.reason)
        }
    }

    companion object {
        private const val TAG = "ListeningController"
    }
}
