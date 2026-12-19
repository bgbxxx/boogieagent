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
import kotlin.math.*
import kotlin.random.Random

class AgentEffectsOverlay(private val context: Context) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var effectView: EffectCanvasView? = null
    @Volatile private var attached = false
    @Volatile private var active = false
    @Volatile private var screenshotHidden = false
    @Volatile private var destroyed = false
    @Volatile private var normAnchors: List<PointF> = emptyList()

    fun isShowing(): Boolean = attached && active && !screenshotHidden

    fun setActive(enabled: Boolean) {
        val wasActive = active
        active = enabled
        if (enabled && !wasActive) {
            normAnchors = generateStarField(25)
        } else if (!enabled) {
            normAnchors = emptyList()
        }
        val snapshotAnchors = normAnchors
        mainHandler.post {
            if (enabled) {
                ensureAttached()
                effectView?.setGlowTarget(true, snapshotAnchors)
            } else {
                effectView?.setGlowTarget(false, emptyList())
            }
        }
    }

    fun setScreenshotHidden(hidden: Boolean) {
        screenshotHidden = false
    }

    fun dimEdgeNear(x: Float, y: Float, holdMs: Long = 680L) {
        if (!active || destroyed) return
        val dm = context.resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(1f)
        val h = dm.heightPixels.toFloat().coerceAtLeast(1f)
        val margin = 34f * dm.density
        if (x >= margin && x <= (w - margin) && y >= margin && y <= (h - margin)) return
        mainHandler.post {
            effectView?.triggerEdgeLocalDim(x, y, holdMs)
        }
    }

    fun moveCursorTo(x: Float, y: Float): Long {
        val dm = context.resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(1f)
        val h = dm.heightPixels.toFloat().coerceAtLeast(1f)
        val anchors = normAnchors.ifEmpty {
            generateStarField(25).also { normAnchors = it }
        }
        var minDist = Float.MAX_VALUE
        for (a in anchors) {
            val d = hypot(x - a.x * w, y - a.y * h)
            if (d < minDist) minDist = d
        }
        if (minDist < 22f) {
            mainHandler.post {
                ensureAttached()
                effectView?.dispatchMove(x, y, 70L)
            }
            return 0L
        }
        val durMs = (105L + (minDist / 10.5f).toLong()).coerceIn(115L, 210L)
        mainHandler.post {
            ensureAttached()
            effectView?.dispatchMove(x, y, durMs)
        }
        return durMs
    }

    fun showTap(x: Float, y: Float) {
        mainHandler.post {
            ensureAttached()
            effectView?.dispatchTap(x, y)
        }
    }

    fun showSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 320L) {
        mainHandler.post {
            ensureAttached()
            effectView?.dispatchSwipe(x1, y1, x2, y2, durationMs)
        }
    }

    fun destroy() {
        destroyed = true
        active = false
        normAnchors = emptyList()
        mainHandler.removeCallbacksAndMessages(null)
        if (Looper.myLooper() == Looper.getMainLooper()) detachNow() else mainHandler.post { detachNow() }
    }

    private fun generateStarField(count: Int): List<PointF> {
        val pts = ArrayList<PointF>(count)
        for (i in 0 until count) {
            var bestX = 0.5f
            var bestY = 0.5f
            var bestScore = -1f
            val tries = if (i == 0) 1 else 28
            for (t in 0 until tries) {
                val cx = 0.08f + Random.nextFloat() * 0.84f
                val cy = 0.07f + Random.nextFloat() * 0.86f
                var minD = Float.MAX_VALUE
                for (p in pts) {
                    val dx = (cx - p.x) * 0.56f
                    val dy = (cy - p.y)
                    val d = dx * dx + dy * dy
                    if (d < minD) minD = d
                }
                if (minD > bestScore) {
                    bestScore = minD
                    bestX = cx
                    bestY = cy
                }
            }
            pts.add(PointF(bestX, bestY))
        }
        return pts
    }

    private fun ensureAttached() {
        if (destroyed) return
        if (attached && effectView != null) {
            effectView?.visibility = View.VISIBLE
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
            if (screenshotHidden) view.setCaptureDim(true)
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

    private data class TapRipple(val x: Float, val y: Float, val startMs: Long, val durationMs: Long = 540L)
    private data class SwipeTrail(
        val x1: Float, val y1: Float, val x2: Float, val y2: Float,
        val startMs: Long, val moveMs: Long, val fadeMs: Long = 640L
    )
    private class StarCursor(
        var nx: Float,
        var ny: Float,
        var vx: Float,
        var vy: Float,
        val speedNorm: Float,
        val turnFreq: Float,
        val turnPhase: Float,
        val phase: Float,
        val pulsePeriodSec: Float,
        val sizeMul: Float,
        val spawnDelayMs: Long
    ) {
        var curX = 0f
        var curY = 0f
        var initialized = false
        var state = 0 // 0=IDLE, 1=FLYING, 2=HOLDING, 3=SWIPING, 4=RETURNING
        var fx1 = 0f; var fy1 = 0f; var fcx = 0f; var fcy = 0f; var fx2 = 0f; var fy2 = 0f
        var flightStartMs = 0L
        var flightDurMs = 160L
        var targetX = 0f; var targetY = 0f
        var holdUntilMs = 0L
        var tapOnArrival = false
        var returnAfterHold = false
        var swipeStartMs = 0L
        var swipeMoveMs = 300L
        var sx1 = 0f; var sy1 = 0f; var sx2 = 0f; var sy2 = 0f
        var tapKick = 0f
    }

    private class EffectCanvasView(
        ctx: Context,
        private val onFullyIdle: () -> Unit
    ) : View(ctx) {

        private val d = ctx.resources.displayMetrics.density
        private fun dp(v: Float): Float = v * d

        private var baseHue = 275f
        private var baseSat = 0.65f
        private var baseLight = 0.72f
        private var primaryBright = Color.WHITE
        private var primaryCore = Color.WHITE
        private var primaryGlow = Color.WHITE
        private var sweepColors = IntArray(6)
        private var sweepShader: SweepGradient? = null
        private val shaderMatrix = Matrix()
        private var lastW = 0
        private var lastH = 0
        private var cornerRadiusPx = dp(28f)

        private var glowTarget = false
        private var glowAlpha = 0f
        private var lastFrameMs = 0L
        private var spawnFieldMs = 0L
        private var actionBoost = 0f
        private var captureDimActive = false
        private var captureDim = 0f
        private var captureHoldUntilMs = 0L
        private val releaseDimRunnable = Runnable { captureDimActive = false; postInvalidateOnAnimation() }
        private var edgeDimX = 0f
        private var edgeDimY = 0f
        private var edgeDimAlpha = 0f
        private var edgeDimActive = false
        private var edgeDimUntilMs = 0L
        private var lastEdgeDimX = -1f
        private var lastEdgeDimY = -1f
        private var edgeDimShader: RadialGradient? = null
        private val edgeDimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
        }

        private val stars = ArrayList<StarCursor>()
        private val taps = ArrayList<TapRipple>()
        private val swipes = ArrayList<SwipeTrail>()

        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val rectF = RectF()
        private val flightPath = Path()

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
            primaryBright = hslToColor(baseHue, (baseSat + 0.12f).coerceAtMost(1f), (baseLight + 0.14f).coerceAtMost(0.95f))
            primaryCore = hslToColor(baseHue, 0.18f, 0.98f)
            primaryGlow = hslToColor((baseHue + 10f) % 360f, (baseSat + 0.18f).coerceAtMost(1f), (baseLight + 0.08f).coerceAtMost(0.92f))
            sweepShader = null
        }

        private fun ensureStars(anchors: List<PointF>) {
            if (anchors.isEmpty() && stars.isNotEmpty()) return
            val src = if (anchors.isNotEmpty()) anchors else List(25) {
                PointF(0.08f + Random.nextFloat() * 0.84f, 0.07f + Random.nextFloat() * 0.86f)
            }
            stars.clear()
            for (p in src) {
                val ang = Random.nextFloat() * (2f * PI.toFloat())
                val spd = 0.017f + Random.nextFloat() * 0.017f
                stars.add(
                    StarCursor(
                        nx = p.x, ny = p.y,
                        vx = cos(ang) * spd, vy = sin(ang) * spd * 0.56f,
                        speedNorm = spd,
                        turnFreq = 0.28f + Random.nextFloat() * 0.42f,
                        turnPhase = Random.nextFloat() * (2f * PI.toFloat()),
                        phase = Random.nextFloat() * (2f * PI.toFloat()),
                        pulsePeriodSec = 1.65f + Random.nextFloat() * 1.45f,
                        sizeMul = 0.62f + Random.nextFloat() * 0.28f,
                        spawnDelayMs = Random.nextLong(0L, 300L)
                    )
                )
            }
            spawnFieldMs = SystemClock.uptimeMillis()
        }

        fun setCaptureDim(dim: Boolean) {
            removeCallbacks(releaseDimRunnable)
            if (dim) {
                captureDimActive = true
                captureHoldUntilMs = SystemClock.uptimeMillis() + 850L
                postInvalidateOnAnimation()
            } else {
                val wait = (captureHoldUntilMs - SystemClock.uptimeMillis()).coerceAtLeast(0L)
                if (wait > 0L) postDelayed(releaseDimRunnable, wait) else {
                    captureDimActive = false
                    postInvalidateOnAnimation()
                }
            }
        }

        fun triggerEdgeLocalDim(x: Float, y: Float, holdMs: Long) {
            edgeDimX = x
            edgeDimY = y
            edgeDimActive = true
            edgeDimUntilMs = SystemClock.uptimeMillis() + holdMs
            postInvalidateOnAnimation()
        }

        fun setGlowTarget(on: Boolean, anchors: List<PointF>) {
            if (on && !glowTarget) {
                refreshPalette()
                ensureStars(anchors)
            }
            glowTarget = on
            postInvalidateOnAnimation()
        }

        private fun screenW(): Float = (if (width > 0) width else context.resources.displayMetrics.widthPixels).toFloat()
        private fun screenH(): Float = (if (height > 0) height else context.resources.displayMetrics.heightPixels).toFloat()

        private fun starHomeX(s: StarCursor): Float = s.nx * screenW()
        private fun starHomeY(s: StarCursor): Float = s.ny * screenH()

        private fun startBezier(s: StarCursor, toX: Float, toY: Float, durMs: Long, newState: Int) {
            val sx = if (s.initialized) s.curX else starHomeX(s)
            val sy = if (s.initialized) s.curY else starHomeY(s)
            val dx = toX - sx
            val dy = toY - sy
            val dist = hypot(dx, dy)
            val mx = (sx + toX) * 0.5f
            val my = (sy + toY) * 0.5f
            val w = screenW(); val h = screenH()
            var nx = if (dist > 1f) -dy / dist else 0f
            var ny = if (dist > 1f) dx / dist else 1f
            if (nx * (w * 0.5f - mx) + ny * (h * 0.5f - my) < 0f) {
                nx = -nx; ny = -ny
            }
            val bend = (dist * 0.14f).coerceIn(dp(10f), dp(52f))
            s.fx1 = sx; s.fy1 = sy
            s.fcx = mx + nx * bend; s.fcy = my + ny * bend
            s.fx2 = toX; s.fy2 = toY
            s.flightStartMs = SystemClock.uptimeMillis()
            s.flightDurMs = durMs.coerceAtLeast(80L)
            s.state = newState
            s.initialized = true
        }

        private fun pickNearestStar(x: Float, y: Float): StarCursor? {
            if (stars.isEmpty()) ensureStars(emptyList())
            val preferred = stars.filter { it.state == 0 || it.state == 4 }.ifEmpty { stars }
            return preferred.minByOrNull { s ->
                val sx = if (s.initialized) s.curX else starHomeX(s)
                val sy = if (s.initialized) s.curY else starHomeY(s)
                hypot(x - sx, y - sy)
            }
        }

        fun dispatchMove(x: Float, y: Float, durMs: Long) {
            val s = pickNearestStar(x, y) ?: return
            s.targetX = x
            s.targetY = y
            s.tapOnArrival = false
            s.returnAfterHold = true
            s.holdUntilMs = SystemClock.uptimeMillis() + durMs + 850L
            startBezier(s, x, y, durMs, 1)
            actionBoost = max(actionBoost, 0.7f)
            postInvalidateOnAnimation()
        }

        fun dispatchTap(x: Float, y: Float) {
            val now = SystemClock.uptimeMillis()
            val existing = stars.firstOrNull { (it.state == 1 || it.state == 2) && hypot(it.targetX - x, it.targetY - y) <= dp(56f) }
            if (existing != null) {
                existing.curX = x
                existing.curY = y
                existing.targetX = x
                existing.targetY = y
                existing.state = 2
                existing.tapOnArrival = false
                existing.returnAfterHold = true
                existing.holdUntilMs = now + 170L
                existing.tapKick = 1f
                taps.add(TapRipple(x, y, now))
                if (taps.size > 10) taps.removeAt(0)
            } else {
                val s = pickNearestStar(x, y)
                if (s != null) {
                    val sx = if (s.initialized) s.curX else starHomeX(s)
                    val sy = if (s.initialized) s.curY else starHomeY(s)
                    val dist = hypot(x - sx, y - sy)
                    if (dist < dp(24f)) {
                        s.curX = x; s.curY = y; s.state = 2
                        s.returnAfterHold = true
                        s.holdUntilMs = now + 170L
                        s.tapKick = 1f
                        taps.add(TapRipple(x, y, now))
                        if (taps.size > 10) taps.removeAt(0)
                    } else {
                        val quick = (95L + (dist / 13f).toLong()).coerceIn(105L, 175L)
                        s.targetX = x; s.targetY = y
                        s.tapOnArrival = true
                        s.returnAfterHold = true
                        s.holdUntilMs = now + quick + 160L
                        startBezier(s, x, y, quick, 1)
                    }
                } else {
                    taps.add(TapRipple(x, y, now))
                }
            }
            actionBoost = 1f
            postInvalidateOnAnimation()
        }

        fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
            val now = SystemClock.uptimeMillis()
            val dur = durationMs.coerceIn(140L, 1200L)
            swipes.add(SwipeTrail(x1, y1, x2, y2, now, dur))
            if (swipes.size > 6) swipes.removeAt(0)
            val s = pickNearestStar(x1, y1)
            if (s != null) {
                s.state = 3
                s.swipeStartMs = now
                s.swipeMoveMs = dur
                s.sx1 = x1; s.sy1 = y1; s.sx2 = x2; s.sy2 = y2
                s.curX = x1; s.curY = y1
                s.initialized = true
            }
            actionBoost = 1f
            postInvalidateOnAnimation()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            updateCornerRadius()
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(releaseDimRunnable)
            super.onDetachedFromWindow()
        }

        private fun updateCornerRadius() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val rc = rootWindowInsets?.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)
                    if (rc != null && rc.radius > 0) cornerRadiusPx = rc.radius.toFloat()
                } catch (_: Exception) {}
            }
        }

        private fun stepStarDrift(now: Long, dtSec: Float, aspect: Float) {
            val tSec = now / 1000.0
            for (i in stars.indices) {
                val s = stars[i]
                val turn = sin(tSec * s.turnFreq + s.turnPhase).toFloat() * 0.55f * dtSec
                val c = cos(turn); val sn = sin(turn)
                var vx = s.vx * c - s.vy * sn
                var vy = s.vx * sn + s.vy * c
                val m = 0.055f
                if (s.nx < m) vx += (m - s.nx) * 0.45f * dtSec else if (s.nx > 1f - m) vx -= (s.nx - (1f - m)) * 0.45f * dtSec
                if (s.ny < m) vy += (m - s.ny) * 0.35f * dtSec else if (s.ny > 1f - m) vy -= (s.ny - (1f - m)) * 0.35f * dtSec
                for (j in stars.indices) {
                    if (i == j) continue
                    val dx = (s.nx - stars[j].nx) * aspect
                    val dy = s.ny - stars[j].ny
                    val d2 = dx * dx + dy * dy
                    if (d2 in 0.00001f..0.021f) {
                        val dist = sqrt(d2)
                        val push = (0.145f - dist) * 0.16f * dtSec / dist
                        vx += dx * push / aspect; vy += dy * push
                    }
                }
                val cur = hypot(vx * aspect, vy).coerceAtLeast(0.0001f)
                val blend = (cur + (s.speedNorm * aspect - cur) * (dtSec * 2.2f).coerceAtMost(1f)) / cur
                s.vx = vx * blend; s.vy = vy * blend
                s.nx = (s.nx + s.vx * dtSec).coerceIn(0.03f, 0.97f)
                s.ny = (s.ny + s.vy * dtSec).coerceIn(0.03f, 0.97f)
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width
            val h = height
            if (w <= 0 || h <= 0) return
            if (w != lastW || h != lastH || sweepShader == null) {
                lastW = w; lastH = h
                updateCornerRadius()
                sweepShader = SweepGradient(w * 0.5f, h * 0.5f, sweepColors, null)
            }

            val now = SystemClock.uptimeMillis()
            val dtSec = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs).coerceIn(1L, 80L) / 1000f)
            lastFrameMs = now

            val target = if (glowTarget) 1f else 0f
            glowAlpha = if (glowAlpha < target) min(target, glowAlpha + dtSec * 2.6f) else max(target, glowAlpha - dtSec * 2.4f)
            if (actionBoost > 0f) actionBoost = max(0f, actionBoost - dtSec * 2.4f)
            if (edgeDimActive && now >= edgeDimUntilMs) edgeDimActive = false
            val edgeDimTgt = if (edgeDimActive) 1f else 0f
            edgeDimAlpha = if (edgeDimAlpha < edgeDimTgt) min(edgeDimTgt, edgeDimAlpha + dtSec * 7.5f) else max(edgeDimTgt, edgeDimAlpha - dtSec * 3.2f)
            val edgeDimMul = 1f
            val starDimMul = 1f

            // 1. Обводка экрана — плавно выезжает из-за краёв и уезжает обратно
            if (glowAlpha > 0.005f) {
                val useEdgeCutout = edgeDimAlpha > 0.005f
                val borderLayer = if (useEdgeCutout) canvas.saveLayer(0f, 0f, w.toFloat(), h.toFloat(), null) else -1
                val edgeEase = if (glowTarget) {
                    val inv = 1f - glowAlpha
                    1f - inv * inv * inv
                } else {
                    glowAlpha * glowAlpha * (3f - 2f * glowAlpha)
                }
                val angle = ((now % 6400L) / 6400f) * 360f
                val pulse = 0.5f + 0.5f * sin((now / 1000.0) * (2.0 * PI / 2.2)).toFloat()
                val breathe = 0.74f + 0.26f * pulse + 0.22f * actionBoost
                shaderMatrix.reset()
                shaderMatrix.setRotate(angle, w * 0.5f, h * 0.5f)
                sweepShader?.setLocalMatrix(shaderMatrix)
                borderPaint.shader = sweepShader

                val maxSpread = dp(17f) * (0.86f + 0.18f * pulse + 0.14f * actionBoost)
                val slideOutDist = maxSpread * 1.18f + dp(10f)
                val slideOffset = -(1f - edgeEase) * slideOutDist
                val edgeVis = (edgeEase * 1.35f).coerceIn(0f, 1f)
                for (i in 5 downTo 1) {
                    val frac = i / 5f
                    val strokeW = maxSpread * frac
                    val alphaF = (1f - frac * 0.78f) * 0.44f * edgeVis * breathe * edgeDimMul
                    borderPaint.strokeWidth = strokeW
                    borderPaint.alpha = (alphaF * 255f).toInt().coerceIn(0, 255)
                    val inset = strokeW * 0.36f + slideOffset
                    rectF.set(inset, inset, w - inset, h - inset)
                    val r = (cornerRadiusPx - inset * 0.5f).coerceAtLeast(dp(12f))
                    canvas.drawRoundRect(rectF, r, r, borderPaint)
                }
                borderPaint.strokeWidth = dp(2.4f) * (0.9f + 0.25f * pulse)
                borderPaint.alpha = (edgeVis * edgeDimMul * (195 + 50 * pulse + 30 * actionBoost)).toInt().coerceIn(0, 255)
                val edgeInset = dp(1.2f) + slideOffset
                rectF.set(edgeInset, edgeInset, w - edgeInset, h - edgeInset)
                val edgeR = (cornerRadiusPx - slideOffset * 0.5f).coerceAtLeast(dp(12f))
                canvas.drawRoundRect(rectF, edgeR, edgeR, borderPaint)
                if (useEdgeCutout) {
                    val rad = dp(54f)
                    if (edgeDimShader == null || lastEdgeDimX != edgeDimX || lastEdgeDimY != edgeDimY) {
                        lastEdgeDimX = edgeDimX
                        lastEdgeDimY = edgeDimY
                        edgeDimShader = RadialGradient(
                            edgeDimX, edgeDimY, rad,
                            intArrayOf(Color.argb(235, 0, 0, 0), Color.argb(140, 0, 0, 0), Color.TRANSPARENT),
                            floatArrayOf(0f, 0.55f, 1f),
                            Shader.TileMode.CLAMP
                        )
                    }
                    edgeDimPaint.shader = edgeDimShader
                    edgeDimPaint.alpha = (edgeDimAlpha * 255f).toInt().coerceIn(0, 255)
                    canvas.drawCircle(edgeDimX, edgeDimY, rad, edgeDimPaint)
                    canvas.restoreToCount(borderLayer)
                }
            }


            // 2. Свайпы
            val swipeIt = swipes.iterator()
            while (swipeIt.hasNext()) {
                val sw = swipeIt.next()
                val elapsed = now - sw.startMs
                if (elapsed >= sw.moveMs + sw.fadeMs) { swipeIt.remove(); continue }
                val dx = sw.x2 - sw.x1
                val dy = sw.y2 - sw.y1
                val totalLen = hypot(dx, dy)
                val angleDeg = (atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI).toFloat()
                val brushR = dp(12.5f)
                canvas.save()
                canvas.translate(sw.x1, sw.y1)
                canvas.rotate(angleDeg)
                if (elapsed <= sw.moveMs) {
                    val moveT = (elapsed.toFloat() / sw.moveMs.toFloat()).coerceIn(0f, 1f)
                    val eased = 1f - (1f - moveT) * (1f - moveT)
                    val curLen = totalLen * eased
                    val auraR = brushR + dp(6.5f)
                    corePaint.color = primaryGlow; corePaint.alpha = 58
                    rectF.set(-auraR, -auraR, curLen + auraR, auraR)
                    canvas.drawRoundRect(rectF, auraR, auraR, corePaint)
                    corePaint.color = primaryBright; corePaint.alpha = 148
                    rectF.set(-brushR, -brushR, curLen + brushR, brushR)
                    canvas.drawRoundRect(rectF, brushR, brushR, corePaint)
                    val innerR = brushR * 0.46f
                    corePaint.color = primaryCore; corePaint.alpha = 205
                    rectF.set(-innerR, -innerR, curLen + innerR, innerR)
                    canvas.drawRoundRect(rectF, innerR, innerR, corePaint)
                } else {
                    val f = ((elapsed - sw.moveMs).toFloat() / sw.fadeMs.toFloat()).coerceIn(0f, 1f)
                    val bodyRaw = (1f - f / 0.56f).coerceIn(0f, 1f)
                    val bodyAlpha = bodyRaw * bodyRaw
                    if (bodyAlpha > 0.01f) {
                        corePaint.color = primaryBright; corePaint.alpha = (bodyAlpha * 135f).toInt().coerceIn(0, 255)
                        rectF.set(-brushR, -brushR, totalLen + brushR, brushR)
                        canvas.drawRoundRect(rectF, brushR, brushR, corePaint)
                    }
                    val e1 = 1f - (1f - f) * (1f - f) * (1f - f)
                    val wr1 = brushR + dp(2f) + dp(34f) * e1
                    ringPaint.color = primaryBright
                    ringPaint.strokeWidth = dp(3.0f) * (1f - f * 0.65f)
                    ringPaint.alpha = ((1f - f) * 235f).toInt().coerceIn(0, 255)
                    rectF.set(-wr1, -wr1, totalLen + wr1, wr1)
                    canvas.drawRoundRect(rectF, wr1, wr1, ringPaint)
                }
                canvas.restore()
            }

            // 3. Волны от нажатий
            val tapIt = taps.iterator()
            while (tapIt.hasNext()) {
                val tp = tapIt.next()
                val elapsed = now - tp.startMs
                if (elapsed >= tp.durationMs) { tapIt.remove(); continue }
                val t = (elapsed.toFloat() / tp.durationMs.toFloat()).coerceIn(0f, 1f)
                val easeOut = 1f - (1f - t) * (1f - t) * (1f - t)
                val alpha = (1f - t).coerceIn(0f, 1f)
                val tapRad = dp(10f) + dp(32f) * easeOut
                ringPaint.color = Color.argb(255, 22, 16, 30)
                ringPaint.strokeWidth = dp(5.0f) * (1f - t * 0.55f)
                ringPaint.alpha = (alpha * starDimMul * 105f).toInt().coerceIn(0, 255)
                canvas.drawCircle(tp.x, tp.y, tapRad, ringPaint)
                ringPaint.color = primaryBright
                ringPaint.strokeWidth = dp(3.0f) * (1f - t * 0.65f)
                ringPaint.alpha = (alpha * starDimMul * 235f).toInt().coerceIn(0, 255)
                canvas.drawCircle(tp.x, tp.y, tapRad, ringPaint)
                ringPaint.strokeWidth = dp(5.5f) * (1f - t * 0.5f)
                ringPaint.alpha = (alpha * 95f).toInt().coerceIn(0, 255)
                canvas.drawCircle(tp.x, tp.y, dp(6f) + dp(20f) * easeOut, ringPaint)
            }

            // 4. Звёздный рой курсоров (25 плавно дрейфующих)
            if (stars.isNotEmpty()) stepStarDrift(now, dtSec, (w.toFloat() / h.toFloat()).coerceIn(0.35f, 2.5f))
            var anyStarBusy = false
            for (s in stars) {
                val hx = s.nx * w
                val hy = s.ny * h
                if (!s.initialized) {
                    s.curX = hx; s.curY = hy; s.initialized = true
                }
                if (s.tapKick > 0f) s.tapKick = max(0f, s.tapKick - dtSec * 4.5f)

                var activeScale = 0.62f * s.sizeMul
                var starAlphaMul = 0.78f

                when (s.state) {
                    0 -> { s.curX = hx; s.curY = hy }
                    1 -> {
                        anyStarBusy = true
                        val el = now - s.flightStartMs
                        val raw = (el.toFloat() / s.flightDurMs.toFloat()).coerceIn(0f, 1f)
                        val headT = 1f - (1f - raw) * (1f - raw) * (1f - raw)
                        val tailT = (raw * raw * 0.72f).coerceIn(0f, headT)
                        s.curX = evalQuadX(s, headT); s.curY = evalQuadY(s, headT)
                        drawStarTrail(canvas, s, tailT, headT, 0.95f, primaryBright, primaryCore)
                        activeScale = 0.65f + 0.42f * headT
                        starAlphaMul = 1f
                        if (raw >= 1f) {
                            s.curX = s.fx2; s.curY = s.fy2
                            s.state = 2
                            if (s.tapOnArrival) {
                                s.tapOnArrival = false
                                s.tapKick = 1f
                                s.holdUntilMs = now + 150L
                                taps.add(TapRipple(s.curX, s.curY, now))
                                if (taps.size > 10) taps.removeAt(0)
                            }
                        }
                    }
                    2 -> {
                        anyStarBusy = true
                        activeScale = 1.04f + 0.25f * s.tapKick
                        starAlphaMul = 1f
                        if (now >= s.holdUntilMs && s.returnAfterHold) {
                            val dHome = hypot(hx - s.curX, hy - s.curY)
                            val retDur = (210L + (dHome / 8.5f).toLong()).coerceIn(220L, 380L)
                            startBezier(s, hx, hy, retDur, 4)
                        }
                    }
                    3 -> {
                        anyStarBusy = true
                        val el = now - s.swipeStartMs
                        val raw = (el.toFloat() / s.swipeMoveMs.toFloat()).coerceIn(0f, 1f)
                        val eased = 1f - (1f - raw) * (1f - raw)
                        s.curX = s.sx1 + (s.sx2 - s.sx1) * eased
                        s.curY = s.sy1 + (s.sy2 - s.sy1) * eased
                        activeScale = 1.06f
                        starAlphaMul = 1f
                        if (raw >= 1f) {
                            val dHome = hypot(hx - s.curX, hy - s.curY)
                            val retDur = (230L + (dHome / 8f).toLong()).coerceIn(240L, 400L)
                            startBezier(s, hx, hy, retDur, 4)
                        }
                    }
                    4 -> {
                        anyStarBusy = true
                        s.fx2 = hx; s.fy2 = hy
                        val el = now - s.flightStartMs
                        val raw = (el.toFloat() / s.flightDurMs.toFloat()).coerceIn(0f, 1f)
                        val headT = 1f - (1f - raw) * (1f - raw) * (1f - raw)
                        val tailT = (raw * raw * 0.78f).coerceIn(0f, headT)
                        s.curX = evalQuadX(s, headT); s.curY = evalQuadY(s, headT)
                        drawStarTrail(canvas, s, tailT, headT, 0.52f * (1f - raw * 0.5f), primaryBright, primaryCore)
                        activeScale = 1.02f - (1.02f - 0.62f * s.sizeMul) * headT
                        starAlphaMul = 0.88f
                        if (raw >= 1f) {
                            s.curX = hx; s.curY = hy
                            s.state = 0
                        }
                    }
                }

                val spawnAge = now - spawnFieldMs - s.spawnDelayMs
                val spawnT = if (spawnFieldMs == 0L) 1f else (spawnAge / 340f).coerceIn(0f, 1f)
                val spawnEase = 1f - (1f - spawnT) * (1f - spawnT) * (1f - spawnT)
                val baseVis = if (s.state == 0) glowAlpha * spawnEase else max(glowAlpha, 0.85f)
                if (baseVis <= 0.01f) continue

                val twinkle = 0.5f + 0.5f * sin((now / 1000.0) * (2.0 * PI / s.pulsePeriodSec) + s.phase).toFloat()
                val scale = activeScale * (0.86f + 0.24f * twinkle) * (0.35f + 0.65f * spawnEase)
                val a = (baseVis * starDimMul * starAlphaMul * (0.58f + 0.42f * twinkle)).coerceIn(0f, 1f)

                if (s.state != 0) {
                    ringPaint.color = primaryBright
                    ringPaint.strokeWidth = dp(1.6f)
                    ringPaint.alpha = (a * (90f + 70f * twinkle)).toInt().coerceIn(0, 255)
                    canvas.drawCircle(s.curX, s.curY, dp(10f) + dp(4f) * twinkle, ringPaint)
                }
                drawPhantomDot(canvas, s.curX, s.curY, a, scale, primaryBright, primaryCore)
            }

            if (glowTarget || glowAlpha > 0.005f || taps.isNotEmpty() || swipes.isNotEmpty() || anyStarBusy || edgeDimAlpha > 0.005f || edgeDimActive) {
                postInvalidateOnAnimation()
            } else {
                stars.clear()
                lastFrameMs = 0L
                onFullyIdle()
            }
        }

        private fun evalQuadX(s: StarCursor, t: Float): Float {
            val u = 1f - t
            return u * u * s.fx1 + 2f * u * t * s.fcx + t * t * s.fx2
        }

        private fun evalQuadY(s: StarCursor, t: Float): Float {
            val u = 1f - t
            return u * u * s.fy1 + 2f * u * t * s.fcy + t * t * s.fy2
        }

        private fun drawStarTrail(
            canvas: Canvas,
            s: StarCursor,
            tailT: Float,
            headT: Float,
            strength: Float,
            bright: Int,
            core: Int
        ) {
            if (headT - tailT <= 0.01f || strength <= 0.02f) return
            val tx = evalQuadX(s, tailT); val ty = evalQuadY(s, tailT)
            val hx = evalQuadX(s, headT); val hy = evalQuadY(s, headT)
            flightPath.reset()
            val steps = 12
            for (i in 0..steps) {
                val tt = tailT + (headT - tailT) * (i.toFloat() / steps)
                val px = evalQuadX(s, tt); val py = evalQuadY(s, tt)
                if (i == 0) flightPath.moveTo(px, py) else flightPath.lineTo(px, py)
            }
            val tailCol = Color.argb(0, Color.red(bright), Color.green(bright), Color.blue(bright))
            val glowCol = Color.argb((strength * 140f).toInt().coerceIn(0, 255), Color.red(bright), Color.green(bright), Color.blue(bright))
            val coreCol = Color.argb((strength * 215f).toInt().coerceIn(0, 255), Color.red(core), Color.green(core), Color.blue(core))
            val darkTail = Color.argb(0, 20, 14, 28)
            val darkHead = Color.argb((strength * 95f).toInt().coerceIn(0, 255), 20, 14, 28)
            trailPaint.shader = LinearGradient(tx, ty, hx, hy, darkTail, darkHead, Shader.TileMode.CLAMP)
            trailPaint.strokeWidth = dp(9.8f) * strength
            canvas.drawPath(flightPath, trailPaint)
            trailPaint.shader = LinearGradient(tx, ty, hx, hy, tailCol, glowCol, Shader.TileMode.CLAMP)
            trailPaint.strokeWidth = dp(7.5f) * strength
            canvas.drawPath(flightPath, trailPaint)
            trailPaint.shader = LinearGradient(tx, ty, hx, hy, tailCol, coreCol, Shader.TileMode.CLAMP)
            trailPaint.strokeWidth = dp(2.4f) * strength
            canvas.drawPath(flightPath, trailPaint)
            trailPaint.shader = null
        }

        private fun drawPhantomDot(
            canvas: Canvas,
            x: Float,
            y: Float,
            alpha: Float,
            scale: Float,
            glowColor: Int,
            coreColor: Int
        ) {
            val s = scale.coerceAtLeast(0.05f)
            corePaint.color = Color.argb((alpha * 62f).toInt().coerceIn(0, 255), 18, 12, 26)
            canvas.drawCircle(x, y, dp(11.6f) * s, corePaint)
            corePaint.color = glowColor
            corePaint.alpha = (alpha * 78f).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, dp(13.2f) * s, corePaint)
            corePaint.alpha = (alpha * 158f).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, dp(8.0f) * s, corePaint)
            ringPaint.color = Color.argb((alpha * 155f).toInt().coerceIn(0, 255), 28, 18, 38)
            ringPaint.strokeWidth = dp(1.5f) * s
            canvas.drawCircle(x, y, dp(4.7f) * s, ringPaint)
            corePaint.color = coreColor
            corePaint.alpha = (alpha * 246f).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, dp(4.0f) * s, corePaint)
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
