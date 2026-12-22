package com.crossclip.app.ui.motion

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import androidx.core.content.ContextCompat
import com.crossclip.app.R
import kotlin.math.max

/**
 * 精密双端连接桥（本机 ━━━ [AES-256] ━━━ 电脑）：
 * - 闲置状态严格 0 FPS，不启任何循环动画
 * - 收到/发出同步时触发一道拖尾光球沿桥飞跃 + 目标节点扩散涟漪 + 触觉反馈
 * - 握手态呈现极克制的单次往返微脉冲，退后台立刻停帧
 * - onDraw 全程 0-GC
 */
class SyncBridgePulseView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), MotionAware {

    enum class BridgeState {
        DISCONNECTED,
        HANDSHAKING,
        LAN_CONNECTED,
        REMOTE_CONNECTED,
        ERROR
    }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dashedTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val nodeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val nodeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val badgeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }
    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private val badgeRect = RectF()
    private val glyphRect = RectF()
    private val badgeMetrics = Paint.FontMetrics()
    private val labelMetrics = Paint.FontMetrics()

    private val nodeRadius = MotionPolicy.dp(this, 16f)
    private val sideInset = MotionPolicy.dp(this, 24f)
    private val trackStrokePx = MotionPolicy.dp(this, 1.8f)
    private val badgePadH = MotionPolicy.dp(this, 9f)
    private val badgeHeight = MotionPolicy.dp(this, 21f)
    private val labelOffsetY = MotionPolicy.dp(this, 13f)
    private val orbRadius = MotionPolicy.dp(this, 4.2f)

    private var bridgeState: BridgeState = BridgeState.DISCONNECTED
    private var accentColor: Int = ContextCompat.getColor(context, R.color.text_muted)
    private var badgeText: String = "未配对"
    private var motionAllowed: Boolean = false

    // 同步飞球状态
    private var pulseActive: Boolean = false
    private var pulseIncoming: Boolean = false
    private var pulseFraction: Float = 0f

    // 抵达端涟漪状态
    private var rippleActive: Boolean = false
    private var rippleAtLeft: Boolean = false
    private var rippleFraction: Float = 0f

    // 握手扫描微点
    private var scanFraction: Float = -1f

    private var pulseAnimator: ValueAnimator? = null
    private var rippleAnimator: ValueAnimator? = null
    private var scanAnimator: ValueAnimator? = null

    private val pulseInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val rippleInterpolator = DecelerateInterpolator(1.8f)

    private val colorTrackIdle = ContextCompat.getColor(context, R.color.bridge_track)
    private val colorNodeFill = ContextCompat.getColor(context, R.color.bridge_node_fill)
    private val colorNodeStroke = ContextCompat.getColor(context, R.color.bridge_node_stroke)
    private val colorBadgeBg = ContextCompat.getColor(context, R.color.bridge_badge_bg)
    private val colorTextPrimary = ContextCompat.getColor(context, R.color.text_primary)
    private val colorTextSecondary = ContextCompat.getColor(context, R.color.text_secondary)
    private val colorTextMuted = ContextCompat.getColor(context, R.color.text_muted)

    init {
        trackPaint.strokeWidth = trackStrokePx
        dashedTrackPaint.strokeWidth = trackStrokePx
        dashedTrackPaint.pathEffect = DashPathEffect(
            floatArrayOf(MotionPolicy.dp(this, 4f), MotionPolicy.dp(this, 4f)),
            0f
        )
        nodeFillPaint.color = colorNodeFill
        nodeStrokePaint.strokeWidth = MotionPolicy.dp(this, 1.2f)
        glyphPaint.strokeWidth = MotionPolicy.dp(this, 1.5f)
        badgeFillPaint.color = colorBadgeBg
        badgeStrokePaint.strokeWidth = MotionPolicy.dp(this, 1f)
        badgeTextPaint.textSize = MotionPolicy.sp(this, 10.5f)
        labelTextPaint.textSize = MotionPolicy.sp(this, 11f)
        labelTextPaint.color = colorTextSecondary
        ripplePaint.strokeWidth = MotionPolicy.dp(this, 1.6f)
    }

    fun setBridgeState(state: BridgeState, accentColor: Int, badgeText: String) {
        if (this.bridgeState == state && this.accentColor == accentColor && this.badgeText == badgeText) {
            return
        }
        this.bridgeState = state
        this.accentColor = accentColor
        this.badgeText = badgeText
        syncHandshakeAnimator()
        invalidate()
    }

    /**
     * 触发一次剪贴板飞跃脉冲：
     * @param incoming true 表示电脑 → 本机，false 表示本机 → 电脑
     */
    fun triggerPulse(incoming: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        } else {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }

        if (!motionAllowed || MotionPolicy.isReducedMotion(context)) {
            invalidate()
            return
        }

        pulseAnimator?.removeAllListeners()
        pulseAnimator?.cancel()
        rippleAnimator?.removeAllListeners()
        rippleAnimator?.cancel()
        rippleActive = false
        pulseIncoming = incoming
        pulseActive = true
        pulseFraction = 0f

        pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 520L
            interpolator = pulseInterpolator
            addUpdateListener { anim ->
                pulseFraction = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    val wasActive = pulseActive
                    pulseActive = false
                    if (wasActive && motionAllowed) {
                        startTargetRipple(atLeft = incoming)
                    } else {
                        invalidate()
                    }
                }
            })
            start()
        }
    }

    private fun startTargetRipple(atLeft: Boolean) {
        rippleAnimator?.removeAllListeners()
        rippleAnimator?.cancel()
        rippleAtLeft = atLeft
        rippleActive = true
        rippleFraction = 0f
        rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 380L
            interpolator = rippleInterpolator
            addUpdateListener { anim ->
                rippleFraction = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    rippleActive = false
                    invalidate()
                }
            })
            start()
        }
    }

    private fun syncHandshakeAnimator() {
        val needScan = bridgeState == BridgeState.HANDSHAKING &&
            motionAllowed &&
            isAttachedToWindow &&
            visibility == VISIBLE &&
            !MotionPolicy.isReducedMotion(context)
        if (!needScan) {
            scanAnimator?.cancel()
            scanAnimator = null
            scanFraction = -1f
            return
        }
        if (scanAnimator?.isRunning == true) return
        scanAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1350L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = pulseInterpolator
            addUpdateListener { anim ->
                scanFraction = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun startMotion() {
        motionAllowed = true
        syncHandshakeAnimator()
    }

    override fun stopMotion() {
        motionAllowed = false
        pulseAnimator?.removeAllListeners()
        pulseAnimator?.cancel()
        pulseAnimator = null
        rippleAnimator?.removeAllListeners()
        rippleAnimator?.cancel()
        rippleAnimator = null
        scanAnimator?.removeAllListeners()
        scanAnimator?.cancel()
        scanAnimator = null
        pulseActive = false
        rippleActive = false
        scanFraction = -1f
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            stopMotion()
        }
    }

    override fun onDetachedFromWindow() {
        stopMotion()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = MotionPolicy.dp(this, 66f).toInt()
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val cy = MotionPolicy.dp(this, 24f)
        val leftX = sideInset + nodeRadius
        val rightX = width - sideInset - nodeRadius
        val startLineX = leftX + nodeRadius + MotionPolicy.dp(this, 6f)
        val endLineX = rightX - nodeRadius - MotionPolicy.dp(this, 6f)
        val midX = (leftX + rightX) * 0.5f

        val isOnline = bridgeState == BridgeState.LAN_CONNECTED || bridgeState == BridgeState.REMOTE_CONNECTED

        // 1. 中间轨道线（已连接用精致实线，其余用细虚线）
        if (isOnline) {
            trackPaint.color = Color.argb(
                90,
                Color.red(accentColor),
                Color.green(accentColor),
                Color.blue(accentColor)
            )
            canvas.drawLine(startLineX, cy, endLineX, cy, trackPaint)
        } else {
            dashedTrackPaint.color = if (bridgeState == BridgeState.ERROR) {
                Color.argb(135, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            } else {
                colorTrackIdle
            }
            canvas.drawLine(startLineX, cy, endLineX, cy, dashedTrackPaint)
        }

        // 2. 握手态柔缓微点（仅 HANDSHAKING 时存在）
        if (scanFraction >= 0f && !pulseActive) {
            val sx = startLineX + (endLineX - startLineX) * scanFraction
            pulsePaint.color = accentColor
            pulsePaint.alpha = 180
            canvas.drawCircle(sx, cy, MotionPolicy.dp(this, 3.2f), pulsePaint)
            pulsePaint.alpha = 55
            canvas.drawCircle(sx, cy, MotionPolicy.dp(this, 6.5f), pulsePaint)
        }

        // 3. 中央加密徽章（AES-256 / 未配对 / 握手中）
        val badgeTextW = badgeTextPaint.measureText(badgeText)
        val badgeW = max(MotionPolicy.dp(this, 56f), badgeTextW + badgePadH * 2f)
        val halfBw = badgeW * 0.5f
        val halfBh = badgeHeight * 0.5f
        badgeRect.set(midX - halfBw, cy - halfBh, midX + halfBw, cy + halfBh)

        canvas.drawRoundRect(badgeRect, halfBh, halfBh, badgeFillPaint)
        badgeStrokePaint.color = if (isOnline || bridgeState == BridgeState.ERROR) {
            Color.argb(115, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        } else {
            colorNodeStroke
        }
        canvas.drawRoundRect(badgeRect, halfBh, halfBh, badgeStrokePaint)

        badgeTextPaint.color = if (isOnline || bridgeState == BridgeState.ERROR || bridgeState == BridgeState.HANDSHAKING) {
            accentColor
        } else {
            colorTextMuted
        }
        badgeTextPaint.getFontMetrics(badgeMetrics)
        val badgeBaseY = cy - (badgeMetrics.ascent + badgeMetrics.descent) * 0.5f
        canvas.drawText(badgeText, midX, badgeBaseY, badgeTextPaint)

        // 4. 同步飞跃光球 + 5 级柔和拖尾（绘制在徽章之上，视觉通透干脆）
        if (pulseActive) {
            val fromX = if (pulseIncoming) endLineX else startLineX
            val toX = if (pulseIncoming) startLineX else endLineX
            val span = toX - fromX
            val headX = fromX + span * pulseFraction

            // 5 个零分配渐隐拖尾节点
            for (i in 4 downTo 1) {
                val tailT = (pulseFraction - i * 0.045f).coerceIn(0f, 1f)
                val tx = fromX + span * tailT
                val ratio = (5 - i) / 5f
                pulsePaint.color = accentColor
                pulsePaint.alpha = (ratio * 110f).toInt()
                canvas.drawCircle(tx, cy, orbRadius * (0.55f + ratio * 0.45f), pulsePaint)
            }
            // 外圈柔晕
            pulsePaint.color = accentColor
            pulsePaint.alpha = 72
            canvas.drawCircle(headX, cy, orbRadius * 2.1f, pulsePaint)
            // 核心亮点
            pulsePaint.alpha = 255
            canvas.drawCircle(headX, cy, orbRadius, pulsePaint)
        }

        // 5. 抵达节点扩散涟漪
        if (rippleActive) {
            val rx = if (rippleAtLeft) leftX else rightX
            val radius = nodeRadius + rippleFraction * MotionPolicy.dp(this, 13f)
            ripplePaint.color = accentColor
            ripplePaint.alpha = ((1f - rippleFraction) * 195f).toInt().coerceIn(0, 255)
            canvas.drawCircle(rx, cy, radius, ripplePaint)
        }

        // 6. 左节点（本机）与右节点（电脑）
        val activeStroke = if (isOnline) {
            Color.argb(140, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        } else {
            colorNodeStroke
        }
        drawPhoneNode(canvas, leftX, cy, activeStroke, if (isOnline) colorTextPrimary else colorTextSecondary)
        drawDesktopNode(canvas, rightX, cy, activeStroke, if (isOnline) colorTextPrimary else colorTextSecondary)

        // 7. 节点下方极简标签
        labelTextPaint.getFontMetrics(labelMetrics)
        val labelY = cy + nodeRadius + labelOffsetY
        labelTextPaint.color = if (isOnline) colorTextSecondary else colorTextMuted
        canvas.drawText("本机", leftX, labelY, labelTextPaint)
        canvas.drawText("电脑", rightX, labelY, labelTextPaint)
    }

    private fun drawPhoneNode(canvas: Canvas, cx: Float, cy: Float, strokeColor: Int, iconColor: Int) {
        canvas.drawCircle(cx, cy, nodeRadius, nodeFillPaint)
        nodeStrokePaint.color = strokeColor
        canvas.drawCircle(cx, cy, nodeRadius, nodeStrokePaint)

        // 极简手机线框
        glyphPaint.color = iconColor
        val hw = MotionPolicy.dp(this, 4.4f)
        val hh = MotionPolicy.dp(this, 7.2f)
        glyphRect.set(cx - hw, cy - hh, cx + hw, cy + hh)
        val r = MotionPolicy.dp(this, 1.8f)
        canvas.drawRoundRect(glyphRect, r, r, glyphPaint)
        canvas.drawLine(
            cx - MotionPolicy.dp(this, 1.4f),
            cy + hh - MotionPolicy.dp(this, 2.2f),
            cx + MotionPolicy.dp(this, 1.4f),
            cy + hh - MotionPolicy.dp(this, 2.2f),
            glyphPaint
        )
    }

    private fun drawDesktopNode(canvas: Canvas, cx: Float, cy: Float, strokeColor: Int, iconColor: Int) {
        canvas.drawCircle(cx, cy, nodeRadius, nodeFillPaint)
        nodeStrokePaint.color = strokeColor
        canvas.drawCircle(cx, cy, nodeRadius, nodeStrokePaint)

        // 极简显示器线框
        glyphPaint.color = iconColor
        val hw = MotionPolicy.dp(this, 6.8f)
        val hh = MotionPolicy.dp(this, 4.6f)
        val topOffset = MotionPolicy.dp(this, 1.4f)
        glyphRect.set(cx - hw, cy - hh - topOffset, cx + hw, cy + hh - topOffset)
        val r = MotionPolicy.dp(this, 1.6f)
        canvas.drawRoundRect(glyphRect, r, r, glyphPaint)
        val standTop = cy + hh - topOffset
        val standBottom = standTop + MotionPolicy.dp(this, 3.0f)
        canvas.drawLine(cx, standTop, cx, standBottom, glyphPaint)
        canvas.drawLine(
            cx - MotionPolicy.dp(this, 3.5f),
            standBottom,
            cx + MotionPolicy.dp(this, 3.5f),
            standBottom,
            glyphPaint
        )
    }
}
