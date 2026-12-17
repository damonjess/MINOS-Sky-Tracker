package com.example.minosskytracker.tracking

import kotlin.math.sqrt

/**
 * Constant-velocity Kalman filter for a target centre in normalised frame coordinates.
 *
 * State vector: [x, y, vx, vy]
 *  - x, y: centre in normalised frame coordinates (0..1).
 *  - vx, vy: velocity in normalised frame units per second.
 *
 * The process model assumes white-noise acceleration with spectral density [processNoise]
 * (normalised units squared per second cubed). [measurementNoise] is the variance of the
 * measured centre in normalised units squared. The 4x4 covariance is maintained in a
 * flat array so predicting and updating a track does not allocate.
 */
class KalmanTracker(
    private val processNoise: Float = DEFAULT_PROCESS_NOISE,
    private val measurementNoise: Float = DEFAULT_MEASUREMENT_NOISE
) {
    var x = 0f
        private set
    var y = 0f
        private set
    var vx = 0f
        private set
    var vy = 0f
        private set

    /** Root mean of the x/y position variance (normalised units). Grows during coasting. */
    val positionUncertainty: Float
        get() = if (!initialized) {
            Float.MAX_VALUE
        } else {
            sqrt(maxOf(0f, 0.5f * (covariance[0] + covariance[5])))
        }

    private val covariance = FloatArray(16)
    private val scratch = FloatArray(16)
    private val old = FloatArray(16)
    private var initialized = false

    /** Start the filter at a measured position with a large initial velocity variance. */
    fun initialize(positionX: Float, positionY: Float) {
        x = positionX
        y = positionY
        vx = 0f
        vy = 0f
        covariance.fill(0f)
        covariance[0] = measurementNoise
        covariance[5] = measurementNoise
        covariance[10] = INITIAL_VELOCITY_VARIANCE
        covariance[15] = INITIAL_VELOCITY_VARIANCE
        initialized = true
    }

    /**
     * Shift the estimated position after a measured camera movement.
     * Velocity is left unchanged; call [resetVelocity] when the movement makes the
     * previous velocity unreliable.
     */
    fun translate(dx: Float, dy: Float) {
        if (!initialized) return
        x += dx
        y += dy
    }

    /** Drop the estimated velocity after substantial camera movement. */
    fun resetVelocity() {
        vx = 0f
        vy = 0f
    }

    /**
     * Advance the state by [dtSeconds] with the constant-velocity model:
     * x' = x + vx*dt, y' = y + vy*dt, velocity unchanged.
     */
    fun predict(dtSeconds: Float) {
        if (!initialized) return
        val dt = dtSeconds.coerceIn(MIN_DT_SECONDS, MAX_DT_SECONDS)
        x += vx * dt
        y += vy * dt

        // P = F * P * F^T with F = [[1,0,dt,0],[0,1,0,dt],[0,0,1,0],[0,0,0,1]].
        for (c in 0 until 4) {
            scratch[c] = covariance[c] + dt * covariance[8 + c]
            scratch[4 + c] = covariance[4 + c] + dt * covariance[12 + c]
            scratch[8 + c] = covariance[8 + c]
            scratch[12 + c] = covariance[12 + c]
        }
        for (r in 0 until 4) {
            val row = r * 4
            covariance[row] = scratch[row] + dt * scratch[row + 2]
            covariance[row + 1] = scratch[row + 1] + dt * scratch[row + 3]
            covariance[row + 2] = scratch[row + 2]
            covariance[row + 3] = scratch[row + 3]
        }

        // Continuous white-noise acceleration process noise.
        val dt2 = dt * dt
        val dt3 = dt2 * dt
        val q = processNoise
        val qPos = q * dt3 / 3f
        val qCross = q * dt2 / 2f
        val qVel = q * dt
        covariance[0] += qPos
        covariance[5] += qPos
        covariance[2] += qCross
        covariance[7] += qCross
        covariance[8] += qCross
        covariance[13] += qCross
        covariance[10] += qVel
        covariance[15] += qVel
    }

    /** Correct the state with a newly observed centre (measurement z = [measuredX, measuredY]). */
    fun update(measuredX: Float, measuredY: Float) {
        if (!initialized) {
            initialize(measuredX, measuredY)
            return
        }
        val innovationX = measuredX - x
        val innovationY = measuredY - y

        // S = H P H^T + R, with H selecting the x and y rows.
        val s00 = covariance[0] + measurementNoise
        val s01 = covariance[1]
        val s10 = covariance[4]
        val s11 = covariance[5] + measurementNoise
        val det = s00 * s11 - s01 * s10
        if (det <= 1e-12f || det.isNaN()) {
            x = measuredX
            y = measuredY
            return
        }
        val invDet = 1f / det

        // K = P H^T S^-1 (4 x 2).
        val k00 = (covariance[0] * s11 - covariance[1] * s10) * invDet
        val k01 = (-covariance[0] * s01 + covariance[1] * s00) * invDet
        val k10 = (covariance[4] * s11 - covariance[5] * s10) * invDet
        val k11 = (-covariance[4] * s01 + covariance[5] * s00) * invDet
        val k20 = (covariance[8] * s11 - covariance[9] * s10) * invDet
        val k21 = (-covariance[8] * s01 + covariance[9] * s00) * invDet
        val k30 = (covariance[12] * s11 - covariance[13] * s10) * invDet
        val k31 = (-covariance[12] * s01 + covariance[13] * s00) * invDet

        x += k00 * innovationX + k01 * innovationY
        y += k10 * innovationX + k11 * innovationY
        vx += k20 * innovationX + k21 * innovationY
        vy += k30 * innovationX + k31 * innovationY

        // P = (I - K H) P; H selects rows 0 and 1 of P.
        System.arraycopy(covariance, 0, old, 0, 16)
        for (i in 0 until 4) {
            val ki0: Float
            val ki1: Float
            when (i) {
                0 -> { ki0 = k00; ki1 = k01 }
                1 -> { ki0 = k10; ki1 = k11 }
                2 -> { ki0 = k20; ki1 = k21 }
                else -> { ki0 = k30; ki1 = k31 }
            }
            val row = i * 4
            for (j in 0 until 4) {
                covariance[row + j] = old[row + j] - ki0 * old[j] - ki1 * old[4 + j]
            }
        }
        // Remove floating-point asymmetry and keep the variances positive.
        for (i in 0 until 4) {
            for (j in i + 1 until 4) {
                val value = 0.5f * (covariance[i * 4 + j] + covariance[j * 4 + i])
                covariance[i * 4 + j] = value
                covariance[j * 4 + i] = value
            }
        }
        if (covariance[0] < 1e-9f) covariance[0] = 1e-9f
        if (covariance[5] < 1e-9f) covariance[5] = 1e-9f
    }

    companion object {
        const val DEFAULT_PROCESS_NOISE = 1.2f
        const val DEFAULT_MEASUREMENT_NOISE = 0.0005f
        private const val INITIAL_VELOCITY_VARIANCE = 4.0f
        private const val MIN_DT_SECONDS = 0.001f
        private const val MAX_DT_SECONDS = 2.0f
    }
}
