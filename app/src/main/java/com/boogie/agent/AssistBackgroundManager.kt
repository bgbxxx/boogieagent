package com.boogie.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.Gravity
import android.view.RoundedCorner
import android.view.View
import android.view.WindowManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin

data class CometConfig(
    val clockwise: Boolean,
    val angularSpeedMode: Boolean,
    val speedRevPerSec: Float,
    val thicknessDp: Float,
    val tailFraction: Float,
    val flashSpeed: Float,
    val glowEnabled: Boolean,
    val pulseEnabled: Boolean
) {
    companion object {
        fun fromPrefs(prefs: PrefsManager): CometConfig = CometConfig(
            clockwise = prefs.assistCometClockwise,
            angularSpeedMode = prefs.assistCometSpeedMode == "angular",
            speedRevPerSec = prefs.assistCometSpeed,
            thicknessDp = prefs.assistCometThicknessDp,
            tailFraction = prefs.assistCometTailFraction,
            flashSpeed = prefs.assistCometFlashSpeed,
            glowEnabled = prefs.assistCometGlowEnabled,
            pulseEnabled = prefs.assistCometPulseEnabled
        )
    }
}

/**
 * Управляет фоновым ожиданием ответа для режима Цифрового помощника (AssistOverlayActivity):
 * - хранит непросмотренную сессию, чтобы повторный жест открывал её вместо пустого чата;
 * - рисует поверх экрана неперехватывающую VSync-комету по реальному периметру экрана:
 *   1) пока ответ идёт — летает фрагмент с угасающим хвостом (угловая или линейная скорость, пульсация, свечение);
 *   2) как только ответ пришёл — хвост замирает, голова долетает и замыкает круг;
 *   3) в момент замыкания обводка дважды вспыхивает (с настраиваемой скоростью) и плавно гаснет.
 */
object AssistBackgroundManager {

    private const val UNREAD_TTL_MS = 20L * 60L * 1000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile private var pendingSessionId: String? = null
    @Volatile private var hasUnreadReply: Boolean = false
    @Volatile private var unreadCompletedAtMs: Long = 0L
    @Volatile private var appContextRef: Context? = null
    @Volatile private var pendingCometErrorResult: Boolean? = null

    private var streamWatchJob: Job? = null
    private var previewFinishRunnable: Runnable? = null
    private var deferredUnlockRunnable: Runnable? = null
    private var unlockPollRunnable: Runnable? = null
    private var unlockReceiver: BroadcastReceiver? = null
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

    fun runPreview(context: Context, simulateError: Boolean = false): Boolean {
        val appCtx = context.applicationContext
        val canOverlay = Settings.canDrawOverlays(appCtx)
        val hasA11y = AgentAccessibilityService.instance != null
        if (!canOverlay && !hasA11y) return false

        val cfg = CometConfig.fromPrefs(PrefsManager(appCtx))
        mainHandler.post {
            previewFinishRunnable?.let { mainHandler.removeCallbacks(it) }
            previewFinishRunnable = null
            showOrResumeCometOverlayOnMain(appCtx, cfg, forceRestart = true)
            val finishTask = Runnable {
                previewFinishRunnable = null
                cometView?.triggerAnswerArrived(isError = simulateError)
            }
            previewFinishRunnable = finishTask
            mainHandler.postDelayed(finishTask, 2600L)
        }
        return true
    }

    fun stopPreviewIfRunning() {
        mainHandler.post {
            val task = previewFinishRunnable ?: return@post
            mainHandler.removeCallbacks(task)
            previewFinishRunnable = null
            if (pendingSessionId == null) {
                cometView?.fadeOutAndFinish()
            }
        }
    }

    fun enterBackgroundWaiting(context: Context, sessionId: String) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        val prefs = PrefsManager(appCtx)
        val cometOn = prefs.assistCometEnabled
        val cfg = CometConfig.fromPrefs(prefs)

        pendingSessionId = sessionId
        hasUnreadReply = false
        unreadCompletedAtMs = 0L
        pendingCometErrorResult = null
        streamWatchJob?.cancel()

        NiobiEventBus.emit(NiobiLogTag.UI, "Помощник свернут в фон — жду ответ")
        if (cometOn) {
            ensureScreenReceiverRegistered(appCtx)
            showOrResumeCometOverlay(appCtx, cfg)
        }

        val flow = ChatStreamHub.getStreamFlow(sessionId)
        if (flow == null) {
            hasUnreadReply = true
            unreadCompletedAtMs = System.currentTimeMillis()
            if (cometOn) triggerCometComplete(appCtx, isError = false)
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
                if (cometOn) triggerCometComplete(appCtx, isError = isErr)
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
                    if (cometOn) triggerCometComplete(appCtx, isError = isErr)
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
        appContextRef?.let { ChatNotificationManager.cancelForSession(it, sessionId) }
        if (pendingSessionId == sessionId && !ChatStreamHub.isRunning(sessionId)) {
            pendingSessionId = null
            hasUnreadReply = false
            unreadCompletedAtMs = 0L
        }
        dismissCometOverlay(immediate = false)
    }

    fun markSessionViewed(sessionId: String) {
        if (sessionId.isBlank()) return
        appContextRef?.let { ChatNotificationManager.cancelForSession(it, sessionId) }
        clearPendingIfMatches(sessionId)
    }

    private fun clearPendingIfMatches(sessionId: String) {
        if (pendingSessionId != sessionId) return
        pendingSessionId = null
        hasUnreadReply = false
        unreadCompletedAtMs = 0L
        pendingCometErrorResult = null
        streamWatchJob?.cancel()
        streamWatchJob = null
        dismissCometOverlay(immediate = false)
    }

    private fun ensureScreenReceiverRegistered(appCtx: Context) {
        mainHandler.post {
            if (unlockReceiver != null) return@post
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    when (intent?.action) {
                        Intent.ACTION_SCREEN_OFF -> {
                            stopUnlockPollOnMain()
                            deferredUnlockRunnable?.let { mainHandler.removeCallbacks(it) }
                            deferredUnlockRunnable = null
                            cometView?.pauseForScreenOff()
                        }
                        Intent.ACTION_USER_PRESENT, Intent.ACTION_SCREEN_ON -> {
                            checkUnlockAndResumeOnMain(appCtx)
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            try {
                // RECEIVER_EXPORTED нужен, чтобы ACTION_USER_PRESENT от SystemUI (Keyguard)
                // гарантированно доходил на Android 14–16 / OriginOS
                ContextCompat.registerReceiver(appCtx, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
                unlockReceiver = receiver
            } catch (_: Exception) {
                unlockReceiver = null
            }
        }
    }

    private fun stopUnlockPollOnMain() {
        unlockPollRunnable?.let { mainHandler.removeCallbacks(it) }
        unlockPollRunnable = null
    }

    private fun startUnlockPollOnMain(appCtx: Context, maxTicks: Int = 420) {
        stopUnlockPollOnMain()
        var ticksLeft = maxTicks
        val poll = object : Runnable {
            override fun run() {
                if (unlockPollRunnable !== this) return
                val pm = try {
                    appCtx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                } catch (_: Exception) { null }
                if (pm != null && !pm.isInteractive) {
                    unlockPollRunnable = null
                    return
                }
                if (!ChatNotificationManager.isDeviceLockedOrScreenOff(appCtx)) {
                    unlockPollRunnable = null
                    handleUnlockedNowOnMain(appCtx)
                    return
                }
                ticksLeft--
                if (ticksLeft > 0) {
                    mainHandler.postDelayed(this, 140L)
                } else {
                    unlockPollRunnable = null
                }
            }
        }
        unlockPollRunnable = poll
        mainHandler.postDelayed(poll, 140L)
    }

    private fun checkUnlockAndResumeOnMain(appCtx: Context) {
        if (ChatNotificationManager.isDeviceLockedOrScreenOff(appCtx)) {
            startUnlockPollOnMain(appCtx)
        } else {
            stopUnlockPollOnMain()
            handleUnlockedNowOnMain(appCtx)
        }
    }

    private fun unregisterScreenReceiverOnMain() {
        stopUnlockPollOnMain()
        deferredUnlockRunnable?.let { mainHandler.removeCallbacks(it) }
        deferredUnlockRunnable = null
        val r = unlockReceiver ?: return
        unlockReceiver = null
        try {
            appContextRef?.unregisterReceiver(r)
        } catch (_: Exception) {}
    }

    private fun handleUnlockedNowOnMain(appCtx: Context) {
        deferredUnlockRunnable?.let { mainHandler.removeCallbacks(it) }
        deferredUnlockRunnable = null

        val deferredErr = pendingCometErrorResult
        if (deferredErr != null) {
            cometView?.resumeAfterUnlock()
            val finishTask = Runnable {
                deferredUnlockRunnable = null
                if (ChatNotificationManager.isDeviceLockedOrScreenOff(appCtx)) {
                    startUnlockPollOnMain(appCtx)
                    return@Runnable
                }
                val errFlag = pendingCometErrorResult ?: return@Runnable
                pendingCometErrorResult = null
                val sid = pendingSessionId
                if (sid == null) {
                    unregisterScreenReceiverOnMain()
                    return@Runnable
                }
                val prefs = PrefsManager(appCtx)
                if (!prefs.assistCometEnabled) {
                    unregisterScreenReceiverOnMain()
                    return@Runnable
                }
                val existing = cometView
                if (existing != null && existing.isAttachedToWindow) {
                    existing.resumeAfterUnlock()
                    existing.triggerAnswerArrived(errFlag)
                } else {
                    val cfg = CometConfig.fromPrefs(prefs)
                    showOrResumeCometOverlayOnMain(appCtx, cfg, forceRestart = true)
                    cometView?.triggerAnswerArrived(errFlag)
                }
            }
            deferredUnlockRunnable = finishTask
            mainHandler.postDelayed(finishTask, 140L)
            return
        }

        val sid = pendingSessionId
        if (sid != null && ChatStreamHub.isRunning(sid)) {
            val existing = cometView
            if (existing != null && existing.isAttachedToWindow) {
                existing.resumeAfterUnlock()
            } else {
                val prefs = PrefsManager(appCtx)
                if (prefs.assistCometEnabled) {
                    showOrResumeCometOverlayOnMain(appCtx, CometConfig.fromPrefs(prefs), forceRestart = false)
                }
            }
        } else {
            cometView?.resumeAfterUnlock()
            if (cometView == null) {
                unregisterScreenReceiverOnMain()
            }
        }
    }

    private fun showOrResumeCometOverlay(appCtx: Context, cfg: CometConfig) {
        mainHandler.post {
            showOrResumeCometOverlayOnMain(appCtx, cfg, forceRestart = false)
        }
    }

    private fun showOrResumeCometOverlayOnMain(appCtx: Context, cfg: CometConfig, forceRestart: Boolean) {
        val existing = cometView
        if (!forceRestart && existing != null && existing.isAttachedToWindow && existing.isOrbitingActive()) {
            existing.updateConfig(cfg)
            return
        }
        removeCometImmediateOnMain()

        val canOverlay = Settings.canDrawOverlays(appCtx)
        val a11ySvc = AgentAccessibilityService.instance
        val (hostCtx, winType) = when {
            canOverlay -> appCtx to WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            a11ySvc != null -> a11ySvc to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            else -> return
        }
        val wm = hostCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val pal = DynamicTheme.getPalette(appCtx)
        val view = EdgeCometBorderView(
            ctx = hostCtx,
            pal = pal,
            cfg = cfg,
            onWindowVisible = {
                mainHandler.post {
                    appContextRef?.let { checkUnlockAndResumeOnMain(it) }
                }
            },
            onDone = {
                mainHandler.post { removeCometImmediateOnMain() }
            }
        )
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

    private fun triggerCometComplete(appCtx: Context, isError: Boolean) {
        mainHandler.post {
            if (ChatNotificationManager.isDeviceLockedOrScreenOff(appCtx)) {
                pendingCometErrorResult = isError
                ensureScreenReceiverRegistered(appCtx)
                cometView?.pauseForScreenOff()
                NiobiEventBus.emit(
                    NiobiLogTag.UI,
                    "Ответ готов при заблокированном экране — замкну комету после разблокировки"
                )
            } else {
                pendingCometErrorResult = null
                cometView?.resumeAfterUnlock()
                cometView?.triggerAnswerArrived(isError)
            }
        }
    }

    private fun dismissCometOverlay(immediate: Boolean) {
        mainHandler.post {
            previewFinishRunnable?.let { mainHandler.removeCallbacks(it) }
            previewFinishRunnable = null
            if (immediate) {
                stopUnlockPollOnMain()
                deferredUnlockRunnable?.let { mainHandler.removeCallbacks(it) }
                deferredUnlockRunnable = null
                pendingCometErrorResult = null
                removeCometImmediateOnMain()
            } else {
                val v = cometView
                if (v != null && v.isAttachedToWindow && v.isFinishingAnimation()) {
                    // Даём замыканию и двойной вспышке доиграть до конца — removeCometImmediateOnMain вызовется из onDone
                    return@post
                }
                stopUnlockPollOnMain()
                deferredUnlockRunnable?.let { mainHandler.removeCallbacks(it) }
                deferredUnlockRunnable = null
                pendingCometErrorResult = null
                if (v != null && v.isAttachedToWindow) {
                    v.resumeAfterUnlock()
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
        val sid = pendingSessionId
        val keepListening = pendingCometErrorResult != null || (sid != null && ChatStreamHub.isRunning(sid))
        if (!keepListening) {
            unregisterScreenReceiverOnMain()
        }
    }

    private class EdgeCometBorderView(
        ctx: Context,
        private val pal: ExpressivePalette,
        private var cfg: CometConfig,
        private val onWindowVisible: () -> Unit,
        private val onDone: () -> Unit
    ) : View(ctx) {

        private enum class Phase {
            ORBITING,
            CLOSING,
            FLASHING,
            DONE
        }

        private companion object {
            const val ANGLE_TABLE_SIZE = 512
            const val ERROR_RED = 0xFFFF1724.toInt()
            const val ERROR_HIGHLIGHT = 0xFFFF5252.toInt()
        }

        private val d = resources.displayMetrics.density
        private val perimeterPath = Path()
        private val segPath = Path()
        private val pathMeasure = PathMeasure()
        private val angleToNormTable = FloatArray(ANGLE_TABLE_SIZE + 1)
        private var angleTableReady = false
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
        private var currentSpeed = cfg.speedRevPerSec

        private var headU = 0.12f
        private var frozenTailU = 0f
        private var closeProgress = 0f
        private var enterAlpha = 0f
        private var fadeOutAlpha = 1f
        private var pulseTime = 0f
        private var flashElapsed = 0f
        private var isErrorMode = false
        private var flash1Vibrated = false
        private var flash2Vibrated = false

        private var accentColor = pal.primary
        private var highlightColor = Md3eStyle.blendColors(pal.primary, Color.WHITE, 0.48f)

        private var running = false
        private var pausedForLock = false
        private var lastFrameNs = 0L
        private val tickRunnable = Runnable { stepFrame() }

        fun isOrbitingActive(): Boolean = phase == Phase.ORBITING && !isFadingOut

        fun isFinishingAnimation(): Boolean = phase == Phase.CLOSING || phase == Phase.FLASHING

        fun pauseForScreenOff() {
            pausedForLock = true
            stopAnimation()
        }

        fun resumeAfterUnlock() {
            pausedForLock = false
            if (phase != Phase.DONE && isAttachedToWindow) {
                startLoop()
            }
        }

        fun updateConfig(next: CometConfig) {
            cfg = next
            if (phase == Phase.ORBITING) {
                currentSpeed = next.speedRevPerSec
            }
            invalidate()
        }

        fun startOrbiting() {
            phase = Phase.ORBITING
            isFadingOut = false
            isErrorMode = false
            flash1Vibrated = false
            flash2Vibrated = false
            currentSpeed = cfg.speedRevPerSec
            enterAlpha = 0f
            fadeOutAlpha = 1f
            pulseTime = 0f
            accentColor = pal.primary
            highlightColor = Md3eStyle.blendColors(pal.primary, Color.WHITE, 0.48f)
            startLoop()
        }

        fun triggerAnswerArrived(isError: Boolean) {
            if (isFadingOut || phase == Phase.DONE) return
            isErrorMode = isError
            if (isError) {
                accentColor = ERROR_RED
                highlightColor = ERROR_HIGHLIGHT
            }
            if (phase == Phase.ORBITING) {
                val tailSpan = cfg.tailFraction.coerceIn(0.08f, 0.65f)
                frozenTailU = if (cfg.clockwise) headU - tailSpan else headU + tailSpan
                closeProgress = 0f
                flash1Vibrated = false
                flash2Vibrated = false
                phase = Phase.CLOSING
                startLoop()
            }
        }

        @Suppress("DEPRECATION")
        private fun triggerErrorVibration(durationMs: Long, amplitude: Int) {
            try {
                val vib: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
                } else {
                    context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
                if (vib == null || !vib.hasVibrator()) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val effect = VibrationEffect.createOneShot(durationMs, amplitude.coerceIn(1, 255))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val attrs = VibrationAttributes.Builder()
                            .setUsage(VibrationAttributes.USAGE_NOTIFICATION)
                            .build()
                        vib.vibrate(effect, attrs)
                    } else {
                        vib.vibrate(effect)
                    }
                } else {
                    vib.vibrate(durationMs)
                }
            } catch (_: Exception) {}
        }

        fun fadeOutAndFinish() {
            if (phase == Phase.DONE) {
                onDone()
                return
            }
            if (phase == Phase.CLOSING || phase == Phase.FLASHING) {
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
            if (running || pausedForLock) return
            running = true
            lastFrameNs = SystemClock.elapsedRealtimeNanos()
            removeCallbacks(tickRunnable)
            postOnAnimation(tickRunnable)
            invalidate()
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (visibility == VISIBLE) {
                onWindowVisible()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            rebuildPerimeter(w, h)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            requestApplyInsets()
            if (width > 0 && height > 0) rebuildPerimeter(width, height)
            if (phase != Phase.DONE && !pausedForLock) startLoop()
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
                RectF(inset, inset, w - inset, h - inset),
                radii,
                Path.Direction.CW
            )
            pathMeasure.setPath(perimeterPath, false)
            totalLen = pathMeasure.length
            rebuildAngleTable(w * 0.5f, h * 0.5f)
        }

        private fun rebuildAngleTable(cx: Float, cy: Float) {
            if (totalLen <= 1f) {
                angleTableReady = false
                return
            }
            val samples = 720
            val uSamples = FloatArray(samples + 1)
            val sSamples = FloatArray(samples + 1)
            val pos = FloatArray(2)
            var prevA = 0.0
            var accA = 0.0
            for (i in 0..samples) {
                val frac = i.toFloat() / samples.toFloat()
                val dist = if (i == samples) totalLen else frac * totalLen
                pathMeasure.getPosTan(dist, pos, null)
                val a = atan2((pos[1] - cy).toDouble(), (pos[0] - cx).toDouble())
                if (i == 0) {
                    accA = a
                } else {
                    var da = a - prevA
                    while (da <= -Math.PI) da += 2.0 * Math.PI
                    while (da > Math.PI) da -= 2.0 * Math.PI
                    accA += da
                }
                prevA = a
                uSamples[i] = accA.toFloat()
                sSamples[i] = frac
            }
            val a0 = uSamples[0]
            val span = (uSamples[samples] - a0)
            if (span <= 1f) {
                angleTableReady = false
                return
            }
            for (i in 0..samples) {
                uSamples[i] = ((uSamples[i] - a0) / span).coerceIn(0f, 1f)
            }
            uSamples[0] = 0f
            uSamples[samples] = 1f

            var j = 0
            for (k in 0..ANGLE_TABLE_SIZE) {
                val targetU = k.toFloat() / ANGLE_TABLE_SIZE.toFloat()
                while (j + 1 < samples && uSamples[j + 1] < targetU) {
                    j++
                }
                val u0 = uSamples[j]
                val u1 = uSamples[j + 1]
                val s0 = sSamples[j]
                val s1 = sSamples[j + 1]
                val f = if (u1 - u0 <= 1e-6f) 0f else ((targetU - u0) / (u1 - u0)).coerceIn(0f, 1f)
                angleToNormTable[k] = s0 + (s1 - s0) * f
            }
            angleToNormTable[0] = 0f
            angleToNormTable[ANGLE_TABLE_SIZE] = 1f
            angleTableReady = true
        }

        private fun phaseToNorm(u: Float): Float {
            if (!cfg.angularSpeedMode || !angleTableReady) return u
            val fl = floor(u.toDouble()).toFloat()
            val fr = (u - fl).coerceIn(0f, 1f)
            val scaled = fr * ANGLE_TABLE_SIZE
            val idx = scaled.toInt().coerceIn(0, ANGLE_TABLE_SIZE - 1)
            val frac = scaled - idx
            val mapped = angleToNormTable[idx] + (angleToNormTable[idx + 1] - angleToNormTable[idx]) * frac
            return fl + mapped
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

            val dir = if (cfg.clockwise) 1f else -1f
            val tailSpan = cfg.tailFraction.coerceIn(0.08f, 0.65f)
            pulseTime += dt

            when (phase) {
                Phase.ORBITING -> {
                    enterAlpha = (enterAlpha + dt / 0.22f).coerceAtMost(1f)
                    currentSpeed = cfg.speedRevPerSec
                    headU += dir * currentSpeed * dt
                    if (headU > 1000f) headU -= 1000f
                    else if (headU < -1000f) headU += 1000f
                }
                Phase.CLOSING -> {
                    enterAlpha = (enterAlpha + dt / 0.16f).coerceAtMost(1f)
                    val targetCloseSpeed = maxOf(cfg.speedRevPerSec * 1.65f, 0.52f)
                    currentSpeed += (targetCloseSpeed - currentSpeed) * (dt * 6.5f).coerceAtMost(1f)
                    headU += dir * currentSpeed * dt
                    val covered = abs(headU - frozenTailU).coerceAtLeast(tailSpan)
                    closeProgress = ((covered - tailSpan) / (1f - tailSpan)).coerceIn(0f, 1f)
                    if (covered >= 1.0f) {
                        phase = Phase.FLASHING
                        flashElapsed = 0f
                        flash1Vibrated = false
                        flash2Vibrated = false
                        if (isErrorMode && !isFadingOut) {
                            flash1Vibrated = true
                            val spd = cfg.flashSpeed.coerceIn(0.35f, 2.5f)
                            val dur1 = (95f / spd).toLong().coerceIn(55L, 165L)
                            triggerErrorVibration(dur1, 235)
                        }
                    }
                }
                Phase.FLASHING -> {
                    val spd = cfg.flashSpeed.coerceIn(0.35f, 2.5f)
                    flashElapsed += dt * spd
                    if (isErrorMode && !isFadingOut && !flash2Vibrated && flashElapsed >= 0.30f) {
                        flash2Vibrated = true
                        val dur2 = (130f / spd).toLong().coerceIn(70L, 210L)
                        triggerErrorVibration(dur2, 255)
                    }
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

        private fun drawSpan(canvas: Canvas, normA: Float, normB: Float, paint: Paint) {
            val low = minOf(normA, normB)
            val high = maxOf(normA, normB)
            val span = high - low
            if (span <= 0.0004f || totalLen <= 1f) return
            if (span >= 0.9995f) {
                canvas.drawPath(perimeterPath, paint)
                return
            }
            val s = ((low % 1f) + 1f) % 1f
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

            val thickScale = (cfg.thicknessDp / 3.0f).coerceIn(0.45f, 2.4f)
            val tailSpan = cfg.tailFraction.coerceIn(0.08f, 0.65f)
            val pulseWave = 0.5f + 0.5f * sin(pulseTime * 3.8f)

            when (phase) {
                Phase.ORBITING -> {
                    val startU = if (cfg.clockwise) headU - tailSpan else headU + tailSpan
                    val pulseAlpha = if (cfg.pulseEnabled) (0.70f + 0.30f * pulseWave) else 1f
                    val pulseWidth = if (cfg.pulseEnabled) (0.85f + 0.30f * pulseWave) else 1f
                    drawCometRibbon(
                        canvas = canvas,
                        tailU = startU,
                        headU = headU,
                        tailFloor = 0f,
                        segments = 24,
                        master = master * pulseAlpha,
                        widthMul = thickScale * pulseWidth
                    )
                }
                Phase.CLOSING -> {
                    val tailFloor = closeProgress * closeProgress * 0.75f
                    val pulseMix = 1f - closeProgress
                    val pulseAlpha = if (cfg.pulseEnabled) (1f - pulseMix * 0.22f * (1f - pulseWave)) else 1f
                    val pulseWidth = if (cfg.pulseEnabled) (1f + pulseMix * 0.14f * (pulseWave - 0.5f)) else 1f
                    drawCometRibbon(
                        canvas = canvas,
                        tailU = frozenTailU,
                        headU = headU,
                        tailFloor = tailFloor,
                        segments = 30,
                        master = master * pulseAlpha,
                        widthMul = thickScale * pulseWidth
                    )
                }
                Phase.FLASHING -> {
                    val intensity = computeDoubleFlashIntensity(flashElapsed) * fadeOutAlpha
                    if (intensity <= 0.005f) return
                    val ar = Color.red(accentColor)
                    val ag = Color.green(accentColor)
                    val ab = Color.blue(accentColor)

                    if (cfg.glowEnabled) {
                        val outerAlphaMul = if (isErrorMode) 118f else 82f
                        val midAlphaMul = if (isErrorMode) 210f else 165f
                        outerGlowPaint.strokeWidth = (13f + 7f * intensity) * thickScale * d
                        outerGlowPaint.color = Color.argb((intensity * outerAlphaMul).toInt().coerceIn(0, 255), ar, ag, ab)
                        canvas.drawPath(perimeterPath, outerGlowPaint)

                        midGlowPaint.strokeWidth = (6.8f + 3.0f * intensity) * thickScale * d
                        midGlowPaint.color = Color.argb((intensity * midAlphaMul).toInt().coerceIn(0, 255), ar, ag, ab)
                        canvas.drawPath(perimeterPath, midGlowPaint)
                    }

                    val coreWhiteMix = if (isErrorMode) intensity * 0.22f else intensity * 0.60f
                    val coreCol = Md3eStyle.blendColors(accentColor, Color.WHITE, coreWhiteMix)
                    corePaint.strokeWidth = (2.8f + 1.3f * intensity) * thickScale * d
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
            tailU: Float,
            headU: Float,
            tailFloor: Float,
            segments: Int,
            master: Float,
            widthMul: Float
        ) {
            val deltaU = headU - tailU
            if (abs(deltaU) <= 0.001f) return
            val stepU = deltaU / segments
            val overlapU = if (deltaU >= 0f) 0.0025f else -0.0025f
            val ar = Color.red(accentColor)
            val ag = Color.green(accentColor)
            val ab = Color.blue(accentColor)

            for (i in 0 until segments) {
                val u0 = tailU + i * stepU
                val u1 = if (i == segments - 1) headU else (u0 + stepU + overlapU)
                val n0 = phaseToNorm(u0)
                val n1 = phaseToNorm(u1)
                val t = (i + 0.5f) / segments.toFloat()
                val fade = (tailFloor + (1f - tailFloor) * (t * t)) * master
                if (fade <= 0.01f) continue

                if (cfg.glowEnabled) {
                    val outerMul = if (isErrorMode) 78f else 52f
                    val midMul = if (isErrorMode) 172f else 126f
                    outerGlowPaint.strokeWidth = (5f + 7.5f * t) * widthMul * d
                    outerGlowPaint.color = Color.argb((fade * outerMul).toInt().coerceIn(0, 255), ar, ag, ab)
                    drawSpan(canvas, n0, n1, outerGlowPaint)

                    midGlowPaint.strokeWidth = (3.0f + 3.6f * t) * widthMul * d
                    midGlowPaint.color = Color.argb((fade * midMul).toInt().coerceIn(0, 255), ar, ag, ab)
                    drawSpan(canvas, n0, n1, midGlowPaint)
                }

                val coreCol = Md3eStyle.blendColors(accentColor, highlightColor, t * t)
                corePaint.strokeWidth = (1.7f + 1.4f * t) * widthMul * d
                corePaint.color = Color.argb(
                    (fade * 245f).toInt().coerceIn(0, 255),
                    Color.red(coreCol),
                    Color.green(coreCol),
                    Color.blue(coreCol)
                )
                drawSpan(canvas, n0, n1, corePaint)
            }
        }
    }
}
