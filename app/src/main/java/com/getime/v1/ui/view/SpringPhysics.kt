package com.getime.v1.ui.view

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Exact closed-form analytical damped harmonic oscillator for 120Hz Choreographer animations.
 * Fixes HW-29..32:
 * - Analytical solution eliminates Symplectic Euler damping drift and guarantees stability at any frame rate
 * - Guards stiffness/damping/initial/target/dtSeconds against NaN/Infinity
 * - Returns true on the final settling frame so callers render the exact settled target value
 * - Zero-allocation, zero external dependencies
 */
class SpringValue(
    initial: Float = 0f,
    stiffness: Float = 380f,
    damping: Float = 32f
) {
    private val k: Double = if (stiffness.isFinite() && stiffness > 0.001f) stiffness.toDouble() else 380.0
    private val c: Double = if (damping.isFinite() && damping >= 0f) damping.toDouble() else 32.0
    private val omega0: Double = sqrt(k)
    private val zeta: Double = c / (2.0 * omega0)

    var value: Float = if (initial.isFinite()) initial else 0f
        private set

    var target: Float = value
        set(v) {
            field = if (v.isFinite()) v else value
        }

    private var velocity: Double = 0.0

    fun snapTo(v: Float) {
        val safe = if (v.isFinite()) v else 0f
        value = safe
        target = safe
        velocity = 0.0
    }

    fun isSettled(): Boolean =
        abs(target - value) < POSITION_EPSILON && abs(velocity) < VELOCITY_EPSILON

    /**
     * Advances the spring by dtSeconds.
     * Returns true if the caller should draw this frame (including the final settling frame).
     */
    fun step(dtSeconds: Float): Boolean {
        if (!value.isFinite() || !target.isFinite() || !velocity.isFinite()) {
            snapTo(if (target.isFinite()) target else 0f)
            return true
        }
        if (value == target && velocity == 0.0) {
            return false
        }
        if (isSettled()) {
            value = target
            velocity = 0.0
            return true // HW-31: ensure caller paints the exact settled state once
        }
        if (!dtSeconds.isFinite() || dtSeconds <= 0f) {
            return true
        }

        val dt = dtSeconds.toDouble().coerceAtMost(MAX_DT_SECONDS)
        val x0 = value.toDouble() - target.toDouble()
        val v0 = velocity

        val nextX: Double
        val nextV: Double

        when {
            zeta < 0.9999 -> {
                // Under-damped analytical solution
                val omegaD = omega0 * sqrt(1.0 - zeta * zeta)
                val decay = exp(-zeta * omega0 * dt)
                val c1 = x0
                val c2 = (v0 + zeta * omega0 * x0) / omegaD
                val cosTerm = cos(omegaD * dt)
                val sinTerm = sin(omegaD * dt)
                nextX = decay * (c1 * cosTerm + c2 * sinTerm)
                nextV = decay * ((c2 * omegaD - c1 * zeta * omega0) * cosTerm - (c1 * omegaD + c2 * zeta * omega0) * sinTerm)
            }
            zeta <= 1.0001 -> {
                // Critically damped analytical solution
                val decay = exp(-omega0 * dt)
                val c1 = x0
                val c2 = v0 + omega0 * x0
                nextX = decay * (c1 + c2 * dt)
                nextV = decay * (c2 - omega0 * (c1 + c2 * dt))
            }
            else -> {
                // Over-damped analytical solution
                val s = sqrt(zeta * zeta - 1.0)
                val r1 = -omega0 * (zeta - s)
                val r2 = -omega0 * (zeta + s)
                val c2 = (v0 - r1 * x0) / (r2 - r1)
                val c1 = x0 - c2
                val e1 = exp(r1 * dt)
                val e2 = exp(r2 * dt)
                nextX = c1 * e1 + c2 * e2
                nextV = c1 * r1 * e1 + c2 * r2 * e2
            }
        }

        val computedValue = (target.toDouble() + nextX).toFloat()
        if (!computedValue.isFinite() || !nextV.isFinite()) {
            snapTo(target)
            return true
        }

        value = computedValue
        velocity = nextV
        if (isSettled()) {
            value = target
            velocity = 0.0
        }
        return true
    }

    companion object {
        private const val POSITION_EPSILON = 0.0008f
        private const val VELOCITY_EPSILON = 0.002
        private const val MAX_DT_SECONDS = 0.10
    }
}
