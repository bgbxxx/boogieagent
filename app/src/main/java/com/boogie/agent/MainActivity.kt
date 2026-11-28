package com.boogie.agent

import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: PrefsManager
    private lateinit var chatContainer: LinearLayout
    private lateinit var scrollView: ScrollView
    private var activeLiveHeaderTv: TextView? = null
    private var activeLiveBodyTv: TextView? = null

    private var bgSurface = 0
    private var surfaceContainer = 0
    private var surfaceContainerHigh = 0
    private var primaryColor = 0
    private var onPrimaryColor = 0
    private var secondaryContainer = 0
    private var onSecondaryContainer = 0
    private var onSurface = 0
    private var onSurfaceVariant = 0
    private var outlineVariant = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = DynamicTheme.getPalette(this)
        bgSurface = p.bgSurface
        surfaceContainer = p.surfaceContainer
        surfaceContainerHigh = p.surfaceContainerHigh
        primaryColor = p.primary
        onPrimaryColor = p.onPrimary
        secondaryContainer = p.secondaryContainer
        onSecondaryContainer = p.onSecondaryContainer
        onSurface = p.onSurface
        onSurfaceVariant = p.onSurfaceVariant
        outlineVariant = p.outlineVariant
        window.statusBarColor = bgSurface
        window.navigationBarColor = bgSurface
        prefs = PrefsManager(this)
        AgentState.windowMode = WindowMode.fromId(prefs.windowModeId)
        AgentState.hideWaitsInReport = prefs.hideWaitsInReport

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgSurface)
            fitsSystemWindows = true
            setPadding(dp(16), dp(16), dp(16), dp(14))
        }

        // Expressive Top App Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(14))
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleTv = TextView(this).apply {
            text = "Niobi"
            textSize = 24f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
            letterSpacing = -0.02f
        }

        val subtitleTv = TextView(this).apply {
            text = "Автономный UI-агент • Material You"
            textSize = 12f
            setTextColor(primaryColor)
        }

        titleCol.addView(titleTv)
        titleCol.addView(subtitleTv)

        val permsBtn = createPillButton("Права", secondaryContainer, onSecondaryContainer).apply {
            setOnClickListener { showPermissionsDialog() }
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), 1)
        }

        val keysBtn = createPillButton("API и Память", primaryColor, onPrimaryColor).apply {
            setOnClickListener { showSettingsDialog() }
        }

        topBar.addView(titleCol)
        topBar.addView(permsBtn)
        topBar.addView(spacer)
        topBar.addView(keysBtn)

        // Feed / Chat Scroll Area
        scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            isVerticalScrollBarEnabled = false
        }

        chatContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(12))
        }
        scrollView.addView(chatContainer)

        if (!prefs.isSystemScanned) {
            val scanReport = SystemScanner.scanAndSave(this, prefs)
            appendAgentCard("Первичное сканирование системы завершено", scanReport)
        } else {
            appendAgentCard(
                "Готов к работе",
                "Системный индекс загружен. Напиши или скажи задачу — я знаю все установленные приложения и готов к действию."
            )
        }

        // Expressive Quick Chips Row
        val chipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(6), 0, dp(10))
        }
        val chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val presets = listOf(
            "Погода в ExteraGram" to "Зайди в Chrome, найди погоду на завтра, потом открой ExteraGram и напиши ",
            "Написать в ВК" to "Открой ВКонтакте, найди диалог с  и напиши ",
            "Написать в Telegram" to "Открой Telegram, найди чат  и отправь ",
            "Поставить будильник" to "Поставь будильник на 07:30"
        )

        val goalInput = EditText(this).apply {
            hint = "Опиши задачу для смартфона..."
            setHintTextColor(onSurfaceVariant)
            setTextColor(onSurface)
            textSize = 15f
            background = null
            maxLines = 4
            setPadding(dp(16), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        presets.forEach { (label, template) ->
            val chip = TextView(this).apply {
                text = label
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(onSecondaryContainer)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = GradientDrawable().apply {
                    setColor(surfaceContainerHigh)
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), outlineVariant)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(8)
                }
                setOnClickListener {
                    goalInput.setText(template)
                    goalInput.setSelection(template.length)
                    goalInput.requestFocus()
                }
            }
            applySpringTouch(chip)
            chipsRow.addView(chip)
        }
        chipsScroll.addView(chipsRow)

        // Expressive Bottom Input Dock
        val inputDock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(surfaceContainer)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), outlineVariant)
            }
        }

        val runBtn = TextView(this).apply {
            text = "Пуск"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onPrimaryColor)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = GradientDrawable().apply {
                setColor(primaryColor)
                cornerRadius = dp(22).toFloat()
            }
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
                appendUserBubble(goal)
            startLiveReportCard()
                AgentAccessibilityService.instance?.startGoal(goal)
            }
        }
        applySpringTouch(runBtn)

        val micBtn = TextView(this).apply {
            text = "🎤"
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(secondaryContainer)
                cornerRadius = dp(20).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                startActivity(Intent(this@MainActivity, VoiceTriggerActivity::class.java))
            }
        }
        applySpringTouch(micBtn)

        inputDock.addView(goalInput)
        inputDock.addView(micBtn)
        inputDock.addView(runBtn)

        // Панель управления выполнением (Стоп, Пауза, Назад, Дальше)
        val controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(4))
            alpha = 0.45f
        }

        fun makeCtrlBtn(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(fg)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(18).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
                applySpringTouch(this)
                setOnClickListener { onClick() }
            }
        }

        val ctrlStopBtn = makeCtrlBtn("Стоп", android.graphics.Color.parseColor("#F2B8B5"), android.graphics.Color.parseColor("#601410")) {
            AgentAccessibilityService.instance?.stopAgent("Нажата кнопка СТОП в приложении")
        }
        val ctrlPauseBtn = makeCtrlBtn("Пауза", secondaryContainer, onSecondaryContainer) {
            AgentAccessibilityService.instance?.pauseAgent()
        }
        val ctrlBackBtn = makeCtrlBtn("Назад", surfaceContainerHigh, onSurface) {
            AgentAccessibilityService.instance?.undoLastAction()
        }
        val ctrlNextBtn = makeCtrlBtn("Дальше", primaryColor, onPrimaryColor) {
            AgentAccessibilityService.instance?.resumeOrStepForward()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        }

        controlBar.addView(ctrlStopBtn)
        controlBar.addView(ctrlPauseBtn)
        controlBar.addView(ctrlBackBtn)
        controlBar.addView(ctrlNextBtn)

        root.addView(topBar)
        root.addView(scrollView)
        root.addView(controlBar)
        root.addView(chipsScroll)
        root.addView(inputDock)
        setContentView(root)

        lifecycleScope.launch {
            AgentState.status.collect { st ->
                val active = st == Status.RUNNING || st == Status.PAUSED || st == Status.AWAITING_APPROVAL || st == Status.WAITING_FOR_REPLY
                controlBar.alpha = if (active) 1f else 0.38f
                ctrlStopBtn.isEnabled = active
                ctrlPauseBtn.isEnabled = st == Status.RUNNING
                ctrlBackBtn.isEnabled = active
                ctrlNextBtn.isEnabled = st == Status.PAUSED || st == Status.AWAITING_APPROVAL || st == Status.RUNNING
            }
        }

        startOverlayIfPermitted()

        lifecycleScope.launch {
            AgentState.logs.collect { stepList ->
                val bodyTv = activeLiveBodyTv
                if (bodyTv != null && stepList.isNotEmpty()) {
                    bodyTv.text = buildString {
                        appendLine("Выполняю задачу...")
                        appendLine()
                        appendLine("--- Лог действий (в реальном времени) ---")
                        stepList.forEachIndexed { idx, s -> appendLine("${idx + 1}. $s") }
                    }
                    scrollToBottom()
                }
            }
        }

        lifecycleScope.launch {
            AgentState.finalReport.collect { report ->
                if (!report.isNullOrBlank()) {
                    if (activeLiveBodyTv != null && activeLiveHeaderTv != null) {
                        activeLiveHeaderTv?.text = "Отчёт о выполнении"
                        activeLiveBodyTv?.text = report
                        activeLiveHeaderTv = null
                        activeLiveBodyTv = null
                        scrollToBottom()
                    } else {
                        appendAgentCard("Отчёт о выполнении", report, showCopyLogs = true)
                    }
                    AgentState.consumeReport()
                }
            }
        }
    }

    private fun createPillButton(label: String, bgColor: Int, fgColor: Int): TextView {
        return TextView(this).apply {
            text = label
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(fgColor)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(24).toFloat()
            }
            applySpringTouch(this)
        }
    }

    private fun appendUserBubble(text: String) {
        val promptText = text
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(6), 0, dp(6))
        }
        val copyPromptBtn = TextView(this).apply {
            this.text = "📋"
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(9), dp(7), dp(9), dp(7))
            background = GradientDrawable().apply {
                setColor(surfaceContainerHigh)
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
            applySpringTouch(this)
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Boogie Prompt", promptText))
                Toast.makeText(this@MainActivity, "Запрос скопирован", Toast.LENGTH_SHORT).show()
            }
        }
        val bubble = TextView(this).apply {
            this.text = promptText
            textSize = 15f
            setTextColor(onPrimaryColor)
            setPadding(dp(18), dp(13), dp(18), dp(13))
            background = GradientDrawable().apply {
                setColor(primaryColor)
                cornerRadii = floatArrayOf(
                    dp(24).toFloat(), dp(24).toFloat(),
                    dp(24).toFloat(), dp(24).toFloat(),
                    dp(6).toFloat(), dp(6).toFloat(),
                    dp(24).toFloat(), dp(24).toFloat()
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                weight = 0f
            }
            maxWidth = (resources.displayMetrics.widthPixels * 0.72f).toInt()
        }
        wrapper.addView(copyPromptBtn)
        wrapper.addView(bubble)
        chatContainer.addView(wrapper)
        scrollToBottom()
    }

    private fun startLiveReportCard() {
        val (hTv, bTv) = createAgentCardViews("Выполнение задачи...", "Подготовка к запуску...", showCopyLogs = true)
        activeLiveHeaderTv = hTv
        activeLiveBodyTv = bTv
    }

    private fun appendAgentCard(header: String, body: String, showCopyLogs: Boolean = false) {
        createAgentCardViews(header, body, showCopyLogs)
    }

    private fun createAgentCardViews(header: String, body: String, showCopyLogs: Boolean): Pair<TextView, TextView> {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(surfaceContainer)
                cornerRadii = floatArrayOf(
                    dp(24).toFloat(), dp(24).toFloat(),
                    dp(24).toFloat(), dp(24).toFloat(),
                    dp(24).toFloat(), dp(24).toFloat(),
                    dp(6).toFloat(), dp(6).toFloat()
                )
                setStroke(dp(1), outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
                marginEnd = dp(24)
            }
        }

        val headerTv = TextView(this).apply {
            text = header
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(primaryColor)
            setPadding(0, 0, 0, dp(6))
        }

        val bodyTv = TextView(this).apply {
            text = body
            textSize = 14.5f
            setLineSpacing(dp(2).toFloat(), 1.05f)
            setTextColor(onSurface)
        }

        card.addView(headerTv)
        card.addView(bodyTv)

        if (showCopyLogs) {
            val copyBtn = TextView(this).apply {
                text = "Скопировать логи"
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(onSecondaryContainer)
                setPadding(dp(14), dp(7), dp(14), dp(7))
                background = GradientDrawable().apply {
                    setColor(secondaryContainer)
                    cornerRadius = dp(16).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(10)
                }
                setOnClickListener {
                    val raw = if (AgentState.detailedActionLog.isNotEmpty()) {
                        AgentState.detailedActionLog.joinToString("\n")
                    } else {
                        bodyTv.text.toString()
                    }
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Niobi Logs", raw))
                    Toast.makeText(this@MainActivity, "Подробные логи скопированы", Toast.LENGTH_SHORT).show()
                }
            }
            applySpringTouch(copyBtn)
            card.addView(copyBtn)
        }

        chatContainer.addView(card)
        scrollToBottom()
        return Pair(headerTv, bodyTv)
    }

    private fun scrollToBottom() {
        scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun applySpringTouch(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f)
                        .setInterpolator(OvershootInterpolator(2.2f))
                        .setDuration(220).start()
                }
            }
            false
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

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
            .setTitle("Права на iQOO Z10 (OriginOS 6)")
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
        val scroll = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        val autoSendSwitch = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
            text = "Отправлять сообщения без подтверждения"
            isChecked = prefs.autoSendMessages
            setPadding(0, dp(4), 0, dp(8))
        }
        val hideWaitsSwitch = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
            text = "Скрывать ожидания в отчёте"
            isChecked = prefs.hideWaitsInReport
            setPadding(0, dp(4), 0, dp(8))
        }
        val currentWinMode = WindowMode.fromId(prefs.windowModeId)
        val windowModeGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, dp(2), 0, dp(8))
        }
        val allWinModes = WindowMode.values()
        allWinModes.forEachIndexed { idx, mode ->
            val rb = RadioButton(this).apply {
                id = 9100 + idx
                text = mode.label
                textSize = 14f
                setPadding(dp(4), dp(4), dp(4), dp(4))
            }
            windowModeGroup.addView(rb)
            if (mode == currentWinMode) {
                windowModeGroup.check(rb.id)
            }
        }
        val rescanBtn = createPillButton("Пересканировать систему", secondaryContainer, onSecondaryContainer).apply {
            gravity = Gravity.CENTER
            setOnClickListener {
                val info = SystemScanner.scanAndSave(this@MainActivity, prefs)
                Toast.makeText(this@MainActivity, "Система обновлена!", Toast.LENGTH_SHORT).show()
                appendAgentCard("Обновление индекса системы", info)
            }
        }
        val modelInput = EditText(this).apply {
            hint = "gemini-3.8-flash"
            setText(prefs.modelName)
        }
        val keysInput = EditText(this).apply {
            hint = "Бесплатные API-ключи Gemini (по одному на строку)"
            setText(prefs.apiKeysRaw)
            minLines = 3
            maxLines = 5
        }
        val memInput = EditText(this).apply {
            hint = "Твой контекст и стиль общения"
            setText(prefs.userMemory)
            minLines = 3
            maxLines = 6
        }
        layout.addView(autoSendSwitch)
        layout.addView(hideWaitsSwitch)
        layout.addView(TextView(this).apply {
            text = "Режим открытия приложений:"
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(2))
        })
        layout.addView(windowModeGroup)
        layout.addView(rescanBtn)
        layout.addView(TextView(this).apply { text = "Модель Gemini:" })
        layout.addView(modelInput)
        layout.addView(TextView(this).apply { text = "API-ключи (ротация при 429):"; setPadding(0, dp(8), 0, 0) })
        layout.addView(keysInput)
        layout.addView(TextView(this).apply { text = "Память агента о тебе:"; setPadding(0, dp(8), 0, 0) })
        layout.addView(memInput)
        scroll.addView(layout)

        AlertDialog.Builder(this)
            .setTitle("Настройки Gemini и Памяти")
            .setView(scroll)
            .setPositiveButton("Сохранить") { _, _ ->
                prefs.modelName = modelInput.text.toString().trim().ifEmpty { "gemini-3.8-flash" }
                prefs.apiKeysRaw = keysInput.text.toString()
                prefs.userMemory = memInput.text.toString()
                prefs.autoSendMessages = autoSendSwitch.isChecked
                prefs.hideWaitsInReport = hideWaitsSwitch.isChecked
                val checkedIdx = windowModeGroup.checkedRadioButtonId - 9100
                val chosenMode = allWinModes.getOrElse(checkedIdx) { WindowMode.NATIVE_RECENTS }
                prefs.windowModeId = chosenMode.id
                AgentState.windowMode = chosenMode
                AgentAccessibilityService.instance?.onWindowModeChanged(chosenMode)
                OverlayService.instance?.refreshWindowModeButton()
                Toast.makeText(this, "Сохранено", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
}
