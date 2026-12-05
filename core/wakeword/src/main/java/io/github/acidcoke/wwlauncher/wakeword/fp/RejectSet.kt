package io.github.acidcoke.wwlauncher.wakeword.fp

import io.github.acidcoke.wwlauncher.wakeword.FeatureMatrix

/**
 * One audio false-positive entry: the features around its anchor (where the wake word
 * model fired, or came closest to firing) and the DTW distance under which a new
 * detection counts as "the same sound".
 */
data class RejectEntry(
    val id: Long,
    /** Wake words this entry applies to; null means all of them. */
    val wakeWordIds: Set<String>?,
    val features: FeatureMatrix,
    val threshold: Float,
) {
    fun appliesTo(wakeWordId: String, explicitOnly: Boolean = false): Boolean =
        if (wakeWordIds == null) !explicitOnly else wakeWordId in wakeWordIds
}

data class RejectMatch(val entryId: Long, val distance: Float)

/** The reject set of plan §7 step 3: suppresses detections that sound like a flagged clip. */
class RejectSet(private val entries: List<RejectEntry>) {
    private val prepared = entries.map { FeatureDtw.prepare(it.features) }

    val isEmpty: Boolean get() = entries.isEmpty()
    val size: Int get() = entries.size

    /** The closest entry for [wakeWordId] within its threshold, if any. */
    /** Closest entry within its threshold; with [explicitOnly], entries for "all wake words" are skipped. */
    fun match(wakeWordId: String, query: FeatureMatrix, explicitOnly: Boolean = false): RejectMatch? {
        if (entries.none { it.appliesTo(wakeWordId, explicitOnly) }) return null
        val q = FeatureDtw.prepare(query)
        var best: RejectMatch? = null
        for ((i, e) in entries.withIndex()) {
            if (!e.appliesTo(wakeWordId, explicitOnly)) continue
            val d = FeatureDtw.distance(q, prepared[i])
            if (d <= e.threshold && (best == null || d < best.distance)) best = RejectMatch(e.id, d)
        }
        return best
    }

    companion object {
        /**
         * Features compared around a detection: one second ending at the detection frame.
         * microWakeWord fires near the end of the phrase, so this covers the wake word.
         */
        const val WINDOW_FRAMES = 100

        /**
         * Default distance threshold, between the replay and the different-sound distances
         * measured on the golden clips (see [FeatureDtw] and RejectSetTest).
         */
        const val DEFAULT_THRESHOLD = 11.5f

        /** Keep this much margin below the closest true positive (plan §7.3). */
        private const val TRUE_POSITIVE_MARGIN = 0.9f

        /**
         * Threshold for a new entry: the default, lowered so that none of the stored true
         * positives (the user's own wake word) would have been rejected.
         */
        fun calibrate(entry: FeatureMatrix, truePositives: List<FeatureMatrix>, base: Float = DEFAULT_THRESHOLD): Float {
            val closest = closestDistance(entry, truePositives) ?: return base
            return minOf(base, closest * TRUE_POSITIVE_MARGIN)
        }

        fun closestDistance(entry: FeatureMatrix, others: List<FeatureMatrix>): Float? =
            others.minOfOrNull { FeatureDtw.distance(entry, it) }

        /** True when the entry is so close to a true positive that it could block real use. */
        fun conflictsWithTruePositives(entry: FeatureMatrix, truePositives: List<FeatureMatrix>, base: Float = DEFAULT_THRESHOLD): Boolean {
            val closest = closestDistance(entry, truePositives) ?: return false
            return closest <= base
        }
    }
}
