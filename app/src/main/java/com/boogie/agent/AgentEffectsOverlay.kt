package com.boogie.agent

import android.content.Context
import android.graphics.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class AgentEffectsOverlay(private val context: Context) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var effectView: EffectCanvasView? = null
    @Volatile private var attached = false
    @Volatile private var active = false
    @Volatile private var screenshotHidden = false

    fun isShowing(): Boolean = attached && active && !screenshotHidden

    fun setActive(enabled: Boolean) {
        active = enabled
        mainHandler.post {
            if (enabled) {
                ensureAttached()
                effectView?.setGlowTarget(true)
            } else {
                effectView?.setGlowTarget(false)
            }
        }
    }

    fun setScreenshotHidden(hidden: Boolean) {
        screenshotHidden = hidden
        mainHandler.post {
            effectView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        }
    }

    fun showTap(x: Float, y: Float) {
        mainHandler.post {
            ensureAttached()
            effectView?.triggerTap(x, y)
        }
    }

    fun showSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 320L) {
        mainHandler.post {
            ensureAttached()
            effectView?.triggerSwipe(x1, y1, x2, y2, durationMs)
        }
    }

    fun destroy() {
        active = false
        mainHandler.post { detachNow() }
    }

    private fun ensureAttached() {
        if (attached && effectView != null) {
            effectView?.visibility = if (screenshotHidden) View.INVISIBLE else View.VISIBLE
            return
        }
        try {
            val view = EffectCanvasView(context) { if (!active) detachNow() }
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            wm.addView(view, lp)
            effectView = view
            attached = true
            if (screenshotHidden) view.visibility = View.INVISIBLE
        } catch (_: Exception) {
            attached = false
            effectView = null
        }
    }

    private fun detachNow() {
        val v = effectView ?: return
        effectView = null
        attached = false
        try { wm.removeViewImmediate(v) } catch (_: Exception) {
            try { wm.removeView(v) } catch (_: Exception) {}
        }
    }

    private data class TapRipple(val x: Float, val y: Float, val startMs: Long, val durationMs: Long = 520L)
    private data class SwipeTrail(
        val x1: Float, val y1: Float, val x2: Float, val y2: Float,
        val startMs: Long, val moveMs: Long, val fadeMs: Long = 440L
    )

    private class EffectCanvasView(
        ctx: Context,
        private val onFullyIdle: () -> Unit
    ) : View(ctx) {

        private val d = ctx.resources.displayMetrics.density
        private fun dp(v: Float): Float = v * d

        private var baseHue = 275f
        private var baseSat = 0.65f
        private var baseLight = 0.72f
        private var sweepColors = IntArray(6)
        private var sweepShader: SweepGradient? = null
        private val shaderMatrix = Matrix()
        private var lastW = 0
        private var lastH = 0
        private var cornerRadiusPx = dp(28f)

        private var glowTarget = false
        private var glowAlpha = 0f
        private var lastFrameMs = 0L
        private var actionBoost = 0f

        private val taps = ArrayList<TapRipple>()
        private val swipes = ArrayList<SwipeTrail>()

        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val rectF = RectF()

        init {
            refreshPalette()
            isClickable = false
            isFocusable = false
        }

        private fun refreshPalette() {
            val pal = DynamicTheme.getPalette(context)
            val hsl = colorToHsl(pal.primary)
            baseHue = hsl[0]
            baseSat = hsl[1].coerceIn(0.35f, 0.92f)
            baseLight = hsl[2].coerceIn(0.50f, 0.85f)
            val c1 = hslToColor((baseHue - 18f + 360f) % 360f, (baseSat + 0.14f).coerceAtMost(1f), (baseLight + 0.12f).coerceAtMost(0.94f))
            val c2 = hslToColor(baseHue, (baseSat + 0.08f).coerceAtMost(1f), baseLight)
            val c3 = hslToColor((baseHue + 20f) % 360f, (baseSat + 0.18f).coerceAtMost(1f), (baseLight - 0.10f).coerceAtLeast(0.38f))
            val c4 = hslToColor((baseHue + 6f) % 360f, (baseSat * 0.78f).coerceAtLeast(0.28f), (baseLight + 0.16f).coerceAtMost(0.96f))
            val c5 = hslToColor((baseHue - 10f + 360f) % 360f, (baseSat + 0.12f).coerceAtMost(1f), (baseLight - 0.06f).coerceAtLeast(0.42f))
            sweepColors = intArrayOf(c1, c2, c3, c4, c5, c1)
            sweepShader = null
        }

        fun setGlowTarget(on: Boolean) {
            if (on && !glowTarget) refreshPalette()
            glowTarget = on
            postInvalidateOnAnimation()
        }

        fun triggerTap(x: Float, y: Float) {
            taps.add(TapRipple(x, y, SystemClock.uptimeMillis()))
            if (taps.size > 10) taps.removeAt(0)
            actionBoost = 1f
            postInvalidateOnAnimation()
        }

        fun triggerSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
            swipes.add(SwipeTrail(x1, y1, x2, y2, SystemClock.uptimeMillis(), durationMs.coerceIn(140L, 1200L)))
            if (swipes.size > 6) swipes.removeAt(0)
            actionBoost = 1f
            postInvalidateOnAnimation()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            updateCornerRadius()
        }

        private fun updateCornerRadius() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val rc = rootWindowInsets?.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)
                    if (rc != null && rc.radius > 0) cornerRadiusPx = rc.radius.toFloat()
                } catch (_: Exception) {}
            }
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

            val target = if (glowTarget) 1f else 0f
            glowAlpha = if (glowAlpha < target) min(target, glowAlpha + dtSec * 3.2f) else max(target, glowAlpha - dtSec * 2.6f)
            if (actionBoost > 0f) actionBoost = max(0f, actionBoost - dtSec * 2.4f)

            if (glowAlpha > 0.005f) {
                val angle = ((now % 6400L) / 6400f) * 360f
                val pulse = 0.5f + 0.5f * sin((now / 1000.0) * (2.0 * PI / 2.2)).toFloat()
                val breathe = 0.74f + 0.26f * pulse + 0.22f * actionBoost
                shaderMatrix.reset()
                shaderMatrix.setRotate(angle, w * 0.5f, h * 0.5f)
                sweepShader?.setLocalMatrix(shaderMatrix)
                borderPaint.shader = sweepShader

                val maxSpread = dp(17f) * (0.86f + 0.18f * pulse + 0.14f * actionBoost)
                for (i in 5 downTo 1) {
                    val frac = i / 5f
                    val strokeW = maxSpread * frac
                    val alphaF = (1f - frac * 0.78f) * 0.44f * glowAlpha * breathe
                    borderPaint.strokeWidth = strokeW
                    borderPaint.alpha = (alphaF * 255f).toInt().coerceIn(0, 255)
                    val inset = strokeW * 0.36f
                    rectF.set(inset, inset, w - inset, h - inset)
                    val r = (cornerRadiusPx - inset * 0.5f).coerceAtLeast(dp(12f))
                    canvas.drawRoundRect(rectF, r, r, borderPaint)
                }
                borderPaint.strokeWidth = dp(2.4f) * (0.9f + 0.25f * pulse)
                borderPaint.alpha = (glowAlpha * (195 + 50 * pulse + 30 * actionBoost)).toInt().coerceIn(0, 255)
                val edgeInset = dp(1.2f)
                rectF.set(edgeInset, edgeInset, w - edgeInset, h - edgeInset)
                canvas.drawRoundRect(rectF, cornerRadiusPx, cornerRadiusPx, borderPaint)
            }

            val primaryBright = hslToColor(baseHue, (baseSat + 0.12f).coerceAtMost(1f), (baseLight + 0.14f).coerceAtMost(0.95f))
            val primaryCore = hslToColor(baseHue, 0.18f, 0.98f)

            val swipeIt = swipes.iterator()
            while (swipeIt.hasNext()) {
                val sw = swipeIt.next()
                val elapsed = now - sw.startMs
                if (elapsed >= sw.moveMs + sw.fadeMs) { swipeIt.remove(); continue }
                val moveT = (elapsed.toFloat() / sw.moveMs.toFloat()).coerceIn(0f, 1f)
                val eased = 1f - (1f - moveT) * (1f - moveT)
                val cx = sw.x1 + (sw.x2 - sw.x1) * eased
                val cy = sw.y1 + (sw.y2 - sw.y1) * eased

                val tailT = ((elapsed - sw.moveMs * 0.35f).coerceAtLeast(0f) / (sw.moveMs * 0.65f + sw.fadeMs)).coerceIn(0f, 1f)
                val tailEased = tailT * tailT
                val tx = sw.x1 + (sw.x2 - sw.x1) * tailEased
                val ty = sw.y1 + (sw.y2 - sw.y1) * tailEased
                val fadeOut = if (elapsed <= sw.moveMs) 1f else (1f - (elapsed - sw.moveMs).toFloat() / sw.fadeMs.toFloat()).coerceIn(0f, 1f)

                val tailCol = Color.argb(0, Color.red(primaryBright), Color.green(primaryBright), Color.blue(primaryBright))
                val headCol = Color.argb((fadeOut * 210).toInt().coerceIn(0, 255), Color.red(primaryBright), Color.green(primaryBright), Color.blue(primaryBright))
                trailPaint.shader = LinearGradient(tx, ty, cx, cy, tailCol, headCol, Shader.TileMode.CLAMP)
                trailPaint.strokeWidth = dp(10f) * fadeOut
                canvas.drawLine(tx, ty, cx, cy, trailPaint)
                trailPaint.shader = null
                drawPhantomDot(canvas, cx, cy, fadeOut, primaryBright, primaryCore)
            }

            val tapIt = taps.iterator()
            while (tapIt.hasNext()) {
                val tp = tapIt.next()
                val elapsed = now - tp.startMs
                if (elapsed >= tp.durationMs) { tapIt.remove(); continue }
                val t = (elapsed.toFloat() / tp.durationMs.toFloat()).coerceIn(0f, 1f)
                val easeOut = 1f - (1f - t) * (1f - t) * (1f - t)
                val alpha = (1f - t).coerceIn(0f, 1f)

                ringPaint.color = primaryBright
                ringPaint.strokeWidth = dp(3.0f) * (1f - t * 0.65f)
                ringPaint.alpha = (alpha * 225f).toInt().coerceIn(0, 255)
                canvas.drawCircle(tp.x, tp.y, dp(10f) + dp(30f) * easeOut, ringPaint)

                ringPaint.strokeWidth = dp(5.5f) * (1f - t * 0.5f)
                ringPaint.alpha = (alpha * 90f).toInt().coerceIn(0, 255)
                canvas.drawCircle(tp.x, tp.y, dp(6f) + dp(19f) * easeOut, ringPaint)

                val dotAlpha = 1f - (t * 1.25f).coerceAtMost(1f)
                if (dotAlpha > 0.02f) drawPhantomDot(canvas, tp.x, tp.y, dotAlpha, primaryBright, primaryCore)
            }

            if (glowTarget || glowAlpha > 0.005f || taps.isNotEmpty() || swipes.isNotEmpty()) {
                postInvalidateOnAnimation()
            } else {
                lastFrameMs = 0L
                onFullyIdle()
            }
        }

        private fun drawPhantomDot(canvas: Canvas, x: Float, y: Float, alpha: Float, glowColor: Int, coreColor: Int) {
            corePaint.color = glowColor
            corePaint.alpha = (alpha * 70f).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, dp(15f), corePaint)
            corePaint.alpha = (alpha * 145f).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, dp(9.5f), corePaint)
            corePaint.color = coreColor
            corePaint.alpha = (alpha * 245f).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, dp(5.2f), corePaint)
        }
    }

    companion object {
        fun colorToHsl(color: Int): FloatArray {
            val r = Color.red(color) / 255f
            val g = Color.green(color) / 255f
            val b = Color.blue(color) / 255f
            val maxC = max(r, max(g, b))
            val minC = min(r, min(g, b))
            val d = maxC - minC
            val l = (maxC + minC) * 0.5f
            val s = if (d == 0f) 0f else d / (1f - abs(2f * l - 1f))
            val h = when {
                d == 0f -> 0f
                maxC == r -> 60f * (((g - b) / d) % 6f)
                maxC == g -> 60f * (((b - r) / d) + 2f)
                else -> 60f * (((r - g) / d) + 4f)
            }
            return floatArrayOf((h + 360f) % 360f, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))
        }

        fun hslToColor(h: Float, s: Float, l: Float, alpha: Int = 255): Int {
            val hue = ((h % 360f) + 360f) % 360f
            val sat = s.coerceIn(0f, 1f)
            val lig = l.coerceIn(0f, 1f)
            val c = (1f - abs(2f * lig - 1f)) * sat
            val x = c * (1f - abs((hue / 60f) % 2f - 1f))
            val m = lig - c * 0.5f
            val (r1, g1, b1) = when {
                hue < 60f -> Triple(c, x, 0f)
                hue < 120f -> Triple(x, c, 0f)
                hue < 180f -> Triple(0f, c, x)
                hue < 240f -> Triple(0f, x, c)
                hue < 300f -> Triple(x, 0f, c)
                else -> Triple(c, 0f, x)
            }
            return Color.argb(
                alpha.coerceIn(0, 255),
                ((r1 + m) * 255f).toInt().coerceIn(0, 255),
                ((g1 + m) * 255f).toInt().coerceIn(0, 255),
                ((b1 + m) * 255f).toInt().coerceIn(0, 255)
            )
        }
    }
}
