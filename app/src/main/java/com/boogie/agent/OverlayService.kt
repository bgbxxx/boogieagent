package com.boogie.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private var overlayView: LinearLayout? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createOverlay()
    }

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
            .setContentText("Плавающий пульт управления поверх окон")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        startForeground(101, notif)
    }

    private fun createOverlay() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 180
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 18, 24, 18)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E616161D"))
                cornerRadius = 36f
                setStroke(2, Color.parseColor("#BB86FC"))
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val statusTv = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            text = "Boogie Agent: готов"
            maxWidth = 560
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val closeBtn = TextView(this).apply {
            text = "✕"
            textSize = 16f
            setTextColor(Color.parseColor("#AAAAAA"))
            setPadding(24, 4, 8, 4)
            setOnClickListener {
                stopSelf()
            }
        }

        headerRow.addView(statusTv)
        headerRow.addView(closeBtn)

        val previewTv = TextView(this).apply {
            setTextColor(Color.parseColor("#E0E0E0"))
            textSize = 13f
            setPadding(0, 12, 0, 12)
            visibility = View.GONE
            maxWidth = 650
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 8, 0, 0)
        }

        val approveBtn = Button(this).apply {
            text = "Отправить"
            textSize = 12f
            visibility = View.GONE
            setOnClickListener {
                AgentAccessibilityService.instance?.approvePendingAction()
            }
        }

        val stopBtn = Button(this).apply {
            text = "СТОП"
            textSize = 12f
            setTextColor(Color.parseColor("#FF5252"))
            visibility = View.GONE
            setOnClickListener {
                AgentAccessibilityService.instance?.stopAgent("Нажата кнопка СТОП на пульте")
            }
        }

        btnRow.addView(approveBtn)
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
        windowManager.addView(root, params)

        scope.launch {
            AgentState.status.collect { st ->
                statusTv.text = AgentState.currentStepText.value
                when (st) {
                    Status.AWAITING_APPROVAL -> {
                        val msg = AgentState.pendingAction.value?.text ?: ""
                        previewTv.text = "Подтверди отправку:\n«$msg»"
                        previewTv.visibility = View.VISIBLE
                        approveBtn.visibility = View.VISIBLE
                        stopBtn.visibility = View.VISIBLE
                    }
                    Status.RUNNING -> {
                        previewTv.visibility = View.GONE
                        approveBtn.visibility = View.GONE
                        stopBtn.visibility = View.VISIBLE
                    }
                    else -> {
                        previewTv.visibility = View.GONE
                        approveBtn.visibility = View.GONE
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

    override fun onDestroy() {
        scope.cancel()
        overlayView?.let {
            if (it.isAttachedToWindow) {
                windowManager.removeView(it)
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
