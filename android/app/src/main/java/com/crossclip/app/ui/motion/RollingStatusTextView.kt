package com.crossclip.app.ui.motion

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.crossclip.app.R
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sin

/**
 * 顶栏右侧灵动状态胶囊：
 * - 状态变化时执行 220ms 垂直滚轮切换，完成后自动停帧 0 FPS
 * - 握手/重连态左端状态点柔缓呼吸，静止态（已连接/未配对/错误）严格 0 FPS
 * - onDraw 全程零对象分配
 */
class RollingStatusTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), MotionAware {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val oldTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val capsuleRect = RectF()
    private val fontMetrics = Paint.FontMetrics()

    private val strokeWidthPx = MotionPolicy.dp(this, 1f)
    private val paddingH = MotionPolicy.dp(this, 11f)
    private val paddingV = MotionPolicy.dp(this, 6f)
    private val dotRadius = MotionPolicy.dp(this, 3.2f)
    private val dotGap = MotionPolicy.dp(this, 6.5f)
    private val rollDistance = MotionPolicy.dp(this, 12f)

    private var currentText: String = "未配对"
    private var previousText: String? = null
    private var rollProgress: Float = 1f

    private var dotColor: Int = ContextCompat.getColor(context, R.color.text_muted)
    private var labelColor: Int = ContextCompat.getColor(context, R.color.text_secondary)
    private var fillColor: Int = ContextCompat.getColor(context, R.color.surface_recessed)
    private var borderColor: Int = ContextCompat.getColor(context, R.color.card_stroke)
    private var shouldPulse: Boolean = false
    private var pulsePhase: Float = 0f
    private var motionAllowed: Boolean = false

    private var rollAnimator: ValueAnimator? = null
    private var pulseAnimator: ValueAnimator? = null

    init {
        val spSize = MotionPolicy.sp(this, 12f)
        textPaint.textSize = spSize
        oldTextPaint.textSize = spSize
        strokePaint.strokeWidth = strokeWidthPx
        applyColors()
        isClickable = true
        isFocusable = true
    }

    private fun applyColors() {
        bgPaint.color = fillColor
        strokePaint.color = borderColor
        dotPaint.color = dotColor
        textPaint.color = labelColor
        oldTextPaint.color = labelColor
    }

    fun setStatus(
        text: String,
        dotColor: Int,
        textColor: Int,
        bgColor: Int,
        strokeColor: Int,
        pulsing: Boolean
    ) {
        val textChanged = text != currentText
        val visualChanged = this.dotColor != dotColor ||
            this.labelColor != textColor ||
            this.fillColor != bgColor ||
            this.borderColor != strokeColor ||
            this.shouldPulse != pulsing

        if (!textChanged && !visualChanged) return

        this.dotColor = dotColor
        this.labelColor = textColor
        this.fillColor = bgColor
        this.borderColor = strokeColor
        this.shouldPulse = pulsing
        applyColors()
        contentDescription = text

        if (textChanged) {
            if (motionAllowed && !MotionPolicy.isReducedMotion(context) && width > 0) {
                previousText = currentText
                currentText = text
                startRollAnimation()
            } else {
                previousText = null
                currentText = text
                rollProgress = 1f
            }
            requestLayout()
        }

        syncPulseAnimator()
        invalidate()
    }

    private fun startRollAnimation() {
        rollAnimator?.removeAllListeners()
        rollAnimator?.cancel()
        rollProgress = 0f
        rollAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener { anim ->
                rollProgress = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    previousText = null
                    rollProgress = 1f
                    requestLayout()
                    invalidate()
                }
            })
            start()
        }
    }

    private fun syncPulseAnimator() {
        val needPulse = shouldPulse && motionAllowed && isAttachedToWindow &&
            visibility == VISIBLE && !MotionPolicy.isReducedMotion(context)
        if (!needPulse) {
            pulseAnimator?.cancel()
            pulseAnimator = null
            pulsePhase = 0f
            return
        }
        if (pulseAnimator?.isRunning == true) return
        pulseAnimator = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
            duration = 1600L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                pulsePhase = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun startMotion() {
        motionAllowed = true
        syncPulseAnimator()
    }

    override fun stopMotion() {
        motionAllowed = false
        pulseAnimator?.removeAllListeners()
        pulseAnimator?.cancel()
        pulseAnimator = null
        rollAnimator?.removeAllListeners()
        rollAnimator?.cancel()
        rollAnimator = null
        previousText = null
        rollProgress = 1f
        pulsePhase = 0f
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            pulseAnimator?.cancel()
            pulseAnimator = null
        } else if (motionAllowed) {
            syncPulseAnimator()
        }
    }

    override fun onDetachedFromWindow() {
        stopMotion()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        textPaint.getFontMetrics(fontMetrics)
        val curW = textPaint.measureText(currentText)
        val prevW = previousText?.let { textPaint.measureText(it) } ?: 0f
        val maxTextW = max(curW, prevW)
        val contentW = paddingH * 2f + dotRadius * 2f + dotGap + maxTextW
        val textH = fontMetrics.descent - fontMetrics.ascent
        val contentH = max(MotionPolicy.dp(this, 30f), textH + paddingV * 2f)

        val resolvedW = resolveSize(ceil(contentW).toInt(), widthMeasureSpec)
        val resolvedH = resolveSize(ceil(contentH).toInt(), heightMeasureSpec)
        setMeasuredDimension(resolvedW, resolvedH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val halfStroke = strokeWidthPx * 0.5f
        capsuleRect.set(halfStroke, halfStroke, width - halfStroke, height - halfStroke)
        val radius = capsuleRect.height() * 0.5f

        canvas.drawRoundRect(capsuleRect, radius, radius, bgPaint)
        canvas.drawRoundRect(capsuleRect, radius, radius, strokePaint)

        // 左侧状态圆点（仅握手/重连时柔和呼吸）
        val dotCx = paddingH + dotRadius
        val dotCy = height * 0.5f
        if (shouldPulse && pulseAnimator?.isRunning == true) {
            val wave = (sin(pulsePhase.toDouble()).toFloat() + 1f) * 0.5f
            dotPaint.color = dotColor
            dotPaint.alpha = (60 + (wave * 85f)).toInt()
            canvas.drawCircle(dotCx, dotCy, dotRadius * (1.25f + wave * 0.65f), dotPaint)
            dotPaint.alpha = 255
        } else {
            dotPaint.color = dotColor
            dotPaint.alpha = 255
        }
        canvas.drawCircle(dotCx, dotCy, dotRadius, dotPaint)

        // 右侧垂直滚轮文字
        textPaint.getFontMetrics(fontMetrics)
        val textX = dotCx + dotRadius + dotGap
        val baseline = height * 0.5f - (fontMetrics.ascent + fontMetrics.descent) * 0.5f

        canvas.save()
        canvas.clipRect(textX - 2f, strokeWidthPx, width - paddingH + 2f, height - strokeWidthPx)

        val oldText = previousText
        if (oldText != null && rollProgress < 1f) {
            val outAlpha = ((1f - rollProgress) * 255f).toInt().coerceIn(0, 255)
            oldTextPaint.color = labelColor
            oldTextPaint.alpha = outAlpha
            canvas.drawText(oldText, textX, baseline - rollProgress * rollDistance, oldTextPaint)

            val inAlpha = (rollProgress * 255f).toInt().coerceIn(0, 255)
            textPaint.color = labelColor
            textPaint.alpha = inAlpha
            canvas.drawText(currentText, textX, baseline + (1f - rollProgress) * rollDistance, textPaint)
        } else {
            textPaint.color = labelColor
            textPaint.alpha = 255
            canvas.drawText(currentText, textX, baseline, textPaint)
        }
        canvas.restore()
    }
}
