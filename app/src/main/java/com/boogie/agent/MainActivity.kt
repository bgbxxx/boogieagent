package com.boogie.agent

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_LAUNCH_VOICE = "launch_voice"
    }

    private lateinit var prefs: PrefsManager
    private lateinit var pal: ExpressivePalette
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var drawerController: DrawerController
    private lateinit var chatContainer: LinearLayout
    private lateinit var scrollView: ScrollView
    private lateinit var goalInput: EditText
    private lateinit var subtitleTv: TextView
    private lateinit var chipsScrollRef: View
    private lateinit var inputDockRef: View
    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var swipeTracking = false

    private var activeSessionId: String = ""
    private var activeTaskSessionId: String? = null
    private var hasPlaceholderCard: Boolean = false
    private var activeLiveHeaderTv: TextView? = null
    private var activeLiveBodyTv: TextView? = null
    private var activeLiveFreezeLogs: ((String) -> Unit)? = null

    private val speechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) appendDictatedText(spoken)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pal = DynamicTheme.getPalette(this)
        window.statusBarColor = pal.bgSurface
        window.navigationBarColor = pal.bgSurface
        prefs = PrefsManager(this)
        AgentState.windowMode = WindowMode.fromId(prefs.windowModeId)
        AgentState.hideWaitsInReport = prefs.hideWaitsInReport

        drawerLayout = DrawerLayout(this).apply {
            setScrimColor(Color.argb(145, 0, 0, 0))
            layoutParams = DrawerLayout.LayoutParams(
                DrawerLayout.LayoutParams.MATCH_PARENT,
                DrawerLayout.LayoutParams.MATCH_PARENT
            )
        }

        val mainContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bgSurface)
            fitsSystemWindows = true
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = DrawerLayout.LayoutParams(
                DrawerLayout.LayoutParams.MATCH_PARENT,
                DrawerLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Top App Bar: [☰] [Clover] [Niobi / model] [Права] [+]
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(12))
        }

        val menuBtn = createIconCircleButton(R.drawable.ic_menu, pal.surfaceContainerHigh, pal.onSurface, 40, 20).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(10)
            setOnClickListener { drawerLayout.openDrawer(GravityCompat.START) }
        }

        val brandIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_monochrome)
            setColorFilter(pal.primary)
            scaleX = 1.25f
            scaleY = 1.25f
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(8) }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        titleCol.addView(TextView(this).apply {
            text = "Niobi"
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            letterSpacing = -0.02f
        })
        subtitleTv = TextView(this).apply {
            text = prefs.modelName
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(pal.primary)
        }
        titleCol.addView(subtitleTv)

        val permsBtn = createPillButton("Права", pal.secondaryContainer, pal.onSecondaryContainer).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener { showPermissionsDialog() }
        }

        val newChatQuickBtn = createIconCircleButton(R.drawable.ic_add, pal.primary, pal.onPrimary, 40, 20).apply {
            setOnClickListener { startNewSession() }
        }

        topBar.addView(menuBtn)
        topBar.addView(brandIcon)
        topBar.addView(titleCol)
        topBar.addView(permsBtn)
        topBar.addView(newChatQuickBtn)

        // Chat Feed
        scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            isVerticalScrollBarEnabled = false
        }
        chatContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(12))
        }
        scrollView.addView(chatContainer)

        // Quick Chips
        val chipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(6), 0, dp(10))
        }
        val chipsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val presets = listOf(
            "Погода в ExteraGram" to "Зайди в Chrome, найди погоду на завтра, потом открой ExteraGram и напиши ",
            "Написать в ВК" to "Открой ВКонтакте, найди диалог с  и напиши ",
            "Написать в Telegram" to "Открой Telegram, найди чат  и отправь ",
            "Поставить будильник" to "Поставь будильник на 07:30"
        )

        goalInput = EditText(this).apply {
            hint = "Опиши задачу для смартфона..."
            setHintTextColor(pal.onSurfaceVariant)
            setTextColor(pal.onSurface)
            textSize = 15f
            background = null
            maxLines = 4
            setPadding(dp(16), dp(12), dp(10), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        presets.forEach { (label, template) ->
            val chip = TextView(this).apply {
                text = label
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(pal.onSecondaryContainer)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = GradientDrawable().apply {
                    setColor(pal.surfaceContainerHigh)
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), pal.outlineVariant)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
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
        chipsScrollRef = chipsScroll

        // Bottom Input Dock
        val inputDock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainer)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }

        val micBtn = createIconCircleButton(R.drawable.ic_mic, pal.secondaryContainer, pal.onSecondaryContainer, 42, 20).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6)
            contentDescription = "Голосовой ввод"
            setOnClickListener { launchVoiceDictation() }
        }

        val runBtn = TextView(this).apply {
            text = "Пуск"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onPrimary)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = GradientDrawable().apply {
                setColor(pal.primary)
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
                if (hasPlaceholderCard) {
                    chatContainer.removeAllViews()
                    hasPlaceholderCard = false
                }
                activeTaskSessionId = activeSessionId
                ChatHistoryStore.appendUserMessage(this@MainActivity, activeSessionId, goal)
                appendUserBubble(goal)
                startLiveReportCard()
                drawerController.refreshSessions(activeSessionId)
                AgentAccessibilityService.instance?.startGoal(goal)
            }
        }
        applySpringTouch(runBtn)

        inputDock.addView(goalInput)
        inputDock.addView(micBtn)
        inputDock.addView(runBtn)
        inputDockRef = inputDock

        // Control Bar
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

        val ctrlStopBtn = makeCtrlBtn("Стоп", Color.parseColor("#F2B8B5"), Color.parseColor("#601410")) {
            AgentAccessibilityService.instance?.stopAgent("Нажата кнопка СТОП в приложении")
        }
        val ctrlPauseBtn = makeCtrlBtn("Пауза", pal.secondaryContainer, pal.onSecondaryContainer) {
            AgentAccessibilityService.instance?.pauseAgent()
        }
        val ctrlBackBtn = makeCtrlBtn("Назад", pal.surfaceContainerHigh, pal.onSurface) {
            AgentAccessibilityService.instance?.undoLastAction()
        }
        val ctrlNextBtn = makeCtrlBtn("Дальше", pal.primary, pal.onPrimary) {
            AgentAccessibilityService.instance?.resumeOrStepForward()
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = 0 }

        controlBar.addView(ctrlStopBtn)
        controlBar.addView(ctrlPauseBtn)
        controlBar.addView(ctrlBackBtn)
        controlBar.addView(ctrlNextBtn)

        mainContent.addView(topBar)
        mainContent.addView(scrollView)
        mainContent.addView(controlBar)
        mainContent.addView(chipsScroll)
        mainContent.addView(inputDock)

        drawerController = DrawerController(
            activity = this,
            pal = pal,
            drawerLayout = drawerLayout,
            onNewChat = { startNewSession() },
            onSelectSession = { selectSession(it) },
            onDeleteSession = { performDeleteSession(it) },
            onOpenSettings = { startActivity(Intent(this, SettingsActivity::class.java)) }
        )

        drawerLayout.addView(mainContent)
        drawerLayout.addView(drawerController.buildDrawerView(prefs.modelName))
        setContentView(drawerLayout)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (drawerLayout.isDrawerOpen(GravityCompat.START)) {
                    drawerLayout.closeDrawer(GravityCompat.START)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        val initialSession = ChatHistoryStore.getOrCreateActiveSession(this, prefs.lastSessionId)
        activeSessionId = initialSession.id
        prefs.lastSessionId = activeSessionId
        renderSession(initialSession)
        drawerController.refreshSessions(activeSessionId)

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
                if (bodyTv != null && stepList.isNotEmpty() && activeTaskSessionId == activeSessionId) {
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
                    val targetSid = activeTaskSessionId ?: activeSessionId
                    ChatHistoryStore.appendAgentReport(
                        this@MainActivity, targetSid, "Отчёт о выполнении",
                        taskReport.report, taskReport.detailedLogs
                    )
                    if (targetSid == activeSessionId) {
                        if (activeLiveBodyTv != null && activeLiveHeaderTv != null) {
                            activeLiveHeaderTv?.text = "Отчёт о выполнении"
                            activeLiveBodyTv?.text = taskReport.report
                            activeLiveFreezeLogs?.invoke(taskReport.detailedLogs)
                            activeLiveHeaderTv = null
                            activeLiveBodyTv = null
                            activeLiveFreezeLogs = null
                            scrollToBottom()
                        } else {
                            if (hasPlaceholderCard) {
                                chatContainer.removeAllViews()
                                hasPlaceholderCard = false
                            }
                            appendAgentCard("Отчёт о выполнении", taskReport.report, showCopyLogs = true, frozenLogs = taskReport.detailedLogs)
                        }
                    }
                    activeTaskSessionId = null
                    drawerController.refreshSessions(activeSessionId)
                    AgentState.consumeReport()
                }
            }
        }

        lifecycleScope.launch {
            var seenRev = AgentState.historyRevision.value
            AgentState.historyRevision.collect { rev ->
                if (rev != seenRev) {
                    seenRev = rev
                    val cur = ChatHistoryStore.getOrCreateActiveSession(this@MainActivity, activeSessionId)
                    activeSessionId = cur.id
                    prefs.lastSessionId = activeSessionId
                    if (activeLiveBodyTv == null) renderSession(cur)
                    drawerController.refreshSessions(activeSessionId)
                }
            }
        }

        if (intent?.getBooleanExtra(EXTRA_LAUNCH_VOICE, false) == true) {
            intent.removeExtra(EXTRA_LAUNCH_VOICE)
            window.decorView.post { launchVoiceDictation() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_LAUNCH_VOICE, false)) {
            intent.removeExtra(EXTRA_LAUNCH_VOICE)
            window.decorView.post { launchVoiceDictation() }
        }
    }

    private fun isPointInsideView(view: View, rawX: Float, rawY: Float): Boolean {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val x = rawX.toInt()
        val y = rawY.toInt()
        return x >= loc[0] && x <= loc[0] + view.width && y >= loc[1] && y <= loc[1] + view.height
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (::drawerLayout.isInitialized && !drawerLayout.isDrawerOpen(GravityCompat.START)) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val inChips = ::chipsScrollRef.isInitialized && isPointInsideView(chipsScrollRef, ev.rawX, ev.rawY)
                    val inDock = ::inputDockRef.isInitialized && isPointInsideView(inputDockRef, ev.rawX, ev.rawY)
                    swipeTracking = !inChips && !inDock
                    swipeStartX = ev.rawX
                    swipeStartY = ev.rawY
                }
                MotionEvent.ACTION_POINTER_DOWN -> swipeTracking = false
                MotionEvent.ACTION_MOVE -> {
                    if (swipeTracking) {
                        val dx = ev.rawX - swipeStartX
                        val dy = ev.rawY - swipeStartY
                        if (kotlin.math.abs(dy) > dp(24) || dx < -dp(20)) {
                            swipeTracking = false
                        } else if (dx > dp(44) && dx > kotlin.math.abs(dy) * 1.5f) {
                            swipeTracking = false
                            val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                            super.dispatchTouchEvent(cancel)
                            cancel.recycle()
                            drawerLayout.openDrawer(GravityCompat.START)
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> swipeTracking = false
            }
        } else {
            swipeTracking = false
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        if (::subtitleTv.isInitialized) subtitleTv.text = prefs.modelName
        if (::drawerController.isInitialized) {
            drawerController.updateModelSubtitle(prefs.modelName)
            drawerController.refreshSessions(activeSessionId)
        }
    }

    private fun startNewSession() {
        activeLiveHeaderTv = null
        activeLiveBodyTv = null
        activeLiveFreezeLogs = null
        val fresh = ChatHistoryStore.createNewSession(this)
        activeSessionId = fresh.id
        prefs.lastSessionId = activeSessionId
        renderSession(fresh)
        drawerController.refreshSessions(activeSessionId)
    }

    private fun selectSession(sessionId: String) {
        if (sessionId == activeSessionId) return
        val target = ChatHistoryStore.getSession(this, sessionId) ?: return
        activeLiveHeaderTv = null
        activeLiveBodyTv = null
        activeLiveFreezeLogs = null
        activeSessionId = target.id
        prefs.lastSessionId = activeSessionId
        renderSession(target)
        drawerController.refreshSessions(activeSessionId)
    }

    private fun performDeleteSession(sessionId: String) {
        ChatHistoryStore.deleteSession(this, sessionId)
        if (sessionId == activeSessionId) {
            activeLiveHeaderTv = null
            activeLiveBodyTv = null
            activeLiveFreezeLogs = null
            val next = ChatHistoryStore.getOrCreateActiveSession(this, "")
            activeSessionId = next.id
            prefs.lastSessionId = activeSessionId
            renderSession(next)
        }
        drawerController.refreshSessions(activeSessionId)
    }

    private fun renderSession(session: ChatSession) {
        chatContainer.removeAllViews()
        hasPlaceholderCard = false
        if (session.messages.isEmpty()) {
            hasPlaceholderCard = true
            if (!prefs.isSystemScanned) {
                val scanReport = SystemScanner.scanAndSave(this, prefs)
                appendAgentCard("Первичное сканирование системы завершено", scanReport)
            } else {
                appendAgentCard(
                    "Готов к работе",
                    "Системный индекс загружен. Напиши или продиктуй задачу — я знаю все установленные приложения и готов к действию."
                )
            }
            return
        }
        session.messages.forEach { msg ->
            if (msg.role == "user") {
                appendUserBubble(msg.body)
            } else {
                appendAgentCard(
                    msg.header.ifBlank { "Отчёт о выполнении" },
                    msg.body,
                    showCopyLogs = msg.detailedLogs.isNotBlank(),
                    frozenLogs = msg.detailedLogs
                )
            }
        }
    }

    private fun launchVoiceDictation() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Niobi: продиктуй задачу...")
        }
        try {
            speechLauncher.launch(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Голосовой ввод недоступен на устройстве", Toast.LENGTH_SHORT).show()
        }
    }

    private fun appendDictatedText(spoken: String) {
        val existing = goalInput.text?.toString() ?: ""
        if (existing.isBlank()) {
            goalInput.setText(spoken)
            goalInput.setSelection(spoken.length)
        } else {
            val s1 = goalInput.selectionStart.coerceIn(0, existing.length)
            val s2 = goalInput.selectionEnd.coerceIn(0, existing.length)
            val start = minOf(s1, s2)
            val end = maxOf(s1, s2)
            val before = existing.substring(0, start)
            val after = existing.substring(end)
            val lead = if (before.isNotEmpty() && !before.last().isWhitespace()) " " else ""
            val trail = if (after.isNotEmpty() && !after.first().isWhitespace()) " " else ""
            val inserted = lead + spoken + trail
            val updated = before + inserted + after
            goalInput.setText(updated)
            goalInput.setSelection((before + inserted).length.coerceAtMost(updated.length))
        }
        goalInput.requestFocus()
    }

    private fun createIconCircleButton(iconRes: Int, bgColor: Int, tintColor: Int, sizeDp: Int, iconSizeDp: Int): LinearLayout {
        val btn = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(bgColor)
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            applySpringTouch(this)
        }
        btn.addView(ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(tintColor)
            layoutParams = LinearLayout.LayoutParams(dp(iconSizeDp), dp(iconSizeDp))
        })
        return btn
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
        val copyBtn = createIconCircleButton(R.drawable.ic_copy, pal.surfaceContainerHigh, pal.onSurfaceVariant, 34, 16).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6)
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Niobi Prompt", promptText))
                Toast.makeText(this@MainActivity, "Запрос скопирован", Toast.LENGTH_SHORT).show()
            }
        }
        val bubble = TextView(this).apply {
            this.text = promptText
            textSize = 15f
            setTextColor(pal.onPrimary)
            setPadding(dp(18), dp(13), dp(18), dp(13))
            background = GradientDrawable().apply {
                setColor(pal.primary)
                cornerRadii = floatArrayOf(
                    dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(),
                    dp(6).toFloat(), dp(6).toFloat(), dp(24).toFloat(), dp(24).toFloat()
                )
            }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            maxWidth = (resources.displayMetrics.widthPixels * 0.72f).toInt()
        }
        wrapper.addView(copyBtn)
        wrapper.addView(bubble)
        chatContainer.addView(wrapper)
        scrollToBottom()
    }

    private fun startLiveReportCard() {
        val (hTv, bTv, freezeFn) = createAgentCardViews("Выполнение задачи...", "Подготовка к запуску...", true)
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
                setColor(pal.surfaceContainer)
                cornerRadii = floatArrayOf(
                    dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(),
                    dp(24).toFloat(), dp(24).toFloat(), dp(6).toFloat(), dp(6).toFloat()
                )
                setStroke(dp(1), pal.outlineVariant)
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
            setTextColor(pal.primary)
            setPadding(0, 0, 0, dp(6))
        }
        val bodyTv = TextView(this).apply {
            text = body
            textSize = 14.5f
            setLineSpacing(dp(2).toFloat(), 1.05f)
            setTextColor(pal.onSurface)
        }
        card.addView(headerTv)
        card.addView(bodyTv)

        if (showCopyLogs) {
            val copyBtn = TextView(this).apply {
                text = "Скопировать логи"
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onSecondaryContainer)
                setPadding(dp(14), dp(7), dp(14), dp(7))
                background = GradientDrawable().apply {
                    setColor(pal.secondaryContainer)
                    cornerRadius = dp(16).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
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
        return Triple(headerTv, bodyTv) { snapshot -> frozenLogsSnapshot = snapshot }
    }

    private fun scrollToBottom() {
        scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun applySpringTouch(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f)
                    .setInterpolator(OvershootInterpolator(2.2f))
                    .setDuration(220).start()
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

    private fun isNotificationListenerEnabled(): Boolean = try {
        (Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: "").contains(packageName)
    } catch (_: Exception) { false }

    private fun showPermissionsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(16))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }
        container.addView(TextView(this).apply {
            text = "Права Niobi"
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        container.addView(TextView(this).apply {
            text = "Нажми на пункт, чтобы открыть нужный раздел системы"
            textSize = 12.5f
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(4), 0, dp(14))
        })

        var dialog: AlertDialog? = null

        fun addPermRow(title: String, desc: String, granted: Boolean?, action: () -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(pal.surfaceContainer)
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), pal.outlineVariant)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                applySpringTouch(this)
                setOnClickListener { dialog?.dismiss(); action() }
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
                setTextColor(pal.onSurface)
            })
            textCol.addView(TextView(this).apply {
                text = desc
                textSize = 12f
                setTextColor(pal.onSurfaceVariant)
            })
            val badgeText = when (granted) { true -> "Вкл"; false -> "Нужно"; null -> "Открыть" }
            val badgeBg = when (granted) { true -> Color.parseColor("#B5F1CC"); false -> Color.parseColor("#F2B8B5"); null -> pal.secondaryContainer }
            val badgeFg = when (granted) { true -> Color.parseColor("#0F3822"); false -> Color.parseColor("#601410"); null -> pal.onSecondaryContainer }
            row.addView(textCol)
            row.addView(TextView(this).apply {
                text = badgeText
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(badgeFg)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = GradientDrawable().apply {
                    setColor(badgeBg)
                    cornerRadius = dp(14).toFloat()
                }
            })
            container.addView(row)
        }

        addPermRow("Спец. возможности", "Чтение экрана и нажатия в приложениях", AgentAccessibilityService.instance != null) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        addPermRow("Поверх других окон", "Плавающий пульт управления Niobi", Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        addPermRow("Доступ к уведомлениям", "Отслеживание входящих ответов в фоне", isNotificationListenerEnabled()) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        addPermRow("Автозапуск и батарея", "Ограничения фона в OriginOS", null) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        container.addView(createPillButton("Готово", pal.primary, pal.onPrimary).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { dialog?.dismiss() }
        })

        dialog = AlertDialog.Builder(this).setView(container).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }
}
