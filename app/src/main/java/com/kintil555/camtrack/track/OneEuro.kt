package com.kintil555.camtrack.track

import kotlin.math.PI
import kotlin.math.abs

/**
 * One Euro filter (Casiez et al.): heavy smoothing while a point is slow or still (kills
 * sub-pixel jitter), light smoothing while it moves fast (no visible lag).
 * Units are whatever the caller feeds in; [velocity] is units per second.
 */
class OneEuro(
    private val minCutoff: Float = 1.2f,
    private val beta: Float = 0.1f,
    private val dCutoff: Float = 1.5f,
) {
    private var has = false
    private var xPrev = 0f
    private var dxPrev = 0f

    var velocity = 0f
        private set

    private fun alpha(cutoff: Float, dt: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoff)
        return 1f / (1f + tau / dt)
    }

    fun filter(x: Float, dt: Float): Float {
        if (!has) {
            has = true
            xPrev = x
            dxPrev = 0f
            velocity = 0f
            return x
        }
        val d = dt.coerceIn(1f / 240f, 0.2f)
        val dx = (x - xPrev) / d
        dxPrev += alpha(dCutoff, d) * (dx - dxPrev)
        val cutoff = minCutoff + beta * abs(dxPrev)
        xPrev += alpha(cutoff, d) * (x - xPrev)
        velocity = dxPrev
        return xPrev
    }
}
