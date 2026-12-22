package com.crossclip.app.ui.motion

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import com.crossclip.app.R

/**
 * 核心 Hero 仪表盘容器：
 * - 1dp 基础暖灰细描边 + 1.5dp Canvas SweepGradient 柔和微流光描边
 * - 每帧仅调用 Matrix.setRotate + SweepGradient.setLocalMatrix，零 GC 分配
 * - IDLE / ERROR 状态以及后台 onPause/onStop 严格 0 FPS
 */
class AnimatedBorderHeroView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr), MotionAware {

    enum class BorderMode {
        IDLE,
        LAN_ACTIVE,
        REMOTE_ACTIVE,
        HANDSHAKING,
        ERROR
    }

    private val cornerRadiusPx = MotionPolicy.dp(this, 20f)
    private val baseStrokePx = MotionPolicy.dp(this, 1f)
    private val glowStrokePx = MotionPolicy.dp(this, 1.5f)

    private val colorIdle = ContextCompat.getColor(context, R.color.border_idle)
    private val colorLan = ContextCompat.getColor(context, R.color.border_glow_lan)
    private val colorLanSoft = ContextCompat.getColor(context, R.color.border_glow_lan_soft)
    private val colorRemote = ContextCompat.getColor(context, R.color.border_glow_remote)
    private val colorRemoteSoft = ContextCompat.getColor(context, R.color.border_glow_remote_soft)
    private val colorWarn = ContextCompat.getColor(context, R.color.border_glow_warn)
    private val colorWarnSoft = ContextCompat.getColor(context, R.color.border_glow_warn_soft)
    private val colorError = ContextCompat.getColor(context, R.color.border_glow_error)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.card_bg)
    }

    private val baseStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = baseStrokePx
        color = colorIdle
    }

    private val glowStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = glowStrokePx
        strokeCap = Paint.Cap.ROUND
    }

    private val cardRect = RectF()
    private val borderRect = RectF()
    private val clipPath = Path()
    private val shaderMatrix = Matrix()

    private var sweepGradient: SweepGradient? = null
    private var sweepAngle: Float = 0f
    private var flashBoost: Float = 0f
    private var mode: BorderMode = BorderMode.IDLE
    private var motionAllowed: Boolean = false

    private var rotationAnimator: ValueAnimator? = null
    private var flashAnimator: ValueAnimator? = null

    init {
        setWillNotDraw(false)
        clipToPadding = false
    }

    fun setBorderMode(newMode: BorderMode) {
        if (mode == newMode) return
        mode = newMode
        rebuildShader()
        syncRotationAnimator()
        invalidate()
    }

    /** 每次剪贴板同步瞬间给予一次 520ms 柔和边框光晕微增强 */
    fun triggerSyncFlash() {
        if (!motionAllowed || MotionPolicy.isReducedMotion(context)) return
        flashAnimator?.cancel()
        flashAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 520L
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { anim ->
                flashBoost = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun rebuildShader() {
        if (width <= 0 || height <= 0) {
            sweepGradient = null
            return
        }
        val cx = width * 0.5f
        val cy = height * 0.5f
        when (mode) {
            BorderMode.LAN_ACTIVE -> sweepGradient = buildSweep(cx, cy, colorLan, colorLanSoft)
            BorderMode.REMOTE_ACTIVE -> sweepGradient = buildSweep(cx, cy, colorRemote, colorRemoteSoft)
            BorderMode.HANDSHAKING -> sweepGradient = buildSweep(cx, cy, colorWarn, colorWarnSoft)
            BorderMode.ERROR, BorderMode.IDLE -> sweepGradient = null
        }
        glowStrokePaint.shader = sweepGradient
    }

    private fun buildSweep(cx: Float, cy: Float, primary: Int, soft: Int): SweepGradient {
        val transparent = Color.TRANSPARENT
        val midSoft = Color.argb(120, Color.red(soft), Color.green(soft), Color.blue(soft))
        val peak = Color.argb(215, Color.red(primary), Color.green(primary), Color.blue(primary))
        val colors = intArrayOf(transparent, transparent, midSoft, peak, midSoft, transparent, transparent)
        val stops = floatArrayOf(0f, 0.58f, 0.72f, 0.82f, 0.90f, 0.96f, 1f)
        return SweepGradient(cx, cy, colors, stops)
    }

    private fun syncRotationAnimator() {
        val shouldAnimate = motionAllowed &&
            isAttachedToWindow &&
            visibility == VISIBLE &&
            !MotionPolicy.isReducedMotion(context) &&
            (mode == BorderMode.LAN_ACTIVE || mode == BorderMode.REMOTE_ACTIVE || mode == BorderMode.HANDSHAKING)

        if (!shouldAnimate) {
            rotationAnimator?.cancel()
            rotationAnimator = null
            return
        }

        val targetDuration = if (mode == BorderMode.HANDSHAKING) 2400L else 5400L
        val existing = rotationAnimator
        if (existing != null && existing.isRunning && existing.duration == targetDuration) {
            return
        }
        existing?.cancel()
        val startDeg = sweepAngle
        rotationAnimator = ValueAnimator.ofFloat(startDeg, startDeg + 360f).apply {
            duration = targetDuration
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                sweepAngle = (anim.animatedValue as Float) % 360f
                invalidate()
            }
            start()
        }
    }

    override fun startMotion() {
        motionAllowed = true
        syncRotationAnimator()
    }

    override fun stopMotion() {
        motionAllowed = false
        rotationAnimator?.cancel()
        rotationAnimator = null
        flashAnimator?.cancel()
        flashAnimator = null
        flashBoost = 0f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val halfGlow = glowStrokePx * 0.5f
        cardRect.set(halfGlow, halfGlow, w - halfGlow, h - halfGlow)
        borderRect.set(halfGlow, halfGlow, w - halfGlow, h - halfGlow)
        clipPath.reset()
        clipPath.addRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
        rebuildShader()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            rotationAnimator?.cancel()
            rotationAnimator = null
        } else if (motionAllowed) {
            syncRotationAnimator()
        }
    }

    override fun onDetachedFromWindow() {
        stopMotion()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, bgPaint)
    }

    override fun dispatchDraw(canvas: Canvas) {
        val saveCount = canvas.save()
        canvas.clipPath(clipPath)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(saveCount)

        // 先绘制基础 1dp 精细描边
        when (mode) {
            BorderMode.ERROR -> {
                baseStrokePaint.color = colorError
                baseStrokePaint.strokeWidth = glowStrokePx
                canvas.drawRoundRect(borderRect, cornerRadiusPx, cornerRadiusPx, baseStrokePaint)
            }
            BorderMode.IDLE -> {
                baseStrokePaint.color = colorIdle
                baseStrokePaint.strokeWidth = baseStrokePx
                canvas.drawRoundRect(borderRect, cornerRadiusPx, cornerRadiusPx, baseStrokePaint)
            }
            else -> {
                baseStrokePaint.color = colorIdle
                baseStrokePaint.strokeWidth = baseStrokePx
                canvas.drawRoundRect(borderRect, cornerRadiusPx, cornerRadiusPx, baseStrokePaint)

                val reduced = MotionPolicy.isReducedMotion(context)
                if (reduced) {
                    // 减动效降级为静态高对比细描边
                    glowStrokePaint.shader = null
                    glowStrokePaint.color = when (mode) {
                        BorderMode.LAN_ACTIVE -> colorLan
                        BorderMode.REMOTE_ACTIVE -> colorRemote
                        else -> colorWarn
                    }
                    glowStrokePaint.alpha = 180
                    canvas.drawRoundRect(borderRect, cornerRadiusPx, cornerRadiusPx, glowStrokePaint)
                } else {
                    val shader = sweepGradient
                    if (shader != null) {
                        shaderMatrix.setRotate(sweepAngle, width * 0.5f, height * 0.5f)
                        shader.setLocalMatrix(shaderMatrix)
                        glowStrokePaint.shader = shader
                        glowStrokePaint.alpha = (185 + (flashBoost * 70f)).toInt().coerceIn(0, 255)
                        canvas.drawRoundRect(borderRect, cornerRadiusPx, cornerRadiusPx, glowStrokePaint)
                    }
                }
            }
        }
    }
}
