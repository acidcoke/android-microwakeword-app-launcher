package io.github.acidcoke.wwlauncher.fp

import android.content.Context
import io.github.acidcoke.wwlauncher.audio.Wav
import io.github.acidcoke.wwlauncher.clips.ClipStore
import io.github.acidcoke.wwlauncher.data.AppDatabase
import io.github.acidcoke.wwlauncher.data.DetectionOutcome
import io.github.acidcoke.wwlauncher.data.FalsePositiveEntity
import io.github.acidcoke.wwlauncher.data.FalsePositiveSource
import io.github.acidcoke.wwlauncher.data.FalsePositiveWithTargets
import io.github.acidcoke.wwlauncher.data.ModelSource
import io.github.acidcoke.wwlauncher.data.WakeWordEntity
import io.github.acidcoke.wwlauncher.models.WakeWordRepository
import io.github.acidcoke.wwlauncher.wakeword.FeatureMatrix
import io.github.acidcoke.wwlauncher.wakeword.ModelAnalysis
import io.github.acidcoke.wwlauncher.wakeword.engine.MicroWakeWordModel
import io.github.acidcoke.wwlauncher.wakeword.fp.RejectEntry
import io.github.acidcoke.wwlauncher.wakeword.fp.RejectSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File

/** Result of the "test" button: would this entry trigger the wake word at its current sensitivity? */
data class TriggerTest(val wakeWordId: String, val wakeWordName: String, val peakScore: Float, val cutoff: Float) {
    val wouldTrigger: Boolean get() = peakScore > cutoff
}

data class AddResult(val id: Long, val warning: String? = null)

/**
 * The user-editable false-positive list (plan §7.2): captured, recorded, imported and
 * typed entries, the reject set built from the audio ones, and its calibration against
 * true positives (plan §7.3).
 */
class FalsePositiveRepository(
    private val context: Context,
    private val db: AppDatabase,
    private val wakeWords: WakeWordRepository,
    private val clips: ClipStore,
) {
    private val dao = db.falsePositives()

    fun observe(): Flow<List<FalsePositiveWithTargets>> = dao.observeAll()

    /**
     * Flags a detection as a false positive ("Not me", undo, spoken "Stop", history) and adds
     * it to the reject set for its wake word. [features] can be passed when the detection's
     * feature file has not been written yet.
     */
    suspend fun flagDetection(detectionId: Long, features: FeatureMatrix? = null): AddResult? = withContext(Dispatchers.IO) {
        val d = db.detections().get(detectionId) ?: return@withContext null
        val wasCancellingStop = d.wakeWordId == WakeWordRepository.STOP_ID && d.outcome == DetectionOutcome.STOP && d.detail == STOP_CANCELLED
        db.detections().setOutcome(detectionId, DetectionOutcome.FLAGGED)
        if (wasCancellingStop) restoreCancelledLaunch(d.ts)
        dao.forDetection(detectionId)?.let { return@withContext AddResult(it.id) }
        val feat = features ?: clips.readFeatures(d.featurePath) ?: return@withContext null
        val word = wakeWords.get(d.wakeWordId)
        val label = "Captured: ${word?.name ?: d.wakeWordId} " + java.text.DateFormat.getDateTimeInstance().format(d.ts)
        val threshold = calibratedThreshold(feat, setOf(d.wakeWordId))
        val id = dao.insertWithTargets(
            FalsePositiveEntity(label = label, source = FalsePositiveSource.CAPTURED, detectionId = detectionId, audioPath = d.clipPath, threshold = threshold.first),
            setOf(d.wakeWordId),
        )
        val featFile = clips.falsePositiveFeatures(id)
        clips.writeFeatures(featFile, feat)
        dao.setFiles(id, d.clipPath, featFile.absolutePath)
        AddResult(id, threshold.second)
    }

    /**
     * A false "Stop" cancelled a launch and flagged it as a false positive: that launch was
     * right, so it becomes a true positive again and its captured entry is removed.
     */
    private suspend fun restoreCancelledLaunch(stopTs: Long) {
        val launch = db.detections().flaggedBetween(WakeWordRepository.STOP_ID, stopTs - CANCEL_LOOKBACK_MS, stopTs) ?: return
        db.detections().setOutcome(launch.id, DetectionOutcome.LAUNCHED)
        dao.forDetection(launch.id)?.let { delete(it.id) }
    }

    /**
     * Adds a recorded or imported sound. Its features are anchored where the target wake
     * word's model fires (or comes closest), so they line up with live detections.
     */
    suspend fun addAudio(label: String, source: FalsePositiveSource, pcm: ShortArray, wakeWordIds: Set<String>?): AddResult = withContext(Dispatchers.Default) {
        require(source == FalsePositiveSource.RECORDED || source == FalsePositiveSource.IMPORTED)
        val targets = targetWords(wakeWordIds)
        require(targets.isNotEmpty()) { "No wake word to test against" }
        // Anchor on the wake word that reacts most strongly to this sound.
        var best: Pair<WakeWordEntity, ModelAnalysis.Result>? = null
        for (w in targets) {
            val r = analyze(w, pcm) ?: continue
            if (best == null || r.peakMean > best.second.peakMean) best = w to r
        }
        val analysis = best?.second ?: throw IllegalStateException("Could not analyse the sound")
        val features = analysis.anchorWindow()
        val (threshold, warning) = calibratedThreshold(features, targets.map { it.id }.toSet())
        val id = dao.insertWithTargets(FalsePositiveEntity(label = label.ifBlank { "Sound" }, source = source, threshold = threshold), wakeWordIds)
        val audio = clips.falsePositiveClip(id)
        val feat = clips.falsePositiveFeatures(id)
        withContext(Dispatchers.IO) {
            Wav.write(audio, pcm)
            clips.writeFeatures(feat, features)
        }
        dao.setFiles(id, audio.absolutePath, feat.absolutePath)
        AddResult(id, warning)
    }

    /** A typed phrase for the speech-recognition check (plan §7.4). */
    suspend fun addTyped(text: String, language: String, wakeWordIds: Set<String>?): AddResult {
        val clean = text.trim()
        require(clean.isNotEmpty()) { "Type a phrase" }
        val id = dao.insertWithTargets(
            FalsePositiveEntity(label = clean, source = FalsePositiveSource.TYPED, text = clean, language = language),
            wakeWordIds,
        )
        return AddResult(id)
    }

    /**
     * Adds the bundled wake words' near-miss phrases ([SuggestedPhrases]) as typed entries,
     * switched off. Phrases an entry already has for that wake word are skipped.
     */
    suspend fun addSuggestedPhrases(): Int = withContext(Dispatchers.IO) {
        val installed = wakeWords.all().map { it.wakeWord.id }.toSet()
        val existing = dao.all().filter { it.entry.source == FalsePositiveSource.TYPED }.flatMap { fp ->
            val text = fp.entry.text?.lowercase() ?: return@flatMap emptyList()
            (fp.wakeWordIds ?: installed).map { it to text }
        }.toSet()
        val missing = SuggestedPhrases.missing(installed, existing)
        for ((wakeWordId, phrase) in missing) {
            dao.insertWithTargets(
                FalsePositiveEntity(
                    label = phrase + SuggestedPhrases.LABEL_SUFFIX,
                    source = FalsePositiveSource.TYPED,
                    text = phrase,
                    language = SuggestedPhrases.LANGUAGE,
                    enabled = false,
                ),
                setOf(wakeWordId),
            )
        }
        missing.size
    }

    suspend fun setEnabled(id: Long, enabled: Boolean) = dao.setEnabled(id, enabled)
    suspend fun rename(id: Long, label: String) = dao.rename(id, label)
    suspend fun setTargets(id: Long, wakeWordIds: Set<String>?) = dao.setTargets(id, wakeWordIds)

    suspend fun delete(id: Long) = withContext(Dispatchers.IO) {
        val e = dao.get(id)?.entry
        if (e != null && e.source != FalsePositiveSource.CAPTURED) e.audioPath?.let { File(it).delete() }
        e?.featurePath?.let { File(it).delete() }
        dao.delete(id)
    }

    /** The "Test" button: peak score of the entry's audio for each target wake word. */
    suspend fun test(id: Long): List<TriggerTest> = withContext(Dispatchers.Default) {
        val fp = dao.get(id) ?: return@withContext emptyList()
        val pcm = fp.entry.audioPath?.let { File(it) }?.takeIf { it.isFile }?.let { Wav.read(it).toMono16k() } ?: return@withContext emptyList()
        targetWords(fp.wakeWordIds).mapNotNull { w ->
            analyze(w, pcm)?.let { TriggerTest(w.id, w.name, it.peakMean, w.cutoff) }
        }
    }

    /** Reject set of all enabled audio entries. */
    suspend fun buildRejectSet(): RejectSet = withContext(Dispatchers.IO) {
        RejectSet(dao.all().filter { it.entry.enabled && it.entry.source != FalsePositiveSource.TYPED }.mapNotNull { fp ->
            val features = clips.readFeatures(fp.entry.featurePath) ?: return@mapNotNull null
            RejectEntry(fp.entry.id, fp.wakeWordIds, features, fp.entry.threshold.takeIf { it > 0f } ?: RejectSet.DEFAULT_THRESHOLD)
        })
    }

    /** Enabled typed phrases that apply to [wakeWordId]. */
    suspend fun typedPhrases(wakeWordId: String): List<String> = dao.all()
        .filter { it.entry.enabled && it.entry.source == FalsePositiveSource.TYPED && (it.wakeWordIds == null || wakeWordId in it.wakeWordIds!!) }
        .mapNotNull { it.entry.text }

    private suspend fun targetWords(ids: Set<String>?): List<WakeWordEntity> =
        wakeWords.all().map { it.wakeWord }.filter { w ->
            // "All wake words" means the user's own; internal ones ("Stop") only when named.
            if (ids == null) w.enabled && w.source != ModelSource.INTERNAL else w.id in ids
        }.ifEmpty { if (ids == null) wakeWords.all().map { it.wakeWord }.filter { it.source != ModelSource.INTERNAL } else emptyList() }

    private suspend fun analyze(w: WakeWordEntity, pcm: ShortArray): ModelAnalysis.Result? {
        val bytes = runCatching { wakeWords.modelBytes(w) }.getOrNull() ?: return null
        return runCatching { MicroWakeWordModel.loadOrThrow(bytes) }.getOrNull()?.use { model ->
            ModelAnalysis.analyze(model, pcm, wakeWords.detectorConfig(w))
        }
    }

    /**
     * Default threshold, lowered so that none of the stored true positives of the target
     * wake words would be rejected; with a warning when the entry is very close to them.
     */
    private suspend fun calibratedThreshold(features: FeatureMatrix, wakeWordIds: Set<String>): Pair<Float, String?> {
        val truePositives = wakeWordIds.flatMap { db.detections().truePositives(it) }.mapNotNull { clips.readFeatures(it.featurePath) }
        val threshold = RejectSet.calibrate(features, truePositives)
        val warning = if (RejectSet.conflictsWithTruePositives(features, truePositives)) {
            "This sample is very close to your own wake word and may block real detections."
        } else null
        return threshold to warning
    }

    companion object {
        /** Detail of a "Stop" detection that cancelled a launch (see WakeWordRuntime). */
        const val STOP_CANCELLED = "Cancelled the launch"
        /** How far back a cancelled launch can be: the longest "Stop" window (20 s) plus margin. */
        private const val CANCEL_LOOKBACK_MS = 30_000L
    }
}
