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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
    private lateinit var modeToggleBtn: TextView
    private lateinit var runBtn: TextView
    private lateinit var chipsScrollRef: View
    private lateinit var controlBarRef: View
    private lateinit var inputDockRef: View

    private var isChatMode: Boolean = false
    private var isChatStreaming: Boolean = false
    private var activeSessionId: String = ""
    private var activeTaskSessionId: String? = null
    private var hasPlaceholderCard: Boolean = false
    private var activeLiveHeaderTv: TextView? = null
    private var activeLiveBodyTv: TextView? = null
    private var activeLiveFreezeLogs: ((String) -> Unit)? = null
    private var activeTypewriter: CloudRevealController? = null

    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var swipeTracking = false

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

        // Top App Bar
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
            setPadding(dp(12), dp(11), dp(6), dp(11))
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

        // Bottom Input Dock: [EditText] [Пилюля Агент/Чат] [Микрофон] [Пуск/Отпр.]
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

        modeToggleBtn = TextView(this).apply {
            text = "Агент"
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(pal.secondaryContainer)
                cornerRadius = dp(18).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            applySpringTouch(this)
            setOnClickListener {
                isChatMode = !isChatMode
                updateModeUi()
            }
        }

        val micBtn = createIconCircleButton(R.drawable.ic_mic, pal.surfaceContainerHigh, pal.onSurfaceVariant, 40, 19).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6)
            contentDescription = "Голосовой ввод"
            setOnClickListener { launchVoiceDictation() }
        }

        runBtn = TextView(this).apply {
            text = "Пуск"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onPrimary)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(11), dp(18), dp(11))
            background = GradientDrawable().apply {
                setColor(pal.primary)
                cornerRadius = dp(22).toFloat()
            }
            setOnClickListener {
                val prompt = goalInput.text.toString().trim()
                if (prompt.isEmpty()) return@setOnClickListener
                if (isChatMode) {
                    sendDirectChatMessage(prompt)
                } else {
                    launchAgentGoal(prompt)
                }
            }
        }
        applySpringTouch(runBtn)

        inputDock.addView(goalInput)
        inputDock.addView(modeToggleBtn)
        inputDock.addView(micBtn)
        inputDock.addView(runBtn)
        inputDockRef = inputDock

        // Control Bar (для режима Агента)
        val controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(4))
            alpha = 0.45f
        }
        controlBarRef = controlBar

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

        val ctrlStopBtn = makeCtrlBtn("Стоп", pal.errorContainer, pal.onErrorContainer) {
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
        updateModeUi()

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
                        val bTv = activeLiveBodyTv
                        val hTv = activeLiveHeaderTv
                        if (bTv != null && hTv != null) {
                            hTv.text = "Отчёт о выполнении"
                            activeLiveFreezeLogs?.invoke(taskReport.detailedLogs)
                            activeLiveHeaderTv = null
                            activeLiveBodyTv = null
                            activeLiveFreezeLogs = null
                            val tw = startTypewriter(bTv, showCursor = false)
                            tw.updateTarget(taskReport.report)
                            tw.streamCompleted = true
                        } else {
                            if (hasPlaceholderCard) {
                                chatContainer.removeAllViews()
                                hasPlaceholderCard = false
                            }
                            val (_, createdBodyTv, _) = createAgentCardViews(
                                "Отчёт о выполнении",
                                "",
                                showCopyLogs = true,
                                initialFrozenLogs = taskReport.detailedLogs
                            )
                            val tw = startTypewriter(createdBodyTv, showCursor = false)
                            tw.updateTarget(taskReport.report)
                            tw.streamCompleted = true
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
                    if (activeLiveBodyTv == null && !isChatStreaming) renderSession(cur)
                    drawerController.refreshSessions(activeSessionId)
                }
            }
        }

        if (intent?.getBooleanExtra(EXTRA_LAUNCH_VOICE, false) == true) {
            intent.removeExtra(EXTRA_LAUNCH_VOICE)
            window.decorView.post { launchVoiceDictation() }
        } else if (!prefs.hasSeenOnboarding) {
            window.decorView.post {
                startActivity(Intent(this, OnboardingActivity::class.java))
            }
        }
    }

    private fun updateModeUi() {
        if (isChatMode) {
            modeToggleBtn.text = "Чат"
            modeToggleBtn.setTextColor(pal.onPrimary)
            (modeToggleBtn.background as? GradientDrawable)?.setColor(pal.primary)
            goalInput.hint = "Спроси Gemini о чём угодно..."
            runBtn.text = "Отпр."
            chipsScrollRef.visibility = View.GONE
            controlBarRef.visibility = View.GONE
        } else {
            modeToggleBtn.text = "Агент"
            modeToggleBtn.setTextColor(pal.onSecondaryContainer)
            (modeToggleBtn.background as? GradientDrawable)?.setColor(pal.secondaryContainer)
            goalInput.hint = "Опиши задачу для смартфона..."
            runBtn.text = "Пуск"
            chipsScrollRef.visibility = View.VISIBLE
            controlBarRef.visibility = View.VISIBLE
        }
    }

    private fun launchAgentGoal(goal: String) {
        if (AgentAccessibilityService.instance == null) {
            Toast.makeText(this, "Сначала включи Спец. возможности!", Toast.LENGTH_LONG).show()
            showPermissionsDialog()
            return
        }
        startOverlayIfPermitted()
        goalInput.setText("")
        if (hasPlaceholderCard) {
            chatContainer.removeAllViews()
            hasPlaceholderCard = false
        }
        activeTaskSessionId = activeSessionId
        ChatHistoryStore.appendUserMessage(this, activeSessionId, goal)
        appendUserBubble(goal)
        startLiveReportCard()
        drawerController.refreshSessions(activeSessionId)
        AgentAccessibilityService.instance?.startGoal(goal)
    }

    private fun sendDirectChatMessage(prompt: String) {
        if (isChatStreaming) {
            Toast.makeText(this, "Дождись завершения текущего ответа", Toast.LENGTH_SHORT).show()
            return
        }
        val targetSessionId = activeSessionId
        val priorHistory = ChatHistoryStore.getSession(this, targetSessionId)?.messages?.toList().orEmpty()

        goalInput.setText("")
        if (hasPlaceholderCard) {
            chatContainer.removeAllViews()
            hasPlaceholderCard = false
        }

        ChatHistoryStore.appendUserMessage(this, targetSessionId, prompt)
        appendUserBubble(prompt)
        drawerController.refreshSessions(targetSessionId)

        val (headerTv, bodyTv, freezeLogsFn) = createAgentCardViews("Gemini", "", showCopyLogs = true)
        val tw = startTypewriter(bodyTv, showCursor = true)
        isChatStreaming = true
        runBtn.alpha = 0.55f

        lifecycleScope.launch {
            try {
                val res = GeminiChatClient.streamReply(
                    prefs = prefs,
                    history = priorHistory,
                    userPrompt = prompt,
                    onDelta = { snapshot ->
                        if (activeSessionId == targetSessionId) {
                            tw.updateTarget(snapshot)
                        }
                    }
                )
                val cardTitle = if (res.isError) "Ошибка Gemini" else "Gemini"
                ChatHistoryStore.appendAgentReport(
                    context = this@MainActivity,
                    sessionId = targetSessionId,
                    header = cardTitle,
                    body = res.reply,
                    detailedLogs = res.detailedLogs
                )
                if (activeSessionId == targetSessionId) {
                    headerTv.text = cardTitle
                    freezeLogsFn(res.detailedLogs)
                    tw.updateTarget(res.reply)
                    tw.finishAndAwait()
                } else {
                    tw.cancel()
                }
                drawerController.refreshSessions(activeSessionId)
            } finally {
                isChatStreaming = false
                runBtn.alpha = 1f
            }
        }
    }

    private fun startTypewriter(bodyTv: TextView, showCursor: Boolean): CloudRevealController {
        activeTypewriter?.cancel()
        val controller = CloudRevealController(
            scope = lifecycleScope,
            bodyTv = bodyTv,
            baseTextColor = pal.onSurface,
            cloudTintColor = pal.primary,
            density = resources.displayMetrics.density,
            waitingIndicator = showCursor,
            onContentGrew = { scrollToBottomIfNearEnd() }
        ).start()
        activeTypewriter = controller
        return controller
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
                    val inChips = ::chipsScrollRef.isInitialized && chipsScrollRef.visibility == View.VISIBLE &&
                        isPointInsideView(chipsScrollRef, ev.rawX, ev.rawY)
                    val inDock = ::inputDockRef.isInitialized && isPointInsideView(inputDockRef, ev.rawX, ev.rawY)
                    val hasSelection = (currentFocus as? TextView)?.hasSelection() == true
                    swipeTracking = !inChips && !inDock && !hasSelection
                    swipeStartX = ev.rawX
                    swipeStartY = ev.rawY
                }
                MotionEvent.ACTION_POINTER_DOWN -> swipeTracking = false
                MotionEvent.ACTION_MOVE -> {
                    if (swipeTracking) {
                        val dx = ev.rawX - swipeStartX
                        val dy = ev.rawY - swipeStartY
                        val hasSelection = (currentFocus as? TextView)?.hasSelection() == true
                        val isLongHold = (ev.eventTime - ev.downTime) > 300L
                        if (hasSelection || isLongHold || kotlin.math.abs(dy) > dp(24) || dx < -dp(20)) {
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_LAUNCH_VOICE, false)) {
            intent.removeExtra(EXTRA_LAUNCH_VOICE)
            window.decorView.post { launchVoiceDictation() }
        }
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
        activeTypewriter?.cancel()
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
        activeTypewriter?.cancel()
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
            activeTypewriter?.cancel()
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
                    "Переключай режим пилюлей «Агент / Чат» внизу: в режиме Агента я управляю смартфоном, в режиме Чата — просто общаюсь с тобой."
                )
            }
            return
        }
        session.messages.forEach { msg ->
            if (msg.role == "user") {
                appendUserBubble(msg.body, animate = false)
            } else {
                appendAgentCard(
                    msg.header.ifBlank { "Отчёт о выполнении" },
                    msg.body,
                    showCopyLogs = msg.detailedLogs.isNotBlank(),
                    frozenLogs = msg.detailedLogs,
                    showCopyText = true,
                    animate = false
                )
            }
        }
    }

    private fun launchVoiceDictation() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Niobi: продиктуй текст...")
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

    private fun appendUserBubble(text: String, animate: Boolean = true) {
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
            setTextIsSelectable(true)
            highlightColor = Color.argb(95, Color.red(pal.onPrimary), Color.green(pal.onPrimary), Color.blue(pal.onPrimary))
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
        if (animate) {
            wrapper.alpha = 0f
            wrapper.translationY = dp(34).toFloat()
            wrapper.scaleX = 0.95f
            wrapper.scaleY = 0.95f
        }
        chatContainer.addView(wrapper)
        if (animate) {
            wrapper.post {
                wrapper.pivotX = (wrapper.width - dp(18)).toFloat().coerceAtLeast(1f)
                wrapper.pivotY = wrapper.height.toFloat().coerceAtLeast(1f)
                wrapper.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(350L)
                    .setInterpolator(android.view.animation.OvershootInterpolator(1.35f))
                    .start()
            }
        }
        scrollToBottom()
    }

    private fun startLiveReportCard() {
        val (hTv, bTv, freezeFn) = createAgentCardViews("Выполнение задачи...", "Подготовка к запуску...", true)
        activeLiveHeaderTv = hTv
        activeLiveBodyTv = bTv
        activeLiveFreezeLogs = freezeFn
    }

    private fun appendAgentCard(
        header: String,
        body: String,
        showCopyLogs: Boolean = false,
        frozenLogs: String? = null,
        showCopyText: Boolean = showCopyLogs,
        animate: Boolean = true
    ) {
        createAgentCardViews(header, body, showCopyLogs, frozenLogs, showCopyText, animate)
    }

    private fun createAgentCardViews(
        header: String,
        body: String,
        showCopyLogs: Boolean,
        initialFrozenLogs: String? = null,
        showCopyText: Boolean = showCopyLogs,
        animate: Boolean = true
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
            setTextIsSelectable(true)
            highlightColor = Color.argb(110, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary))
        }
        card.addView(headerTv)
        card.addView(bodyTv)

        if (showCopyText || showCopyLogs) {
            val actionsScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }
            val actionsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (showCopyText) {
                val copyTextBtn = TextView(this).apply {
                    text = "Скопировать ответ"
                    textSize = 12f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(pal.onSurface)
                    setPadding(dp(14), dp(7), dp(14), dp(7))
                    background = GradientDrawable().apply {
                        setColor(pal.surfaceContainerHigh)
                        cornerRadius = dp(16).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (showCopyLogs) marginEnd = dp(8)
                    }
                    setOnClickListener {
                        val txt = bodyTv.text?.toString()?.trim().orEmpty()
                        if (txt.isEmpty() || txt == "•••") {
                            Toast.makeText(this@MainActivity, "Ответ ещё не готов", Toast.LENGTH_SHORT).show()
                        } else {
                            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("Niobi Reply", txt))
                            Toast.makeText(this@MainActivity, "Ответ скопирован", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                applySpringTouch(copyTextBtn)
                actionsRow.addView(copyTextBtn)
            }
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
                    )
                    setOnClickListener {
                        val raw = frozenLogsSnapshot?.takeIf { it.isNotBlank() }
                            ?: if (header == "Gemini" || header == "Ошибка Gemini") {
                                GeminiChatClient.getLiveLogSnapshot()
                                    .ifBlank { "Логи чата ещё пусты (запрос выполняется)" }
                            } else {
                                AgentState.getDetailedLogSnapshot().ifBlank { bodyTv.text.toString() }
                            }
                        copyOrExportLogs(raw)
                    }
                }
                applySpringTouch(copyBtn)
                actionsRow.addView(copyBtn)
            }
            actionsScroll.addView(actionsRow)
            card.addView(actionsScroll)
        }

        if (animate) {
            card.alpha = 0f
            card.translationY = dp(34).toFloat()
            card.scaleX = 0.95f
            card.scaleY = 0.95f
        }
        chatContainer.addView(card)
        if (animate) {
            card.post {
                card.pivotX = dp(18).toFloat()
                card.pivotY = card.height.toFloat().coerceAtLeast(1f)
                card.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(380L)
                    .setInterpolator(android.view.animation.OvershootInterpolator(1.35f))
                    .start()
            }
        }
        scrollToBottom()
        return Triple(headerTv, bodyTv) { snapshot -> frozenLogsSnapshot = snapshot }
    }

    private fun scrollToBottom() {
        scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun scrollToBottomIfNearEnd() {
        val child = scrollView.getChildAt(0)
        if (child == null || (child.bottom - (scrollView.height + scrollView.scrollY)) <= dp(110)) {
            scrollToBottom()
        }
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
        addPermRow("Автозапуск и батарея", "Ограничения фона в ${RomAdapter.current.displayName}", null) {
            RomAdapter.openBackgroundSettings(this)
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

    private fun copyOrExportLogs(rawLogs: String) {
        val text = rawLogs.trim()
        if (text.isEmpty()) {
            android.widget.Toast.makeText(this, "Логи пустые", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val threshold = 4000
        if (text.length <= threshold) {
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Niobi Logs", text))
            android.widget.Toast.makeText(this, "Логи скопированы (${text.length} симв.)", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
            val fileName = "niobi_log_$stamp.txt"
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(text.toByteArray(Charsets.UTF_8))
                    }
                    values.clear()
                    values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                    android.widget.Toast.makeText(this, "Файл сохранён в Загрузки: $fileName", android.widget.Toast.LENGTH_LONG).show()
                    try {
                        val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(android.content.Intent.EXTRA_STREAM, uri)
                            putExtra(android.content.Intent.EXTRA_SUBJECT, fileName)
                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(android.content.Intent.createChooser(share, "Отправить логи ($fileName)"))
                    } catch (_: Exception) {}
                    return
                }
            }
            val dir = getExternalFilesDir(android.os.Environment.DIRECTORY_DOCUMENTS) ?: cacheDir
            val file = java.io.File(dir, fileName)
            file.writeText(text, Charsets.UTF_8)
            android.widget.Toast.makeText(this, "Логи сохранены: ${file.absolutePath}", android.widget.Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            android.widget.Toast.makeText(this, "Ошибка сохранения логов: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
        }
    }

}
