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
            setBackgroundColor(Color.parseColor("#0F0F14"))\n            setPadding(32, 48, 32, 32)\n        }\n\n        val topBar = LinearLayout(this).apply {\n            orientation = LinearLayout.HORIZONTAL\n        }\n\n        val permsBtn = Button(this).apply {\n            text = "Права (OriginOS)"\n            setOnClickListener { showPermissionsDialog() }\n        }\n\n        val keysBtn = Button(this).apply {\n            text = "API и Память"\n            setOnClickListener { showSettingsDialog() }\n        }\n\n        topBar.addView(permsBtn)\n        topBar.addView(keysBtn)\n\n        scrollView = ScrollView(this).apply {\n            layoutParams = LinearLayout.LayoutParams(\n                LinearLayout.LayoutParams.MATCH_PARENT,\n                0,\n                1f\n            )\n            setPadding(0, 24, 0, 24)\n        }\n\n        chatLogTv = TextView(this).apply {\n            setTextColor(Color.parseColor("#ECECF1"))\n            textSize = 15f\n            text = "Привет! Настрой права и вставь API-ключ Gemini сверху, затем напиши любую задачу для смартфона."\n        }\n        scrollView.addView(chatLogTv)\n\n        val inputRow = LinearLayout(this).apply {\n            orientation = LinearLayout.HORIZONTAL\n        }\n\n        val goalInput = EditText(this).apply {\n            hint = "Напиши задачу (например: узнай в ВК у...)"\n            setHintTextColor(Color.GRAY)\n            setTextColor(Color.WHITE)\n            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)\n        }\n\n        val runBtn = Button(this).apply {\n            text = "Пуск"\n            setOnClickListener {\n                val goal = goalInput.text.toString().trim()\n                if (goal.isEmpty()) return@setOnClickListener\n                if (AgentAccessibilityService.instance == null) {\n                    Toast.makeText(this@MainActivity, "Сначала включи Спец. возможности!", Toast.LENGTH_LONG).show()
                    showPermissionsDialog()
                    return@setOnClickListener
                }
                startOverlayIfPermitted()
                goalInput.setText("")
                appendMessage("Ты: $goal")\n                AgentAccessibilityService.instance?.startGoal(goal)\n            }\n        }\n\n        inputRow.addView(goalInput)\n        inputRow.addView(runBtn)\n\n        root.addView(topBar)\n        root.addView(scrollView)\n        root.addView(inputRow)\n        setContentView(root)\n\n        startOverlayIfPermitted()\n\n        lifecycleScope.launch {\n            AgentState.finalReport.collect { report ->\n                if (!report.isNullOrBlank()) {\n                    appendMessage("Агент (Отчёт):
$report")\n                }\n            }\n        }\n    }\n\n    private fun appendMessage(msg: String) {\n        chatLogTv.append("

$msg")\n        scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }\n    }\n\n    private fun startOverlayIfPermitted() {\n        if (Settings.canDrawOverlays(this)) {\n            startForegroundService(Intent(this, OverlayService::class.java))\n        }\n    }\n\n    private fun showPermissionsDialog() {\n        val items = arrayOf(\n            "1. Спец. возможности (Accessibility)",\n            "2. Поверх других окон (Overlay)",\n            "3. Доступ к уведомлениям (ВК/ТГ ответы)",\n            "4. Настройки приложения (Автозапуск и батарея OriginOS)"\n        )\n        AlertDialog.Builder(this)\n            .setTitle("Настройка прав на iQOO Z10")\n            .setItems(items) { _, which ->\n                when (which) {\n                    0 -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))\n                    1 -> startActivity(\n                        Intent(\n                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,\n                            Uri.parse("package:$packageName")\n                        )\n                    )\n                    2 -> startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))\n                    3 -> startActivity(\n                        Intent(\n                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,\n                            Uri.parse("package:$packageName")\n                        )\n                    )\n                }\n            }\n            .show()\n    }\n\n    private fun showSettingsDialog() {\n        val layout = LinearLayout(this).apply {\n            orientation = LinearLayout.VERTICAL\n            setPadding(40, 24, 40, 16)\n        }\n        val keysInput = EditText(this).apply {\n            hint = "Бесплатные API-ключи Gemini (по одному на строку)"\n            setText(prefs.apiKeysRaw)\n            minLines = 3\n        }\n        val memInput = EditText(this).apply {\n            hint = "Твой контекст и стиль общения"\n            setText(prefs.userMemory)\n            minLines = 3\n        }\n        layout.addView(TextView(this).apply { text = "API-ключи (ротация при 429):" })\n        layout.addView(keysInput)\n        layout.addView(TextView(this).apply { text = "Память агента о тебе:" })\n        layout.addView(memInput)\n\n        AlertDialog.Builder(this)\n            .setTitle("Настройки Gemini")\n            .setView(layout)\n            .setPositiveButton("Сохранить") { _, _ ->\n                prefs.apiKeysRaw = keysInput.text.toString()\n                prefs.userMemory = memInput.text.toString()\n                Toast.makeText(this, "Сохранено", Toast.LENGTH_SHORT).show()\n            }\n            .setNegativeButton("Отмена", null)
            .show()
    }
}
