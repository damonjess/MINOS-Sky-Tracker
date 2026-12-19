package com.example.minosskytracker

import com.example.minosskytracker.field.FieldSample
import com.example.minosskytracker.field.FieldTestCsv
import com.example.minosskytracker.field.FieldTestLogger
import com.example.minosskytracker.sky.ObservationMode
import com.example.minosskytracker.tracking.ObjectTrackingEngine
import com.example.minosskytracker.tracking.TrackDetection
import com.example.minosskytracker.tracking.TrackingEvent
import com.example.minosskytracker.tracking.TrackingEventType
import com.example.minosskytracker.tracking.TrackingFrameResult
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Phase 2E synthetic tests for the local field-test CSV logger and tracker event
 * stream. These tests run on the JVM with synthetic detections. They are NOT physical
 * outdoor observations.
 */
class Phase2EFieldLoggingTest {

    private lateinit var dir: File
    private var wallMs = 1_800_000_000_000L
    private var elapsedMs = 10_000L

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("minos-field-test").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun logger(deviceInfo: String = "TestDevice; Android 16") = FieldTestLogger(
        directory = dir,
        deviceInfo = deviceInfo,
        wallClock = { wallMs },
        elapsedClock = { elapsedMs }
    )

    private fun sample(elapsed: Long = elapsedMs) = FieldSample(
        elapsedMs = elapsed,
        aiInferMs = 121.4f,
        aiDecodeMs = 46.2f,
        aiPrepMs = 44.9f,
        aiLatencyMs = 87L,
        aiFps = 2.8f,
        aiIntervalMs = 350L,
        motionFps = 10.4f,
        avgProcessMs = 24.6f,
        pssKb = 236500L,
        cameraConfidence = 0.82f,
        globalMotionConfidence = 0.77f,
        lowConfidence = false,
        imageReliable = true,
        activeTracks = 2,
        confirmedTargets = 2,
        tentativeTracks = 1,
        coastingTracks = 1,
        lostTracks = 0,
        aiDetections = 3,
        unclassifiedMotion = 1
    )

    @Test
    fun sessionLogRecordsSampleTimingsModeZoomAndCameraConfidence() {
        val log = logger()
        val sessionId = log.startSession()
        assertEquals("20270115_080000", sessionId)
        log.setMode(ObservationMode.SKY)
        log.setZoom(1.25f)
        elapsedMs += 1000L
        wallMs += 1000L
        log.recordSample(sample())

        val file = File(dir, "session_$sessionId.csv")
        assertTrue(file.isFile)
        val lines = file.readLines()
        val header = splitCsv(lines.first())
        assertEquals(FieldTestCsv.columns, header)
        assertEquals(FieldTestCsv.header(), lines.first())
        val rows = lines.drop(1).map { splitCsv(it) }
        assertTrue(rows.all { it.size == header.size })

        val events = rows.filter { field(header, it, "record_type") == "event" }
            .map { field(header, it, "event") }
        assertEquals(listOf("session_start", "mode_change", "zoom_change"), events)

        val row = rows.single { field(header, it, "record_type") == "sample" }
        assertEquals(sessionId, field(header, row, "session_id"))
        assertEquals("SKY", field(header, row, "mode"))
        assertEquals("1.25", field(header, row, "zoom"))
        assertEquals("121.4", field(header, row, "ai_infer_ms"))
        assertEquals("46.2", field(header, row, "ai_decode_ms"))
        assertEquals("44.9", field(header, row, "ai_prep_ms"))
        assertEquals("87", field(header, row, "ai_latency_ms"))
        assertEquals("2.80", field(header, row, "ai_fps"))
        assertEquals("350", field(header, row, "ai_interval_ms"))
        assertEquals("10.4", field(header, row, "motion_fps"))
        assertEquals("24.6", field(header, row, "avg_process_ms"))
        assertEquals("236500", field(header, row, "pss_kb"))
        assertEquals("0.820", field(header, row, "camera_confidence"))
        assertEquals("0.770", field(header, row, "global_motion_confidence"))
        assertEquals("false", field(header, row, "low_confidence"))
        assertEquals("true", field(header, row, "image_reliable"))
        assertEquals("2", field(header, row, "active_tracks"))
        assertEquals("2", field(header, row, "confirmed_targets"))
        assertEquals("1", field(header, row, "tentative_tracks"))
        assertEquals("1", field(header, row, "coasting_tracks"))
        assertEquals("0", field(header, row, "lost_tracks"))
        assertEquals("3", field(header, row, "ai_detections"))
        assertEquals("1", field(header, row, "unclassified_motion"))
        assertTrue(field(header, row, "timestamp_utc").endsWith("Z"))
        assertEquals(elapsedMs.toString(), field(header, row, "elapsed_ms"))

        log.stopSession("test_end")
        assertTrue(file.readText().contains(",session_end,"))
        assertFalse(log.isSessionActive())
    }

    @Test
    fun trackRowsAndTrackerEventsContainClassificationBoxAndState() {
        val log = logger()
        val sessionId = log.startSession()
        log.setMode(ObservationMode.SKY)
        val received = ArrayList<TrackingEvent>()
        val engine = ObjectTrackingEngine(
            onEvent = { event ->
                received.add(event)
                log.onTrackingEvent(event)
            }
        ).apply { setObservationMode(ObservationMode.SKY) }

        var t = 1000L
        elapsedMs = t
        wallMs = 1_800_000_000_000L
        var last: TrackingFrameResult? = null
        for (i in 0 until 3) {
            t = 1000L + i * 250L
            elapsedMs = t
            wallMs = 1_800_000_000_000L + (t - 1000L)
            last = engine.update(
                listOf(
                    TrackDetection(
                        centerX = 0.50f + i * 0.01f,
                        centerY = 0.50f,
                        widthNorm = 0.02f,
                        heightNorm = 0.02f,
                        confidence = 0.36f,
                        classId = 14,
                        label = "BIRD"
                    )
                ),
                t,
                frameAspect = 0.75f
            )
            log.recordTracks(last.tracks, t)
        }
        // One missed AI frame produces a predicted (coasting) track row.
        t += 250L
        elapsedMs = t
        wallMs += 250L
        last = engine.update(emptyList(), t, 0.75f)
        log.recordTracks(last.tracks, t)

        assertTrue(received.any { it.type == TrackingEventType.CREATED })
        assertTrue(received.any { it.type == TrackingEventType.CONFIRMED })
        assertTrue(received.any { it.type == TrackingEventType.COASTING })

        val file = File(dir, "session_$sessionId.csv")
        val lines = file.readLines()
        val header = splitCsv(lines.first())
        val rows = lines.drop(1).map { splitCsv(it) }
        assertTrue(rows.all { it.size == header.size })

        val trackRows = rows.filter { field(header, it, "record_type") == "track" }
        assertEquals(4, trackRows.size)
        val observedRow = trackRows.first { field(header, it, "observed") == "true" }
        assertEquals("1", field(header, observedRow, "track_id"))
        assertEquals("CONFIRMED", field(header, observedRow, "track_status"))
        assertEquals("false", field(header, observedRow, "predicted"))
        assertEquals("14", field(header, observedRow, "raw_class_id"))
        assertEquals("BIRD", field(header, observedRow, "raw_class"))
        assertEquals("0.360", field(header, observedRow, "raw_confidence"))
        assertEquals("BIRD", field(header, observedRow, "stable_class"))
        assertEquals("true", field(header, observedRow, "class_stable"))
        assertEquals("SKY", field(header, observedRow, "mode"))
        assertEquals("0.52000", field(header, observedRow, "center_x"))
        assertEquals("0.50000", field(header, observedRow, "center_y"))
        assertEquals("0.51000", field(header, observedRow, "left"))
        assertEquals("0.53000", field(header, observedRow, "right"))

        val predictedRow = trackRows.single { field(header, it, "predicted") == "true" }
        assertEquals("COASTING", field(header, predictedRow, "track_status"))
        assertEquals("false", field(header, predictedRow, "observed"))
        assertEquals("false", field(header, predictedRow, "camera_stale"))

        val eventRows = rows.filter { field(header, it, "record_type") == "event" }
        val confirmed = eventRows.single { field(header, it, "event") == "confirmed" }
        assertEquals("1", field(header, confirmed, "track_id"))
        assertTrue(field(header, confirmed, "event_detail").contains("observations=3"))
        val coasting = eventRows.single { field(header, it, "event") == "coasting" }
        assertEquals("1", field(header, coasting, "track_id"))
        assertTrue(field(header, coasting, "event_detail").contains("missed=1"))
    }

    @Test
    fun projectionRowsCapturePredictedOnScreenBoxesBetweenAiFrames() {
        val log = logger()
        val sessionId = log.startSession()
        log.setMode(ObservationMode.SKY)
        val engine = ObjectTrackingEngine().apply { setObservationMode(ObservationMode.SKY) }
        var t = 1000L
        for (i in 0 until 3) {
            t = 1000L + i * 250L
            elapsedMs = t
            wallMs = 1_800_000_000_000L + (t - 1000L)
            val updated = engine.update(
                listOf(TrackDetection(0.30f + i * 0.02f, 0.50f, 0.03f, 0.03f, 0.40f, 14, "BIRD")),
                t,
                frameAspect = 0.75f
            )
            log.recordTracks(updated.tracks, t)
        }
        val projectedAt = t + 500L
        elapsedMs = projectedAt
        wallMs += 500L
        val projected = engine.predictOnly(projectedAt)
        assertEquals(1, projected.tracks.size)
        log.recordProjection(projected.tracks, projectedAt)

        val file = File(dir, "session_$sessionId.csv")
        val lines = file.readLines()
        val header = splitCsv(lines.first())
        val rows = lines.drop(1).map { splitCsv(it) }
        assertTrue(rows.all { it.size == header.size })

        val trackRows = rows.filter { field(header, it, "record_type") == "track" }
        val projectionRows = rows.filter { field(header, it, "record_type") == "projection" }
        assertEquals(3, trackRows.size)
        assertEquals(1, projectionRows.size)
        assertEquals("true", field(header, trackRows.last(), "observed"))
        assertEquals("false", field(header, trackRows.last(), "predicted"))

        val row = projectionRows.single()
        assertEquals("1", field(header, row, "track_id"))
        assertEquals("CONFIRMED", field(header, row, "track_status"))
        assertEquals("false", field(header, row, "observed"))
        assertEquals("true", field(header, row, "predicted"))
        assertEquals("SKY", field(header, row, "mode"))
        assertEquals("BIRD", field(header, row, "stable_class"))
        assertEquals(projectedAt.toString(), field(header, row, "elapsed_ms"))
        val projectedCenterX = field(header, row, "center_x").toFloat()
        assertTrue("predicted x should be ahead of the last observation", projectedCenterX > 0.34f)
    }

    @Test
    fun trackerEmitsReacquireExpiryLockAndCameraMovementEvents() {
        val events = ArrayList<TrackingEvent>()
        val engine = ObjectTrackingEngine(onEvent = { events.add(it) })
        var t = 1000L
        for (i in 0 until 3) {
            t = 1000L + i * 250L
            engine.update(
                listOf(TrackDetection(0.30f + i * 0.02f, 0.50f, 0.03f, 0.03f, 0.40f, 2, "CAR")),
                t,
                frameAspect = 0.75f
            )
        }
        val confirmed = events.first { it.type == TrackingEventType.CONFIRMED }
        assertEquals(1L, confirmed.trackId)
        assertNotNull(engine.requestTargetLock(reticleRadiusNorm = 1f))
        assertTrue(events.any { it.type == TrackingEventType.LOCK_ACQUIRED })

        t += 250L
        engine.update(emptyList(), t, 0.75f)
        assertTrue(events.any { it.type == TrackingEventType.COASTING && it.trackId == 1L })

        t += 250L
        engine.update(
            listOf(TrackDetection(0.34f, 0.50f, 0.03f, 0.03f, 0.42f, 2, "CAR")),
            t,
            frameAspect = 0.75f
        )
        assertTrue(events.any { it.type == TrackingEventType.REACQUIRED && it.trackId == 1L })

        val significant = engine.onCameraMotion(0.04f, 0f, 0.75f, 0.9f, true, false, t + 50L)
        assertTrue(significant.significant)
        assertTrue(events.any { it.type == TrackingEventType.CAMERA_MOTION_SIGNIFICANT })

        engine.onCameraMotion(0f, 0f, 0.75f, 0.9f, true, false, t + 100L)
        assertTrue(events.any { it.type == TrackingEventType.CAMERA_MOTION_SETTLED })

        engine.update(emptyList(), t + 4000L, 0.75f)
        assertTrue(events.any { it.type == TrackingEventType.EXPIRED && it.trackId == 1L })
        assertTrue(events.any { it.type == TrackingEventType.LOCK_LOST && it.trackId == 1L })
    }

    @Test
    fun exportReportCombinesSessionsAndEscapesCsvFields() {
        val log = logger()
        log.startSession("first, \"marked\"")
        elapsedMs += 1000L
        wallMs += 1000L
        log.recordEvent("marker", "session one")
        log.stopSession("end_one")

        elapsedMs += 1000L
        wallMs += 1000L
        log.startSession("second")
        log.recordEvent("marker", "session two")
        log.stopSession("end_two")

        val report = log.exportReport()
        assertNotNull(report)
        assertTrue(report!!.name.startsWith("field_test_report_"))
        val lines = report.readLines()
        val header = splitCsv(lines.first())
        assertEquals(FieldTestCsv.columns, header)
        assertEquals(1, lines.count { it.startsWith("record_type,") })
        assertTrue(lines.any { it.contains("session_start") && it.contains("\"first, \"\"marked\"\"\"") })
        assertTrue(lines.any { it.contains("session_start") && it.contains(",second,") })
        assertTrue(lines.any { it.contains("end_one") })
        assertTrue(lines.any { it.contains("end_two") })
        lines.drop(1).forEach { assertEquals(header.size, splitCsv(it).size) }
    }

    @Test
    fun exportReturnsNullWithoutSessionsAndOldSessionsArePruned() {
        val log = logger()
        assertNull(log.exportReport())
        log.recordSample(sample())
        assertNull(log.exportReport())

        val created = FieldTestLogger.MAX_SESSIONS + 3
        for (i in 0 until created) {
            wallMs += 1000L
            elapsedMs += 1000L
            log.startSession("session $i")
            log.stopSession("end")
        }
        assertEquals(FieldTestLogger.MAX_SESSIONS, log.sessionCount())
        val report = log.exportReport()
        assertNotNull(report)
        val startRows = report!!.readLines().count { it.contains(",session_start,") }
        assertEquals(FieldTestLogger.MAX_SESSIONS, startRows)
    }

    @Test
    fun loggerDoesNotThrowWhenStorageIsUnavailable() {
        val blocker = File(dir, "not_a_directory")
        assertTrue(blocker.createNewFile() || blocker.exists())
        val log = FieldTestLogger(
            directory = File(blocker, "field_tests"),
            deviceInfo = "Test",
            wallClock = { wallMs },
            elapsedClock = { elapsedMs }
        )
        assertNull(log.startSession("blocked"))
        log.recordEvent("marker", "ignored")
        log.recordSample(sample())
        assertNull(log.exportReport())
        log.setMode(ObservationMode.SKY)
        log.setZoom(2f)
        log.stopSession()
        log.close()
        assertFalse(log.isSessionActive())
        assertEquals(0, log.sessionCount())
    }

    @Test
    fun fieldTestCsvEscapesSpecialCharacters() {
        assertEquals("plain", FieldTestCsv.escape("plain"))
        assertEquals("\"a,b\"", FieldTestCsv.escape("a,b"))
        assertEquals("\"say \"\"hi\"\"\"", FieldTestCsv.escape("say \"hi\""))
        assertEquals("\"line1\nline2\"", FieldTestCsv.escape("line1\nline2"))
    }

    private fun field(header: List<String>, row: List<String>, name: String): String =
        row[header.indexOf(name)]

    private fun splitCsv(line: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < line.length && line[i + 1] == '"') {
                        sb.append('"')
                        i++
                    } else {
                        quoted = false
                    }
                } else {
                    sb.append(c)
                }
            } else {
                when (c) {
                    ',' -> {
                        out.add(sb.toString())
                        sb.setLength(0)
                    }
                    '"' -> quoted = true
                    else -> sb.append(c)
                }
            }
            i++
        }
        out.add(sb.toString())
        return out
    }
}
