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
        val channelId = "boogie_agent_overlay"\n        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {\n            val channel = NotificationChannel(\n                channelId,\n                "Boogie Agent Пульт",\n                NotificationManager.IMPORTANCE_LOW\n            )\n            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)\n        }\n        val notif = NotificationCompat.Builder(this, channelId)\n            .setContentTitle("Boogie Agent активен")\n            .setContentText("Плавающий пульт управления поверх окон")\n            .setSmallIcon(android.R.drawable.ic_dialog_info)\n            .build()\n        startForeground(101, notif)\n    }\n\n    private fun createOverlay() {\n        val params = WindowManager.LayoutParams(\n            WindowManager.LayoutParams.WRAP_CONTENT,\n            WindowManager.LayoutParams.WRAP_CONTENT,\n            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,\n            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,\n            PixelFormat.TRANSLUCENT\n        ).apply {\n            gravity = Gravity.TOP or Gravity.START\n            x = 40\n            y = 180\n        }\n\n        val root = LinearLayout(this).apply {\n            orientation = LinearLayout.VERTICAL\n            setPadding(28, 20, 28, 20)\n            background = GradientDrawable().apply {\n                setColor(Color.parseColor("#E616161D"))\n                cornerRadius = 36f\n                setStroke(2, Color.parseColor("#BB86FC"))\n            }\n        }\n\n        val statusTv = TextView(this).apply {\n            setTextColor(Color.WHITE)\n            textSize = 13f\n            text = "Boogie Agent: готов"\n            maxWidth = 650\n        }\n\n        val previewTv = TextView(this).apply {\n            setTextColor(Color.parseColor("#E0E0E0"))\n            textSize = 13f\n            setPadding(0, 12, 0, 12)\n            visibility = View.GONE\n            maxWidth = 650\n        }\n\n        val btnRow = LinearLayout(this).apply {\n            orientation = LinearLayout.HORIZONTAL\n            setPadding(0, 8, 0, 0)\n        }\n\n        val approveBtn = Button(this).apply {\n            text = "Отправить"\n            textSize = 12f\n            visibility = View.GONE\n            setOnClickListener {\n                AgentAccessibilityService.instance?.approvePendingAction()\n            }\n        }\n\n        val stopBtn = Button(this).apply {\n            text = "СТОП"\n            textSize = 12f\n            setTextColor(Color.parseColor("#FF5252"))\n            setOnClickListener {\n                AgentAccessibilityService.instance?.stopAgent("Нажата кнопка СТОП на пульте")
            }
        }

        btnRow.addView(approveBtn)
        btnRow.addView(stopBtn)
        root.addView(statusTv)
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
        overlayView?.let { windowManager.removeView(it) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
