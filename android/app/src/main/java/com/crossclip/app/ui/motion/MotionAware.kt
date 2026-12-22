package com.crossclip.app.ui.motion

import android.content.Context
import android.provider.Settings
import android.view.View

/**
 * 后台 0 FPS 动效契约：
 * 所有拥有持续或交互动画的自定义 View 必须实现该接口，
 * 由宿主 Activity 在 onResume / onPause / onStop 统一启停。
 */
interface MotionAware {
    fun startMotion()
    fun stopMotion()
}

object MotionPolicy {
    fun isReducedMotion(context: Context): Boolean {
        return try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) == 0f
        } catch (_: Throwable) {
            false
        }
    }

    fun dp(view: View, value: Float): Float = value * view.resources.displayMetrics.density

    fun sp(view: View, value: Float): Float = value * view.resources.displayMetrics.scaledDensity
}
