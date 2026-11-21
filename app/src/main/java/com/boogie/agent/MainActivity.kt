package com.boogie.agent

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: PrefsManager
    private lateinit var chatLogTv: TextView
    private lateinit var scrollView: ScrollView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = PrefsManager(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F0F14"))
            setPadding(32, 48, 32, 32)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val permsBtn = Button(this).apply {
            text = "Права (OriginOS)"
            setOnClickListener { showPermissionsDialog() }
        }

        val keysBtn = Button(this).apply {
            text = "API и Память"
            setOnClickListener { showSettingsDialog() }
        }

        topBar.addView(permsBtn)
        topBar.addView(keysBtn)

        scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setPadding(0, 24, 0, 24)
        }

        chatLogTv = TextView(this).apply {
            setTextColor(Color.parseColor("#ECECF1"))
            textSize = 15f
            text = "Привет! Настрой права и вставь API-ключ Gemini сверху, затем напиши любую задачу для смартфона."
        }
        scrollView.addView(chatLogTv)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val goalInput = EditText(this).apply {
            hint = "Напиши задачу (например: узнай в ВК у...)"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val runBtn = Button(this).apply {
            text = "Пуск"
            setOnClickListener {
                val goal = goalInput.text.toString().trim()
                if (goal.isEmpty()) return@setOnClickListener
                if (AgentAccessibilityService.instance == null) {
                    Toast.makeText(this@MainActivity, "Сначала включи Спец. возможности!", Toast.LENGTH_LONG).show()
                    showPermissionsDialog()
                    return@setOnClickListener
                }
                startOverlayIfPermitted()
                goalInput.setText("")
                appendMessage("Ты: $goal")
                AgentAccessibilityService.instance?.startGoal(goal)
            }
        }

        inputRow.addView(goalInput)
        inputRow.addView(runBtn)

        root.addView(topBar)
        root.addView(scrollView)
        root.addView(inputRow)
        setContentView(root)

        startOverlayIfPermitted()

        lifecycleScope.launch {
            AgentState.finalReport.collect { report ->
                if (!report.isNullOrBlank()) {
                    appendMessage("Агент (Отчёт):\n$report")
                }
            }
        }
    }

    private fun appendMessage(msg: String) {
        chatLogTv.append("\n\n$msg")
        scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun startOverlayIfPermitted() {
        if (Settings.canDrawOverlays(this)) {
            startForegroundService(Intent(this, OverlayService::class.java))
        }
    }

    private fun showPermissionsDialog() {
        val items = arrayOf(
            "1. Спец. возможности (Accessibility)",
            "2. Поверх других окон (Overlay)",
            "3. Доступ к уведомлениям (ВК/ТГ ответы)",
            "4. Настройки приложения (Автозапуск и батарея OriginOS)"
        )
        AlertDialog.Builder(this)
            .setTitle("Настройка прав на iQOO Z10")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    1 -> startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                    2 -> startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    3 -> startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName")
                        )
                    )
                }
            }
            .show()
    }

    private fun showSettingsDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 16)
        }
        val keysInput = EditText(this).apply {
            hint = "Бесплатные API-ключи Gemini (по одному на строку)"
            setText(prefs.apiKeysRaw)
            minLines = 3
        }
        val modelInput = EditText(this).apply {
            hint = "gemini-3.8-flash"
            setText(prefs.modelName)
        }
        val memInput = EditText(this).apply {
            hint = "Твой контекст и стиль общения"
            setText(prefs.userMemory)
            minLines = 3
        }
        layout.addView(TextView(this).apply { text = "Модель Gemini:" })
        layout.addView(modelInput)
        layout.addView(TextView(this).apply { text = "API-ключи (ротация при 429):" })
        layout.addView(keysInput)
        layout.addView(TextView(this).apply { text = "Память агента о тебе:" })
        layout.addView(memInput)

        AlertDialog.Builder(this)
            .setTitle("Настройки Gemini")
            .setView(layout)
            .setPositiveButton("Сохранить") { _, _ ->
                prefs.modelName = modelInput.text.toString().trim().ifEmpty { "gemini-3.8-flash" }
                prefs.apiKeysRaw = keysInput.text.toString()
                prefs.userMemory = memInput.text.toString()
                Toast.makeText(this, "Сохранено", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
}
