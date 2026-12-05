package io.github.acidcoke.wwlauncher.listening

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.acidcoke.wwlauncher.AppGraph
import io.github.acidcoke.wwlauncher.access.WakeAccessibilityService
import io.github.acidcoke.wwlauncher.audio.InputGain
import io.github.acidcoke.wwlauncher.audio.AudioCapture
import io.github.acidcoke.wwlauncher.audio.CaptureConfig
import io.github.acidcoke.wwlauncher.audio.CaptureState
import io.github.acidcoke.wwlauncher.audio.PcmRingBuffer
import io.github.acidcoke.wwlauncher.data.AppSettings
import io.github.acidcoke.wwlauncher.data.DetectionEntity
import io.github.acidcoke.wwlauncher.data.DetectionOutcome
import io.github.acidcoke.wwlauncher.fp.FalsePositiveRepository
import io.github.acidcoke.wwlauncher.data.ModelSource
import io.github.acidcoke.wwlauncher.data.WakeWordEntity
import io.github.acidcoke.wwlauncher.kaldi.VerifyOutcome
import io.github.acidcoke.wwlauncher.launch.LaunchTarget
import io.github.acidcoke.wwlauncher.models.WakeWordRepository.Companion.STOP_ID
import io.github.acidcoke.wwlauncher.verify.VerifierStatus
import io.github.acidcoke.wwlauncher.wakeword.FeatureMatrix
import io.github.acidcoke.wwlauncher.wakeword.ProbabilityTrace
import io.github.acidcoke.wwlauncher.wakeword.ScoreUpdate
import io.github.acidcoke.wwlauncher.wakeword.WakeWordEngine
import io.github.acidcoke.wwlauncher.wakeword.detect.Detection
import io.github.acidcoke.wwlauncher.wakeword.engine.MicroWakeWordModel
import io.github.acidcoke.wwlauncher.wakeword.engine.ModelLoadResult
import io.github.acidcoke.wwlauncher.wakeword.fp.RejectSet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.sqrt

/**
 * The listening pipeline (plan §3):
 *
 * AudioRecord → ring buffer + frontend (once) → N models → arbiter → detection handling:
 * accessibility-speech check → DTW reject set → optional Kaldi check → binding → launch →
 * feedback → "Stop" window. Every detection is recorded with its clip (plan §7).
 */
class WakeWordRuntime(
    private val context: Context,
    private val graph: AppGraph,
    private val onStatus: (ListeningStatus) -> Unit,
    private val onDetectionText: (String?) -> Unit,
) : AudioCapture.Listener {

    private data class PendingDetection(
        val detection: Detection,
        val features: FeatureMatrix,
        /** Absolute 16 kHz sample index where the detection's last frame ends. */
        val endSample: Long,
        val time: Long,
        val trace: ProbabilityTrace.Snapshot?,
    )

    private data class LaunchRecord(val detectionId: Long, val wakeWordId: String, val packageName: String, val time: Long, val features: FeatureMatrix)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val handlerExecutor = Executors.newSingleThreadExecutor { Thread(it, "wakeword-detections") }
    private val handling = handlerExecutor.asCoroutineDispatcher()
    private val engine = WakeWordEngine(historySeconds = 6)
    private val ring = PcmRingBuffer(SAMPLE_RATE * RING_SECONDS)
    private val capture = AudioCapture(context, this)
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val detections = Channel<PendingDetection>(16, BufferOverflow.DROP_OLDEST)
    private val captureMutex = Mutex()
    private val launchDecider = LaunchDecider(SAME_APP_MS)

    @Volatile private var settings = AppSettings()
    @Volatile private var words: Map<String, WakeWordEntity> = emptyMap()
    @Volatile private var rejectSet = RejectSet(emptyList())
    @Volatile private var captureState: CaptureState = CaptureState.Stopped
    @Volatile private var captureRunning = false
    @Volatile private var blockReason: String? = null
    @Volatile private var loadErrors: Map<String, String> = emptyMap()
    @Volatile private var stopWindowUntil = 0L
    @Volatile private var voiceAccessActive = false
    @Volatile private var lastLaunch: LaunchRecord? = null
    @Volatile private var lastDetectionId: Long? = null
    @Volatile private var warmedUp = false
    @Volatile private var stopped = false
    private val loadedModels = ConcurrentHashMap<String, String>()
    private var duckRequest: AudioFocusRequest? = null

    /** Per wake word, the update with the highest window mean since the last snapshot (audio thread only). */
    private val intervalPeaks = HashMap<String, ScoreUpdate>()
    private var lastScoreFrame = 0L
    val scores = MutableStateFlow<Map<String, ScoreUpdate>>(emptyMap())

    /** Practice mode (plan §12.4): detections of this wake word are counted, not launched. */
    @Volatile var practice: PracticeSession? = null

    fun start() {
        engine.scoreListener = { u ->
            val peak = intervalPeaks[u.wakeWordId]
            if (peak == null || u.mean >= peak.mean) intervalPeaks[u.wakeWordId] = u
            practice?.onScore(u)
        }
        scope.launch(handling) {
            for (p in detections) {
                try {
                    handle(p)
                } catch (t: Throwable) {
                    Log.e(TAG, "detection handling failed", t)
                }
            }
        }
        scope.launch {
            combine(graph.settings.settings, graph.db.wakeWords().observeAll()) { s, ws -> s to ws }
                .collectLatest { (s, ws) -> applyConfig(s, ws) }
        }
        scope.launch { graph.falsePositives.observe().collectLatest { rejectSet = graph.falsePositives.buildRejectSet() } }
        scope.launch {
            graph.conditions.blockReason(graph.settings.settings).collect {
                blockReason = it
                updateCapture()
            }
        }
        scope.launch {
            WakeAccessibilityService.voiceAccessActive.collect {
                voiceAccessActive = it
                updateStopActive()
            }
        }
        scope.launch { graph.verification.status.collect { publish() } }
        scope.launch {
            while (isActive) {
                delay(PERIODIC_MS)
                periodic()
            }
        }
    }

    fun stop() {
        stopped = true
        practice = null
        detections.close()
        scope.launch(Dispatchers.Default) {
            captureMutex.withLock {
                capture.stop()
                captureRunning = false
            }
            graph.feedback.unduck(duckRequest)
            engine.close()
            handlerExecutor.shutdown()
            scope.cancel()
        }
    }

    /** "Start again" after the microphone failed: reopen it. */
    fun restartCapture() {
        scope.launch {
            captureMutex.withLock {
                capture.stop()
                captureRunning = false
            }
            updateCapture()
        }
    }

    // ---------------------------------------------------------------- configuration

    private suspend fun applyConfig(s: AppSettings, all: List<WakeWordEntity>) {
        settings = s
        updateInputGain()
        val wantStop = s.stopEnabled || s.voiceAccessStop
        val desired = all.filter { (it.enabled && it.source != ModelSource.INTERNAL) || (it.id == STOP_ID && wantStop) }
        words = desired.associateBy { it.id }
        val errors = HashMap<String, String>()
        for (w in desired) {
            val signature = modelSignature(w)
            if (loadedModels[w.id] == signature) {
                engine.setConfig(w.id, configFor(w))
                continue
            }
            val bytes = try {
                graph.wakeWords.modelBytes(w)
            } catch (e: Exception) {
                errors[w.id] = "${w.name}: model file missing"
                continue
            }
            when (val r = MicroWakeWordModel.load(bytes)) {
                is ModelLoadResult.Success -> {
                    val group = if (w.id == STOP_ID) WakeWordEngine.GROUP_INTERNAL else WakeWordEngine.GROUP_WAKE
                    engine.addModel(w.id, r.model, configFor(w), group, active = w.id != STOP_ID)
                    loadedModels[w.id] = signature
                }
                is ModelLoadResult.Failure -> errors[w.id] = "${w.name}: ${r.message}"
            }
        }
        for (id in loadedModels.keys.toList() - words.keys) {
            engine.removeModel(id)
            loadedModels.remove(id)
        }
        loadErrors = errors
        if (!warmedUp && loadedModels.isNotEmpty() && engine.frameCount == 0L) {
            engine.warmUp()
            warmedUp = true
        }
        if (s.verificationEnabled) scope.launch { graph.verification.ensureLoaded(s) } else graph.verification.unload()
        updateStopActive()
        updateCapture()
    }

    /**
     * Identifies the loaded model file. A custom model updated in place keeps its path and may
     * keep an identical manifest, so the file's size and modification time are part of it.
     */
    private fun modelSignature(w: WakeWordEntity): String {
        val file = if (w.modelPath.startsWith("asset:")) null else File(w.modelPath)
        return "${w.modelPath}#${w.modelVersion}#${w.manifestJson.hashCode()}#${file?.length()}#${file?.lastModified()}"
    }

    private fun configFor(w: WakeWordEntity) = graph.wakeWords.detectorConfig(
        w,
        if (settings.mediaSensitivityEnabled && w.mediaCutoff != null && audioManager.isMusicActive) w.mediaCutoff!! else w.cutoff,
    )

    private fun captureConfig(s: AppSettings) = CaptureConfig(
        source = runCatching { CaptureConfig.Source.valueOf(s.audioSource) }.getOrDefault(CaptureConfig.Source.VOICE_RECOGNITION),
        preferredDeviceKey = s.microphoneKey,
        echoCancellation = runCatching { CaptureConfig.EchoMode.valueOf(s.echoCancellation) }.getOrDefault(CaptureConfig.EchoMode.AUTO),
        noiseSuppression = s.noiseSuppression,
    )

    private suspend fun updateCapture() = captureMutex.withLock {
        if (stopped) return@withLock
        val hasWords = words.keys.any { it != STOP_ID } && loadedModels.keys.any { it != STOP_ID }
        val permitted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val shouldRun = hasWords && blockReason == null && permitted
        val cfg = captureConfig(settings)
        if (shouldRun && (!captureRunning || !capture.isRunning)) {
            capture.start(cfg)
            captureRunning = true
        } else if (shouldRun) {
            capture.reconfigure(cfg)
        } else if (captureRunning) {
            capture.stop()
            captureRunning = false
        }
        publish()
    }

    private fun publish() {
        if (stopped) return
        val names = words.values.filter { it.id != STOP_ID && loadedModels.containsKey(it.id) }.map { it.name }
        val warnings = loadErrors.values.toMutableList()
        val s = settings
        if (s.verificationEnabled) {
            when (val v = graph.verification.status.value) {
                is VerifierStatus.MissingModel -> warnings += "Speech check: no model for \"${v.language}\" yet (detections are not checked)"
                is VerifierStatus.Failed -> warnings += "Speech check failed to load: ${v.message}"
                else -> Unit
            }
        }
        val permitted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val status = when {
            !permitted -> ListeningStatus.Error("Microphone permission is missing", needsTap = true)
            names.isEmpty() && loadErrors.isNotEmpty() -> ListeningStatus.Error(loadErrors.values.first())
            names.isEmpty() -> ListeningStatus.Paused("no wake word is turned on")
            blockReason != null -> ListeningStatus.Paused(blockReason!!)
            else -> when (val c = captureState) {
                is CaptureState.Failed -> ListeningStatus.Error(c.reason)
                is CaptureState.Silenced -> ListeningStatus.Paused(
                    if (voiceAccessActive) "Paused while Voice Access is listening" else "another app is using the microphone",
                )
                is CaptureState.Running -> ListeningStatus.Listening(
                    wakeWords = names,
                    microphone = c.device?.let { d -> d.productName.ifEmpty { d.kind.label } },
                    echoCancellation = c.echoCancellation,
                    stopArmed = engine.isActive(STOP_ID),
                    usingFallbackMicrophone = c.usingFallback,
                    microphoneKey = c.device?.key,
                    warnings = warnings + listOfNotNull(if (c.usingFallback) "Preferred microphone not connected: using the built-in one" else null),
                )
                else -> ListeningStatus.Starting
            }
        }
        onStatus(status)
    }

    private fun periodic() {
        // Sensitivity while media plays (plan §14.2).
        if (settings.mediaSensitivityEnabled) words.values.forEach { engine.setConfig(it.id, configFor(it)) }
        if (stopWindowUntil != 0L && System.currentTimeMillis() >= stopWindowUntil) closeStopWindow()
    }

    // ---------------------------------------------------------------- audio thread

    override fun onAudio(pcm: ShortArray, length: Int) {
        if (stopped) return
        // Fixed per-mic gain (plan §14.1) before anything else, so clips and takes hold what the model heard.
        InputGain.apply(pcm, length, inputGain)
        ring.append(pcm, 0, length)
        practice?.let { p -> p.onAudio(pcm, length, ring.totalSamples)?.let { keepTake(p, it) } }
        val released = engine.process(pcm, 0, length)
        for (d in released) {
            val features = engine.history.copyEndingAt(d.frameIndex, RejectSet.WINDOW_FRAMES)
            val endSample = d.frameIndex * SAMPLES_PER_FRAME + WINDOW_SAMPLES
            detections.trySend(PendingDetection(d, features, endSample, System.currentTimeMillis(), engine.trace(d.wakeWordId)))
        }
        val frame = engine.frameCount
        if (frame - lastScoreFrame >= SCORE_PUBLISH_FRAMES) {
            lastScoreFrame = frame
            // Each snapshot holds the highest mean since the last one, so the graph keeps short peaks.
            if (scores.subscriptionCount.value > 0 && intervalPeaks.isNotEmpty()) scores.value = HashMap(intervalPeaks)
            intervalPeaks.clear()
        }
    }

    override fun onStateChanged(state: CaptureState) {
        captureState = state
        updateInputGain()
        publish()
    }

    // ---------------------------------------------------------------- detections

    private suspend fun handle(p: PendingDetection) {
        val d = p.detection
        val s = settings
        if (d.wakeWordId == STOP_ID) return handleStop(p, s)
        val word = words[d.wakeWordId] ?: return
        practice?.let { if (it.wakeWordId == word.id) { it.onDetection(d); return } }

        val media = audioManager.isMusicActive
        val running = captureState as? CaptureState.Running ?: (captureState as? CaptureState.Silenced)?.running
        fun entity(outcome: DetectionOutcome, detail: String? = null, pkg: String? = null) = DetectionEntity(
            wakeWordId = word.id, ts = p.time, score = d.score, peakScore = d.peak, cutoff = d.cutoff, outcome = outcome,
            launchedPackage = pkg, micDeviceType = running?.device?.kind?.name, mediaPlaying = media,
            aecOn = running?.echoCancellation ?: false, modelVersion = word.modelVersion, trace = traceText(p.trace), detail = detail,
        )

        // TalkBack reading "okay nabu" aloud must not open an app (plan §12.4).
        if (s.ignoreDuringAccessibilitySpeech && accessibilitySpeechPlaying()) {
            record(p, entity(DetectionOutcome.IGNORED_ACCESSIBILITY_SPEECH), s)
            return
        }
        rejectSet.match(word.id, p.features)?.let { m ->
            record(p, entity(DetectionOutcome.REJECTED_REJECT_SET, "Sounds like false positive #${m.entryId} (distance %.1f)".format(m.distance)), s)
            graph.feedback.rejected(s)
            return
        }
        if (s.verificationEnabled && word.verifyEnabled) {
            awaitSamples(p.endSample + VERIFY_AFTER)
            val audio = ring.copyRange(p.endSample - VERIFY_BEFORE, p.endSample + VERIFY_AFTER)
            val outcome = graph.verification.verify(word, audio, s)
            if (outcome?.decision == VerifyOutcome.Decision.REJECT) {
                record(p, entity(DetectionOutcome.REJECTED_VERIFIER, "Heard \"${outcome.text.ifEmpty { "?" }}\""), s)
                graph.feedback.rejected(s)
                return
            }
        }

        val now = System.currentTimeMillis()
        val decision = launchDecider.decide(graph.db.bindings().forWakeWord(word.id), { pkg, activity ->
            graph.installedApps.launchIntent(pkg, activity) != null
        }, now)
        val target = when (decision) {
            LaunchDecision.NoBinding -> {
                record(p, entity(DetectionOutcome.NO_BINDING), s)
                graph.feedback.cancelled(s, "No app is chosen for ${word.name}")
                graph.notifications.alert("${word.name}: no app chosen", "Open Wake Word Launcher and choose which app \"${word.name}\" opens.")
                return
            }
            is LaunchDecision.AppMissing -> {
                val b = decision.binding
                graph.db.bindings().setMissing(b.packageName, true)
                record(p, entity(DetectionOutcome.APP_MISSING, pkg = b.packageName), s)
                graph.feedback.cancelled(s, "${b.label} is not installed")
                graph.notifications.alert("${b.label} is not installed", "\"${word.name}\" is bound to an app that was removed. Choose another app.")
                return
            }
            is LaunchDecision.Duplicate -> return // two wake words for the same app fired together: launch once
            is LaunchDecision.Launch -> decision.target
        }

        graph.feedback.detected(s, target.label)
        val path = withContext(Dispatchers.Main) { graph.launcher.launch(target, s) }
        launchDecider.launched(target.packageName, now)
        val id = record(p, entity(DetectionOutcome.LAUNCHED, "Opened via ${path.name.lowercase()}", target.packageName), s)
        lastLaunch = LaunchRecord(id, word.id, target.packageName, now, p.features)
        lastDetectionId = id
        onDetectionText("${word.name} → ${target.label}")
        openStopWindow(s)
        // "Not me" stays on the notification only for a while after this launch.
        scope.launch {
            delay(NOT_ME_WINDOW_MS)
            if (lastDetectionId == id) {
                lastDetectionId = null
                onDetectionText(null)
            }
        }
    }

    private suspend fun handleStop(p: PendingDetection, s: AppSettings) {
        val launch = lastLaunch
        val now = System.currentTimeMillis()
        val cancels = launch != null && now < stopWindowUntil
        val pauses = !cancels && s.voiceAccessStop && voiceAccessActive
        if (!cancels && !pauses) return
        fun entity(outcome: DetectionOutcome, detail: String) = DetectionEntity(
            wakeWordId = STOP_ID, ts = p.time, score = p.detection.score, peakScore = p.detection.peak, cutoff = p.detection.cutoff,
            outcome = outcome, trace = traceText(p.trace), detail = detail,
        )
        // Only entries marked for "Stop" itself: sounds flagged for a wake word must not block it.
        rejectSet.match(STOP_ID, p.features, explicitOnly = true)?.let { m ->
            record(p, entity(DetectionOutcome.REJECTED_REJECT_SET, "Sounds like false positive #${m.entryId} (distance %.1f)".format(m.distance)), s)
            return
        }
        if (cancels) {
            closeStopWindow()
            withContext(Dispatchers.Main) { graph.launcher.goHome(s) }
            graph.falsePositives.flagDetection(launch!!.detectionId, launch.features)
            graph.feedback.cancelled(s)
            lastLaunch = null
            launchDecider.reset()
            record(p, entity(DetectionOutcome.STOP, FalsePositiveRepository.STOP_CANCELLED), s)
            lastDetectionId = null
            onDetectionText(null)
        } else {
            val ok = withContext(Dispatchers.Main) { WakeAccessibilityService.pauseVoiceAccess() }
            if (ok) {
                graph.feedback.say(s, "Voice Access paused")
                record(p, entity(DetectionOutcome.STOP, "Paused Voice Access"), s)
            }
        }
    }

    /** "Not me" from the notification or the UI. */
    suspend fun notMe() {
        val s = settings
        val launch = lastLaunch
        if (launch != null && System.currentTimeMillis() - launch.time < s.stopWindowSeconds * 1000L) {
            closeStopWindow()
            withContext(Dispatchers.Main) { graph.launcher.goHome(s) }
            graph.falsePositives.flagDetection(launch.detectionId, launch.features)
            graph.feedback.cancelled(s)
            lastLaunch = null
            launchDecider.reset()
        } else {
            lastDetectionId?.let { graph.falsePositives.flagDetection(it) }
        }
        lastDetectionId = null
        onDetectionText(null)
    }

    private suspend fun record(p: PendingDetection, e: DetectionEntity, s: AppSettings): Long {
        val id = graph.db.detections().insert(e)
        scope.launch {
            awaitSamples(p.endSample + CLIP_AFTER)
            val pcm = if (s.saveClips && s.recordingConsent) ring.copyRange(p.endSample - CLIP_BEFORE, p.endSample + CLIP_AFTER) else null
            graph.clips.saveDetection(id, pcm, p.features)
            maybeCleanup(s)
        }
        return id
    }

    @Volatile private var lastCleanup = 0L
    @Volatile private var lastOverCapWarning = 0L

    private suspend fun maybeCleanup(s: AppSettings) {
        val now = System.currentTimeMillis()
        if (now - lastCleanup < CLEANUP_INTERVAL_MS) return
        lastCleanup = now
        val r = graph.clips.cleanup(s.detectionRetentionDays, s.storageCapMb)
        if (r.overCap && now - lastOverCapWarning > OVER_CAP_WARNING_MS) {
            lastOverCapWarning = now
            graph.notifications.alert(
                "Recordings are almost full",
                "Kept false-positive recordings are never deleted automatically. Export and delete them in Settings → Recordings.",
            )
        }
    }

    private suspend fun awaitSamples(target: Long) {
        withTimeoutOrNull(3000) {
            while (ring.totalSamples < target && captureRunning) delay(40)
        }
    }

    private fun accessibilitySpeechPlaying(): Boolean = runCatching {
        audioManager.activePlaybackConfigurations.any { it.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY }
    }.getOrDefault(false)

    private fun traceText(t: ProbabilityTrace.Snapshot?): String? =
        t?.probabilities?.takeLast(60)?.joinToString(",") { "%.2f".format(it) }

    // ---------------------------------------------------------------- "Stop" (plan §7.1, §12.5)

    private fun openStopWindow(s: AppSettings) {
        if (!s.stopEnabled || !loadedModels.containsKey(STOP_ID)) return
        stopWindowUntil = System.currentTimeMillis() + s.stopWindowSeconds * 1000L
        if (s.duckDuringStopWindow && duckRequest == null) duckRequest = graph.feedback.duck()
        updateStopActive()
    }

    private fun closeStopWindow() {
        stopWindowUntil = 0L
        graph.feedback.unduck(duckRequest)
        duckRequest = null
        updateStopActive()
    }

    /** "Stop" runs only inside a launch window or while Voice Access is listening. */
    private fun updateStopActive() {
        if (!loadedModels.containsKey(STOP_ID)) return
        val active = System.currentTimeMillis() < stopWindowUntil || (settings.voiceAccessStop && voiceAccessActive)
        if (engine.isActive(STOP_ID) != active) {
            engine.setActive(STOP_ID, active)
            publish()
        }
    }

    // ---------------------------------------------------------------- recording for the false-positive list

    /** The fixed gain of the microphone in use (1 when none is set). */
    @Volatile private var inputGain = 1f

    private fun updateInputGain() {
        val device = when (val st = captureState) {
            is CaptureState.Running -> st.device
            is CaptureState.Silenced -> st.running.device
            else -> null
        }
        inputGain = device?.key?.let { settings.micGains[it] }?.coerceIn(InputGain.MIN, InputGain.MAX) ?: 1f
    }

    /**
     * Keeps a practice try as a training take (plan §7.3), with a little audio around the speech
     * (0.25 s before, 0.15 s after, as the Voice Incubator does). Only with the recording consent,
     * and only a try the model came near ([PracticeSession.Segment.isTake]), so a remark between
     * tries is not kept as a positive. The person is read now, not when the session began, so a
     * name loaded or changed during practice is the one used.
     */
    private fun keepTake(p: PracticeSession, segment: PracticeSession.Segment) {
        val s = settings
        if (!segment.isTake(p.cutoff) || !s.recordingConsent || !s.saveClips) return
        val person = s.practicePerson
        val pcm = ring.copyRange(segment.startSample - TAKE_BEFORE, segment.endSample + TAKE_AFTER)
        val running = captureState as? CaptureState.Running
        val gain = inputGain
        scope.launch(Dispatchers.IO) {
            runCatching {
                graph.clips.takes.save(p.wakeWordId, person, pcm, segment.peak, segment.detected, running?.device?.kind?.name, running?.device?.key, gain)
            }.onFailure { Log.w(TAG, "Could not keep the practice take", it) }
        }
    }

    /** Records [millis] of what the microphone hears right now (the "record false trigger" button). */
    suspend fun recordFromMicrophone(millis: Int): ShortArray {
        val start = ring.totalSamples
        val end = start + SAMPLE_RATE.toLong() * millis / 1000
        withTimeoutOrNull(millis + 2000L) { while (ring.totalSamples < end) delay(50) }
        return ring.copyRange(start, end)
    }

    val isCapturing: Boolean get() = captureRunning && captureState is CaptureState.Running

    companion object {
        private const val TAG = "WakeWordRuntime"
        const val SAMPLE_RATE = 16000
        private const val RING_SECONDS = 8
        private const val SAMPLES_PER_FRAME = 160L
        private const val WINDOW_SAMPLES = 480L
        private const val CLIP_BEFORE = 3L * SAMPLE_RATE
        private const val CLIP_AFTER = 1L * SAMPLE_RATE
        private const val TAKE_BEFORE = SAMPLE_RATE / 4L
        private const val TAKE_AFTER = SAMPLE_RATE * 15L / 100
        private const val VERIFY_BEFORE = 5L * SAMPLE_RATE / 2
        private const val VERIFY_AFTER = 3L * SAMPLE_RATE / 10
        private const val SAME_APP_MS = 2000L
        private const val SCORE_PUBLISH_FRAMES = 10L
        private const val PERIODIC_MS = 1000L
        private const val NOT_ME_WINDOW_MS = 60_000L
        private const val CLEANUP_INTERVAL_MS = 30L * 60 * 1000
        private const val OVER_CAP_WARNING_MS = 24L * 60 * 60 * 1000
    }
}

/**
 * Practice mode (plan §12.4): "say your wake word 10 times". Speech segments are found with
 * a simple energy detector, and each one is scored by the highest window mean the model
 * reached, so near misses show how far the cutoff would have to move. Each try is also
 * reported as a [Segment], so it can be kept as a training take (plan §7.3).
 */
class PracticeSession(val wakeWordId: String, val cutoff: Float) {
    /** One try: samples of the ring buffer (speech only), its peak score and whether it was detected. */
    data class Segment(val startSample: Long, val endSample: Long, val peak: Float, val detected: Boolean) {
        val seconds: Float get() = (endSample - startSample) / 16000f

        /**
         * Worth keeping as a positive: long enough to be the phrase and not a cough, short enough not
         * to be a sentence (Voice Incubator: 0.4–2.5 s), and the model came at least halfway to
         * [cutoff], so "that didn't work" or the TV between tries is not kept. Close misses are
         * kept: they are what training should improve.
         */
        fun isTake(cutoff: Float): Boolean = seconds in MIN_TAKE_SECONDS..MAX_TAKE_SECONDS && (detected || peak >= cutoff * MIN_PEAK_FRACTION)
    }

    data class State(val attempts: List<Float> = emptyList(), val detections: Int = 0, val speaking: Boolean = false) {
        val detectionRate: Float get() = if (attempts.isEmpty()) 0f else detections.toFloat() / attempts.size
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private var noiseFloor = 300.0
    private var speechSamples = 0L
    private var silenceSamples = 0L
    private var inSpeech = false
    private var segmentPeak = 0f
    private var segmentDetected = false
    private var segmentStart = 0L
    private var segmentEnd = 0L

    /** Feeds a chunk that ends at sample [total]; returns the try that just ended, if one did. */
    fun onAudio(pcm: ShortArray, length: Int, total: Long): Segment? {
        var sum = 0.0
        for (i in 0 until length) sum += pcm[i].toDouble() * pcm[i]
        val rms = sqrt(sum / length.coerceAtLeast(1))
        val speech = rms > noiseFloor * 3 && rms > 400
        if (!speech) noiseFloor = noiseFloor * 0.98 + rms * 0.02
        if (speech) {
            speechSamples += length
            silenceSamples = 0
            if (speechSamples == length.toLong()) segmentStart = total - length
            if (!inSpeech && speechSamples > 16000 * 0.15) {
                inSpeech = true
                _state.value = _state.value.copy(speaking = true)
            }
        } else {
            if (silenceSamples == 0L) segmentEnd = total - length
            silenceSamples += length
            if (silenceSamples > 16000 * 0.5) {
                val ended = if (inSpeech) endSegment() else null
                speechSamples = 0
                return ended
            }
        }
        return null
    }

    fun onScore(u: ScoreUpdate) {
        if (u.wakeWordId != wakeWordId) return
        if (u.mean > segmentPeak) segmentPeak = u.mean
    }

    fun onDetection(d: Detection) {
        segmentDetected = true
        if (d.score > segmentPeak) segmentPeak = d.score
    }

    private fun endSegment(): Segment {
        inSpeech = false
        val segment = Segment(segmentStart, segmentEnd, segmentPeak, segmentDetected)
        val s = _state.value
        _state.value = s.copy(
            attempts = s.attempts + segmentPeak,
            detections = s.detections + if (segmentDetected) 1 else 0,
            speaking = false,
        )
        segmentPeak = 0f
        segmentDetected = false
        return segment
    }

    /** A cutoff that would have caught about 90 % of the attempts (never below 0.3). */
    fun suggestedCutoff(): Float? {
        val peaks = _state.value.attempts.filter { it > 0.05f }.sorted()
        if (peaks.size < 5) return null
        val p10 = peaks[(peaks.size * 0.1).toInt().coerceAtMost(peaks.size - 1)]
        return (p10 * 0.97f).coerceIn(0.3f, 0.99f)
    }

    companion object {
        const val MIN_TAKE_SECONDS = 0.4f
        const val MAX_TAKE_SECONDS = 2.5f

        /** A try must reach this fraction of the cutoff to be kept as a take. */
        const val MIN_PEAK_FRACTION = 0.5f
    }
}
