package com.boogie.agent

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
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
    private var activeLiveFreezeLogs: ((String) -> Unit)? = null
    private lateinit var subtitleTv: TextView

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

        val brandIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_monochrome)
            setColorFilter(primaryColor)
            scaleX = 1.25f
            scaleY = 1.25f
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                marginEnd = dp(10)
            }
        }

        val titleTv = TextView(this).apply {
            text = "Niobi"
            textSize = 24f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
            letterSpacing = -0.02f
        }

        subtitleTv = TextView(this).apply {
            text = "Автономный агент • ${prefs.modelName}"
            textSize = 11.5f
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

        val keysBtn = createPillButton("Настройки", primaryColor, onPrimaryColor).apply {
            setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
        }

        topBar.addView(brandIcon)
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
            AgentState.finalReport.collect { taskReport ->
                if (taskReport != null && taskReport.report.isNotBlank()) {
                    if (activeLiveBodyTv != null && activeLiveHeaderTv != null) {
                        activeLiveHeaderTv?.text = "Отчёт о выполнении"
                        activeLiveBodyTv?.text = taskReport.report
                        activeLiveFreezeLogs?.invoke(taskReport.detailedLogs)
                        activeLiveHeaderTv = null
                        activeLiveBodyTv = null
                        activeLiveFreezeLogs = null
                        scrollToBottom()
                    } else {
                        appendAgentCard("Отчёт о выполнении", taskReport.report, showCopyLogs = true, frozenLogs = taskReport.detailedLogs)
                    }
                    AgentState.consumeReport()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::subtitleTv.isInitialized) {
            subtitleTv.text = "Автономный агент • ${prefs.modelName}"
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
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Niobi Prompt", promptText))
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
        val (hTv, bTv, freezeFn) = createAgentCardViews("Выполнение задачи...", "Подготовка к запуску...", showCopyLogs = true)
        activeLiveHeaderTv = hTv
        activeLiveBodyTv = bTv
        activeLiveFreezeLogs = freezeFn
    }

    private fun appendAgentCard(header: String, body: String, showCopyLogs: Boolean = false, frozenLogs: String? = null) {
        createAgentCardViews(header, body, showCopyLogs, frozenLogs)
    }

    private fun createAgentCardViews(
        header: String,
        body: String,
        showCopyLogs: Boolean,
        initialFrozenLogs: String? = null
    ): Triple<TextView, TextView, (String) -> Unit> {
        var frozenLogsSnapshot: String? = initialFrozenLogs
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
                    val raw = frozenLogsSnapshot?.takeIf { it.isNotBlank() }
                        ?: AgentState.getDetailedLogSnapshot().ifBlank { bodyTv.text.toString() }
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
        return Triple(headerTv, bodyTv) { snapshot ->
            frozenLogsSnapshot = snapshot
        }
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

    private fun isNotificationListenerEnabled(): Boolean {
        return try {
            val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
            flat.contains(packageName)
        } catch (_: Exception) {
            false
        }
    }

    private fun showPermissionsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(16))
            background = GradientDrawable().apply {
                setColor(bgSurface)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), outlineVariant)
            }
        }

        container.addView(TextView(this).apply {
            text = "Права Niobi"
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
        })

        container.addView(TextView(this).apply {
            text = "Нажми на пункт, чтобы открыть нужный раздел системы"
            textSize = 12.5f
            setTextColor(onSurfaceVariant)
            setPadding(0, dp(4), 0, dp(14))
        })

        var dialog: AlertDialog? = null

        fun addPermRow(title: String, desc: String, granted: Boolean?, action: () -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(surfaceContainer)
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), outlineVariant)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(8)
                }
                applySpringTouch(this)
                setOnClickListener {
                    dialog?.dismiss()
                    action()
                }
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                }
            }
            textCol.addView(TextView(this).apply {
                text = title
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(onSurface)
            })
            textCol.addView(TextView(this).apply {
                text = desc
                textSize = 12f
                setTextColor(onSurfaceVariant)
            })
            val badgeText = when (granted) {
                true -> "Вкл"
                false -> "Нужно"
                null -> "Открыть"
            }
            val badgeBg = when (granted) {
                true -> Color.parseColor("#B5F1CC")
                false -> Color.parseColor("#F2B8B5")
                null -> secondaryContainer
            }
            val badgeFg = when (granted) {
                true -> Color.parseColor("#0F3822")
                false -> Color.parseColor("#601410")
                null -> onSecondaryContainer
            }
            val badge = TextView(this).apply {
                text = badgeText
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(badgeFg)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = GradientDrawable().apply {
                    setColor(badgeBg)
                    cornerRadius = dp(14).toFloat()
                }
            }
            row.addView(textCol)
            row.addView(badge)
            container.addView(row)
        }

        addPermRow(
            "Спец. возможности",
            "Чтение экрана и нажатия в приложениях",
            AgentAccessibilityService.instance != null
        ) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        addPermRow(
            "Поверх других окон",
            "Плавающий пульт управления Niobi",
            Settings.canDrawOverlays(this)
        ) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        addPermRow(
            "Доступ к уведомлениям",
            "Отслеживание входящих ответов в фоне",
            isNotificationListenerEnabled()
        ) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        addPermRow(
            "Автозапуск и батарея",
            "Ограничения фона в OriginOS",
            null
        ) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        val closeBtn = createPillButton("Готово", primaryColor, onPrimaryColor).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
            setOnClickListener { dialog?.dismiss() }
        }
        container.addView(closeBtn)

        dialog = AlertDialog.Builder(this)
            .setView(container)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }
}
