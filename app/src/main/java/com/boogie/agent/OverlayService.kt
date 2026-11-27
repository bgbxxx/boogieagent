package com.boogie.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*

class OverlayService : Service() {

    companion object {
        @Volatile
        var instance: OverlayService? = null
    }

    private lateinit var windowManager: WindowManager
    private var overlayView: LinearLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var modeBtnTv: TextView? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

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

    private fun startForegroundNotification() {
        val channelId = "boogie_agent_overlay"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Boogie Agent Пульт",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notif = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Boogie Agent активен")
            .setContentText("Плавающий пульт MD3 Expressive поверх окон")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        startForeground(101, notif)
    }

    private fun createOverlay() {
        val pal = DynamicTheme.getPalette(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(72)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor((pal.surfaceContainer and 0x00FFFFFF) or (0xF2 shl 24))
                cornerRadius = dp(26).toFloat()
                setStroke(dp(1), pal.primary)
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply {
                marginEnd = dp(10)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.primary)
            }
        }

        val statusTv = TextView(this).apply {
            setTextColor(pal.onSurface)
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            text = "Boogie Agent: готов"
            maxWidth = dp(220)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val closeBtn = TextView(this).apply {
            text = "✕"
            textSize = 14f
            setTextColor(pal.onSurfaceVariant)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(6), dp(4))
            setOnClickListener {
                stopSelf()
            }
        }

        val bgModeBtn = TextView(this).apply {
            text = "Окно: ${AgentState.windowMode.shortLabel}"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setColor(pal.secondaryContainer)
                cornerRadius = dp(14).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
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

        headerRow.addView(statusDot)
        headerRow.addView(statusTv)
        headerRow.addView(bgModeBtn)
        headerRow.addView(closeBtn)

        val previewTv = TextView(this).apply {
            setTextColor(pal.onSecondaryContainer)
            textSize = 13f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
            maxWidth = dp(250)
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(10), 0, 0)
            visibility = View.GONE
        }

        val approveBtn = TextView(this).apply {
            text = "Отправить"
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onPrimary)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(pal.primary)
                cornerRadius = dp(20).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                AgentAccessibilityService.instance?.approvePendingAction()
            }
        }

        val stopBtn = TextView(this).apply {
            text = "Стоп"
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.parseColor("#601410"))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2B8B5"))
                cornerRadius = dp(20).toFloat()
            }
            setOnClickListener {
                AgentAccessibilityService.instance?.stopAgent("Нажата кнопка СТОП на пульте")
            }
        }

        val pauseBtn = TextView(this).apply {
            text = "Пауза"
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(pal.secondaryContainer)
                cornerRadius = dp(20).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                AgentAccessibilityService.instance?.togglePause()
            }
        }

        val undoBtn = TextView(this).apply {
            text = "Назад"
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(20).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                AgentAccessibilityService.instance?.undoLastAction()
            }
        }

        btnRow.addView(approveBtn)
        btnRow.addView(pauseBtn)
        btnRow.addView(undoBtn)
        btnRow.addView(stopBtn)
        root.addView(headerRow)
        root.addView(previewTv)
        root.addView(btnRow)

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        root.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initX + (event.rawX - touchX).toInt()
                    params.y = initY + (event.rawY - touchY).toInt()
                    windowManager.updateViewLayout(root, params)
                    true
                }
                else -> false
            }
        }

        overlayView = root
        overlayParams = params
        windowManager.addView(root, params)

        scope.launch {
            AgentState.status.collect { st ->
                statusTv.text = AgentState.currentStepText.value
                val dotDrawable = statusDot.background as? GradientDrawable
                when (st) {
                    Status.AWAITING_APPROVAL -> {
                        dotDrawable?.setColor(Color.parseColor("#F2B8B5"))
                        val msg = AgentState.pendingAction.value?.text ?: ""
                        previewTv.text = "Подтверди отправку:\n«$msg»"
                        previewTv.visibility = View.VISIBLE
                        btnRow.visibility = View.VISIBLE
                        approveBtn.visibility = View.VISIBLE
                        stopBtn.visibility = View.VISIBLE
                    }
                    Status.RUNNING -> {
                        dotDrawable?.setColor(Color.parseColor("#A8C7FA"))
                        previewTv.visibility = View.GONE
                        btnRow.visibility = View.VISIBLE
                        approveBtn.visibility = View.GONE
                        pauseBtn.text = "Пауза"
                        pauseBtn.visibility = View.VISIBLE
                        undoBtn.visibility = if (AgentState.lastExecutedAction != null) View.VISIBLE else View.GONE
                        stopBtn.visibility = View.VISIBLE
                    }
                    Status.PAUSED -> {
                        dotDrawable?.setColor(Color.parseColor("#FFD580"))
                        previewTv.visibility = View.GONE
                        btnRow.visibility = View.VISIBLE
                        approveBtn.visibility = View.GONE
                        pauseBtn.text = "Дальше"
                        pauseBtn.visibility = View.VISIBLE
                        undoBtn.visibility = if (AgentState.lastExecutedAction != null) View.VISIBLE else View.GONE
                        stopBtn.visibility = View.VISIBLE
                    }
                    Status.WAITING_FOR_REPLY -> {
                        dotDrawable?.setColor(Color.parseColor("#C8E6C9"))
                        previewTv.visibility = View.GONE
                        btnRow.visibility = View.VISIBLE
                        approveBtn.visibility = View.GONE
                        pauseBtn.visibility = View.GONE
                        undoBtn.visibility = View.GONE
                        stopBtn.visibility = View.VISIBLE
                    }
                    Status.COMPLETED -> {
                        dotDrawable?.setColor(Color.parseColor("#B5F1CC"))
                        previewTv.visibility = View.GONE
                        btnRow.visibility = View.GONE
                        approveBtn.visibility = View.GONE
                        pauseBtn.visibility = View.GONE
                        undoBtn.visibility = View.GONE
                        stopBtn.visibility = View.GONE
                    }
                    else -> {
                        dotDrawable?.setColor(pal.primary)
                        previewTv.visibility = View.GONE
                        btnRow.visibility = View.GONE
                        approveBtn.visibility = View.GONE
                        pauseBtn.visibility = View.GONE
                        undoBtn.visibility = View.GONE
                        stopBtn.visibility = View.GONE
                    }
                }
            }
        }

        scope.launch {
            AgentState.currentStepText.collect { txt ->
                statusTv.text = txt
            }
        }
    }

    fun refreshWindowModeButton() {
        modeBtnTv?.post {
            modeBtnTv?.text = "Окно: ${AgentState.windowMode.shortLabel}"
        }
    }

    fun setPassThrough(passThrough: Boolean) {
        val view = overlayView ?: return
        val lp = overlayParams ?: return
        if (!view.isAttachedToWindow) return
        try {
            lp.flags = if (passThrough) {
                lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            windowManager.updateViewLayout(view, lp)
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        instance = null
        scope.cancel()
        overlayView?.let {
            if (it.isAttachedToWindow) {
                windowManager.removeView(it)
            }
        }
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onBind(intent: Intent?): IBinder? = null
}
