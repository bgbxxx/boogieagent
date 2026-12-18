package com.boogie.agent

import android.content.Context
import android.graphics.*
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import kotlin.math.*

class AssistEdgeGlowView(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    private var sweepShader: SweepGradient? = null
    private var sweepColors = IntArray(6)
    private val shaderMatrix = Matrix()
    private var lastW = 0
    private var lastH = 0
    private var cornerRadiusPx = dp(28f)

    private var targetOn = false
    private var progress = 0f
    private var lastFrameMs = 0L

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rectF = RectF()

    init {
        val pal = DynamicTheme.getPalette(ctx)
        val hsl = AgentEffectsOverlay.colorToHsl(pal.primary)
        val h = hsl[0]
        val s = hsl[1].coerceIn(0.35f, 0.92f)
        val l = hsl[2].coerceIn(0.50f, 0.85f)
        val c1 = AgentEffectsOverlay.hslToColor((h - 18f + 360f) % 360f, (s + 0.14f).coerceAtMost(1f), (l + 0.12f).coerceAtMost(0.94f))
        val c2 = AgentEffectsOverlay.hslToColor(h, (s + 0.08f).coerceAtMost(1f), l)
        val c3 = AgentEffectsOverlay.hslToColor((h + 20f) % 360f, (s + 0.18f).coerceAtMost(1f), (l - 0.10f).coerceAtLeast(0.38f))
        val c4 = AgentEffectsOverlay.hslToColor((h + 6f) % 360f, (s * 0.78f).coerceAtLeast(0.28f), (l + 0.16f).coerceAtMost(0.96f))
        val c5 = AgentEffectsOverlay.hslToColor((h - 10f + 360f) % 360f, (s + 0.12f).coerceAtMost(1f), (l - 0.06f).coerceAtLeast(0.42f))
        sweepColors = intArrayOf(c1, c2, c3, c4, c5, c1)
        isClickable = false
        isFocusable = false
    }

    fun setVisibleTarget(on: Boolean) {
        targetOn = on
        postInvalidateOnAnimation()
    }

    private fun updateCornerRadius() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val rc = rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
                if (rc != null && rc.radius > 0) cornerRadiusPx = rc.radius.toFloat()
            } catch (_: Exception) {}
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateCornerRadius()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        if (w != lastW || h != lastH || sweepShader == null) {
            lastW = w
            lastH = h
            updateCornerRadius()
            sweepShader = SweepGradient(w * 0.5f, h * 0.5f, sweepColors, null)
        }
        val now = SystemClock.uptimeMillis()
        val dtSec = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs).coerceIn(1L, 80L) / 1000f)
        lastFrameMs = now

        val target = if (targetOn) 1f else 0f
        progress = if (progress < target) min(target, progress + dtSec * 3.2f) else max(target, progress - dtSec * 3.4f)

        if (progress > 0.005f) {
            val ease = if (targetOn) {
                val inv = 1f - progress
                1f - inv * inv * inv
            } else {
                progress * progress * (3f - 2f * progress)
            }
            val angle = ((now % 6400L) / 6400f) * 360f
            val pulse = 0.5f + 0.5f * sin((now / 1000.0) * (2.0 * PI / 2.2)).toFloat()
            val breathe = 0.78f + 0.22f * pulse
            shaderMatrix.reset()
            shaderMatrix.setRotate(angle, w * 0.5f, h * 0.5f)
            sweepShader?.setLocalMatrix(shaderMatrix)
            borderPaint.shader = sweepShader

            val maxSpread = dp(17f) * (0.88f + 0.16f * pulse)
            val slideOutDist = maxSpread * 1.18f + dp(10f)
            val slideOffset = -(1f - ease) * slideOutDist
            val vis = (ease * 1.35f).coerceIn(0f, 1f)

            for (i in 5 downTo 1) {
                val frac = i / 5f
                val strokeW = maxSpread * frac
                borderPaint.strokeWidth = strokeW
                borderPaint.alpha = ((1f - frac * 0.78f) * 0.44f * vis * breathe * 255f).toInt().coerceIn(0, 255)
                val inset = strokeW * 0.36f + slideOffset
                rectF.set(inset, inset, w - inset, h - inset)
                val r = (cornerRadiusPx - inset * 0.5f).coerceAtLeast(dp(12f))
                canvas.drawRoundRect(rectF, r, r, borderPaint)
            }
            borderPaint.strokeWidth = dp(2.4f) * (0.9f + 0.22f * pulse)
            borderPaint.alpha = (vis * (195 + 50 * pulse)).toInt().coerceIn(0, 255)
            val edgeInset = dp(1.2f) + slideOffset
            rectF.set(edgeInset, edgeInset, w - edgeInset, h - edgeInset)
            val edgeR = (cornerRadiusPx - slideOffset * 0.5f).coerceAtLeast(dp(12f))
            canvas.drawRoundRect(rectF, edgeR, edgeR, borderPaint)
        }
        if (targetOn || progress > 0.005f) {
            postInvalidateOnAnimation()
        } else {
            lastFrameMs = 0L
        }
    }
}

class AssistLassoView(
    ctx: Context,
    pal: ExpressivePalette,
    private val onSelected: (RectF) -> Unit
) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    private val drawPath = Path()
    private var minX = Float.MAX_VALUE
    private var minY = Float.MAX_VALUE
    private var maxX = 0f
    private var maxY = 0f
    private var hasPoints = false
    private var flashRect: RectF? = null
    private var flashStartMs = 0L

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = pal.primary
        strokeWidth = dp(11f)
        alpha = 115
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.WHITE
        strokeWidth = dp(3.4f)
        alpha = 240
    }
    private val boxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = pal.primary
    }

    fun resetPath() {
        drawPath.reset()
        hasPoints = false
        flashRect = null
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                drawPath.reset()
                drawPath.moveTo(x, y)
                minX = x; maxX = x; minY = y; maxY = y
                hasPoints = true
                flashRect = null
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!hasPoints) return false
                drawPath.lineTo(x, y)
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!hasPoints) return false
                hasPoints = false
                var l = minX; var t = minY; var r = maxX; var b = maxY
                if (r - l < dp(36f) && b - t < dp(36f)) {
                    val half = dp(78f)
                    l = (x - half).coerceAtLeast(0f)
                    r = (x + half).coerceAtMost(width.toFloat())
                    t = (y - half).coerceAtLeast(0f)
                    b = (y + half).coerceAtMost(height.toFloat())
                }
                val rect = RectF(l, t, r, b)
                flashRect = rect
                flashStartMs = SystemClock.uptimeMillis()
                drawPath.reset()
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                postInvalidateOnAnimation()
                onSelected(rect)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.argb(68, 0, 0, 0))
        if (hasPoints) {
            canvas.drawPath(drawPath, glowPaint)
            canvas.drawPath(drawPath, corePaint)
        }
        val fr = flashRect
        if (fr != null) {
            val el = SystemClock.uptimeMillis() - flashStartMs
            if (el < 280L) {
                val a = (1f - el / 280f).coerceIn(0f, 1f)
                boxFillPaint.alpha = (a * 55f).toInt()
                canvas.drawRoundRect(fr, dp(16f), dp(16f), boxFillPaint)
                glowPaint.alpha = (a * 160f).toInt()
                canvas.drawRoundRect(fr, dp(16f), dp(16f), glowPaint)
                corePaint.alpha = (a * 245f).toInt()
                canvas.drawRoundRect(fr, dp(16f), dp(16f), corePaint)
                glowPaint.alpha = 115
                corePaint.alpha = 240
                postInvalidateOnAnimation()
            } else {
                flashRect = null
            }
        }
    }
}
