package com.crossclip.app.ui.motion

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.util.AttributeSet
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.crossclip.app.R
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * 底部悬浮 Dock 触感主行动胶囊按钮：
 * - 物理按压 0.96f + 半隐式欧拉弹簧回弹 + 触觉反馈
 * - 内联状态机：IDLE（推送剪贴板 ↗）→ SENDING（发送中…）→ SUCCESS（✓ 已送达）/ FAILURE（× 失败）→ 1.5s 回弹就绪
 * - 静止收敛即刻停帧 0 FPS，后台 stopMotion() 立即停帧
 */
class TactileActionButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), MotionAware {

    enum class ActionState {
        IDLE,
        SENDING,
        SUCCESS,
        FAILURE
    }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val spinnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val pillRect = RectF()
    private val spinnerRect = RectF()
    private val fontMetrics = Paint.FontMetrics()

    private val scaleSpring = SpringSolver(
        stiffness = SpringSolver.STIFFNESS_TACTILE,
        damping = SpringSolver.DAMPING_TACTILE,
        initialValue = 1f
    )

    private var state: ActionState = ActionState.IDLE
    private var idleLabel: String = "推送剪贴板 ↗"
    private var displayLabel: String = idleLabel
    private var motionAllowed: Boolean = false

    private var springFrameScheduled = false
    private var lastFrameNanos = 0L

    // 发送中加载旋转角度
    private var spinnerAngle = 0f
    private var spinnerAnimator: ValueAnimator? = null

    // 失败态横向微抖动偏移
    private var shakeOffsetPx = 0f
    private var shakeAnimator: ValueAnimator? = null

    private val maxShakePx = MotionPolicy.dp(this, 4.5f)
    private val spinnerSize = MotionPolicy.dp(this, 13f)
    private val spinnerGap = MotionPolicy.dp(this, 8f)

    private val colorPrimary = ContextCompat.getColor(context, R.color.primary)
    private val colorOnPrimary = ContextCompat.getColor(context, R.color.on_primary)
    private val colorSuccess = ContextCompat.getColor(context, R.color.success_color)
    private val colorDanger = ContextCompat.getColor(context, R.color.danger_color)
    private val colorDisabled = ContextCompat.getColor(context, R.color.text_muted)

    private val resetToIdleRunnable = Runnable {
        if (state == ActionState.SUCCESS || state == ActionState.FAILURE) {
            setIdle()
        }
    }

    private val springFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            springFrameScheduled = false
            val dt = if (lastFrameNanos == 0L) 0.016f else (frameTimeNanos - lastFrameNanos) / 1_000_000_000f
            lastFrameNanos = frameTimeNanos
            val settled = scaleSpring.step(dt)
            invalidate()
            if (!settled && motionAllowed && isAttachedToWindow) {
                scheduleSpringFrame()
            } else {
                lastFrameNanos = 0L
            }
        }
    }

    init {
        textPaint.textSize = MotionPolicy.sp(this, 14.5f)
        spinnerPaint.strokeWidth = MotionPolicy.dp(this, 1.9f)
        isClickable = true
        isFocusable = true
        contentDescription = idleLabel
    }

    fun getActionState(): ActionState = state

    fun setIdleLabel(label: String) {
        idleLabel = label
        if (state == ActionState.IDLE) {
            displayLabel = label
            contentDescription = label
            invalidate()
        }
    }

    fun setSending() {
        removeCallbacks(resetToIdleRunnable)
        shakeAnimator?.cancel()
        shakeOffsetPx = 0f
        state = ActionState.SENDING
        displayLabel = "发送中…"
        contentDescription = displayLabel
        syncSpinnerAnimator()
        invalidate()
    }

    fun showSuccess(shortText: String = "✓ 已送达") {
        removeCallbacks(resetToIdleRunnable)
        stopSpinnerAnimator()
        shakeAnimator?.cancel()
        shakeOffsetPx = 0f
        state = ActionState.SUCCESS
        displayLabel = shortText
        contentDescription = shortText

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        } else {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }

        if (motionAllowed && !MotionPolicy.isReducedMotion(context)) {
            scaleSpring.stiffness = SpringSolver.STIFFNESS_BOUNCE
            scaleSpring.damping = SpringSolver.DAMPING_BOUNCE
            scaleSpring.target = 1f
            scaleSpring.impulse(0.65f)
            scheduleSpringFrame()
        }

        invalidate()
        postDelayed(resetToIdleRunnable, 1500L)
    }

    fun showFailure(shortReason: String? = null) {
        removeCallbacks(resetToIdleRunnable)
        stopSpinnerAnimator()
        state = ActionState.FAILURE
        displayLabel = formatFailureText(shortReason)
        contentDescription = displayLabel

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            performHapticFeedback(HapticFeedbackConstants.REJECT)
        } else {
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }

        if (motionAllowed && !MotionPolicy.isReducedMotion(context)) {
            shakeAnimator?.cancel()
            shakeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 320L
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    val decay = exp((-4.5 * t)).toFloat()
                    shakeOffsetPx = (sin(t * 5.0 * PI).toFloat() * maxShakePx * decay)
                    invalidate()
                }
                start()
            }
        }

        invalidate()
        postDelayed(resetToIdleRunnable, 1500L)
    }

    fun setIdle() {
        removeCallbacks(resetToIdleRunnable)
        stopSpinnerAnimator()
        shakeAnimator?.cancel()
        shakeOffsetPx = 0f
        state = ActionState.IDLE
        displayLabel = idleLabel
        contentDescription = idleLabel
        invalidate()
    }

    private fun formatFailureText(reason: String?): String {
        val clean = reason?.trim().orEmpty()
        if (clean.isEmpty()) return "× 发送失败"
        return when {
            clean.contains("空") -> "× 剪贴板为空"
            clean.contains("未连接") || clean.contains("未配对") -> "× 未连接电脑"
            clean.contains("403") || clean.contains("密钥") -> "× 密钥失效"
            clean.contains("429") || clean.contains("限流") -> "× 已限流"
            clean.length <= 7 -> "× $clean"
            else -> "× 发送失败"
        }
    }

    private fun syncSpinnerAnimator() {
        val needSpin = state == ActionState.SENDING &&
            motionAllowed &&
            isAttachedToWindow &&
            visibility == VISIBLE &&
            !MotionPolicy.isReducedMotion(context)
        if (!needSpin) {
            stopSpinnerAnimator()
            return
        }
        if (spinnerAnimator?.isRunning == true) return
        spinnerAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 850L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                spinnerAngle = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopSpinnerAnimator() {
        spinnerAnimator?.cancel()
        spinnerAnimator = null
    }

    private fun scheduleSpringFrame() {
        if (springFrameScheduled || !motionAllowed) return
        springFrameScheduled = true
        Choreographer.getInstance().postFrameCallback(springFrameCallback)
    }

    override fun startMotion() {
        motionAllowed = true
        syncSpinnerAnimator()
    }

    override fun stopMotion() {
        motionAllowed = false
        removeCallbacks(resetToIdleRunnable)
        stopSpinnerAnimator()
        shakeAnimator?.cancel()
        shakeAnimator = null
        shakeOffsetPx = 0f
        if (springFrameScheduled) {
            Choreographer.getInstance().removeFrameCallback(springFrameCallback)
            springFrameScheduled = false
        }
        lastFrameNanos = 0L
        scaleSpring.snapTo(1f)
        if (state == ActionState.SUCCESS || state == ActionState.FAILURE) {
            state = ActionState.IDLE
            displayLabel = idleLabel
            contentDescription = idleLabel
        }
    }

    override fun onDetachedFromWindow() {
        stopMotion()
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (state != ActionState.SENDING) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    if (motionAllowed && !MotionPolicy.isReducedMotion(context)) {
                        scaleSpring.stiffness = SpringSolver.STIFFNESS_TACTILE
                        scaleSpring.damping = SpringSolver.DAMPING_TACTILE
                        scaleSpring.target = 0.96f
                        scheduleSpringFrame()
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                releasePress()
                if (event.x in 0f..width.toFloat() && event.y in 0f..height.toFloat()) {
                    if (state != ActionState.SENDING) {
                        performClick()
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                releasePress()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    private fun releasePress() {
        if (motionAllowed && !MotionPolicy.isReducedMotion(context)) {
            scaleSpring.stiffness = SpringSolver.STIFFNESS_TACTILE
            scaleSpring.damping = SpringSolver.DAMPING_TACTILE
            scaleSpring.target = 1f
            scheduleSpringFrame()
        } else {
            scaleSpring.snapTo(1f)
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val bgColor: Int
        val fgColor: Int
        if (!isEnabled) {
            bgColor = colorDisabled
            fgColor = Color.WHITE
        } else {
            when (state) {
                ActionState.IDLE -> {
                    bgColor = colorPrimary
                    fgColor = colorOnPrimary
                }
                ActionState.SENDING -> {
                    bgColor = Color.argb(
                        225,
                        Color.red(colorPrimary),
                        Color.green(colorPrimary),
                        Color.blue(colorPrimary)
                    )
                    fgColor = colorOnPrimary
                }
                ActionState.SUCCESS -> {
                    bgColor = colorSuccess
                    fgColor = colorOnPrimary
                }
                ActionState.FAILURE -> {
                    bgColor = colorDanger
                    fgColor = colorOnPrimary
                }
            }
        }

        val scale = scaleSpring.value
        val cx = width * 0.5f
        val cy = height * 0.5f

        canvas.save()
        canvas.translate(shakeOffsetPx, 0f)
        canvas.scale(scale, scale, cx, cy)

        pillRect.set(0f, 0f, width.toFloat(), height.toFloat())
        val radius = height * 0.5f
        bgPaint.color = bgColor
        canvas.drawRoundRect(pillRect, radius, radius, bgPaint)

        textPaint.color = fgColor
        textPaint.getFontMetrics(fontMetrics)
        val baseline = cy - (fontMetrics.ascent + fontMetrics.descent) * 0.5f

        if (state == ActionState.SENDING) {
            val textW = textPaint.measureText(displayLabel)
            val totalW = spinnerSize + spinnerGap + textW
            val startX = cx - totalW * 0.5f
            val spinCx = startX + spinnerSize * 0.5f
            val halfSpin = spinnerSize * 0.5f
            spinnerRect.set(spinCx - halfSpin, cy - halfSpin, spinCx + halfSpin, cy + halfSpin)

            // 淡底环
            spinnerPaint.color = Color.argb(75, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
            canvas.drawArc(spinnerRect, 0f, 360f, false, spinnerPaint)
            // 动态旋转弧
            spinnerPaint.color = fgColor
            canvas.drawArc(spinnerRect, spinnerAngle, 108f, false, spinnerPaint)

            val textCenterX = startX + spinnerSize + spinnerGap + textW * 0.5f
            canvas.drawText(displayLabel, textCenterX, baseline, textPaint)
        } else {
            canvas.drawText(displayLabel, cx, baseline, textPaint)
        }

        canvas.restore()
    }
}
