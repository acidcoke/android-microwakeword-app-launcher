package io.github.acidcoke.wwlauncher.clips

import android.content.Context
import io.github.acidcoke.wwlauncher.audio.Wav
import io.github.acidcoke.wwlauncher.data.AppDatabase
import io.github.acidcoke.wwlauncher.data.DetectionEntity
import io.github.acidcoke.wwlauncher.data.DetectionOutcome
import io.github.acidcoke.wwlauncher.data.FalsePositiveSource
import io.github.acidcoke.wwlauncher.wakeword.FeatureMatrix
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Recordings of detections and false-positive entries (plan §7.3): 16 kHz mono PCM16 WAV
 * plus the reject-set features. Flagged clips are kept until the user deletes them;
 * ordinary detections expire; nothing leaves the device except through [export].
 */
class ClipStore(context: Context, private val db: AppDatabase) {
    val dir = File(context.filesDir, "clips").apply { mkdirs() }

    /** Practice takes of the wake words, kept for training (plan §7.3). */
    val takes = TakeStore(File(dir, "takes"))

    fun detectionClip(id: Long) = File(dir, "detection-$id.wav")
    fun detectionFeatures(id: Long) = File(dir, "detection-$id.feat")
    fun falsePositiveClip(id: Long) = File(dir, "fp-$id.wav")
    fun falsePositiveFeatures(id: Long) = File(dir, "fp-$id.feat")

    suspend fun saveDetection(id: Long, pcm: ShortArray?, features: FeatureMatrix?) = withContext(Dispatchers.IO) {
        val clip = pcm?.takeIf { it.isNotEmpty() }?.let { detectionClip(id).also { f -> Wav.write(f, it) } }
        val feat = features?.takeIf { it.frames > 0 }?.let { detectionFeatures(id).also { f -> f.outputStream().buffered().use { o -> it.writeTo(o) } } }
        db.detections().setFiles(id, clip?.absolutePath, feat?.absolutePath)
        // "Stop" / "Not me" can flag a detection before its clip is written (1 s after the
        // detection): link the clip to that false-positive entry now.
        if (clip != null) {
            db.falsePositives().forDetection(id)?.takeIf { it.audioPath == null }?.let {
                db.falsePositives().setFiles(it.id, clip.absolutePath, it.featurePath)
            }
        }
    }

    fun writeFeatures(file: File, features: FeatureMatrix) {
        file.parentFile?.mkdirs()
        file.outputStream().buffered().use { features.writeTo(it) }
    }

    fun readFeatures(path: String?): FeatureMatrix? =
        path?.let { File(it) }?.takeIf { it.isFile }?.let { f -> runCatching { f.inputStream().buffered().use { FeatureMatrix.readFrom(it) } }.getOrNull() }

    /** Everything kept, practice takes included (shown in Settings). */
    fun usageBytes(): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /**
     * What the storage limit applies to: detections and false-positive entries. Practice takes are
     * kept like flagged clips and have their own limit ([TakeStore.MAX_TAKES] per person and word);
     * counting them here would make cleanup delete detection history to make room for them.
     */
    fun cappedBytes(): Long = dir.listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() }

    data class CleanupResult(val deleted: Int, val usageBytes: Long, val overCap: Boolean)

    /**
     * Deletes ordinary detections older than [retentionDays], then the oldest ordinary ones
     * until under [capMb]. Flagged and pinned clips are never deleted here: if they alone
     * exceed the cap, [CleanupResult.overCap] tells the UI to warn.
     */
    suspend fun cleanup(retentionDays: Int, capMb: Int): CleanupResult = withContext(Dispatchers.IO) {
        val expired = db.detections().expired(System.currentTimeMillis() - retentionDays * DAY_MS)
        deleteDetections(expired)
        var usage = cappedBytes()
        val cap = capMb * 1024L * 1024L
        var deleted = expired.size
        if (usage > cap) {
            val ordinary = db.detections().withClips().filter { !it.pinned && it.outcome != DetectionOutcome.FLAGGED }
            for (d in ordinary) {
                if (usage <= cap) break
                usage -= fileSize(d.clipPath) + fileSize(d.featurePath)
                deleteDetections(listOf(d))
                deleted++
            }
        }
        usage = cappedBytes()
        CleanupResult(deleted, usage, usage > cap * 9 / 10)
    }

    private suspend fun deleteDetections(list: List<DetectionEntity>) {
        if (list.isEmpty()) return
        // Captured false positives keep their own copy of the features, so this is safe.
        list.forEach { d -> d.clipPath?.let { File(it).delete() }; d.featurePath?.let { File(it).delete() } }
        db.detections().delete(list)
    }

    private fun fileSize(path: String?) = path?.let { File(it).length() } ?: 0L

    /**
     * "Delete all recordings": every audio clip and the detection history. The features
     * of false-positive entries stay (they are not audio and keep the reject set working).
     */
    suspend fun deleteAllRecordings() = withContext(Dispatchers.IO) {
        dir.listFiles()?.filter { it.isFile && (it.name.endsWith(".wav") || it.name.startsWith("detection-")) }?.forEach { it.delete() }
        takes.deleteAll()
        db.detections().deleteAll()
        db.falsePositives().clearAudioPaths()
    }

    /**
     * Training export (plan §7.3): a zip with negatives/ (flagged detections and audio
     * false-positive entries) and positives/ (detections that were not undone, and pinned
     * ones, and practice takes under positives/takes/<wake word>/<person>/), plus metadata.csv.
     * Returns the number of clips written.
     */
    suspend fun export(out: OutputStream, wakeWordId: String?, wakeWordNames: Map<String, String>): Int = withContext(Dispatchers.IO) {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        var count = 0
        ZipOutputStream(out.buffered()).use { zip ->
            val csv = StringBuilder("file,label,wake_word_id,wake_word,timestamp,score,peak_score,cutoff,model_version,microphone,media_playing,echo_cancellation,source\n")
            for (d in db.detections().withClips()) {
                if (wakeWordId != null && d.wakeWordId != wakeWordId) continue
                val file = d.clipPath?.let { File(it) }?.takeIf { it.isFile } ?: continue
                val negative = d.outcome == DetectionOutcome.FLAGGED || d.outcome == DetectionOutcome.REJECTED_REJECT_SET ||
                    d.outcome == DetectionOutcome.REJECTED_VERIFIER
                val positive = d.pinned || d.outcome == DetectionOutcome.LAUNCHED
                if (!negative && !positive) continue
                val folder = if (negative) "negatives" else "positives"
                val name = "$folder/${d.wakeWordId}-${d.id}.wav"
                zip.putNextEntry(ZipEntry(name)); file.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                csv.append(listOf(name, folder.dropLast(1), d.wakeWordId, wakeWordNames[d.wakeWordId].orEmpty(), iso.format(Date(d.ts)),
                    d.score, d.peakScore, d.cutoff, d.modelVersion, d.micDeviceType.orEmpty(), d.mediaPlaying, d.aecOn, "detection:${d.outcome}").joinToString(",") { csvCell(it) }).append('\n')
                count++
            }
            for (fp in db.falsePositives().all()) {
                if (fp.entry.source == FalsePositiveSource.TYPED) continue
                val ids = fp.wakeWordIds
                if (wakeWordId != null && ids != null && wakeWordId !in ids) continue
                val file = fp.entry.audioPath?.let { File(it) }?.takeIf { it.isFile } ?: continue
                val name = "negatives/fp-${fp.entry.id}.wav"
                zip.putNextEntry(ZipEntry(name)); file.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                csv.append(listOf(name, "negative", ids?.joinToString(";") ?: "*", fp.entry.label, iso.format(Date(fp.entry.ts)),
                    "", "", "", "", "", "", "", "false_positive:${fp.entry.source}").joinToString(",") { csvCell(it) }).append('\n')
                count++
            }
            for (t in takes.all(wakeWordId)) {
                val m = t.meta
                val name = "positives/takes/${m.wakeWordId}/${TakeStore.slug(m.person)}/${t.wav.name}"
                zip.putNextEntry(ZipEntry(name)); t.wav.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                csv.append(listOf(name, "positive", m.wakeWordId, wakeWordNames[m.wakeWordId].orEmpty(), iso.format(Date(m.ts)),
                    "", m.peak, "", "", m.microphone.orEmpty(), "", "", "practice:${m.person}:${if (m.heard) "heard" else "missed"}").joinToString(",") { csvCell(it) }).append('\n')
                count++
            }
            zip.putNextEntry(ZipEntry("metadata.csv"))
            zip.write(csv.toString().toByteArray())
            zip.closeEntry()
        }
        count
    }

    private fun csvCell(v: Any?): String {
        val s = v?.toString().orEmpty()
        return if (s.any { it == ',' || it == '"' || it == '\n' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
    }

    companion object {
        private const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
