package com.example.minosskytracker.tracking

import com.example.minosskytracker.sky.ObservationMode
import com.example.minosskytracker.sky.SkyDuplicatePolicy
import com.example.minosskytracker.sky.SkyObservationPolicy
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Persistent multi-object tracker. In Phase 2C it tracks on-device AI object detections;
 * Phase 2A motion detections can still be passed for diagnostic tracking/tests.
 *
 * Per processed frame:
 *  1. Expire tracks that are already past the expiry timeout.
 *  2. Predict every live track to the frame time with its [KalmanTracker].
 *  3. Build an association cost matrix using predicted-centre distance, bounding-box
 *     overlap (IoU) and movement-direction consistency, with distance gates.
 *  4. Solve the assignment optimally with the Hungarian algorithm.
 *  5. Update matched tracks (Kalman correction, size smoothing, trail, confidence) and
 *     move missed tracks CONFIRMED -> COASTING -> LOST -> EXPIRED by elapsed time.
 *  6. Start TENTATIVE tracks for unmatched detections (limited per frame).
 *  7. Confirm TENTATIVE tracks after [TrackingConfig.confirmHits] observations inside
 *     [TrackingConfig.confirmWindowFrames] frames; never show them before that.
 *  8. Release the target lock if the selected track reaches LOST or expires.
 *
 * All public methods are synchronized: the analyzer thread calls [update] while the UI
 * thread calls [requestTargetLock] and [releaseTarget]. Snapshots returned to the UI
 * are immutable copies; the internal track objects are updated in place.
 */
class ObjectTrackingEngine(
    private val config: TrackingConfig = TrackingConfig(),
    private val log: (String) -> Unit = {},
    private val onEvent: (TrackingEvent) -> Unit = {}
) {

    private data class ClassObservation(
        val classId: Int,
        val label: String,
        val confidence: Float
    )

    private data class CameraShiftSample(
        val timestampMs: Long,
        val dxNorm: Float,
        val dyNorm: Float
    )

    private class Track(
        val id: Long,
        var status: TrackStatus,
        val firstSeenMs: Long,
        var lastObservationMs: Long,
        var observationCount: Int,
        var missedObservations: Int,
        var consecutiveMissed: Int,
        var framesTracked: Int,
        var confidence: Float,
        var classId: Int?,
        var label: String?,
        var widthNorm: Float,
        var heightNorm: Float,
        var lastObservedCenterX: Float,
        var lastObservedCenterY: Float,
        var lastObservedWidthNorm: Float,
        var lastObservedHeightNorm: Float,
        /** First observation position, translated with camera compensation. */
        var originX: Float,
        var originY: Float,
        /** Largest frame-height distance from the origin seen so far. */
        var maxDisplacementNorm: Float,
        var previousCenterX: Float,
        var previousCenterY: Float,
        val kalman: KalmanTracker,
        val trail: ArrayDeque<TrackPoint>,
        val aiOrigin: Boolean = false,
        val classHistory: ArrayDeque<ClassObservation> = ArrayDeque(),
        var stableClassConfidence: Float = 0f,
        var rawClassId: Int? = null,
        var rawLabel: String? = null,
        var rawConfidence: Float = 0f,
        var classAgreement: Float = 0f,
        var cameraStale: Boolean = false
    )

    private val tracks = ArrayList<Track>()
    private val cameraShiftSamples = ArrayDeque<CameraShiftSample>()
    private var cameraMotionActive = false
    private var nextTrackId = 1L
    private var selectedTrackId: Long? = null
    private var frameAspect = 0.75f
    private var lastUpdateMs = Long.MIN_VALUE
    @Volatile
    private var observationMode: ObservationMode = ObservationMode.GENERAL

    // Reusable assignment buffers (max tracks 24 + max detections 24 = 48).
    private val costMatrix = Array(MAX_ASSIGNMENT) { DoubleArray(MAX_ASSIGNMENT) }
    private val hungarianU = DoubleArray(MAX_ASSIGNMENT + 1)
    private val hungarianV = DoubleArray(MAX_ASSIGNMENT + 1)
    private val hungarianP = IntArray(MAX_ASSIGNMENT + 1)
    private val hungarianWay = IntArray(MAX_ASSIGNMENT + 1)
    private val hungarianMinv = DoubleArray(MAX_ASSIGNMENT + 1)
    private val hungarianUsed = BooleanArray(MAX_ASSIGNMENT + 1)
    private val assignment = IntArray(MAX_ASSIGNMENT)
    private val trackMatch = IntArray(MAX_TRACKS)
    private val detectionMatched = BooleanArray(MAX_DETECTIONS)
    private val claimedDetections = BooleanArray(MAX_DETECTIONS)

    /** Select the tracking profile. Tracks and IDs are kept across a mode switch. */
    @Synchronized
    fun setObservationMode(mode: ObservationMode) {
        observationMode = mode
    }

    @Synchronized
    fun observationMode(): ObservationMode = observationMode

    /**
     * Process one analysed frame.
     *
     * @param detections AI or motion detections (normalised coordinates).
     * @param nowMs monotonic elapsed-realtime timestamp for this frame.
     * @param frameAspect upright analysis frame width / height.
     */
    @Synchronized
    fun update(
        detections: List<TrackObservation>,
        nowMs: Long,
        frameAspect: Float
    ): TrackingFrameResult {
        this.frameAspect = if (frameAspect.isFinite() && frameAspect > 0f) {
            frameAspect.coerceIn(0.2f, 5f)
        } else {
            DEFAULT_FRAME_ASPECT
        }

        val expiredIds = ArrayList<Long>(2)
        var lockLost: Long? = null

        // 1. Remove tracks that already passed the expiry timeout before this frame.
        if (tracks.isNotEmpty()) {
            val iterator = tracks.iterator()
            while (iterator.hasNext()) {
                val track = iterator.next()
                if (nowMs - track.lastObservationMs > config.expireMs) {
                    val wasTentative = track.status == TrackStatus.TENTATIVE
                    iterator.remove()
                    track.status = TrackStatus.EXPIRED
                    if (wasTentative) {
                        log(
                            String.format(
                                Locale.US,
                                "dropped-tentative id=%d reason=stale-before-frame nowMs=%d",
                                track.id,
                                nowMs
                            )
                        )
                        emit(
                            TrackingEventType.DROPPED_TENTATIVE,
                            nowMs,
                            track.id,
                            "reason=stale-before-frame"
                        )
                        continue
                    }
                    if (track.id == selectedTrackId) lockLost = track.id
                    expiredIds.add(track.id)
                    log(
                        String.format(
                            Locale.US,
                            "expired id=%d reason=stale-before-frame nowMs=%d",
                            track.id,
                            nowMs
                        )
                    )
                    emit(
                        TrackingEventType.EXPIRED,
                        nowMs,
                        track.id,
                        "reason=stale-before-frame"
                    )
                }
            }
        }

        // 2. Predict all live tracks to this frame time.
        val dtSeconds = if (lastUpdateMs == Long.MIN_VALUE) {
            0f
        } else {
            (nowMs - lastUpdateMs).coerceIn(0L, MAX_PREDICT_GAP_MS) / 1000f
        }
        for (track in tracks) {
            track.previousCenterX = track.kalman.x
            track.previousCenterY = track.kalman.y
            if (dtSeconds > 0f) track.kalman.predict(dtSeconds)
            track.framesTracked++
        }

        val detectionCount = min(detections.size, MAX_DETECTIONS)
        val trackCount = tracks.size
        for (i in 0 until trackCount) trackMatch[i] = -1
        for (j in 0 until detectionCount) detectionMatched[j] = false

        // 3. Build the gated association cost matrix and 4. solve it optimally.
        if (trackCount > 0 && detectionCount > 0) {
            val size = trackCount + detectionCount
            val unmatchedCost = (config.maxAssociationCost + 0.05f).toDouble()
            val maxCost = config.maxAssociationCost
            for (i in 0 until size) {
                val row = costMatrix[i]
                for (j in 0 until size) {
                    row[j] = when {
                        i < trackCount && j < detectionCount -> {
                            if (detections[j].confidence < config.minDetectionConfidence) {
                                DISALLOWED_COST
                            } else {
                                val cost = associationCost(tracks[i], detections[j], nowMs)
                                if (cost <= maxCost) cost.toDouble() else DISALLOWED_COST
                            }
                        }
                        i < trackCount || j < detectionCount -> unmatchedCost
                        else -> 0.0
                    }
                }
            }
            solveAssignment(size)
            val validCostLimit = DISALLOWED_COST * 0.5
            for (i in 0 until trackCount) {
                val col = assignment[i]
                if (col in 0 until detectionCount && costMatrix[i][col] < validCostLimit) {
                    trackMatch[i] = col
                    detectionMatched[col] = true
                }
            }
        }

        // 5. Update matched tracks and advance missed tracks.
        for (i in 0 until trackCount) {
            val track = tracks[i]
            val match = trackMatch[i]
            if (match >= 0) {
                applyObservation(track, detections[match], nowMs)
            } else {
                applyMiss(track, nowMs)
            }
        }

        // Confirmation windows and coasting / expiry timeouts.
        val iterator = tracks.iterator()
        while (iterator.hasNext()) {
            val track = iterator.next()
            val elapsed = nowMs - track.lastObservationMs
            when (track.status) {
                TrackStatus.TENTATIVE -> {
                    // Sky mode rejects static AI clutter: the track must show real motion
                    // before it can confirm. A stationary candidate stays tentative until
                    // the stationary timeout, so a slow target can still confirm later.
                    val skyAi = observationMode == ObservationMode.SKY && track.aiOrigin
                    val hitsMet = track.observationCount >= config.confirmHits
                    val confirmNow = if (skyAi) {
                        hitsMet &&
                            track.consecutiveMissed <= config.maxTentativeMisses &&
                            track.maxDisplacementNorm >= config.skyMinTrackMotionNorm
                    } else {
                        hitsMet && track.framesTracked <= config.confirmWindowFrames
                    }
                    val stationaryTimeout = skyAi &&
                        hitsMet &&
                        nowMs - track.firstSeenMs >= config.skyStationaryDropMs
                    val windowExpired = if (skyAi) {
                        !hitsMet && track.framesTracked >= config.confirmWindowFrames
                    } else {
                        track.framesTracked >= config.confirmWindowFrames
                    }
                    if (confirmNow) {
                        track.status = TrackStatus.CONFIRMED
                        log(
                            String.format(
                                Locale.US,
                                "confirmed id=%d observations=%d frames=%d nowMs=%d",
                                track.id,
                                track.observationCount,
                                track.framesTracked,
                                nowMs
                            )
                        )
                        emit(
                            TrackingEventType.CONFIRMED,
                            nowMs,
                            track.id,
                            String.format(
                                Locale.US,
                                "observations=%d frames=%d",
                                track.observationCount,
                                track.framesTracked
                            )
                        )
                    } else if (stationaryTimeout) {
                        iterator.remove()
                        track.status = TrackStatus.EXPIRED
                        log(
                            String.format(
                                Locale.US,
                                "dropped-tentative id=%d reason=stationary observations=%d frames=%d nowMs=%d",
                                track.id,
                                track.observationCount,
                                track.framesTracked,
                                nowMs
                            )
                        )
                        emit(
                            TrackingEventType.DROPPED_TENTATIVE,
                            nowMs,
                            track.id,
                            String.format(
                                Locale.US,
                                "reason=stationary observations=%d frames=%d",
                                track.observationCount,
                                track.framesTracked
                            )
                        )
                    } else if (windowExpired ||
                        track.consecutiveMissed > config.maxTentativeMisses
                    ) {
                        iterator.remove()
                        track.status = TrackStatus.EXPIRED
                        log(
                            String.format(
                                Locale.US,
                                "dropped-tentative id=%d observations=%d frames=%d nowMs=%d",
                                track.id,
                                track.observationCount,
                                track.framesTracked,
                                nowMs
                            )
                        )
                        emit(
                            TrackingEventType.DROPPED_TENTATIVE,
                            nowMs,
                            track.id,
                            String.format(
                                Locale.US,
                                "observations=%d frames=%d",
                                track.observationCount,
                                track.framesTracked
                            )
                        )
                    }
                }

                TrackStatus.CONFIRMED -> Unit

                TrackStatus.COASTING -> {
                    if (elapsed > config.expireMs) {
                        iterator.remove()
                        track.status = TrackStatus.EXPIRED
                        expiredIds.add(track.id)
                        log(
                            String.format(
                                Locale.US,
                                "expired id=%d lastObservationMs=%d nowMs=%d",
                                track.id,
                                track.lastObservationMs,
                                nowMs
                            )
                        )
                        emit(
                            TrackingEventType.EXPIRED,
                            nowMs,
                            track.id,
                            "lastObservationMs=${track.lastObservationMs}"
                        )
                    } else if (elapsed > config.coastMaxMs) {
                        track.status = TrackStatus.LOST
                        track.confidence = (track.confidence * 0.5f).coerceAtLeast(MIN_CONFIDENCE)
                        log(
                            String.format(
                                Locale.US,
                                "lost id=%d elapsedMs=%d nowMs=%d",
                                track.id,
                                elapsed,
                                nowMs
                            )
                        )
                        emit(TrackingEventType.LOST, nowMs, track.id, "elapsedMs=$elapsed")
                    }
                }

                TrackStatus.LOST -> {
                    if (elapsed > config.expireMs) {
                        iterator.remove()
                        track.status = TrackStatus.EXPIRED
                        expiredIds.add(track.id)
                        log(
                            String.format(
                                Locale.US,
                                "expired id=%d lastObservationMs=%d nowMs=%d",
                                track.id,
                                track.lastObservationMs,
                                nowMs
                            )
                        )
                        emit(
                            TrackingEventType.EXPIRED,
                            nowMs,
                            track.id,
                            "lastObservationMs=${track.lastObservationMs}"
                        )
                    }
                }

                TrackStatus.EXPIRED -> iterator.remove()
            }
        }

        // 6. Start tentative tracks for unmatched detections, with strict limits so a
        // noisy frame cannot create dozens of targets.
        var tentativeCount = 0
        for (track in tracks) if (track.status == TrackStatus.TENTATIVE) tentativeCount++
        var createdThisFrame = 0
        val maxTracks = min(config.maxTracks, MAX_TRACKS)
        val maxTentative = min(config.maxTentativeTracks, maxTracks)
        for (j in 0 until detectionCount) claimedDetections[j] = detectionMatched[j]
        for (j in 0 until detectionCount) {
            if (detectionMatched[j]) continue
            if (createdThisFrame >= config.maxNewTracksPerFrame) break
            if (tentativeCount >= maxTentative) continue
            val det = detections[j]
            if (det.confidence < config.minDetectionConfidence) continue
            if (observationMode == ObservationMode.SKY) {
                var duplicate = false
                // Two boxes from one physical object in the same frame must not create
                // two track IDs, even when the second box is unmatched by the solver.
                for (k in 0 until detectionCount) {
                    if (k == j || !claimedDetections[k]) continue
                    val other = detections[k]
                    if (isSkyDuplicate(
                            det,
                            other.classId,
                            other.centerX,
                            other.centerY,
                            other.widthNorm,
                            other.heightNorm
                        )
                    ) {
                        duplicate = true
                        break
                    }
                }
                if (!duplicate) {
                    for (track in tracks) {
                        if (track.status == TrackStatus.EXPIRED ||
                            track.status == TrackStatus.LOST ||
                            track.cameraStale
                        ) continue
                        val trackClass = track.rawClassId ?: track.classId
                        if (isSkyDuplicate(
                                det,
                                trackClass,
                                track.kalman.x,
                                track.kalman.y,
                                track.widthNorm,
                                track.heightNorm
                            )
                        ) {
                            duplicate = true
                            break
                        }
                    }
                }
                if (duplicate) {
                    log(
                        String.format(
                            Locale.US,
                            "suppressed-duplicate class=%s cx=%.3f cy=%.3f nowMs=%d",
                            det.label ?: UNKNOWN_CLASS_LABEL,
                            det.centerX,
                            det.centerY,
                            nowMs
                        )
                    )
                    emit(
                        TrackingEventType.SUPPRESSED_DUPLICATE,
                        nowMs,
                        null,
                        String.format(
                            Locale.US,
                            "class=%s cx=%.3f cy=%.3f",
                            det.label ?: UNKNOWN_CLASS_LABEL,
                            det.centerX,
                            det.centerY
                        )
                    )
                    continue
                }
            }
            if (tracks.size >= maxTracks) {
                // Make room by dropping the oldest LOST track (never a visible or locked one).
                var oldestLostIndex = -1
                for (i in tracks.indices) {
                    val candidate = tracks[i]
                    if (candidate.status == TrackStatus.LOST && candidate.id != selectedTrackId) {
                        oldestLostIndex = i
                        break
                    }
                }
                if (oldestLostIndex < 0) break
                val evicted = tracks.removeAt(oldestLostIndex)
                evicted.status = TrackStatus.EXPIRED
                expiredIds.add(evicted.id)
                log(
                    String.format(
                        Locale.US,
                        "expired id=%d reason=evicted-for-new-track nowMs=%d",
                        evicted.id,
                        nowMs
                    )
                )
                emit(
                    TrackingEventType.EXPIRED,
                    nowMs,
                    evicted.id,
                    "reason=evicted-for-new-track"
                )
            }
            tracks.add(createTrack(det, nowMs))
            claimedDetections[j] = true
            tentativeCount++
            createdThisFrame++
        }

        // 7. Validate the target lock. COASTING keeps the lock; LOST or removal releases it.
        val selected = selectedTrackId
        if (selected != null) {
            val track = tracks.firstOrNull { it.id == selected }
            val lostNow = track == null ||
                track.status == TrackStatus.LOST ||
                track.status == TrackStatus.EXPIRED
            if (lostNow) {
                selectedTrackId = null
                if (lockLost == null) lockLost = selected
                log(
                    String.format(
                        Locale.US,
                        "lock-lost id=%d reason=%s nowMs=%d",
                        selected,
                        if (track == null) "removed" else "lost",
                        nowMs
                    )
                )
                emit(
                    TrackingEventType.LOCK_LOST,
                    nowMs,
                    selected,
                    "reason=${if (track == null) "removed" else "lost"}"
                )
            }
        }
        lastUpdateMs = nowMs

        // 8. Build immutable snapshots for the UI. Track IDs stay in ascending order.
        var confirmedTargets = 0
        var tentative = 0
        var coasting = 0
        var lost = 0
        val snapshots: List<TrackedObject> = if (tracks.isEmpty()) {
            emptyList()
        } else {
            val list = ArrayList<TrackedObject>(tracks.size)
            for (track in tracks) {
                when (track.status) {
                    TrackStatus.CONFIRMED -> confirmedTargets++
                    TrackStatus.COASTING -> {
                        confirmedTargets++
                        coasting++
                    }
                    TrackStatus.TENTATIVE -> tentative++
                    TrackStatus.LOST -> lost++
                    TrackStatus.EXPIRED -> Unit
                }
                list.add(snapshot(track, nowMs = nowMs))
            }
            list
        }

        return TrackingFrameResult(
            tracks = snapshots,
            confirmedTargetCount = confirmedTargets,
            tentativeCount = tentative,
            coastingCount = coasting,
            lostCount = lost,
            expiredTrackIds = if (expiredIds.isEmpty()) emptyList() else expiredIds,
            selectedTrackId = selectedTrackId,
            lockLostTrackId = lockLost
        )
    }

    /**
     * Project all live tracks to [nowMs] without changing observations, misses or statuses.
     * Used between AI inference frames so the UI shows smooth Kalman-predicted boxes.
     */
    @Synchronized
    fun predictOnly(nowMs: Long): TrackingFrameResult {
        if (tracks.isEmpty()) {
            return TrackingFrameResult(selectedTrackId = selectedTrackId)
        }
        val dtSeconds = if (lastUpdateMs == Long.MIN_VALUE) {
            0f
        } else {
            (nowMs - lastUpdateMs).coerceIn(0L, MAX_PREDICT_GAP_MS) / 1000f
        }
        // Project the age from the current clock, not from the last update time.
        val ageNowMs = nowMs
        var confirmedTargets = 0
        var tentative = 0
        var coasting = 0
        var lost = 0
        val list = ArrayList<TrackedObject>(tracks.size)
        for (track in tracks) {
            when (track.status) {
                TrackStatus.CONFIRMED -> confirmedTargets++
                TrackStatus.COASTING -> {
                    confirmedTargets++
                    coasting++
                }
                TrackStatus.TENTATIVE -> tentative++
                TrackStatus.LOST -> lost++
                TrackStatus.EXPIRED -> Unit
            }
            val projectedX = track.kalman.x + track.kalman.vx * dtSeconds
            val projectedY = track.kalman.y + track.kalman.vy * dtSeconds
            list.add(
                snapshot(
                    track,
                    centerX = projectedX,
                    centerY = projectedY,
                    previousX = track.kalman.x,
                    previousY = track.kalman.y,
                    nowMs = ageNowMs
                )
            )
        }
        return TrackingFrameResult(
            tracks = list,
            confirmedTargetCount = confirmedTargets,
            tentativeCount = tentative,
            coastingCount = coasting,
            lostCount = lost,
            selectedTrackId = selectedTrackId
        )
    }

    /**
     * Lock the confirmed track nearest to the centre reticle, if it lies inside the
     * reticle radius. Only CONFIRMED tracks (fresh observations, not predictions) with
     * enough confidence are suitable. Returns the existing selection if already locked.
     */
    @Synchronized
    fun requestTargetLock(reticleRadiusNorm: Float? = null): Long? {
        selectedTrackId?.let { return it }
        val aspect = frameAspect
        val lockRadius = if (reticleRadiusNorm != null && reticleRadiusNorm.isFinite() && reticleRadiusNorm > 0f) {
            reticleRadiusNorm.coerceIn(MIN_LOCK_RADIUS_NORM, 1f)
        } else {
            config.reticleRadiusNorm
        }
        var best: Track? = null
        var bestDistance = Float.MAX_VALUE
        for (track in tracks) {
            if (track.status != TrackStatus.CONFIRMED) continue
            if (track.consecutiveMissed != 0) continue
            if (track.cameraStale) continue
            if (track.confidence < config.minLockConfidence) continue
            val dx = (track.kalman.x - 0.5f) * aspect
            val dy = track.kalman.y - 0.5f
            val distance = hypot(dx, dy)
            if (distance > lockRadius) continue
            val better = best == null ||
                distance < bestDistance - 1e-6f ||
                (abs(distance - bestDistance) <= 1e-6f && track.confidence > best!!.confidence)
            if (better) {
                best = track
                bestDistance = distance
            }
        }
        val chosen = best ?: return null
        selectedTrackId = chosen.id
        log(String.format(Locale.US, "lock-acquired id=%d distance=%.3f", chosen.id, bestDistance))
        emit(
            TrackingEventType.LOCK_ACQUIRED,
            eventNowMs(),
            chosen.id,
            String.format(Locale.US, "distance=%.3f", bestDistance)
        )
        return chosen.id
    }

    /** Release the current target lock. Returns the released track ID, or null. */
    @Synchronized
    fun releaseTarget(): Long? {
        val id = selectedTrackId ?: return null
        selectedTrackId = null
        log(String.format(Locale.US, "lock-released id=%d", id))
        emit(TrackingEventType.LOCK_RELEASED, eventNowMs(), id)
        return id
    }

    /**
     * Clear all track state, for example when the camera stops or frames stop for a long
     * time. The track ID counter is NOT reset, so IDs stay unique for the whole session.
     * Returns the track ID that was locked before the reset, or null.
     */
    @Synchronized
    fun reset(): Long? {
        val released = selectedTrackId
        selectedTrackId = null
        val count = tracks.size
        tracks.clear()
        cameraShiftSamples.clear()
        cameraMotionActive = false
        lastUpdateMs = Long.MIN_VALUE
        if (released != null) {
            log(String.format(Locale.US, "lock-released id=%d reason=reset", released))
            emit(TrackingEventType.LOCK_RELEASED, eventNowMs(), released, "reason=reset")
        }
        if (count > 0) {
            log("reset cleared=$count")
            emit(
                TrackingEventType.TRACKS_RESET,
                eventNowMs(),
                null,
                "cleared=$count released=${released ?: -1L}"
            )
        }
        return released
    }

    /** Currently locked track ID, or null. */
    @Synchronized
    fun selectedTrackId(): Long? = selectedTrackId

    /**
     * Feed one camera-motion estimate measured from the low-resolution motion frame.
     *
     * [shiftXNorm] and [shiftYNorm] are scene content shifts in normalised frame
     * coordinates: positive x means content moved right in the new frame. Reliable small
     * shifts translate live tracks to keep their IDs aligned with the scene. A single big
     * shift or accumulated movement over [TrackingConfig.cameraMotionWindowMs] is
     * significant: old predictions become stale and are hidden until a fresh AI
     * observation confirms the track again. Excessive movement that cannot be measured
     * reliably clears the old tracks instead of guessing where they went.
     */
    @Synchronized
    fun onCameraMotion(
        shiftXNorm: Float,
        shiftYNorm: Float,
        frameAspect: Float,
        confidence: Float,
        reliable: Boolean,
        excessive: Boolean,
        nowMs: Long
    ): CameraMotionOutcome {
        if (tracks.isEmpty()) {
            cameraShiftSamples.clear()
            cameraMotionActive = false
            return CameraMotionOutcome()
        }
        val aspect = if (frameAspect.isFinite() && frameAspect > 0f) {
            frameAspect.coerceIn(0.2f, 5f)
        } else {
            this.frameAspect
        }
        if (!reliable || !shiftXNorm.isFinite() || !shiftYNorm.isFinite() ||
            confidence < config.cameraMotionMinConfidence
        ) {
            return CameraMotionOutcome()
        }
        if (excessive) {
            val released = selectedTrackId
            selectedTrackId = null
            val count = tracks.size
            tracks.clear()
            cameraShiftSamples.clear()
            cameraMotionActive = false
            log(
                String.format(
                    Locale.US,
                    "camera-motion reset tracks=%d released=%d nowMs=%d",
                    count,
                    released ?: -1L,
                    nowMs
                )
            )
            emit(
                TrackingEventType.CAMERA_MOTION_RESET,
                nowMs,
                null,
                "tracks=$count released=${released ?: -1L}"
            )
            if (released != null) {
                log(String.format(Locale.US, "lock-released id=%d reason=camera-motion", released))
                emit(TrackingEventType.LOCK_RELEASED, nowMs, released, "reason=camera-motion")
            }
            return CameraMotionOutcome(
                significant = true,
                tracksReset = true,
                releasedTrackId = released
            )
        }

        // Compensate every live track by this frame's reliable content shift.
        for (track in tracks) {
            track.kalman.translate(shiftXNorm, shiftYNorm)
            track.lastObservedCenterX += shiftXNorm
            track.lastObservedCenterY += shiftYNorm
            track.originX += shiftXNorm
            track.originY += shiftYNorm
            track.previousCenterX += shiftXNorm
            track.previousCenterY += shiftYNorm
        }

        val singleMag = hypot(shiftXNorm * aspect, shiftYNorm)
        if (singleMag < config.cameraMotionStopNorm) {
            // The camera stopped: old movement samples must not keep hiding fresh tracks.
            val wasActive = cameraMotionActive
            cameraMotionActive = false
            cameraShiftSamples.clear()
            if (wasActive) {
                log(String.format(Locale.US, "camera-motion settled nowMs=%d", nowMs))
                emit(TrackingEventType.CAMERA_MOTION_SETTLED, nowMs)
            }
            return CameraMotionOutcome()
        }

        while (cameraShiftSamples.isNotEmpty() &&
            nowMs - cameraShiftSamples.first().timestampMs > config.cameraMotionWindowMs
        ) {
            cameraShiftSamples.removeFirst()
        }
        cameraShiftSamples.addLast(CameraShiftSample(nowMs, shiftXNorm, shiftYNorm))
        var sumX = 0f
        var sumY = 0f
        for (sample in cameraShiftSamples) {
            sumX += sample.dxNorm
            sumY += sample.dyNorm
        }
        val accumMag = hypot(sumX * aspect, sumY)
        val significant = singleMag >= config.cameraMotionSingleNorm ||
            accumMag >= config.cameraMotionAccumNorm
        if (!significant) {
            if (cameraMotionActive) {
                cameraMotionActive = false
                cameraShiftSamples.clear()
                log(String.format(Locale.US, "camera-motion settled nowMs=%d", nowMs))
                emit(TrackingEventType.CAMERA_MOTION_SETTLED, nowMs)
            }
            return CameraMotionOutcome()
        }

        // This frame's shift is already applied above. The accumulated window may include
        // earlier reliable frames that were also applied, so no extra translation is done here.
        var staleCount = 0
        for (track in tracks) {
            track.kalman.resetVelocity()
            track.trail.clear()
            track.cameraStale = true
            staleCount++
        }
        if (!cameraMotionActive) {
            cameraMotionActive = true
            log(
                String.format(
                    Locale.US,
                    "camera-motion significant shift=(%.3f,%.3f) window=(%.3f,%.3f) confidence=%.2f staleTracks=%d nowMs=%d",
                    shiftXNorm,
                    shiftYNorm,
                    sumX,
                    sumY,
                    confidence,
                    staleCount,
                    nowMs
                )
            )
            emit(
                TrackingEventType.CAMERA_MOTION_SIGNIFICANT,
                nowMs,
                null,
                String.format(
                    Locale.US,
                    "shift=(%.3f,%.3f) window=(%.3f,%.3f) confidence=%.2f staleTracks=%d",
                    shiftXNorm,
                    shiftYNorm,
                    sumX,
                    sumY,
                    confidence,
                    staleCount
                )
            )
        }
        return CameraMotionOutcome(significant = true, compensated = true)
    }

    /** Update the per-track class history and choose a stable display label. */
    private fun observeClass(track: Track, det: TrackObservation) {
        val classId = det.classId ?: return
        val label = det.label?.takeIf { it.isNotBlank() } ?: UNKNOWN_CLASS_LABEL
        val confidence = det.confidence.coerceIn(0f, 1f)
        track.rawClassId = classId
        track.rawLabel = label
        track.rawConfidence = confidence

        val maxHistory = config.classHistorySize.coerceAtLeast(1)
        while (track.classHistory.size >= maxHistory) track.classHistory.removeFirst()
        track.classHistory.addLast(ClassObservation(classId, label, confidence))
        val historySize = track.classHistory.size

        // Trailing consecutive run of the newest predicted class.
        val trailingClass = track.classHistory.last().classId
        var trailingRun = 0
        var trailingConfSum = 0f
        for (i in track.classHistory.indices.reversed()) {
            val observation = track.classHistory[i]
            if (observation.classId != trailingClass) break
            trailingRun++
            trailingConfSum += observation.confidence
        }
        val trailingAvgConfidence = if (trailingRun > 0) trailingConfSum / trailingRun else 0f

        val establishHits = config.classEstablishObservations.coerceAtLeast(2)
        val switchHits = config.classSwitchObservations.coerceAtLeast(establishHits)
        var currentStable = track.classId
        when {
            currentStable == null -> {
                if (trailingRun >= establishHits &&
                    trailingAvgConfidence >= minStableConfidenceFor(trailingClass)
                ) {
                    track.classId = trailingClass
                    track.label = track.classHistory.last().label
                    track.stableClassConfidence = trailingAvgConfidence
                } else {
                    track.classId = null
                    track.label = null
                    track.stableClassConfidence = 0f
                }
            }

            trailingClass == currentStable -> {
                if (trailingAvgConfidence >= minStableConfidenceFor(currentStable)) {
                    track.stableClassConfidence = trailingAvgConfidence
                }
            }

            trailingRun >= switchHits &&
                trailingAvgConfidence >= minStableConfidenceFor(trailingClass) &&
                trailingAvgConfidence >= track.stableClassConfidence + config.classSwitchConfidenceMargin -> {
                track.classId = trailingClass
                track.label = track.classHistory.last().label
                track.stableClassConfidence = trailingAvgConfidence
                currentStable = trailingClass
            }
        }

        // If the recent observations disagree with each other, do not confidently keep
        // the old category: drop to UNKNOWN until a class is consistent again.
        var dominantCount = 0
        val activeClass = track.classId
        if (activeClass != null) {
            var activeCount = 0
            for (observation in track.classHistory) {
                if (observation.classId == activeClass) activeCount++
            }
            for (observation in track.classHistory) {
                var count = 0
                for (other in track.classHistory) {
                    if (other.classId == observation.classId) count++
                }
                if (count > dominantCount) dominantCount = count
            }
            val ratio = activeCount.toFloat() / historySize
            if (activeCount < config.classMinSupportObservations ||
                ratio < config.classMinSupportRatio
            ) {
                track.classId = null
                track.label = null
                track.stableClassConfidence = 0f
            }
        } else {
            for (observation in track.classHistory) {
                var count = 0
                for (other in track.classHistory) {
                    if (other.classId == observation.classId) count++
                }
                if (count > dominantCount) dominantCount = count
            }
        }
        track.classAgreement = if (historySize > 0) {
            val active = track.classId
            if (active != null) {
                var activeCount = 0
                for (observation in track.classHistory) {
                    if (observation.classId == active) activeCount++
                }
                activeCount.toFloat() / historySize
            } else {
                dominantCount.toFloat() / historySize
            }
        } else {
            0f
        }
    }

    private fun applyObservation(track: Track, det: TrackObservation, nowMs: Long) {
        val oldStatus = track.status
        val gapMs = nowMs - track.lastObservationMs
        val wasLost = oldStatus == TrackStatus.LOST
        val wasReacquired = oldStatus == TrackStatus.COASTING || oldStatus == TrackStatus.LOST

        track.kalman.update(det.centerX, det.centerY)
        val displacement = hypot(
            (track.kalman.x - track.originX) * frameAspect,
            track.kalman.y - track.originY
        )
        if (displacement > track.maxDisplacementNorm) {
            track.maxDisplacementNorm = displacement
        }
        val sizeAlpha = config.sizeSmoothingAlpha.coerceIn(0.05f, 1f)
        track.widthNorm = track.widthNorm * (1f - sizeAlpha) + det.widthNorm * sizeAlpha
        track.heightNorm = track.heightNorm * (1f - sizeAlpha) + det.heightNorm * sizeAlpha
        val confAlpha = config.confidenceSmoothingAlpha.coerceIn(0.05f, 1f)
        track.confidence = (track.confidence * (1f - confAlpha) + det.confidence * confAlpha)
            .coerceIn(MIN_CONFIDENCE, 1f)
        observeClass(track, det)
        track.cameraStale = false
        track.observationCount++
        track.consecutiveMissed = 0
        track.lastObservationMs = nowMs
        track.lastObservedCenterX = det.centerX
        track.lastObservedCenterY = det.centerY
        track.lastObservedWidthNorm = det.widthNorm
        track.lastObservedHeightNorm = det.heightNorm

        if (wasReacquired) {
            track.status = TrackStatus.CONFIRMED
            track.confidence = (track.confidence + 0.05f).coerceAtMost(1f)
            // Do not connect the trail across a long loss; only brief coasting keeps it.
            if (wasLost) track.trail.clear()
            log(
                String.format(
                    Locale.US,
                    "reacquired id=%d gapMs=%d observations=%d nowMs=%d",
                    track.id,
                    gapMs,
                    track.observationCount,
                    nowMs
                )
            )
            emit(
                TrackingEventType.REACQUIRED,
                nowMs,
                track.id,
                String.format(
                    Locale.US,
                    "gapMs=%d observations=%d",
                    gapMs,
                    track.observationCount
                )
            )
        }

        appendTrail(track)
    }

    private fun applyMiss(track: Track, nowMs: Long) {
        track.missedObservations++
        track.consecutiveMissed++
        track.confidence = (track.confidence * 0.93f).coerceAtLeast(MIN_CONFIDENCE)
        if (track.status == TrackStatus.CONFIRMED) {
            track.status = TrackStatus.COASTING
            log(
                String.format(
                    Locale.US,
                    "coasting id=%d missed=%d",
                    track.id,
                    track.consecutiveMissed
                )
            )
            emit(
                TrackingEventType.COASTING,
                nowMs,
                track.id,
                "missed=${track.consecutiveMissed}"
            )
        }
    }

    private fun appendTrail(track: Track) {
        val x = track.kalman.x
        val y = track.kalman.y
        val last = track.trail.lastOrNull()
        if (last != null && hypot(x - last.x, y - last.y) < config.trailMinStepNorm) return
        while (track.trail.size >= config.maxTrailPoints) track.trail.removeFirst()
        track.trail.addLast(TrackPoint(x, y))
    }

    /**
     * Cost of matching one track to one detection. Lower is better.
     * Returns [Float.POSITIVE_INFINITY] when the detection is outside the distance gate.
     */
    private fun associationCost(track: Track, det: TrackObservation, nowMs: Long): Float {
        val aspect = frameAspect
        // After camera movement, never hand an old ID to an object of a different
        // stable class just because it happens to be near the shifted position.
        if (track.cameraStale &&
            track.classId != null &&
            det.classId != null &&
            track.classId != det.classId
        ) {
            return Float.POSITIVE_INFINITY
        }

        val predictedX = track.kalman.x
        val predictedY = track.kalman.y
        val dx = (det.centerX - predictedX) * aspect
        val dy = det.centerY - predictedY
        val distance = hypot(dx, dy)

        val elapsedSec = (nowMs - track.lastObservationMs).coerceAtLeast(0L) / 1000f
        val trackSize = max(track.widthNorm * aspect, track.heightNorm)
        val gate = (config.baseGateNorm +
            config.sizeGateFactor * trackSize +
            config.gateGrowthPerSecond * elapsedSec)
            .coerceAtMost(config.maxGateNorm)
        if (distance > gate) return Float.POSITIVE_INFINITY

        val iou = boxIou(
            predictedX, predictedY, track.widthNorm, track.heightNorm,
            det.centerX, det.centerY, det.widthNorm, det.heightNorm
        )
        val distanceCost = (distance / gate).coerceIn(0f, 1f)
        val overlapCost = (1f - iou).coerceIn(0f, 1f)

        val velocityXPhys = track.kalman.vx * aspect
        val velocityYPhys = track.kalman.vy
        val speed = hypot(velocityXPhys, velocityYPhys)

        var cost = if (track.observationCount >= 2 && speed >= minDirectionSpeed()) {
            val moveX = (det.centerX - track.lastObservedCenterX) * aspect
            val moveY = det.centerY - track.lastObservedCenterY
            val moveDistance = hypot(moveX, moveY)
            val movementCost = if (moveDistance < MIN_DIRECTION_DISTANCE) {
                0.25f
            } else {
                val cos = ((moveX * velocityXPhys + moveY * velocityYPhys) /
                    (moveDistance * speed)).coerceIn(-1f, 1f)
                (1f - cos) * 0.5f
            }
            0.50f * distanceCost + 0.30f * overlapCost + 0.20f * movementCost
        } else {
            0.60f * distanceCost + 0.40f * overlapCost
        }

        // Prefer the same object class; a different class must be clearly better.
        if (track.classId != null && det.classId != null && track.classId != det.classId) {
            cost += config.classMismatchPenalty
        }
        // A LOST track must be clearly reacquired, not grabbed by unrelated motion.
        if (track.status == TrackStatus.LOST) cost += config.lostReacquirePenalty
        return cost
    }

    private fun boxIou(
        ax: Float, ay: Float, aw: Float, ah: Float,
        bx: Float, by: Float, bw: Float, bh: Float
    ): Float {
        val aLeft = ax - aw * 0.5f
        val aRight = ax + aw * 0.5f
        val aTop = ay - ah * 0.5f
        val aBottom = ay + ah * 0.5f
        val bLeft = bx - bw * 0.5f
        val bRight = bx + bw * 0.5f
        val bTop = by - bh * 0.5f
        val bBottom = by + bh * 0.5f
        val overlapW = min(aRight, bRight) - max(aLeft, bLeft)
        val overlapH = min(aBottom, bBottom) - max(aTop, bTop)
        if (overlapW <= 0f || overlapH <= 0f) return 0f
        val intersection = overlapW * overlapH
        val union = aw * ah + bw * bh - intersection
        return if (union <= 1e-9f) 0f else (intersection / union).coerceIn(0f, 1f)
    }

    private fun createTrack(det: TrackObservation, nowMs: Long): Track {
        val kalman = KalmanTracker(config.processNoise, config.measurementNoise)
        kalman.initialize(det.centerX, det.centerY)
        val trail = ArrayDeque<TrackPoint>(config.maxTrailPoints)
        trail.addLast(TrackPoint(det.centerX, det.centerY))
        val aiOrigin = det.classId != null
        val rawLabel = det.label?.takeIf { it.isNotBlank() } ?: UNKNOWN_CLASS_LABEL
        val classHistory = ArrayDeque<ClassObservation>()
        if (aiOrigin) {
            classHistory.addLast(ClassObservation(det.classId!!, rawLabel, det.confidence))
        }
        val track = Track(
            id = nextTrackId++,
            status = TrackStatus.TENTATIVE,
            firstSeenMs = nowMs,
            lastObservationMs = nowMs,
            observationCount = 1,
            missedObservations = 0,
            consecutiveMissed = 0,
            framesTracked = 1,
            confidence = det.confidence.coerceIn(MIN_CONFIDENCE, 1f),
            // A class is shown only after consistent observations. Until then the snapshot
            // exposes UNKNOWN (tentative tracks are never drawn as targets).
            classId = null,
            label = null,
            widthNorm = det.widthNorm,
            heightNorm = det.heightNorm,
            lastObservedCenterX = det.centerX,
            lastObservedCenterY = det.centerY,
            lastObservedWidthNorm = det.widthNorm,
            lastObservedHeightNorm = det.heightNorm,
            originX = det.centerX,
            originY = det.centerY,
            maxDisplacementNorm = 0f,
            previousCenterX = det.centerX,
            previousCenterY = det.centerY,
            kalman = kalman,
            trail = trail,
            aiOrigin = aiOrigin,
            classHistory = classHistory,
            rawClassId = det.classId,
            rawLabel = if (det.classId != null) rawLabel else null,
            rawConfidence = det.confidence,
            classAgreement = if (aiOrigin) 1f / classHistory.size else 0f
        )
        log(
            String.format(
                Locale.US,
                "created id=%d cx=%.3f cy=%.3f confidence=%.2f nowMs=%d",
                track.id,
                det.centerX,
                det.centerY,
                track.confidence,
                nowMs
            )
        )
        emit(
            TrackingEventType.CREATED,
            nowMs,
            track.id,
            String.format(
                Locale.US,
                "cx=%.3f cy=%.3f confidence=%.2f class=%s",
                det.centerX,
                det.centerY,
                track.confidence,
                det.label ?: UNKNOWN_CLASS_LABEL
            )
        )
        return track
    }

    private fun snapshot(
        track: Track,
        centerX: Float = track.kalman.x,
        centerY: Float = track.kalman.y,
        previousX: Float = track.previousCenterX,
        previousY: Float = track.previousCenterY,
        nowMs: Long = lastUpdateMs
    ): TrackedObject {
        val aspect = frameAspect
        val velocityXPhys = track.kalman.vx * aspect
        val velocityYPhys = track.kalman.vy
        val speed = hypot(velocityXPhys, velocityYPhys)
        val direction = if (
            track.status != TrackStatus.TENTATIVE &&
            track.status != TrackStatus.EXPIRED &&
            track.observationCount >= 2 &&
            speed >= minDirectionSpeed()
        ) {
            val degrees = Math.toDegrees(
                atan2(velocityYPhys.toDouble(), velocityXPhys.toDouble())
            )
            ((degrees + 360.0) % 360.0).toFloat()
        } else {
            null
        }
        val displayClassId: Int?
        val displayLabel: String?
        if (!track.aiOrigin) {
            displayClassId = null
            displayLabel = null
        } else if (track.classId != null && track.label != null) {
            displayClassId = track.classId
            displayLabel = track.label
        } else if (track.status == TrackStatus.TENTATIVE) {
            // Tentative tracks are not drawn. Keep the raw label available for diagnostics
            // and existing association tests until the class is stable or UNKNOWN.
            displayClassId = track.rawClassId
            displayLabel = track.rawLabel
        } else {
            displayClassId = null
            displayLabel = UNKNOWN_CLASS_LABEL
        }
        return TrackedObject(
            id = track.id,
            status = track.status,
            centerX = centerX,
            centerY = centerY,
            previousCenterX = previousX,
            previousCenterY = previousY,
            widthNorm = track.widthNorm,
            heightNorm = track.heightNorm,
            velocityX = track.kalman.vx,
            velocityY = track.kalman.vy,
            directionDegrees = direction,
            lastObservationMs = track.lastObservationMs,
            firstSeenMs = track.firstSeenMs,
            observationCount = track.observationCount,
            missedObservations = track.missedObservations,
            consecutiveMissed = track.consecutiveMissed,
            confidence = track.confidence,
            classId = displayClassId,
            label = displayLabel,
            trail = ArrayList(track.trail),
            lastObservedCenterX = track.lastObservedCenterX,
            lastObservedCenterY = track.lastObservedCenterY,
            lastObservedWidthNorm = track.lastObservedWidthNorm,
            lastObservedHeightNorm = track.lastObservedHeightNorm,
            aiOrigin = track.aiOrigin,
            classStable = track.aiOrigin && track.classId != null && track.label != null,
            classAgreement = track.classAgreement,
            rawClassId = track.rawClassId,
            rawLabel = track.rawLabel,
            rawConfidence = track.rawConfidence,
            cameraStale = track.cameraStale,
            ageMs = (nowMs - track.firstSeenMs).coerceAtLeast(0L),
            lastObservationAgeMs = (nowMs - track.lastObservationMs).coerceAtLeast(0L)
        )
    }

    /** Sky mode lowers only the stable-class confidence for AIRPLANE and BIRD. */
    private fun minStableConfidenceFor(classId: Int?): Float {
        return if (observationMode == ObservationMode.SKY &&
            SkyObservationPolicy.isPriorityClass(classId)
        ) {
            config.skyPriorityMinClassConfidence
        } else {
            config.minStableClassConfidence
        }
    }

    private fun minDirectionSpeed(): Float =
        if (observationMode == ObservationMode.SKY) SKY_MIN_DIRECTION_SPEED else MIN_DIRECTION_SPEED

    /** True when [det] and the given box describe one small sky object. */
    private fun isSkyDuplicate(
        det: TrackObservation,
        otherClassId: Int?,
        otherX: Float,
        otherY: Float,
        otherW: Float,
        otherH: Float
    ): Boolean {
        if (observationMode != ObservationMode.SKY) return false
        return SkyDuplicatePolicy.areDuplicateBoxes(
            classIdA = det.classId,
            centerAX = det.centerX,
            centerAY = det.centerY,
            widthA = det.widthNorm,
            heightA = det.heightNorm,
            classIdB = otherClassId,
            centerBX = otherX,
            centerBY = otherY,
            widthB = otherW,
            heightB = otherH,
            frameAspect = frameAspect,
            centerFactor = config.skyDuplicateCenterFactor,
            maxDistanceNorm = config.skyDuplicateMaxDistanceNorm,
            sizeRatioLimit = config.skyDuplicateSizeRatioLimit,
            // Any class pair can refer to one physical object. This check only stops a
            // second track ID from starting, so cross-class suppression is safe here.
            allowCrossClass = true
        )
    }

    /**
     * Minimum-cost assignment for a square [size] x [size] cost matrix (Hungarian
     * algorithm, O(size^3)). Writes the assigned column for each row into [assignment].
     * Reuses preallocated buffers so no arrays are allocated per frame.
     */
    private fun solveAssignment(size: Int) {
        val u = hungarianU
        val v = hungarianV
        val p = hungarianP
        val way = hungarianWay
        val minv = hungarianMinv
        val used = hungarianUsed
        for (i in 0..size) {
            u[i] = 0.0
            v[i] = 0.0
            p[i] = 0
            way[i] = 0
        }
        for (i in 1..size) {
            p[0] = i
            var j0 = 0
            for (j in 0..size) {
                minv[j] = HUNGARIAN_INF
                used[j] = false
            }
            do {
                used[j0] = true
                val i0 = p[j0]
                var delta = HUNGARIAN_INF
                var j1 = 0
                for (j in 1..size) {
                    if (!used[j]) {
                        val cur = costMatrix[i0 - 1][j - 1] - u[i0] - v[j]
                        if (cur < minv[j]) {
                            minv[j] = cur
                            way[j] = j0
                        }
                        if (minv[j] < delta) {
                            delta = minv[j]
                            j1 = j
                        }
                    }
                }
                for (j in 0..size) {
                    if (used[j]) {
                        u[p[j]] += delta
                        v[j] -= delta
                    } else {
                        minv[j] -= delta
                    }
                }
                j0 = j1
            } while (p[j0] != 0)
            do {
                val j1 = way[j0]
                p[j0] = p[j1]
                j0 = j1
            } while (j0 != 0)
        }
        for (i in 0 until size) assignment[i] = -1
        for (j in 1..size) {
            val row = p[j]
            if (row > 0) assignment[row - 1] = j - 1
        }
    }

    private fun emit(
        type: TrackingEventType,
        nowMs: Long,
        trackId: Long? = null,
        detail: String = ""
    ) {
        onEvent(TrackingEvent(type, nowMs, trackId, detail))
    }

    /** Tracker time for UI-thread actions that have no frame timestamp. */
    private fun eventNowMs(): Long = if (lastUpdateMs == Long.MIN_VALUE) 0L else lastUpdateMs

    private companion object {
        const val MAX_TRACKS = 24
        const val MAX_DETECTIONS = 24
        const val MAX_ASSIGNMENT = MAX_TRACKS + MAX_DETECTIONS
        const val DISALLOWED_COST = 1_000_000.0
        const val HUNGARIAN_INF = 1e30
        const val DEFAULT_FRAME_ASPECT = 0.75f
        const val MAX_PREDICT_GAP_MS = 2500L
        const val MIN_CONFIDENCE = 0.02f
        /** Frame-height units per second below which a direction is not reported. */
        const val MIN_DIRECTION_SPEED = 0.08f
        const val SKY_MIN_DIRECTION_SPEED = 0.04f
        /** Frame-height units below which a detection shift carries no direction. */
        const val MIN_DIRECTION_DISTANCE = 0.012f
        const val MIN_LOCK_RADIUS_NORM = 0.01f
    }
}
