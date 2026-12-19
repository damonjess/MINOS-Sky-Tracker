package com.example.minosskytracker.field

import android.content.Context
import com.example.minosskytracker.sky.ObservationMode
import com.example.minosskytracker.tracking.TrackedObject
import com.example.minosskytracker.tracking.TrackingEvent
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/** One periodic camera / AI / motion sample for the local field-test log. */
data class FieldSample(
    val elapsedMs: Long,
    val aiInferMs: Float,
    val aiDecodeMs: Float,
    val aiPrepMs: Float,
    val aiLatencyMs: Long,
    val aiFps: Float,
    val aiIntervalMs: Long,
    val motionFps: Float,
    val avgProcessMs: Float,
    val pssKb: Long,
    val cameraConfidence: Float,
    val globalMotionConfidence: Float,
    val lowConfidence: Boolean,
    val imageReliable: Boolean,
    val activeTracks: Int,
    val confirmedTargets: Int,
    val tentativeTracks: Int,
    val coastingTracks: Int,
    val lostTracks: Int,
    val aiDetections: Int,
    val unclassifiedMotion: Int
)

/** CSV schema shared by raw session files and exported field-test reports. */
object FieldTestCsv {
    val columns: List<String> = listOf(
        "record_type", "timestamp_utc", "elapsed_ms", "session_id", "mode", "zoom",
        "ai_infer_ms", "ai_decode_ms", "ai_prep_ms", "ai_latency_ms", "ai_fps", "ai_interval_ms",
        "motion_fps", "avg_process_ms", "pss_kb", "camera_confidence", "global_motion_confidence",
        "low_confidence", "image_reliable",
        "active_tracks", "confirmed_targets", "tentative_tracks", "coasting_tracks",
        "lost_tracks", "ai_detections", "unclassified_motion",
        "event", "event_detail",
        "track_id", "track_status", "observed", "predicted",
        "raw_class_id", "raw_class", "raw_confidence", "stable_class", "class_stable",
        "class_agreement", "track_confidence",
        "left", "top", "right", "bottom", "center_x", "center_y", "width", "height",
        "age_ms", "observation_count", "missed_count", "direction_deg", "camera_stale"
    )

    fun header(): String = columns.joinToString(",")

    /** Escape one CSV field. Fields with comma, quote, or newline are quoted. */
    fun escape(value: String): String {
        if (value.none { it == ',' || it == '"' || it == '\n' || it == '\r' }) return value
        return "\"" + value.replace("\"", "\"\"") + "\""
    }

    fun row(values: Map<String, String>): String =
        columns.joinToString(",") { escape(values[it].orEmpty()) }
}

/**
 * Lightweight local Phase 2E field-test logger.
 *
 * Writes CSV text rows to app-specific storage. It records no images or video and
 * makes no network calls. Raw rows go to `session_<UTC>.csv`. [exportReport] combines
 * all stored session files into `field_test_report_<UTC>.csv` for sharing.
 *
 * Record types:
 * - `sample`: about one per second; AI timings/FPS/latency, motion FPS, memory,
 *   camera confidence and track counts.
 * - `track`: post-AI-frame track state (`observed=true` when freshly observed,
 *   `predicted=true` for coasting/stale tracks).
 * - `projection`: about one per second; the predicted on-screen boxes between AI
 *   frames (`observed=false`, `predicted=true`). Not a new observation.
 * - `event`: session, mode, zoom, tracker and camera-motion events.
 *
 * The class is pure JVM (clocks are injected) so it can be tested without Android.
 */
class FieldTestLogger(
    val directory: File,
    private val deviceInfo: String = "",
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val elapsedClock: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    constructor(context: Context, deviceInfo: String) : this(
        context.getExternalFilesDir(DIRECTORY_NAME) ?: File(context.filesDir, DIRECTORY_NAME),
        deviceInfo
    )

    private var writer: BufferedWriter? = null
    private var currentSessionId: String = ""

    @Volatile
    private var mode: ObservationMode = ObservationMode.GENERAL

    @Volatile
    private var zoom: Float = 1f

    @Synchronized
    fun setMode(newMode: ObservationMode) {
        if (mode == newMode) return
        val old = mode
        mode = newMode
        if (writer != null) {
            writeEventLocked("mode_change", "from=${old.name} to=${newMode.name}", null, elapsedClock())
        }
    }

    @Synchronized
    fun setZoom(newZoom: Float) {
        if (!newZoom.isFinite() || newZoom <= 0f) return
        val old = zoom
        zoom = newZoom
        if (writer != null && abs(newZoom - old) >= 0.01f) {
            writeEventLocked(
                "zoom_change",
                "from=${fmt(old, 2)} to=${fmt(newZoom, 2)}",
                null,
                elapsedClock()
            )
        }
    }

    @Synchronized
    fun mode(): ObservationMode = mode

    @Synchronized
    fun zoom(): Float = zoom

    /** Open a new session file. Returns the session id, or null if storage failed. */
    @Synchronized
    fun startSession(detail: String = ""): String? {
        if (writer != null) return currentSessionId
        var newWriter: BufferedWriter? = null
        return try {
            directory.mkdirs()
            val nowWall = wallClock()
            val nowElapsed = elapsedClock()
            val id = uniqueSessionId(nowWall)
            val file = File(directory, "$SESSION_PREFIX$id.csv")
            newWriter = BufferedWriter(FileWriter(file, false))
            writer = newWriter
            currentSessionId = id
            newWriter.write(FieldTestCsv.header())
            newWriter.newLine()
            writeEventLocked("session_start", detail.ifBlank { deviceInfo }, null, nowElapsed)
            pruneOldSessions(keepFile = file)
            id
        } catch (_: Exception) {
            // Field logging must never crash the camera or tracking pipeline.
            try {
                newWriter?.close()
            } catch (_: Exception) {
            }
            writer = null
            currentSessionId = ""
            null
        }
    }

    /** Close the active session file and write a session_end row. */
    @Synchronized
    fun stopSession(detail: String = "") {
        val currentWriter = writer ?: return
        writeEventLocked("session_end", detail, null, elapsedClock())
        flushLocked()
        try {
            currentWriter.close()
        } catch (_: Exception) {
        }
        writer = null
        currentSessionId = ""
    }

    @Synchronized
    fun close() {
        stopSession("logger_closed")
    }

    @Synchronized
    fun isSessionActive(): Boolean = writer != null

    @Synchronized
    fun sessionCount(): Int = sessionFiles().size

    @Synchronized
    fun currentSessionId(): String = currentSessionId

    /** Record one generic event (session marker or manual annotation). */
    @Synchronized
    fun recordEvent(
        type: String,
        detail: String = "",
        trackId: Long? = null,
        elapsedMs: Long? = null
    ) {
        if (writer == null) return
        writeEventLocked(type, detail, trackId, elapsedMs ?: elapsedClock())
    }

    /** Record one structured tracker event from [com.example.minosskytracker.tracking.ObjectTrackingEngine]. */
    @Synchronized
    fun onTrackingEvent(event: TrackingEvent) {
        if (writer == null) return
        val nowElapsed = elapsedClock()
        val eventElapsed = if (event.nowMs > 0L) event.nowMs else nowElapsed
        writeEventLocked(event.type.csvName, event.detail, event.trackId, eventElapsed)
    }

    /** Record one periodic camera / AI / motion sample. */
    @Synchronized
    fun recordSample(sample: FieldSample) {
        if (writer == null) return
        writeValuesLocked(
            linkedMapOf(
                "record_type" to "sample",
                "timestamp_utc" to isoUtc(wallClock()),
                "elapsed_ms" to sample.elapsedMs.toString(),
                "session_id" to currentSessionId,
                "mode" to mode.name,
                "zoom" to fmt(zoom, 2),
                "ai_infer_ms" to fmt(sample.aiInferMs, 1),
                "ai_decode_ms" to fmt(sample.aiDecodeMs, 1),
                "ai_prep_ms" to fmt(sample.aiPrepMs, 1),
                "ai_latency_ms" to sample.aiLatencyMs.toString(),
                "ai_fps" to fmt(sample.aiFps, 2),
                "ai_interval_ms" to sample.aiIntervalMs.toString(),
                "motion_fps" to fmt(sample.motionFps, 1),
                "avg_process_ms" to fmt(sample.avgProcessMs, 1),
                "pss_kb" to sample.pssKb.toString(),
                "camera_confidence" to fmt(sample.cameraConfidence, 3),
                "global_motion_confidence" to fmt(sample.globalMotionConfidence, 3),
                "low_confidence" to sample.lowConfidence.toString(),
                "image_reliable" to sample.imageReliable.toString(),
                "active_tracks" to sample.activeTracks.toString(),
                "confirmed_targets" to sample.confirmedTargets.toString(),
                "tentative_tracks" to sample.tentativeTracks.toString(),
                "coasting_tracks" to sample.coastingTracks.toString(),
                "lost_tracks" to sample.lostTracks.toString(),
                "ai_detections" to sample.aiDetections.toString(),
                "unclassified_motion" to sample.unclassifiedMotion.toString()
            )
        )
    }

    /**
     * Record the tracks produced by one applied AI frame. [elapsedMs] is the tracker
     * frame time (elapsed realtime), so confirmation timing matches tracker events.
     */
    @Synchronized
    fun recordTracks(tracks: List<TrackedObject>, elapsedMs: Long) {
        writeTrackRows(tracks, elapsedMs, projected = false)
    }

    /**
     * Record the predicted boxes shown on screen at [elapsedMs] between AI frames.
     * These are projection snapshots, not new observations: observed=false,
     * predicted=true.
     */
    @Synchronized
    fun recordProjection(tracks: List<TrackedObject>, elapsedMs: Long) {
        writeTrackRows(tracks, elapsedMs, projected = true)
    }

    private fun writeTrackRows(tracks: List<TrackedObject>, elapsedMs: Long, projected: Boolean) {
        if (writer == null || tracks.isEmpty()) return
        val nowWall = wallClock()
        val nowElapsed = elapsedClock()
        val timestamp = isoUtc(nowWall - (nowElapsed - elapsedMs).coerceAtLeast(0L))
        val recordType = if (projected) "projection" else "track"
        for (t in tracks) {
            val left = t.centerX - t.widthNorm * 0.5f
            val top = t.centerY - t.heightNorm * 0.5f
            val right = t.centerX + t.widthNorm * 0.5f
            val bottom = t.centerY + t.heightNorm * 0.5f
            writeValuesLocked(
                linkedMapOf(
                    "record_type" to recordType,
                    "timestamp_utc" to timestamp,
                    "elapsed_ms" to elapsedMs.toString(),
                    "session_id" to currentSessionId,
                    "mode" to mode.name,
                    "zoom" to fmt(zoom, 2),
                    "track_id" to t.id.toString(),
                    "track_status" to t.status.name,
                    "observed" to (!projected && t.isObserved).toString(),
                    "predicted" to (projected || t.isPredicted).toString(),
                    "raw_class_id" to (t.rawClassId?.toString() ?: ""),
                    "raw_class" to (t.rawLabel ?: ""),
                    "raw_confidence" to fmt(t.rawConfidence, 3),
                    "stable_class" to (t.label ?: ""),
                    "class_stable" to t.classStable.toString(),
                    "class_agreement" to fmt(t.classAgreement, 2),
                    "track_confidence" to fmt(t.confidence, 3),
                    "left" to fmt(left, 5),
                    "top" to fmt(top, 5),
                    "right" to fmt(right, 5),
                    "bottom" to fmt(bottom, 5),
                    "center_x" to fmt(t.centerX, 5),
                    "center_y" to fmt(t.centerY, 5),
                    "width" to fmt(t.widthNorm, 5),
                    "height" to fmt(t.heightNorm, 5),
                    "age_ms" to t.ageMs.toString(),
                    "observation_count" to t.observationCount.toString(),
                    "missed_count" to t.missedObservations.toString(),
                    "direction_deg" to (t.directionDegrees?.let { fmt(it, 1) } ?: ""),
                    "camera_stale" to t.cameraStale.toString()
                )
            )
        }
    }

    /**
     * Combine all stored session files into one report CSV. Returns the report file, or
     * null when no session data exists or the report could not be written.
     */
    @Synchronized
    fun exportReport(): File? {
        flushLocked()
        val sessions = sessionFiles()
        if (sessions.isEmpty()) return null
        var report: File? = null
        return try {
            directory.mkdirs()
            val stamp = FILE_STAMP_FORMAT.format(Instant.ofEpochMilli(wallClock()))
            val outFile = File(directory, "field_test_report_$stamp.csv")
            report = outFile
            outFile.bufferedWriter().use { out ->
                out.write(FieldTestCsv.header())
                out.newLine()
                for (file in sessions) {
                    var firstLine = true
                    file.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            if (firstLine) {
                                firstLine = false
                                continue
                            }
                            if (line.isNotBlank()) {
                                out.write(line)
                                out.newLine()
                            }
                        }
                    }
                }
            }
            outFile
        } catch (_: Exception) {
            try {
                report?.delete()
            } catch (_: Exception) {
            }
            null
        }
    }

    private fun writeEventLocked(type: String, detail: String, trackId: Long?, elapsedMs: Long) {
        val nowWall = wallClock()
        val nowElapsed = elapsedClock()
        val wallMs = nowWall - (nowElapsed - elapsedMs).coerceAtLeast(0L)
        writeValuesLocked(
            linkedMapOf(
                "record_type" to "event",
                "timestamp_utc" to isoUtc(wallMs),
                "elapsed_ms" to elapsedMs.toString(),
                "session_id" to currentSessionId,
                "mode" to mode.name,
                "zoom" to fmt(zoom, 2),
                "event" to type,
                "event_detail" to detail,
                "track_id" to (trackId?.toString() ?: "")
            )
        )
    }

    private fun writeValuesLocked(values: Map<String, String>) {
        val w = writer ?: return
        try {
            w.write(FieldTestCsv.row(values))
            w.newLine()
            // Field evidence must survive a crash or an export mid-session: flush each row.
            w.flush()
        } catch (_: Exception) {
            // Field logging must never crash the camera or tracking pipeline.
            try {
                w.close()
            } catch (_: Exception) {
            }
            writer = null
            currentSessionId = ""
        }
    }

    private fun flushLocked() {
        val w = writer ?: return
        try {
            w.flush()
        } catch (_: Exception) {
        }
    }

    private fun sessionFiles(): List<File> {
        val files = directory.listFiles { file ->
            file.isFile && file.name.startsWith(SESSION_PREFIX) && file.name.endsWith(".csv")
        } ?: return emptyList()
        return files.sortedBy { it.name }
    }

    private fun uniqueSessionId(nowWall: Long): String {
        val base = FILE_STAMP_FORMAT.format(Instant.ofEpochMilli(nowWall))
        var candidate = base
        var suffix = 2
        while (File(directory, "$SESSION_PREFIX$candidate.csv").exists()) {
            candidate = "${base}_$suffix"
            suffix++
        }
        return candidate
    }

    private fun pruneOldSessions(keepFile: File) {
        val sessions = sessionFiles()
        if (sessions.size <= MAX_SESSIONS) return
        val keep = sessions.takeLast(MAX_SESSIONS).toMutableSet()
        keep.add(keepFile)
        for (file in sessions) {
            if (file !in keep) {
                try {
                    file.delete()
                } catch (_: Exception) {
                }
            }
        }
    }

    companion object {
        const val DIRECTORY_NAME = "field_tests"
        const val MAX_SESSIONS = 20
        private const val SESSION_PREFIX = "session_"
        private val FILE_STAMP_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US).withZone(ZoneOffset.UTC)

        private fun isoUtc(wallMs: Long): String =
            DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(wallMs))

        private fun fmt(value: Float, decimals: Int): String =
            if (value.isFinite()) String.format(Locale.US, "%.${decimals}f", value) else ""
    }
}
