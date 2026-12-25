package com.boogie.agent

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.RoundedCorner
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.pow

/**
 * Управляет фоновым ожиданием ответа для режима Цифрового помощника (AssistOverlayActivity):
 * - хранит непросмотренную сессию, чтобы повторный жест открывал её вместо пустого чата;
 * - рисует поверх экрана неперехватывающую VSync-обводку:
 *   1) пока ответ идёт — вдоль края экрана летает светящийся фрагмент с угасающим хвостом;
 *   2) как только ответ пришёл — хвост замирает, голова продолжает движение и замыкает круг;
 *   3) в момент замыкания обводка вспыхивает два раза и плавно гаснет.
 */
object AssistBackgroundManager {

    private const val UNREAD_TTL_MS = 20L * 60L * 1000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile private var pendingSessionId: String? = null
    @Volatile private var hasUnreadReply: Boolean = false
    @Volatile private var unreadCompletedAtMs: Long = 0L

    private var streamWatchJob: Job? = null
    private var hostWindowManager: WindowManager? = null
    private var cometView: EdgeCometBorderView? = null

    fun getPendingSessionId(): String? {
        val sid = pendingSessionId ?: return null
        if (ChatStreamHub.isRunning(sid)) return sid
        if (hasUnreadReply) {
            val age = System.currentTimeMillis() - unreadCompletedAtMs
            if (age <= UNREAD_TTL_MS) return sid
        }
        clearPendingIfMatches(sid)
        return null
    }

    fun enterBackgroundWaiting(context: Context, sessionId: String) {
        val appCtx = context.applicationContext
        pendingSessionId = sessionId
        hasUnreadReply = false
        unreadCompletedAtMs = 0L
        streamWatchJob?.cancel()

        NiobiEventBus.emit(NiobiLogTag.UI, "Помощник свернут в фон — жду ответ")
        showOrResumeCometOverlay(appCtx)

        val flow = ChatStreamHub.getStreamFlow(sessionId)
        if (flow == null) {
            hasUnreadReply = true
            unreadCompletedAtMs = System.currentTimeMillis()
            triggerCometComplete(isError = false)
            return
        }
        val cur = flow.value
        if (cur.status != HubStreamStatus.RUNNING) {
            if (cur.status == HubStreamStatus.CANCELED) {
                clearPendingIfMatches(sessionId)
            } else {
                hasUnreadReply = true
                unreadCompletedAtMs = System.currentTimeMillis()
                val isErr = cur.status == HubStreamStatus.FAILED || cur.result?.isError == true
                triggerCometComplete(isError = isErr)
            }
            return
        }

        streamWatchJob = bgScope.launch {
            val finalState = flow.first { it.status != HubStreamStatus.RUNNING }
            if (pendingSessionId != sessionId) return@launch
            when (finalState.status) {
                HubStreamStatus.COMPLETED, HubStreamStatus.FAILED -> {
                    hasUnreadReply = true
                    unreadCompletedAtMs = System.currentTimeMillis()
                    val isErr = finalState.status == HubStreamStatus.FAILED || finalState.result?.isError == true
                    NiobiEventBus.emit(
                        NiobiLogTag.UI,
                        if (isErr) "Фоновый ответ (ошибка) готов" else "Фоновый ответ готов — замыкаю обводку"
                    )
                    triggerCometComplete(isError = isErr)
                }
                HubStreamStatus.CANCELED -> {
                    clearPendingIfMatches(sessionId)
                }
                HubStreamStatus.RUNNING -> Unit
            }
        }
    }

    fun onOverlayOpened(sessionId: String) {
        streamWatchJob?.cancel()
        streamWatchJob = null
        dismissCometOverlay(immediate = false)
        if (pendingSessionId == sessionId && !ChatStreamHub.isRunning(sessionId)) {
            pendingSessionId = null
            hasUnreadReply = false
            unreadCompletedAtMs = 0L
        }
    }

    fun markSessionViewed(sessionId: String) {
        if (sessionId.isBlank()) return
        clearPendingIfMatches(sessionId)
    }

    private fun clearPendingIfMatches(sessionId: String) {
        if (pendingSessionId != sessionId) return
        pendingSessionId = null
        hasUnreadReply = false
        unreadCompletedAtMs = 0L
        streamWatchJob?.cancel()
        streamWatchJob = null
        dismissCometOverlay(immediate = false)
    }

    private fun showOrResumeCometOverlay(appCtx: Context) {
        mainHandler.post {
            val existing = cometView
            if (existing != null && existing.isAttachedToWindow && existing.isOrbitingActive()) {
                return@post
            }
            removeCometImmediateOnMain()

            val canOverlay = Settings.canDrawOverlays(appCtx)
            val a11ySvc = AgentAccessibilityService.instance
            val (hostCtx, winType) = when {
                canOverlay -> appCtx to WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                a11ySvc != null -> a11ySvc to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                else -> return@post
            }
            val wm = hostCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
            val pal = DynamicTheme.getPalette(appCtx)
            val view = EdgeCometBorderView(hostCtx, pal) {
                mainHandler.post { removeCometImmediateOnMain() }
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                winType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setFitInsetsTypes(0)
                    setFitInsetsSides(0)
                    setFitInsetsIgnoringVisibility(true)
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            try {
                wm.addView(view, lp)
                hostWindowManager = wm
                cometView = view
                view.startOrbiting()
            } catch (_: Exception) {
                hostWindowManager = null
                cometView = null
            }
        }
    }

    private fun triggerCometComplete(isError: Boolean) {
        mainHandler.post {
            cometView?.triggerAnswerArrived(isError)
        }
    }

    private fun dismissCometOverlay(immediate: Boolean) {
        mainHandler.post {
            if (immediate) {
                removeCometImmediateOnMain()
            } else {
                val v = cometView
                if (v != null && v.isAttachedToWindow) {
                    v.fadeOutAndFinish()
                } else {
                    removeCometImmediateOnMain()
                }
            }
        }
    }

    private fun removeCometImmediateOnMain() {
        val v = cometView
        val wm = hostWindowManager
        cometView = null
        hostWindowManager = null
        if (v != null) {
            v.stopAnimation()
            try {
                if (v.isAttachedToWindow) wm?.removeViewImmediate(v)
            } catch (_: Exception) {
                try { wm?.removeView(v) } catch (_: Exception) {}
            }
        }
    }

    private class EdgeCometBorderView(
        ctx: Context,
        private val pal: ExpressivePalette,
        private val onDone: () -> Unit
    ) : View(ctx) {

        private enum class Phase {
            ORBITING,
            CLOSING,
            FLASHING,
            DONE
        }

        private val d = resources.displayMetrics.density
        private val perimeterPath = Path()
        private val segPath = Path()
        private val pathMeasure = PathMeasure()
        private var totalLen = 0f
        private var lastW = 0
        private var lastH = 0

        private val outerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val midGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        private var phase = Phase.ORBITING
        private var isFadingOut = false
        private val tailLen = 0.24f
        private val orbitSpeed = 0.45f
        private val closeSpeed = 0.72f
        private var currentSpeed = orbitSpeed

        private var headNorm = 0.12f
        private var frozenTailNorm = 0f
        private var closeProgress = 0f
        private var enterAlpha = 0f
        private var fadeOutAlpha = 1f
        private var flashElapsed = 0f

        private var accentColor = pal.primary
        private var highlightColor = Md3eStyle.blendColors(pal.primary, Color.WHITE, 0.48f)

        private var running = false
        private var lastFrameNs = 0L
        private val tickRunnable = Runnable { stepFrame() }

        fun isOrbitingActive(): Boolean = phase == Phase.ORBITING && !isFadingOut

        fun startOrbiting() {
            phase = Phase.ORBITING
            isFadingOut = false
            currentSpeed = orbitSpeed
            enterAlpha = 0f
            fadeOutAlpha = 1f
            accentColor = pal.primary
            highlightColor = Md3eStyle.blendColors(pal.primary, Color.WHITE, 0.48f)
            startLoop()
        }

        fun triggerAnswerArrived(isError: Boolean) {
            if (isFadingOut || phase == Phase.DONE) return
            if (isError) {
                accentColor = Md3eBadges.BAD_BG
                highlightColor = Md3eStyle.blendColors(Md3eBadges.BAD_BG, Color.WHITE, 0.45f)
            }
            if (phase == Phase.ORBITING) {
                frozenTailNorm = headNorm - tailLen
                closeProgress = 0f
                phase = Phase.CLOSING
                startLoop()
            }
        }

        fun fadeOutAndFinish() {
            if (phase == Phase.DONE) {
                onDone()
                return
            }
            isFadingOut = true
            startLoop()
        }

        fun stopAnimation() {
            running = false
            removeCallbacks(tickRunnable)
        }

        private fun startLoop() {
            if (running) return
            running = true
            lastFrameNs = SystemClock.elapsedRealtimeNanos()
            postOnAnimation(tickRunnable)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            rebuildPerimeter(w, h)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            requestApplyInsets()
            if (width > 0 && height > 0) rebuildPerimeter(width, height)
            if (phase != Phase.DONE) startLoop()
        }

        override fun onApplyWindowInsets(insets: android.view.WindowInsets): android.view.WindowInsets {
            val res = super.onApplyWindowInsets(insets)
            if (width > 0 && height > 0) rebuildPerimeter(width, height)
            return res
        }

        override fun onDetachedFromWindow() {
            stopAnimation()
            super.onDetachedFromWindow()
        }

        private fun cornerRadiusPx(position: Int, fallbackPx: Float): Float {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val rc = rootWindowInsets?.getRoundedCorner(position)
                    if (rc != null && rc.radius > 0) {
                        return rc.radius.toFloat().coerceIn(12f * d, 56f * d)
                    }
                } catch (_: Exception) {}
            }
            return fallbackPx
        }

        private fun rebuildPerimeter(w: Int, h: Int) {
            if (w <= 0 || h <= 0) return
            lastW = w
            lastH = h
            val inset = 1.5f * d
            val fallbackR = 34f * d
            val tl = (cornerRadiusPx(RoundedCorner.POSITION_TOP_LEFT, fallbackR) - inset).coerceAtLeast(10f * d)
            val tr = (cornerRadiusPx(RoundedCorner.POSITION_TOP_RIGHT, fallbackR) - inset).coerceAtLeast(10f * d)
            val br = (cornerRadiusPx(RoundedCorner.POSITION_BOTTOM_RIGHT, fallbackR) - inset).coerceAtLeast(10f * d)
            val bl = (cornerRadiusPx(RoundedCorner.POSITION_BOTTOM_LEFT, fallbackR) - inset).coerceAtLeast(10f * d)
            val radii = floatArrayOf(tl, tl, tr, tr, br, br, bl, bl)
            perimeterPath.rewind()
            perimeterPath.addRoundRect(
                android.graphics.RectF(inset, inset, w - inset, h - inset),
                radii,
                Path.Direction.CW
            )
            pathMeasure.setPath(perimeterPath, false)
            totalLen = pathMeasure.length
        }

        private fun stepFrame() {
            if (!running) return
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val dt = ((nowNs - lastFrameNs) * 1e-9f).coerceIn(0.001f, 0.033f)
            lastFrameNs = nowNs

            if (isFadingOut) {
                fadeOutAlpha = (fadeOutAlpha - dt / 0.16f).coerceAtLeast(0f)
                if (fadeOutAlpha <= 0f) {
                    phase = Phase.DONE
                    running = false
                    invalidate()
                    onDone()
                    return
                }
            }

            when (phase) {
                Phase.ORBITING -> {
                    enterAlpha = (enterAlpha + dt / 0.22f).coerceAtMost(1f)
                    headNorm += orbitSpeed * dt
                    if (headNorm > 1000f) headNorm -= 1000f
                }
                Phase.CLOSING -> {
                    enterAlpha = (enterAlpha + dt / 0.16f).coerceAtMost(1f)
                    currentSpeed += (closeSpeed - currentSpeed) * (dt * 6.5f).coerceAtMost(1f)
                    headNorm += currentSpeed * dt
                    val covered = (headNorm - frozenTailNorm).coerceAtLeast(tailLen)
                    closeProgress = ((covered - tailLen) / (1f - tailLen)).coerceIn(0f, 1f)
                    if (covered >= 1.0f) {
                        phase = Phase.FLASHING
                        flashElapsed = 0f
                    }
                }
                Phase.FLASHING -> {
                    flashElapsed += dt
                    if (flashElapsed >= 0.96f) {
                        phase = Phase.DONE
                        running = false
                        invalidate()
                        onDone()
                        return
                    }
                }
                Phase.DONE -> {
                    running = false
                    return
                }
            }

            invalidate()
            postOnAnimation(tickRunnable)
        }

        private fun drawSpan(canvas: Canvas, startNorm: Float, endNorm: Float, paint: Paint) {
            val span = endNorm - startNorm
            if (span <= 0.0005f || totalLen <= 1f) return
            if (span >= 0.9995f) {
                canvas.drawPath(perimeterPath, paint)
                return
            }
            val s = ((startNorm % 1f) + 1f) % 1f
            val e = s + span
            if (e <= 1f) {
                segPath.rewind()
                pathMeasure.getSegment(s * totalLen, e * totalLen, segPath, true)
                canvas.drawPath(segPath, paint)
            } else {
                segPath.rewind()
                pathMeasure.getSegment(s * totalLen, totalLen, segPath, true)
                canvas.drawPath(segPath, paint)
                segPath.rewind()
                pathMeasure.getSegment(0f, (e - 1f) * totalLen, segPath, true)
                canvas.drawPath(segPath, paint)
            }
        }

        private fun computeDoubleFlashIntensity(t: Float): Float {
            return when {
                t < 0f -> 0f
                t < 0.08f -> {
                    val u = t / 0.08f
                    0.35f + 0.65f * (1f - (1f - u) * (1f - u))
                }
                t < 0.30f -> {
                    val u = (t - 0.08f) / 0.22f
                    1f - 0.86f * (u * u * (3f - 2f * u))
                }
                t < 0.40f -> {
                    val u = (t - 0.30f) / 0.10f
                    0.14f + 0.86f * (1f - (1f - u) * (1f - u))
                }
                t < 0.96f -> {
                    val u = (t - 0.40f) / 0.56f
                    (1f - u).toDouble().pow(2.2).toFloat()
                }
                else -> 0f
            }
        }

        override fun onDraw(canvas: Canvas) {
            if (width != lastW || height != lastH) rebuildPerimeter(width, height)
            if (totalLen <= 1f || phase == Phase.DONE) return

            val master = enterAlpha * fadeOutAlpha
            if (master <= 0.005f) return

            when (phase) {
                Phase.ORBITING -> {
                    val startN = headNorm - tailLen
                    drawCometRibbon(canvas, startN, headNorm, tailFloor = 0f, segments = 22, master = master)
                }
                Phase.CLOSING -> {
                    // Хвост замер в frozenTailNorm; по мере замыкания круга плавно добирает яркость
                    val tailFloor = closeProgress * closeProgress * 0.72f
                    drawCometRibbon(canvas, frozenTailNorm, headNorm, tailFloor = tailFloor, segments = 28, master = master)
                }
                Phase.FLASHING -> {
                    val intensity = computeDoubleFlashIntensity(flashElapsed) * fadeOutAlpha
                    if (intensity <= 0.005f) return
                    val ar = Color.red(accentColor)
                    val ag = Color.green(accentColor)
                    val ab = Color.blue(accentColor)

                    outerGlowPaint.strokeWidth = (14f + 8f * intensity) * d
                    outerGlowPaint.color = Color.argb((intensity * 82f).toInt().coerceIn(0, 255), ar, ag, ab)
                    canvas.drawPath(perimeterPath, outerGlowPaint)

                    midGlowPaint.strokeWidth = (7.2f + 3.2f * intensity) * d
                    midGlowPaint.color = Color.argb((intensity * 165f).toInt().coerceIn(0, 255), ar, ag, ab)
                    canvas.drawPath(perimeterPath, midGlowPaint)

                    val coreCol = Md3eStyle.blendColors(accentColor, Color.WHITE, intensity * 0.60f)
                    corePaint.strokeWidth = (3.0f + 1.3f * intensity) * d
                    corePaint.color = Color.argb(
                        (intensity * 255f).toInt().coerceIn(0, 255),
                        Color.red(coreCol),
                        Color.green(coreCol),
                        Color.blue(coreCol)
                    )
                    canvas.drawPath(perimeterPath, corePaint)
                }
                Phase.DONE -> Unit
            }
        }

        private fun drawCometRibbon(
            canvas: Canvas,
            startNorm: Float,
            endNorm: Float,
            tailFloor: Float,
            segments: Int,
            master: Float
        ) {
            val totalSpan = (endNorm - startNorm).coerceIn(0.01f, 1.0f)
            val step = totalSpan / segments
            val overlap = 0.0025f
            val ar = Color.red(accentColor)
            val ag = Color.green(accentColor)
            val ab = Color.blue(accentColor)

            for (i in 0 until segments) {
                val s0 = startNorm + i * step
                val s1 = (s0 + step + overlap).coerceAtMost(endNorm)
                val t = (i + 0.5f) / segments.toFloat()
                val fade = (tailFloor + (1f - tailFloor) * (t * t)) * master
                if (fade <= 0.01f) continue

                outerGlowPaint.strokeWidth = (5f + 8f * t) * d
                outerGlowPaint.color = Color.argb((fade * 54f).toInt().coerceIn(0, 255), ar, ag, ab)
                drawSpan(canvas, s0, s1, outerGlowPaint)

                midGlowPaint.strokeWidth = (3.2f + 3.8f * t) * d
                midGlowPaint.color = Color.argb((fade * 128f).toInt().coerceIn(0, 255), ar, ag, ab)
                drawSpan(canvas, s0, s1, midGlowPaint)

                val coreCol = Md3eStyle.blendColors(accentColor, highlightColor, t * t)
                corePaint.strokeWidth = (1.8f + 1.4f * t) * d
                corePaint.color = Color.argb(
                    (fade * 245f).toInt().coerceIn(0, 255),
                    Color.red(coreCol),
                    Color.green(coreCol),
                    Color.blue(coreCol)
                )
                drawSpan(canvas, s0, s1, corePaint)
            }
        }
    }
}
