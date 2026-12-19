package com.boogie.agent

import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.PendingIntent
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlin.math.hypot

class OverlayService : Service() {

    companion object {
        const val ACTION_HIDE = "com.boogie.agent.action.HIDE_OVERLAY"
        const val ACTION_TOGGLE_PAUSE = "com.boogie.agent.action.TOGGLE_PAUSE"
        const val ACTION_STOP_AGENT = "com.boogie.agent.action.STOP_AGENT"
        const val ACTION_APPROVE = "com.boogie.agent.action.APPROVE_ACTION"

        @Volatile
        var instance: OverlayService? = null
        @Volatile
        var pendingStartAnchorX: Int = -1
        @Volatile
        var pendingStartBottomY: Int = -1
    }

    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var overlayView: DraggableOverlayRoot? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var modeBtnTv: TextView? = null
    private var fixedWidthPx: Int = 0
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    @Volatile private var isDragging: Boolean = false
    @Volatile private var isEditingGoal: Boolean = false
    private var goalEditBoxRef: View? = null
    private var closeGoalEditorFn: ((Boolean) -> Unit)? = null
    @Volatile private var cachedOverlayRect: Rect? = null
    private var pendingUiRefresh: Boolean = false
    private var applyUiStateFn: (() -> Unit)? = null

    private var sawActiveTask: Boolean = false
    private var autoStopJob: Job? = null
    private val notifChannelId = "boogie_agent_overlay"
    private var lastNotifSignature: String = ""

    private var frameUpdateScheduled: Boolean = false
    private var pendingWinX: Int = 0
    private var pendingWinY: Int = 0
    private var settleAnimator: ValueAnimator? = null
    private var activeAnchorBottomY: Int = -1
    private var bottomAnchorUntilMs: Long = 0L
    private var passThroughCount: Int = 0

    private val frameCallback = Choreographer.FrameCallback {
        frameUpdateScheduled = false
        val view = overlayView ?: return@FrameCallback
        val lp = overlayParams ?: return@FrameCallback
        if (!view.isAttachedToWindow) return@FrameCallback
        if (lp.x != pendingWinX || lp.y != pendingWinY) {
            lp.x = pendingWinX
            lp.y = pendingWinY
            try {
                windowManager.updateViewLayout(view, lp)
                updateCachedOverlayRect(lp.x, lp.y, view.width, view.height)
            } catch (_: Exception) {}
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        startForegroundNotification()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        AgentState.windowMode = WindowMode.fromId(PrefsManager(this).windowModeId)
        createOverlay()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun isActiveStatus(st: Status): Boolean {
        return st == Status.RUNNING ||
            st == Status.PROVISIONING_KEY ||
            st == Status.PAUSED ||
            st == Status.AWAITING_APPROVAL ||
            st == Status.WAITING_FOR_REPLY
    }

    private fun openMainApp() {
        if (isEditingGoal) closeGoalEditorFn?.invoke(true)
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            startActivity(intent)
        } catch (_: Exception) {}
    }

    private fun getScreenBounds(): Pair<Int, Int> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = windowManager.maximumWindowMetrics.bounds
                Pair(b.width(), b.height())
            } else {
                val dm = resources.displayMetrics
                Pair(dm.widthPixels, dm.heightPixels)
            }
        } catch (_: Exception) {
            val dm = resources.displayMetrics
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    private fun clampX(rawX: Int): Int {
        val (sw, _) = getScreenBounds()
        val margin = dp(8)
        val w = overlayView?.width?.takeIf { it > 0 } ?: fixedWidthPx
        val maxX = (sw - w - margin).coerceAtLeast(margin)
        return rawX.coerceIn(margin, maxX)
    }

    private fun clampY(rawY: Int): Int {
        val (_, sh) = getScreenBounds()
        val topMargin = dp(32)
        val bottomMargin = dp(12)
        val h = overlayView?.height?.takeIf { it > 0 } ?: dp(68)
        val maxY = (sh - h - bottomMargin).coerceAtLeast(topMargin)
        return rawY.coerceIn(topMargin, maxY)
    }

    private fun schedulePositionUpdate(x: Int, y: Int) {
        pendingWinX = clampX(x)
        pendingWinY = clampY(y)
        if (!frameUpdateScheduled) {
            frameUpdateScheduled = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    private fun animateSettle(targetX: Int, targetY: Int) {
        val view = overlayView ?: return
        val lp = overlayParams ?: return
        if (!view.isAttachedToWindow) return

        val startX = lp.x
        val startY = lp.y
        val endX = clampX(targetX)
        val endY = clampY(targetY)
        if (startX == endX && startY == endY) return

        settleAnimator?.cancel()
        settleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 210L
            interpolator = DecelerateInterpolator(2.2f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val curX = (startX + (endX - startX) * f).toInt()
                val curY = (startY + (endY - startY) * f).toInt()
                if (view.isAttachedToWindow && (lp.x != curX || lp.y != curY)) {
                    lp.x = curX
                    lp.y = curY
                    pendingWinX = curX
                    pendingWinY = curY
                    try {
                        windowManager.updateViewLayout(view, lp)
                        updateCachedOverlayRect(lp.x, lp.y, view.width, view.height)
                    } catch (_: Exception) {}
                }
            }
            start()
        }
    }

    private inner class DraggableOverlayRoot(ctx: Context) : LinearLayout(ctx) {
        private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
        private var downRawX = 0f
        private var downRawY = 0f
        private var prevRawX = 0f
        private var prevRawY = 0f
        private var prevEventTime = 0L
        private var velX = 0f
        private var velY = 0f
        private var startWinX = 0
        private var startWinY = 0
        private var peekStrength = 0f
        private var peekAnim: ValueAnimator? = null
        private var peekHoldUntilMs = 0L
        private var peekLocalRects: List<android.graphics.RectF> = emptyList()
        private var peekMaskBmp: android.graphics.Bitmap? = null
        private var peekShapeBmp: android.graphics.Bitmap? = null
        private var peekMaskCanvas: android.graphics.Canvas? = null
        private var peekShapeCanvas: android.graphics.Canvas? = null
        private val peekTmpRect = android.graphics.RectF()
        private val peekDstInPaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
        }
        private val peekDstOutPaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT)
        }
        private val peekShapePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = android.graphics.Paint.Style.FILL
        }
        private var peekBlurFeather = -1f
        private var peekBlurFilter: android.graphics.BlurMaskFilter? = null
        private val peekReleaseRun = Runnable { animatePeekTo(0f, 320L) }

        init { setWillNotDraw(false) }

        private fun animatePeekTo(target: Float, durMs: Long) {
            peekAnim?.cancel()
            if (kotlin.math.abs(peekStrength - target) < 0.005f) {
                peekStrength = target
                if (target <= 0.005f) peekLocalRects = emptyList()
                invalidate()
                return
            }
            peekAnim = ValueAnimator.ofFloat(peekStrength, target).apply {
                duration = durMs
                interpolator = DecelerateInterpolator(1.9f)
                addUpdateListener { a ->
                    peekStrength = a.animatedValue as Float
                    if (target == 0f && peekStrength <= 0.005f) peekLocalRects = emptyList()
                    invalidate()
                }
                start()
            }
        }

        fun startPeek(rects: List<android.graphics.RectF>, fadeInMs: Long = 140L, holdMs: Long = 580L) {
            removeCallbacks(peekReleaseRun)
            if (visibility != View.VISIBLE) visibility = View.VISIBLE
            peekLocalRects = rects
            peekHoldUntilMs = android.os.SystemClock.uptimeMillis() + holdMs
            animatePeekTo(1f, fadeInMs)
            postDelayed(peekReleaseRun, holdMs + 300L)
        }

        fun scheduleEndPeek(fadeOutMs: Long = 260L) {
            if (peekStrength <= 0.005f && peekLocalRects.isEmpty()) return
            removeCallbacks(peekReleaseRun)
            val wait = (peekHoldUntilMs - android.os.SystemClock.uptimeMillis()).coerceAtLeast(0L)
            if (wait > 0L) postDelayed(peekReleaseRun, wait) else animatePeekTo(0f, fadeOutMs)
        }

        fun cancelPeekFast() {
            removeCallbacks(peekReleaseRun)
            if (peekStrength > 0.005f) animatePeekTo(0f, 160L)
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(peekReleaseRun)
            peekAnim?.cancel(); peekAnim = null
            peekMaskBmp?.recycle(); peekMaskBmp = null; peekMaskCanvas = null
            peekShapeBmp?.recycle(); peekShapeBmp = null; peekShapeCanvas = null
            super.onDetachedFromWindow()
        }

        override fun draw(canvas: android.graphics.Canvas) {
            val w = width
            val h = height
            if (peekStrength <= 0.004f || peekLocalRects.isEmpty() || w <= 0 || h <= 0) {
                super.draw(canvas)
                return
            }
            val mw = (w * 0.25f).toInt().coerceAtLeast(16)
            val mh = (h * 0.25f).toInt().coerceAtLeast(16)
            if (peekMaskBmp?.width != mw || peekMaskBmp?.height != mh) {
                peekMaskBmp?.recycle(); peekShapeBmp?.recycle()
                peekMaskBmp = android.graphics.Bitmap.createBitmap(mw, mh, android.graphics.Bitmap.Config.ARGB_8888)
                peekShapeBmp = android.graphics.Bitmap.createBitmap(mw, mh, android.graphics.Bitmap.Config.ARGB_8888)
                peekMaskCanvas = android.graphics.Canvas(peekMaskBmp!!)
                peekShapeCanvas = android.graphics.Canvas(peekShapeBmp!!)
            }
            val sx = mw.toFloat() / w.toFloat()
            val sy = mh.toFloat() / h.toFloat()
            val feather = (dp(10) * sx).coerceAtLeast(2f)
            val pad = dp(6).toFloat()
            val rad = (dp(10) * sx).coerceAtLeast(2f)
            if (peekBlurFilter == null || peekBlurFeather != feather) {
                peekBlurFeather = feather
                peekBlurFilter = android.graphics.BlurMaskFilter(feather, android.graphics.BlurMaskFilter.Blur.NORMAL)
            }
            peekShapePaint.maskFilter = peekBlurFilter
            val sc = peekShapeCanvas!!
            sc.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.SRC)
            for (lr in peekLocalRects) {
                peekTmpRect.set((lr.left - pad) * sx, (lr.top - pad) * sy, (lr.right + pad) * sx, (lr.bottom + pad) * sy)
                sc.drawRoundRect(peekTmpRect, rad, rad, peekShapePaint)
            }
            val mc = peekMaskCanvas!!
            mc.drawColor(Color.WHITE, android.graphics.PorterDuff.Mode.SRC)
            peekDstOutPaint.alpha = (224f * peekStrength).toInt().coerceIn(0, 255)
            mc.drawBitmap(peekShapeBmp!!, 0f, 0f, peekDstOutPaint)

            val layer = canvas.saveLayer(0f, 0f, w.toFloat(), h.toFloat(), null)
            super.draw(canvas)
            peekTmpRect.set(0f, 0f, w.toFloat(), h.toFloat())
            canvas.drawBitmap(peekMaskBmp!!, null, peekTmpRect, peekDstInPaint)
            canvas.restoreToCount(layer)
        }

        private fun beginTouch(ev: MotionEvent) {
            activeAnchorBottomY = -1
            bottomAnchorUntilMs = 0L
            cancelPeekFast()
            settleAnimator?.cancel()
            val lp = overlayParams ?: return
            startWinX = lp.x
            startWinY = lp.y
            downRawX = ev.rawX
            downRawY = ev.rawY
            prevRawX = ev.rawX
            prevRawY = ev.rawY
            prevEventTime = ev.eventTime
            velX = 0f
            velY = 0f
        }

        private fun startDragMode() {
            if (!isDragging) {
                isDragging = true
                animate().cancel()
                animate().alpha(0.94f).setDuration(110L).start()
            }
        }

        private fun trackMove(ev: MotionEvent) {
            val dt = (ev.eventTime - prevEventTime).coerceAtLeast(1L).toFloat()
            val instVx = (ev.rawX - prevRawX) / dt
            val instVy = (ev.rawY - prevRawY) / dt
            velX = velX * 0.55f + instVx * 0.45f
            velY = velY * 0.55f + instVy * 0.45f
            prevRawX = ev.rawX
            prevRawY = ev.rawY
            prevEventTime = ev.eventTime

            val nx = startWinX + (ev.rawX - downRawX).toInt()
            val ny = startWinY + (ev.rawY - downRawY).toInt()
            schedulePositionUpdate(nx, ny)
        }

        private fun finishDrag() {
            if (!isDragging) return
            isDragging = false
            animate().cancel()
            animate().alpha(1.0f).setDuration(140L).start()
            Choreographer.getInstance().removeFrameCallback(frameCallback)
            frameUpdateScheduled = false

            val lp = overlayParams
            if (lp != null) {
                val glideDx = (velX * 95f).toInt().coerceIn(-dp(110), dp(110))
                val glideDy = (velY * 95f).toInt().coerceIn(-dp(110), dp(110))
                animateSettle(pendingWinX + glideDx, pendingWinY + glideDy)
            }
            if (pendingUiRefresh) {
                pendingUiRefresh = false
                applyUiStateFn?.invoke()
            }
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (isEditingGoal && event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                closeGoalEditorFn?.invoke(true)
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (isEditingGoal) {
                val box = goalEditBoxRef
                if (box != null && box.visibility == View.VISIBLE) {
                    val loc = IntArray(2)
                    box.getLocationOnScreen(loc)
                    val rx = ev.rawX.toInt()
                    val ry = ev.rawY.toInt()
                    if (rx in loc[0]..(loc[0] + box.width) && ry in loc[1]..(loc[1] + box.height)) {
                        return false
                    }
                }
            }
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    beginTouch(ev)
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dist = hypot((ev.rawX - downRawX).toDouble(), (ev.rawY - downRawY).toDouble())
                    if (dist > touchSlop) {
                        startDragMode()
                        trackMove(ev)
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    finishDrag()
                }
            }
            return false
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    beginTouch(ev)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isDragging) {
                        val dist = hypot((ev.rawX - downRawX).toDouble(), (ev.rawY - downRawY).toDouble())
                        if (dist > touchSlop) startDragMode()
                    }
                    if (isDragging) trackMove(ev)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    finishDrag()
                    return true
                }
            }
            return super.onTouchEvent(ev)
        }
    }

    private fun applySpringTouch(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f)
                    .setInterpolator(OvershootInterpolator(2.0f))
                    .setDuration(200).start()
            }
            false
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                notifChannelId,
                "Niobi Пульт",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildServiceActionPendingIntent(action: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, OverlayService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildOverlayNotification(st: Status, stepText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
        }
        val openPi = PendingIntent.getActivity(
            this,
            200,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stepSuffix = if (AgentState.stepCount > 0) " • Шаг ${AgentState.stepCount}" else ""
        val title = when (st) {
            Status.RUNNING -> "Niobi$stepSuffix"
            Status.PROVISIONING_KEY -> "Niobi • Получение ключа"
            Status.PAUSED -> "Niobi • Пауза$stepSuffix"
            Status.AWAITING_APPROVAL -> "Niobi • Подтверди отправку"
            Status.WAITING_FOR_REPLY -> "Niobi • Жду ответа"
            Status.COMPLETED -> "Niobi • Готово"
            else -> "Niobi активен"
        }

        val bodyText = if (st == Status.AWAITING_APPROVAL) {
            val msg = AgentState.pendingAction.value?.text.orEmpty()
            val shortMsg = if (msg.length > 160) msg.take(160) + "…" else msg
            if (shortMsg.isNotBlank()) "Отправить: «$shortMsg»" else stepText.ifBlank { "Жду подтверждения" }
        } else {
            stepText.ifBlank { "Плавающий пульт поверх окон" }
        }

        val builder = NotificationCompat.Builder(this, notifChannelId)
            .setContentTitle(title)
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        when (st) {
            Status.RUNNING, Status.PROVISIONING_KEY -> {
                builder.addAction(
                    R.drawable.ic_pause,
                    "Пауза",
                    buildServiceActionPendingIntent(ACTION_TOGGLE_PAUSE, 201)
                )
                builder.addAction(
                    R.drawable.ic_stop,
                    "Стоп",
                    buildServiceActionPendingIntent(ACTION_STOP_AGENT, 202)
                )
            }
            Status.PAUSED -> {
                builder.addAction(
                    R.drawable.ic_play,
                    "Дальше",
                    buildServiceActionPendingIntent(ACTION_TOGGLE_PAUSE, 201)
                )
                builder.addAction(
                    R.drawable.ic_stop,
                    "Стоп",
                    buildServiceActionPendingIntent(ACTION_STOP_AGENT, 202)
                )
            }
            Status.AWAITING_APPROVAL -> {
                builder.addAction(
                    R.drawable.ic_send,
                    "Отправить",
                    buildServiceActionPendingIntent(ACTION_APPROVE, 203)
                )
                builder.addAction(
                    R.drawable.ic_stop,
                    "Стоп",
                    buildServiceActionPendingIntent(ACTION_STOP_AGENT, 202)
                )
            }
            Status.WAITING_FOR_REPLY -> {
                builder.addAction(
                    R.drawable.ic_stop,
                    "Стоп",
                    buildServiceActionPendingIntent(ACTION_STOP_AGENT, 202)
                )
            }
            else -> Unit
        }
        return builder.build()
    }

    private fun updateForegroundNotification(st: Status, stepText: String) {
        val pendingText = if (st == Status.AWAITING_APPROVAL) AgentState.pendingAction.value?.text.orEmpty() else ""
        val sig = "${st.name}|${AgentState.stepCount}|$stepText|$pendingText"
        if (sig == lastNotifSignature) return
        lastNotifSignature = sig
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(101, buildOverlayNotification(st, stepText))
        } catch (_: Exception) {}
    }

    private fun startForegroundNotification() {
        ensureNotificationChannel()
        val st = AgentState.status.value
        val txt = AgentState.currentStepText.value
        lastNotifSignature = "${st.name}|${AgentState.stepCount}|$txt|"
        val notif = buildOverlayNotification(st, txt)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(101, notif)
            }
        } catch (_: Exception) {
            stopSelf()
        }
    }

    private fun createOverlay() {
        val pal = DynamicTheme.getPalette(this)
        val (sw, _) = getScreenBounds()
        fixedWidthPx = minOf(dp(336), (sw - dp(24)).coerceAtLeast(dp(260)))

        val params = WindowManager.LayoutParams(
            fixedWidthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val aX = pendingStartAnchorX
            val aBot = pendingStartBottomY
            if (aBot > 0) {
                pendingStartAnchorX = -1
                pendingStartBottomY = -1
                activeAnchorBottomY = aBot
                bottomAnchorUntilMs = android.os.SystemClock.uptimeMillis() + 1400L
                x = if (aX >= 0) clampX(aX) else ((sw - fixedWidthPx) / 2).coerceAtLeast(dp(8))
                y = clampY(aBot - dp(94))
            } else {
                x = ((sw - fixedWidthPx) / 2).coerceAtLeast(dp(8))
                y = dp(72)
            }
        }
        pendingWinX = params.x
        pendingWinY = params.y

        val rootBg = GradientDrawable().apply {
            setColor((pal.surfaceContainer and 0x00FFFFFF) or (0xF5 shl 24))
            cornerRadius = dp(28).toFloat()
            setStroke(dp(1), pal.outlineVariant)
        }

        val root = DraggableOverlayRoot(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(12), dp(10))
            background = rootBg
            elevation = dp(10).toFloat()
            layoutTransition = android.animation.LayoutTransition().apply {
                enableTransitionType(android.animation.LayoutTransition.CHANGING)
                setDuration(180L)
            }
            addOnLayoutChangeListener { v, _, top, _, bottom, _, oldTop, _, oldBottom ->
                val newH = bottom - top
                val oldH = oldBottom - oldTop
                if (newH > 0 && newH != oldH && activeAnchorBottomY > 0 && !isDragging &&
                    android.os.SystemClock.uptimeMillis() <= bottomAnchorUntilMs
                ) {
                    val lp = overlayParams ?: return@addOnLayoutChangeListener
                    val ny = clampY(activeAnchorBottomY - newH)
                    if (lp.y != ny && v.isAttachedToWindow) {
                        lp.y = ny
                        pendingWinY = ny
                        try { windowManager.updateViewLayout(v, lp) } catch (_: Exception) {}
                    }
                }
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val brandBtn = FrameLayout(this).apply {
            contentDescription = "Открыть Niobi"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) tooltipText = "Открыть Niobi"
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(4) }
            applySpringTouch(this)
            setOnClickListener { openMainApp() }
        }
        val brandIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_monochrome)
            setColorFilter(pal.primary)
            scaleX = 1.25f
            scaleY = 1.25f
            layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
        }
        brandBtn.addView(brandIcon)

        val statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(8) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.primary)
            }
        }

        val statusTv = TextView(this).apply {
            setTextColor(pal.onSurface)
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            text = "Niobi: готов"
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }

        val bgModeBtn = TextView(this).apply {
            text = "Окно: ${AgentState.windowMode.shortLabel}"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = GradientDrawable().apply {
                setColor(pal.secondaryContainer)
                cornerRadius = dp(14).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            applySpringTouch(this)
            setOnClickListener {
                val modes = WindowMode.values()
                val next = modes[(AgentState.windowMode.ordinal + 1) % modes.size]
                AgentState.windowMode = next
                PrefsManager(this@OverlayService).windowModeId = next.id
                text = "Окно: ${next.shortLabel}"
                AgentAccessibilityService.instance?.onWindowModeChanged(next)
            }
        }
        modeBtnTv = bgModeBtn

        val closeBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(pal.onSurfaceVariant)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Скрыть пульт"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) tooltipText = "Скрыть пульт"
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.surfaceContainerHigh)
            }
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            applySpringTouch(this)
            setOnClickListener { stopSelf() }
        }

        headerRow.addView(brandBtn)
        headerRow.addView(statusDot)
        headerRow.addView(statusTv)
        headerRow.addView(bgModeBtn)
        headerRow.addView(closeBtn)

        val previewTv = TextView(this).apply {
            setTextColor(pal.onSecondaryContainer)
            textSize = 13f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(18).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(10), 0, 0)
            visibility = View.GONE
        }

        fun makeIconPill(
            iconRes: Int,
            bg: Int,
            fg: Int,
            desc: String,
            endMargin: Int = 8,
            onClick: () -> Unit
        ): ImageView {
            return ImageView(this).apply {
                setImageResource(iconRes)
                setColorFilter(fg)
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = desc
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) tooltipText = desc
                setPadding(dp(9), dp(7), dp(9), dp(7))
                visibility = View.GONE
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(18).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(34)).apply {
                    marginEnd = dp(endMargin)
                }
                applySpringTouch(this)
                setOnClickListener { onClick() }
            }
        }

        val goalEditBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        goalEditBoxRef = goalEditBox

        goalEditBox.addView(TextView(this).apply {
            text = "Условия текущей задачи"
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            setPadding(dp(2), 0, dp(2), dp(6))
        })

        val goalEditInput = EditText(this).apply {
            hint = "Измени или дополни задачу..."
            setTextColor(pal.onSurface)
            setHintTextColor(pal.onSurfaceVariant)
            textSize = 13.5f
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        goalEditBox.addView(goalEditInput)

        val editActionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }

        fun closeGoalEditor(triggerRefresh: Boolean = true) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(goalEditInput.windowToken, 0)
            goalEditInput.clearFocus()
            isEditingGoal = false
            goalEditBox.visibility = View.GONE
            setOverlayFocusable(false)
            if (triggerRefresh) {
                applyUiStateFn?.invoke()
            }
        }
        closeGoalEditorFn = { refresh -> closeGoalEditor(triggerRefresh = refresh) }

        fun openGoalEditor() {
            if (AgentState.status.value != Status.PAUSED || AgentState.isKeyProvisioningActive) return
            isEditingGoal = true
            val curGoal = AgentState.currentGoal
            goalEditInput.setText(curGoal)
            goalEditInput.setSelection(curGoal.length)
            goalEditBox.visibility = View.VISIBLE
            btnRow.visibility = View.GONE
            setOverlayFocusable(true)
            goalEditInput.post {
                goalEditInput.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(goalEditInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }

        val editCancelBtn = makeIconPill(R.drawable.ic_close, pal.surfaceContainer, pal.onSurfaceVariant, "Отмена", endMargin = 8) {
            closeGoalEditor(triggerRefresh = true)
        }.apply { visibility = View.VISIBLE }

        val editSaveBtn = makeIconPill(R.drawable.ic_check, pal.secondaryContainer, pal.onSecondaryContainer, "Сохранить", endMargin = 8) {
            val updated = goalEditInput.text.toString().trim()
            closeGoalEditor(triggerRefresh = false)
            if (updated.isNotEmpty()) {
                AgentAccessibilityService.instance?.updateGoalDuringPause(updated, resumeImmediately = false)
            }
            applyUiStateFn?.invoke()
        }.apply { visibility = View.VISIBLE }

        val editSaveResumeBtn = makeIconPill(R.drawable.ic_play, pal.primary, pal.onPrimary, "Сохранить и продолжить", endMargin = 0) {
            val updated = goalEditInput.text.toString().trim()
            closeGoalEditor(triggerRefresh = false)
            if (updated.isNotEmpty()) {
                AgentAccessibilityService.instance?.updateGoalDuringPause(updated, resumeImmediately = true)
            } else {
                AgentAccessibilityService.instance?.resumeOrStepForward()
            }
            applyUiStateFn?.invoke()
        }.apply { visibility = View.VISIBLE }

        editActionsRow.addView(editCancelBtn)
        editActionsRow.addView(editSaveBtn)
        editActionsRow.addView(editSaveResumeBtn)
        goalEditBox.addView(editActionsRow)

        val approveBtn = makeIconPill(R.drawable.ic_send, pal.primary, pal.onPrimary, "Отправить") {
            AgentAccessibilityService.instance?.approvePendingAction()
        }
        val editGoalBtn = makeIconPill(R.drawable.ic_edit, pal.surfaceContainerHigh, pal.primary, "Править задачу") {
            openGoalEditor()
        }
        val pauseBtn = makeIconPill(R.drawable.ic_pause, pal.secondaryContainer, pal.onSecondaryContainer, "Пауза") {
            AgentAccessibilityService.instance?.togglePause()
        }
        val undoBtn = makeIconPill(R.drawable.ic_undo, pal.surfaceContainerHigh, pal.onSurface, "Откатить шаг") {
            AgentAccessibilityService.instance?.undoLastAction()
        }
        val stopBtn = makeIconPill(R.drawable.ic_stop, pal.errorContainer, pal.onErrorContainer, "Стоп", endMargin = 0) {
            closeGoalEditor(triggerRefresh = false)
            AgentAccessibilityService.instance?.stopAgent("Нажата кнопка СТОП на пульте")
        }

        btnRow.addView(approveBtn)
        btnRow.addView(editGoalBtn)
        btnRow.addView(pauseBtn)
        btnRow.addView(undoBtn)
        btnRow.addView(stopBtn)
        root.addView(headerRow)
        root.addView(previewTv)
        root.addView(goalEditBox)
        root.addView(btnRow)

        overlayView = root
        overlayParams = params
        try {
            windowManager.addView(root, params)
        } catch (_: Exception) {
            overlayView = null
            stopSelf()
            return
        }
        root.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            updateCachedOverlayRect(params.x, params.y, v.width, v.height)
        }
        updateCachedOverlayRect(params.x, params.y, fixedWidthPx, dp(68))

        val refreshUi = {
            if (isDragging) {
                pendingUiRefresh = true
            } else {
                val st = AgentState.status.value
                if (st != Status.PAUSED && isEditingGoal) {
                    closeGoalEditor(triggerRefresh = false)
                }
                statusTv.text = AgentState.currentStepText.value
                updateForegroundNotification(st, AgentState.currentStepText.value)
                val dotDrawable = statusDot.background as? GradientDrawable
                val pauseBg = pauseBtn.background as? GradientDrawable
                val isActive = isActiveStatus(st)
                rootBg.setStroke(dp(1), if (isActive) pal.primary else pal.outlineVariant)

                if (isActive) {
                    sawActiveTask = true
                    autoStopJob?.cancel()
                    autoStopJob = null
                } else if (sawActiveTask) {
                    if (autoStopJob == null) {
                        autoStopJob = scope.launch {
                            delay(500L)
                            if (!isActiveStatus(AgentState.status.value)) {
                                stopSelf()
                            }
                        }
                    }
                } else if (autoStopJob == null) {
                    autoStopJob = scope.launch {
                        delay(3500L)
                        if (!isActiveStatus(AgentState.status.value)) {
                            stopSelf()
                        }
                    }
                }

                when (st) {
                    Status.AWAITING_APPROVAL -> {
                        dotDrawable?.setColor(pal.onErrorContainer)
                        val msg = AgentState.pendingAction.value?.text ?: ""
                        val shortMsg = if (msg.length > 140) msg.take(140) + "… (${msg.length} симв.)" else msg
                        previewTv.text = "Подтверди отправку:\n«$shortMsg»"
                        previewTv.visibility = View.VISIBLE
                        btnRow.visibility = View.VISIBLE
                        approveBtn.visibility = View.VISIBLE
                        editGoalBtn.visibility = View.GONE
                        pauseBtn.visibility = View.GONE
                        undoBtn.visibility = View.GONE
                        stopBtn.visibility = View.VISIBLE
                    }
                    Status.RUNNING, Status.PROVISIONING_KEY -> {
                        dotDrawable?.setColor(pal.primary)
                        previewTv.visibility = View.GONE
                        btnRow.visibility = View.VISIBLE
                        approveBtn.visibility = View.GONE
                        editGoalBtn.visibility = View.GONE
                        pauseBtn.setImageResource(R.drawable.ic_pause)
                        pauseBtn.setColorFilter(pal.onSecondaryContainer)
                        pauseBtn.contentDescription = "Пауза"
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) pauseBtn.tooltipText = "Пауза"
                        pauseBg?.setColor(pal.secondaryContainer)
                        pauseBtn.visibility = View.VISIBLE
                        undoBtn.visibility = if (AgentState.lastExecutedAction != null || AgentState.isKeyProvisioningActive) View.VISIBLE else View.GONE
                        stopBtn.visibility = View.VISIBLE
                    }
                    Status.PAUSED -> {
                        dotDrawable?.setColor(Color.parseColor("#FFD580"))
                        previewTv.visibility = View.GONE
                        if (isEditingGoal) {
                            goalEditBox.visibility = View.VISIBLE
                            btnRow.visibility = View.GONE
                        } else {
                            goalEditBox.visibility = View.GONE
                            btnRow.visibility = View.VISIBLE
                            approveBtn.visibility = View.GONE
                            editGoalBtn.visibility = if (!AgentState.isKeyProvisioningActive) View.VISIBLE else View.GONE
                            pauseBtn.setImageResource(R.drawable.ic_play)
                            pauseBtn.setColorFilter(pal.onPrimary)
                            pauseBtn.contentDescription = "Дальше"
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) pauseBtn.tooltipText = "Дальше"
                            pauseBg?.setColor(pal.primary)
                            pauseBtn.visibility = View.VISIBLE
                            undoBtn.visibility = if (AgentState.lastExecutedAction != null || AgentState.isKeyProvisioningActive) View.VISIBLE else View.GONE
                            stopBtn.visibility = View.VISIBLE
                        }
                    }
                    Status.WAITING_FOR_REPLY -> {
                        dotDrawable?.setColor(Color.parseColor("#C8E6C9"))
                        previewTv.visibility = View.GONE
                        btnRow.visibility = View.VISIBLE
                        approveBtn.visibility = View.GONE
                        editGoalBtn.visibility = View.GONE
                        pauseBtn.visibility = View.GONE
                        undoBtn.visibility = View.GONE
                        stopBtn.visibility = View.VISIBLE
                    }
                    Status.COMPLETED -> {
                        dotDrawable?.setColor(Color.parseColor("#B5F1CC"))
                        previewTv.visibility = View.GONE
                        btnRow.visibility = View.GONE
                        approveBtn.visibility = View.GONE
                        editGoalBtn.visibility = View.GONE
                        pauseBtn.visibility = View.GONE
                        undoBtn.visibility = View.GONE
                        stopBtn.visibility = View.GONE
                    }
                    else -> {
                        dotDrawable?.setColor(pal.primary)
                        previewTv.visibility = View.GONE
                        btnRow.visibility = View.GONE
                        approveBtn.visibility = View.GONE
                        editGoalBtn.visibility = View.GONE
                        pauseBtn.visibility = View.GONE
                        undoBtn.visibility = View.GONE
                        stopBtn.visibility = View.GONE
                    }
                }
            }
        }
        applyUiStateFn = refreshUi

        scope.launch {
            AgentState.status.collect { refreshUi() }
        }
        scope.launch {
            AgentState.currentStepText.collect { refreshUi() }
        }
    }

    fun refreshWindowModeButton() {
        modeBtnTv?.post {
            modeBtnTv?.text = "Окно: ${AgentState.windowMode.shortLabel}"
        }
    }

    private fun updateCachedOverlayRect(x: Int, y: Int, w: Int, h: Int) {
        val effW = if (w > 0) w else fixedWidthPx
        val effH = if (h > 0) h else dp(68)
        val pad = dp(18)
        cachedOverlayRect = Rect(x - pad, y - pad, x + effW + pad, y + effH + pad)
    }

    private fun getOverlayScreenRect(): Rect? = cachedOverlayRect

    fun intersectsPoint(x: Int, y: Int): Boolean {
        val r = getOverlayScreenRect() ?: return false
        return r.contains(x, y)
    }

    fun intersectsSegment(x1: Int, y1: Int, x2: Int, y2: Int): Boolean {
        val r = getOverlayScreenRect() ?: return false
        return r.intersects(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2) + 1, maxOf(y1, y2) + 1)
    }

    private fun applyPassThroughOnMain(passThrough: Boolean): Boolean {
        val view = overlayView ?: return false
        val lp = overlayParams ?: return false
        if (!view.isAttachedToWindow) return false
        if (passThrough) {
            if (isDragging || isEditingGoal) return false
            passThroughCount++
        } else {
            passThroughCount = (passThroughCount - 1).coerceAtLeast(0)
            if (passThroughCount > 0) return false
        }
        val wantPass = passThroughCount > 0
        val currentlyPass = (lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
        if (currentlyPass == wantPass) return false
        return try {
            lp.flags = if (wantPass) lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            else lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            windowManager.updateViewLayout(view, lp)
            true
        } catch (_: Exception) { false }
    }

    fun setPassThrough(passThrough: Boolean) {
        if (Looper.myLooper() == Looper.getMainLooper()) applyPassThroughOnMain(passThrough)
        else mainHandler.post { applyPassThroughOnMain(passThrough) }
    }

    fun peekScreenRect(screenRect: Rect, holdMs: Long = 640L) {
        val run = Runnable {
            val view = overlayView ?: return@Runnable
            if (!view.isAttachedToWindow || isDragging || isEditingGoal || view.width <= 0 || view.height <= 0) return@Runnable
            val loc = IntArray(2).also { view.getLocationOnScreen(it) }
            val w = view.width.toFloat()
            val h = view.height.toFloat()
            val l = (screenRect.left - loc[0]).toFloat().coerceIn(0f, w)
            val t = (screenRect.top - loc[1]).toFloat().coerceIn(0f, h)
            val r = (screenRect.right - loc[0]).toFloat().coerceIn(0f, w)
            val b = (screenRect.bottom - loc[1]).toFloat().coerceIn(0f, h)
            if (r - l <= 4f || b - t <= 4f) return@Runnable
            view.startPeek(listOf(android.graphics.RectF(l, t, r, b)), fadeInMs = 130L, holdMs = holdMs)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else mainHandler.post(run)
    }

    fun peekScreenPoint(x: Int, y: Int, radiusDp: Int = 26, holdMs: Long = 680L) {
        val r = dp(radiusDp)
        peekScreenRect(Rect(x - r, y - r, x + r, y + r), holdMs)
    }

    fun peekScreenSegment(x1: Int, y1: Int, x2: Int, y2: Int, padDp: Int = 20, holdMs: Long = 750L) {
        val p = dp(padDp)
        peekScreenRect(Rect(minOf(x1, x2) - p, minOf(y1, y2) - p, maxOf(x1, x2) + p, maxOf(y1, y2) + p), holdMs)
    }

    fun endPeekSoon(fadeOutMs: Long = 260L) {
        if (Looper.myLooper() == Looper.getMainLooper()) overlayView?.scheduleEndPeek(fadeOutMs)
        else mainHandler.post { overlayView?.scheduleEndPeek(fadeOutMs) }
    }

    suspend fun setHiddenForCapture(hidden: Boolean, captureBounds: Rect? = null) {
        if (!hidden) {
            withContext(Dispatchers.Main) {
                overlayView?.scheduleEndPeek(260L)
            }
            return
        }
        if (captureBounds == null) return
        val info = withContext(Dispatchers.Main) {
            val view = overlayView ?: return@withContext null
            if (!view.isAttachedToWindow || isDragging || isEditingGoal || view.width <= 0 || view.height <= 0) return@withContext null
            val loc = IntArray(2).also { view.getLocationOnScreen(it) }
            Triple(view, Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height), Pair(view.width.toFloat(), view.height.toFloat()))
        } ?: return
        val (view, ovRect, dims) = info
        val overlap = Rect(ovRect)
        if (!overlap.intersect(captureBounds)) return
        val screenHits = withContext(Dispatchers.Default) {
            AgentAccessibilityService.instance?.findContentRectsUnder(overlap).orEmpty()
        }
        if (screenHits.isEmpty()) return
        val localRects = screenHits.mapNotNull { r ->
            val l = (r.left - ovRect.left).toFloat().coerceIn(0f, dims.first)
            val t = (r.top - ovRect.top).toFloat().coerceIn(0f, dims.second)
            val rt = (r.right - ovRect.left).toFloat().coerceIn(0f, dims.first)
            val b = (r.bottom - ovRect.top).toFloat().coerceIn(0f, dims.second)
            if (rt - l > 4f && b - t > 4f) android.graphics.RectF(l, t, rt, b) else null
        }
        if (localRects.isEmpty()) return
        val started = withContext(Dispatchers.Main) {
            if (!view.isAttachedToWindow || isDragging || isEditingGoal) return@withContext false
            view.startPeek(localRects, fadeInMs = 140L, holdMs = 360L)
            true
        }
        if (started) delay(155L)
    }

    suspend fun setPassThroughSync(passThrough: Boolean) {
        val changed = withContext(Dispatchers.Main) { applyPassThroughOnMain(passThrough) }
        if (passThrough && changed) delay(35L)
    }

    private fun setOverlayFocusable(focusable: Boolean) {
        val view = overlayView ?: return
        val lp = overlayParams ?: return
        if (!view.isAttachedToWindow) return
        val currentlyNotFocusable = (lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0
        if (currentlyNotFocusable == !focusable) return
        try {
            if (focusable) passThroughCount = 0
            lp.flags = if (focusable) {
                (lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) and
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            } else {
                lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            }
            lp.softInputMode = if (focusable) {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
            }
            if (focusable) {
                val (_, sh) = getScreenBounds()
                if (lp.y > sh / 3) {
                    lp.y = dp(56)
                    pendingWinY = lp.y
                }
            }
            windowManager.updateViewLayout(view, lp)
            updateCachedOverlayRect(lp.x, lp.y, view.width, view.height)
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        autoStopJob?.cancel()
        closeGoalEditorFn?.invoke(false)
        if (instance === this) instance = null
        passThroughCount = 0
        mainHandler.removeCallbacksAndMessages(null)
        settleAnimator?.cancel()
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        scope.cancel()
        overlayView?.let {
            if (it.isAttachedToWindow) {
                try { windowManager.removeView(it) } catch (_: Exception) {}
            }
        }
        overlayView = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                AgentAccessibilityService.instance?.togglePause()
                return START_NOT_STICKY
            }
            ACTION_STOP_AGENT -> {
                closeGoalEditorFn?.invoke(false)
                AgentAccessibilityService.instance?.stopAgent("Нажата кнопка СТОП в уведомлении")
                return START_NOT_STICKY
            }
            ACTION_APPROVE -> {
                AgentAccessibilityService.instance?.approvePendingAction()
                return START_NOT_STICKY
            }
        }
        autoStopJob?.cancel()
        autoStopJob = null
        val aBot = pendingStartBottomY
        val aX = pendingStartAnchorX
        if (aBot > 0) {
            pendingStartBottomY = -1
            pendingStartAnchorX = -1
            activeAnchorBottomY = aBot
            bottomAnchorUntilMs = android.os.SystemClock.uptimeMillis() + 1400L
            val v = overlayView
            val lp = overlayParams
            if (v != null && lp != null && v.isAttachedToWindow) {
                val h = v.height.takeIf { it > 0 } ?: dp(94)
                if (aX >= 0) lp.x = clampX(aX)
                lp.y = clampY(aBot - h)
                pendingWinX = lp.x
                pendingWinY = lp.y
                try { windowManager.updateViewLayout(v, lp) } catch (_: Exception) {}
            }
        }
        applyUiStateFn?.invoke()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
