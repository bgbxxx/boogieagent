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
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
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
    @Volatile private var lastCursorX = -1f
    @Volatile private var lastCursorY = -1f

    fun isShowing(): Boolean = attached && active && !screenshotHidden

    fun setActive(enabled: Boolean) {
        val wasActive = active
        active = enabled
        if (enabled && !wasActive) {
            val dm = context.resources.displayMetrics
            lastCursorX = dm.widthPixels * 0.5f
            lastCursorY = dm.heightPixels * 0.5f
        } else if (!enabled) {
            lastCursorX = -1f
            lastCursorY = -1f
        }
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

    fun moveCursorTo(x: Float, y: Float): Long {
        val dm = context.resources.displayMetrics
        val fromX = if (lastCursorX >= 0f) lastCursorX else dm.widthPixels * 0.5f
        val fromY = if (lastCursorY >= 0f) lastCursorY else dm.heightPixels * 0.5f
        val dist = hypot(x - fromX, y - fromY)
        lastCursorX = x
        lastCursorY = y
        if (dist < 22f) {
            mainHandler.post {
                ensureAttached()
                effectView?.snapCursor(x, y)
            }
            return 0L
        }
        val durMs = (135L + (dist / 11f).toLong()).coerceIn(155L, 235L)
        mainHandler.post {
            ensureAttached()
            effectView?.startFlight(fromX, fromY, x, y, durMs)
        }
        return durMs
    }

    fun showTap(x: Float, y: Float) {
        val prevX = lastCursorX
        val prevY = lastCursorY
        lastCursorX = x
        lastCursorY = y
        val autoFlyDist = if (prevX >= 0f && prevY >= 0f) hypot(x - prevX, y - prevY) else 0f
        mainHandler.post {
            ensureAttached()
            if (autoFlyDist >= 26f) {
                val quickDur = (110L + (autoFlyDist / 16f).toLong()).coerceIn(120L, 190L)
                effectView?.startFlight(prevX, prevY, x, y, quickDur)
            }
            effectView?.triggerTap(x, y)
        }
    }

    fun showSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 320L) {
        lastCursorX = x2
        lastCursorY = y2
        mainHandler.post {
            ensureAttached()
            effectView?.triggerSwipe(x1, y1, x2, y2, durationMs)
        }
    }

    fun destroy() {
        active = false
        lastCursorX = -1f
        lastCursorY = -1f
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

    private data class TapRipple(val x: Float, val y: Float, val startMs: Long, val durationMs: Long = 540L)
    private data class SwipeTrail(
        val x1: Float, val y1: Float, val x2: Float, val y2: Float,
        val startMs: Long, val moveMs: Long, val fadeMs: Long = 640L
    )
    private data class CursorFlight(
        val x1: Float, val y1: Float,
        val cx: Float, val cy: Float,
        val x2: Float, val y2: Float,
        val startMs: Long, val moveMs: Long, val fadeMs: Long = 290L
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
        private var tapKick = 0f

        private var cursorX = -1f
        private var cursorY = -1f
        private var hasCursorPos = false
        private var spawnStartMs = 0L
        private var spawnCenterX = -1f
        private var spawnCenterY = -1f
        private val spawnDurationMs = 540L

        private val taps = ArrayList<TapRipple>()
        private val swipes = ArrayList<SwipeTrail>()
        private val flights = ArrayList<CursorFlight>()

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
            sweepShader = null
        }

        fun setGlowTarget(on: Boolean) {
            if (on && !glowTarget) {
                refreshPalette()
                val dm = context.resources.displayMetrics
                val cx = if (width > 0) width * 0.5f else dm.widthPixels * 0.5f
                val cy = if (height > 0) height * 0.5f else dm.heightPixels * 0.5f
                cursorX = cx
                cursorY = cy
                spawnCenterX = cx
                spawnCenterY = cy
                hasCursorPos = true
                spawnStartMs = SystemClock.uptimeMillis()
                flights.clear()
            }
            glowTarget = on
            postInvalidateOnAnimation()
        }

        fun snapCursor(x: Float, y: Float) {
            cursorX = x
            cursorY = y
            hasCursorPos = true
            postInvalidateOnAnimation()
        }

        fun startFlight(fromX: Float, fromY: Float, toX: Float, toY: Float, moveMs: Long) {
            val sx = if (hasCursorPos) cursorX else fromX
            val sy = if (hasCursorPos) cursorY else fromY
            val dx = toX - sx
            val dy = toY - sy
            val dist = hypot(dx, dy)
            if (dist < 16f) {
                cursorX = toX
                cursorY = toY
                hasCursorPos = true
                postInvalidateOnAnimation()
                return
            }
            val dm = context.resources.displayMetrics
            val screenCx = (if (width > 0) width else dm.widthPixels) * 0.5f
            val screenCy = (if (height > 0) height else dm.heightPixels) * 0.5f
            val mx = (sx + toX) * 0.5f
            val my = (sy + toY) * 0.5f
            var nx = -dy / dist
            var ny = dx / dist
            if (nx * (screenCx - mx) + ny * (screenCy - my) < 0f) {
                nx = -nx
                ny = -ny
            }
            val bend = (dist * 0.14f).coerceIn(dp(12f), dp(58f))
            val ctrlX = mx + nx * bend
            val ctrlY = my + ny * bend

            flights.add(CursorFlight(sx, sy, ctrlX, ctrlY, toX, toY, SystemClock.uptimeMillis(), moveMs))
            if (flights.size > 6) flights.removeAt(0)
            hasCursorPos = true
            actionBoost = max(actionBoost, 0.7f)
            postInvalidateOnAnimation()
        }

        fun triggerTap(x: Float, y: Float) {
            cursorX = x
            cursorY = y
            hasCursorPos = true
            taps.add(TapRipple(x, y, SystemClock.uptimeMillis()))
            if (taps.size > 10) taps.removeAt(0)
            actionBoost = 1f
            tapKick = 1f
            postInvalidateOnAnimation()
        }

        fun triggerSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
            cursorX = x1
            cursorY = y1
            hasCursorPos = true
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
            glowAlpha = if (glowAlpha < target) min(target, glowAlpha + dtSec * 2.6f) else max(target, glowAlpha - dtSec * 2.4f)
            if (actionBoost > 0f) actionBoost = max(0f, actionBoost - dtSec * 2.4f)
            if (tapKick > 0f) tapKick = max(0f, tapKick - dtSec * 4.5f)

            if (glowAlpha > 0.005f) {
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
                    val alphaF = (1f - frac * 0.78f) * 0.44f * edgeVis * breathe
                    borderPaint.strokeWidth = strokeW
                    borderPaint.alpha = (alphaF * 255f).toInt().coerceIn(0, 255)
                    val inset = strokeW * 0.36f + slideOffset
                    rectF.set(inset, inset, w - inset, h - inset)
                    val r = (cornerRadiusPx - inset * 0.5f).coerceAtLeast(dp(12f))
                    canvas.drawRoundRect(rectF, r, r, borderPaint)
                }
                borderPaint.strokeWidth = dp(2.4f) * (0.9f + 0.25f * pulse)
                borderPaint.alpha = (edgeVis * (195 + 50 * pulse + 30 * actionBoost)).toInt().coerceIn(0, 255)
                val edgeInset = dp(1.2f) + slideOffset
                rectF.set(edgeInset, edgeInset, w - edgeInset, h - edgeInset)
                val edgeR = (cornerRadiusPx - slideOffset * 0.5f).coerceAtLeast(dp(12f))
                canvas.drawRoundRect(rectF, edgeR, edgeR, borderPaint)
            }

            val primaryBright = hslToColor(baseHue, (baseSat + 0.12f).coerceAtMost(1f), (baseLight + 0.14f).coerceAtMost(0.95f))
            val primaryCore = hslToColor(baseHue, 0.18f, 0.98f)
            val primaryGlow = hslToColor((baseHue + 10f) % 360f, (baseSat + 0.18f).coerceAtMost(1f), (baseLight + 0.08f).coerceAtMost(0.92f))

            // 1. Облачко появления курсора в центре экрана
            var spawnDotScale = 1f
            val spawnElapsed = if (spawnStartMs > 0L) now - spawnStartMs else spawnDurationMs + 1L
            if (spawnElapsed in 0..spawnDurationMs) {
                val st = (spawnElapsed.toFloat() / spawnDurationMs.toFloat()).coerceIn(0f, 1f)
                val cloudEase = 1f - (1f - st) * (1f - st) * (1f - st)
                val cloudAlpha = (sin(st * PI).toFloat().coerceAtLeast(0f)) * (1f - st * 0.35f)
                if (cloudAlpha > 0.01f && spawnCenterX >= 0f && spawnCenterY >= 0f) {
                    val spread = dp(6f) + dp(26f) * cloudEase
                    val puffR = dp(12f) + dp(18f) * cloudEase
                    corePaint.color = primaryGlow
                    corePaint.alpha = (cloudAlpha * 58f).toInt().coerceIn(0, 255)
                    canvas.drawCircle(spawnCenterX, spawnCenterY, puffR * 1.35f, corePaint)
                    corePaint.color = primaryBright
                    corePaint.alpha = (cloudAlpha * 72f).toInt().coerceIn(0, 255)
                    for (k in 0 until 5) {
                        val ang = (k * 72.0 + st * 35.0) * PI / 180.0
                        val px = spawnCenterX + cos(ang).toFloat() * spread * 0.58f
                        val py = spawnCenterY + sin(ang).toFloat() * spread * 0.58f
                        canvas.drawCircle(px, py, puffR * (0.68f + 0.14f * (k % 2)), corePaint)
                    }
                    ringPaint.color = primaryCore
                    ringPaint.strokeWidth = dp(2.0f) * (1f - st * 0.6f)
                    ringPaint.alpha = (cloudAlpha * 120f).toInt().coerceIn(0, 255)
                    canvas.drawCircle(spawnCenterX, spawnCenterY, dp(5f) + dp(28f) * cloudEase, ringPaint)
                }
                // Расширение из крошечной точки с лёгким пружинным перелётом
                val dtDot = ((st - 0.12f) / 0.62f).coerceIn(0f, 1f)
                val back = 1.7f
                val inv = dtDot - 1f
                spawnDotScale = (0.06f + 0.94f * (1f + inv * inv * ((back + 1f) * inv + back))).coerceAtLeast(0.05f)
            }

            // 2. Перелёт курсора от старой точки к новой по дуге Безье
            val flightIt = flights.iterator()
            while (flightIt.hasNext()) {
                val fl = flightIt.next()
                val elapsed = now - fl.startMs
                if (elapsed >= fl.moveMs + fl.fadeMs) {
                    flightIt.remove()
                    continue
                }
                val moveT = (elapsed.toFloat() / fl.moveMs.toFloat()).coerceIn(0f, 1f)
                val headT = 1f - (1f - moveT) * (1f - moveT) * (1f - moveT)
                val tailRaw = ((elapsed - fl.moveMs * 0.28f).coerceAtLeast(0f) / (fl.moveMs * 0.72f + fl.fadeMs)).coerceIn(0f, 1f)
                val tailT = tailRaw * tailRaw
                val fadeOut = if (elapsed <= fl.moveMs) 1f else (1f - (elapsed - fl.moveMs).toFloat() / fl.fadeMs.toFloat()).coerceIn(0f, 1f)

                val uh = 1f - headT
                val hx = uh * uh * fl.x1 + 2f * uh * headT * fl.cx + headT * headT * fl.x2
                val hy = uh * uh * fl.y1 + 2f * uh * headT * fl.cy + headT * headT * fl.y2
                if (elapsed <= fl.moveMs) {
                    cursorX = hx
                    cursorY = hy
                    hasCursorPos = true
                }

                if (headT - tailT > 0.01f && fadeOut > 0.01f) {
                    val ut = 1f - tailT
                    val tx = ut * ut * fl.x1 + 2f * ut * tailT * fl.cx + tailT * tailT * fl.x2
                    val ty = ut * ut * fl.y1 + 2f * ut * tailT * fl.cy + tailT * tailT * fl.y2

                    flightPath.reset()
                    val steps = 14
                    for (si in 0..steps) {
                        val s = tailT + (headT - tailT) * (si.toFloat() / steps.toFloat())
                        val u = 1f - s
                        val px = u * u * fl.x1 + 2f * u * s * fl.cx + s * s * fl.x2
                        val py = u * u * fl.y1 + 2f * u * s * fl.cy + s * s * fl.y2
                        if (si == 0) flightPath.moveTo(px, py) else flightPath.lineTo(px, py)
                    }

                    val tailCol = Color.argb(0, Color.red(primaryBright), Color.green(primaryBright), Color.blue(primaryBright))
                    val headGlowCol = Color.argb((fadeOut * 140).toInt().coerceIn(0, 255), Color.red(primaryBright), Color.green(primaryBright), Color.blue(primaryBright))
                    val headCoreCol = Color.argb((fadeOut * 215).toInt().coerceIn(0, 255), Color.red(primaryCore), Color.green(primaryCore), Color.blue(primaryCore))

                    trailPaint.shader = LinearGradient(tx, ty, hx, hy, tailCol, headGlowCol, Shader.TileMode.CLAMP)
                    trailPaint.strokeWidth = dp(8.5f) * (0.45f + 0.55f * fadeOut)
                    canvas.drawPath(flightPath, trailPaint)

                    trailPaint.shader = LinearGradient(tx, ty, hx, hy, tailCol, headCoreCol, Shader.TileMode.CLAMP)
                    trailPaint.strokeWidth = dp(2.8f) * (0.45f + 0.55f * fadeOut)
                    canvas.drawPath(flightPath, trailPaint)
                    trailPaint.shader = null
                }
            }

            // 3. Свайпы: мазок круглой кистью -> растворение в волны по форме фигуры
            val swipeIt = swipes.iterator()
            while (swipeIt.hasNext()) {
                val sw = swipeIt.next()
                val elapsed = now - sw.startMs
                if (elapsed >= sw.moveMs + sw.fadeMs) {
                    swipeIt.remove()
                    continue
                }
                val dx = sw.x2 - sw.x1
                val dy = sw.y2 - sw.y1
                val totalLen = hypot(dx, dy)
                val angleDeg = (atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI).toFloat()
                val brushR = dp(12.5f)

                if (elapsed <= sw.moveMs) {
                    val moveT = (elapsed.toFloat() / sw.moveMs.toFloat()).coerceIn(0f, 1f)
                    val eased = 1f - (1f - moveT) * (1f - moveT)
                    val curLen = totalLen * eased
                    cursorX = sw.x1 + dx * eased
                    cursorY = sw.y1 + dy * eased
                    hasCursorPos = true

                    canvas.save()
                    canvas.translate(sw.x1, sw.y1)
                    canvas.rotate(angleDeg)

                    val auraR = brushR + dp(6.5f)
                    corePaint.color = primaryGlow
                    corePaint.alpha = 58
                    rectF.set(-auraR, -auraR, curLen + auraR, auraR)
                    canvas.drawRoundRect(rectF, auraR, auraR, corePaint)

                    corePaint.color = primaryBright
                    corePaint.alpha = 148
                    rectF.set(-brushR, -brushR, curLen + brushR, brushR)
                    canvas.drawRoundRect(rectF, brushR, brushR, corePaint)

                    val innerR = brushR * 0.46f
                    corePaint.color = primaryCore
                    corePaint.alpha = 205
                    rectF.set(-innerR, -innerR, curLen + innerR, innerR)
                    canvas.drawRoundRect(rectF, innerR, innerR, corePaint)

                    ringPaint.color = primaryCore
                    ringPaint.strokeWidth = dp(1.5f)
                    ringPaint.alpha = 165
                    rectF.set(-brushR, -brushR, curLen + brushR, brushR)
                    canvas.drawRoundRect(rectF, brushR, brushR, ringPaint)

                    canvas.restore()
                } else {
                    val f = ((elapsed - sw.moveMs).toFloat() / sw.fadeMs.toFloat()).coerceIn(0f, 1f)
                    val bodyRaw = (1f - f / 0.56f).coerceIn(0f, 1f)
                    val bodyAlpha = bodyRaw * bodyRaw

                    canvas.save()
                    canvas.translate(sw.x1, sw.y1)
                    canvas.rotate(angleDeg)

                    if (bodyAlpha > 0.01f) {
                        val auraR = brushR + dp(5.5f)
                        corePaint.color = primaryGlow
                        corePaint.alpha = (bodyAlpha * 52f).toInt().coerceIn(0, 255)
                        rectF.set(-auraR, -auraR, totalLen + auraR, auraR)
                        canvas.drawRoundRect(rectF, auraR, auraR, corePaint)

                        corePaint.color = primaryBright
                        corePaint.alpha = (bodyAlpha * 135f).toInt().coerceIn(0, 255)
                        rectF.set(-brushR, -brushR, totalLen + brushR, brushR)
                        canvas.drawRoundRect(rectF, brushR, brushR, corePaint)

                        val innerR = brushR * 0.44f
                        corePaint.color = primaryCore
                        corePaint.alpha = (bodyAlpha * 175f).toInt().coerceIn(0, 255)
                        rectF.set(-innerR, -innerR, totalLen + innerR, innerR)
                        canvas.drawRoundRect(rectF, innerR, innerR, corePaint)
                    }

                    // Волна 1: чёткий контур, повторяющий форму мазка
                    val e1 = 1f - (1f - f) * (1f - f) * (1f - f)
                    val wr1 = brushR + dp(2f) + dp(34f) * e1
                    ringPaint.color = primaryBright
                    ringPaint.strokeWidth = dp(3.0f) * (1f - f * 0.65f)
                    ringPaint.alpha = ((1f - f) * 235f).toInt().coerceIn(0, 255)
                    rectF.set(-wr1, -wr1, totalLen + wr1, wr1)
                    canvas.drawRoundRect(rectF, wr1, wr1, ringPaint)

                    // Волна 2: мягкое второе эхо
                    if (f > 0.12f) {
                        val w2 = ((f - 0.12f) / 0.88f).coerceIn(0f, 1f)
                        val e2 = 1f - (1f - w2) * (1f - w2) * (1f - w2)
                        val wr2 = brushR + dp(1.5f) + dp(24f) * e2
                        ringPaint.color = primaryBright
                        ringPaint.strokeWidth = dp(5.2f) * (1f - w2 * 0.55f)
                        ringPaint.alpha = ((1f - w2) * 110f).toInt().coerceIn(0, 255)
                        rectF.set(-wr2, -wr2, totalLen + wr2, wr2)
                        canvas.drawRoundRect(rectF, wr2, wr2, ringPaint)
                    }

                    // Волна 3: тонкий светлый внутренний блик
                    if (f > 0.24f) {
                        val w3 = ((f - 0.24f) / 0.76f).coerceIn(0f, 1f)
                        val e3 = 1f - (1f - w3) * (1f - w3) * (1f - w3)
                        val wr3 = brushR + dp(1f) + dp(16f) * e3
                        ringPaint.color = primaryCore
                        ringPaint.strokeWidth = dp(2.0f) * (1f - w3 * 0.6f)
                        ringPaint.alpha = ((1f - w3) * 135f).toInt().coerceIn(0, 255)
                        rectF.set(-wr3, -wr3, totalLen + wr3, wr3)
                        canvas.drawRoundRect(rectF, wr3, wr3, ringPaint)
                    }

                    canvas.restore()
                }
            }

            // 4. Волны от нажатий
            val tapIt = taps.iterator()
            while (tapIt.hasNext()) {
                val tp = tapIt.next()
                val elapsed = now - tp.startMs
                if (elapsed >= tp.durationMs) {
                    tapIt.remove()
                    continue
                }
                val t = (elapsed.toFloat() / tp.durationMs.toFloat()).coerceIn(0f, 1f)
                val easeOut = 1f - (1f - t) * (1f - t) * (1f - t)
                val alpha = (1f - t).coerceIn(0f, 1f)

                ringPaint.color = primaryBright
                ringPaint.strokeWidth = dp(3.0f) * (1f - t * 0.65f)
                ringPaint.alpha = (alpha * 225f).toInt().coerceIn(0, 255)
                canvas.drawCircle(tp.x, tp.y, dp(10f) + dp(32f) * easeOut, ringPaint)

                ringPaint.strokeWidth = dp(5.5f) * (1f - t * 0.5f)
                ringPaint.alpha = (alpha * 95f).toInt().coerceIn(0, 255)
                canvas.drawCircle(tp.x, tp.y, dp(6f) + dp(20f) * easeOut, ringPaint)

                if (!glowTarget) {
                    val dotAlpha = 1f - (t * 1.25f).coerceAtMost(1f)
                    if (dotAlpha > 0.02f) drawPhantomDot(canvas, tp.x, tp.y, dotAlpha, 1f, primaryBright, primaryCore)
                }
            }

            // 5. Постоянный пульсирующий курсор агента
            if (hasCursorPos && glowAlpha > 0.01f) {
                val idlePulse = 0.5f + 0.5f * sin((now / 1000.0) * (2.0 * PI / 1.75)).toFloat()
                val scale = spawnDotScale * (0.94f + 0.14f * idlePulse + 0.24f * tapKick)

                ringPaint.color = primaryBright
                ringPaint.strokeWidth = dp(1.8f)
                ringPaint.alpha = (glowAlpha * (85f + 75f * idlePulse)).toInt().coerceIn(0, 255)
                canvas.drawCircle(cursorX, cursorY, (dp(10.5f) + dp(4.5f) * idlePulse) * spawnDotScale, ringPaint)

                drawPhantomDot(canvas, cursorX, cursorY, glowAlpha, scale, primaryBright, primaryCore)
            }

            val spawnActive = spawnElapsed in 0..spawnDurationMs
            if (glowTarget || glowAlpha > 0.005f || taps.isNotEmpty() || swipes.isNotEmpty() || flights.isNotEmpty() || spawnActive) {
                postInvalidateOnAnimation()
            } else {
                hasCursorPos = false
                lastFrameMs = 0L
                onFullyIdle()
            }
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
            corePaint.color = glowColor
            corePaint.alpha = (alpha * 72f).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, dp(15.5f) * s, corePaint)
            corePaint.alpha = (alpha * 148f).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, dp(9.5f) * s, corePaint)
            corePaint.color = coreColor
            corePaint.alpha = (alpha * 245f).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, dp(5.2f) * s, corePaint)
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
