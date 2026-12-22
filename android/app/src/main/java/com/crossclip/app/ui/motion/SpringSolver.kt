package com.crossclip.app.ui.motion

import kotlin.math.abs

/**
 * 零依赖、零堆分配的 1D 半隐式欧拉（Semi-Implicit Euler）物理弹簧求解器。
 * 用于驱动按钮按压弹性缩放、回弹过冲与微交互平滑收敛。
 */
class SpringSolver(
    var stiffness: Float = STIFFNESS_TACTILE,
    var damping: Float = DAMPING_TACTILE,
    initialValue: Float = 1f
) {
    var value: Float = initialValue
        private set
    var velocity: Float = 0f
        private set
    var target: Float = initialValue

    fun snapTo(newValue: Float) {
        value = newValue
        target = newValue
        velocity = 0f
    }

    fun impulse(deltaVelocity: Float) {
        velocity += deltaVelocity
    }

    /**
     * 推进物理状态一步，返回 true 表示已静止收敛（调用方可立即停帧达到 0 FPS）。
     */
    fun step(dtSeconds: Float): Boolean {
        val dt = dtSeconds.coerceIn(0.001f, 0.032f)
        val displacement = value - target
        val force = -stiffness * displacement - damping * velocity
        velocity += force * dt
        value += velocity * dt

        if (abs(value - target) < POSITION_EPSILON && abs(velocity) < VELOCITY_EPSILON) {
            value = target
            velocity = 0f
            return true
        }
        return false
    }

    fun isSettled(): Boolean {
        return abs(value - target) < POSITION_EPSILON && abs(velocity) < VELOCITY_EPSILON
    }

    companion object {
        private const val POSITION_EPSILON = 0.0008f
        private const val VELOCITY_EPSILON = 0.004f

        // 干脆利落的物理按键按压/松手参数
        const val STIFFNESS_TACTILE = 540f
        const val DAMPING_TACTILE = 29f

        // 确认成功轻度弹性过冲参数
        const val STIFFNESS_BOUNCE = 380f
        const val DAMPING_BOUNCE = 19f
    }
}
