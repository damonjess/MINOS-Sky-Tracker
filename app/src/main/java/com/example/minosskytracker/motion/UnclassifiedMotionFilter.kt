package com.example.minosskytracker.motion

import com.example.minosskytracker.tracking.TrackedObject
import kotlin.math.max
import kotlin.math.min

/**
 * Keeps Phase 2A motion regions that do not overlap a displayable AI track.
 * These regions are reported separately as UNCLASSIFIED MOTION and never enter
 * the persistent tracker.
 */
object UnclassifiedMotionFilter {
    const val MAX_REGIONS = 8

    fun filter(
        motionDetections: List<MotionDetection>,
        tracks: List<TrackedObject>
    ): List<MotionDetection> {
        if (motionDetections.isEmpty()) return emptyList()
        val displayable = tracks.filter { it.isDisplayable && it.isAiTrack }
        if (displayable.isEmpty()) return motionDetections.take(MAX_REGIONS)
        val kept = ArrayList<MotionDetection>(motionDetections.size)
        for (motion in motionDetections) {
            var overlaps = false
            for (track in displayable) {
                if (overlapsTrack(motion, track)) {
                    overlaps = true
                    break
                }
            }
            if (!overlaps) kept.add(motion)
            if (kept.size >= MAX_REGIONS) break
        }
        return kept
    }

    private fun overlapsTrack(motion: MotionDetection, track: TrackedObject): Boolean {
        val ml = motion.centerX - motion.widthNorm * 0.5f
        val mr = motion.centerX + motion.widthNorm * 0.5f
        val mt = motion.centerY - motion.heightNorm * 0.5f
        val mb = motion.centerY + motion.heightNorm * 0.5f
        val tl = track.centerX - track.widthNorm * 0.5f
        val tr = track.centerX + track.widthNorm * 0.5f
        val tt = track.centerY - track.heightNorm * 0.5f
        val tb = track.centerY + track.heightNorm * 0.5f
        val iw = min(mr, tr) - max(ml, tl)
        val ih = min(mb, tb) - max(mt, tt)
        if (iw <= 0f || ih <= 0f) return false
        val motionArea = motion.widthNorm * motion.heightNorm
        if (motionArea <= 1e-6f) return false
        return (iw * ih) / motionArea > 0.25f
    }
}
