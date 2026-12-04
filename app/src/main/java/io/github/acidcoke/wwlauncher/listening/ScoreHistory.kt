package io.github.acidcoke.wwlauncher.listening

import io.github.acidcoke.wwlauncher.wakeword.ScoreUpdate

/**
 * The last few seconds of each wake word's score, for the live graph (plan §12.4, like the
 * Voice Incubator's "Listen live"). Fed with the runtime's snapshots (one per 100 ms, each the
 * highest window mean since the previous one), so short peaks are not lost between them.
 */
class ScoreHistory(private val capacity: Int = CAPACITY) {
    data class Point(val frameIndex: Long, val mean: Float, val cutoff: Float) {
        val aboveCutoff: Boolean get() = mean > cutoff
    }

    private val points = HashMap<String, ArrayDeque<Point>>()

    /** Adds a snapshot; returns every word's points, oldest first. */
    fun add(snapshot: Map<String, ScoreUpdate>): Map<String, List<Point>> {
        for ((id, u) in snapshot) {
            val list = points.getOrPut(id) { ArrayDeque() }
            val last = list.lastOrNull()
            // A republished snapshot adds nothing. A new runtime starts counting frames again, and after a
            // gap (nobody watching, listening paused) the old points are not joined to the new ones.
            if (last != null && u.frameIndex == last.frameIndex) continue
            if (last != null && (u.frameIndex < last.frameIndex || u.frameIndex - last.frameIndex > MAX_GAP_FRAMES)) list.clear()
            list.addLast(Point(u.frameIndex, u.mean, u.cutoff))
            while (list.size > capacity) list.removeFirst()
        }
        return points.mapValues { it.value.toList() }
    }

    companion object {
        /** 6 s at one snapshot per 100 ms. */
        const val CAPACITY = 60

        /** Snapshots come every 10–12 frames; more than this between two means a gap (0.5 s). */
        const val MAX_GAP_FRAMES = 50L
    }
}
