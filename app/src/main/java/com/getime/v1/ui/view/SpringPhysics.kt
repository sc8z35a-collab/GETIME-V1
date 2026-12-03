package com.getime.v1.ui.view

import kotlin.math.abs

/**
 * Lightweight critically-damped / under-damped spring solver for 120Hz Choreographer animations.
 * Zero external animation library dependencies.
 */
class SpringValue(
    initial: Float = 0f,
    private val stiffness: Float = 380f,
    private val damping: Float = 32f
) {
    var value: Float = initial
        private set
    var target: Float = initial
    private var velocity: Float = 0f

    fun snapTo(v: Float) {
        value = v
        target = v
        velocity = 0f
    }

    fun isSettled(): Boolean =
        abs(target - value) < 0.0008f && abs(velocity) < 0.002f

    fun step(dtSeconds: Float): Boolean {
        if (isSettled()) {
            value = target
            velocity = 0f
            return false
        }
        val dt = dtSeconds.coerceIn(0.001f, 0.033f)
        // Sub-step once for rock-solid numerical stability at any refresh rate
        val half = dt * 0.5f
        integrate(half)
        integrate(half)
        if (isSettled()) {
            value = target
            velocity = 0f
            return false
        }
        return true
    }

    private fun integrate(dt: Float) {
        val force = stiffness * (target - value) - damping * velocity
        velocity += force * dt
        value += velocity * dt
    }
}
