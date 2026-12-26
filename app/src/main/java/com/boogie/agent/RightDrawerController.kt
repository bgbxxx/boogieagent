package com.boogie.agent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class RightDrawerController(
    private val activity: AppCompatActivity,
    private val pal: ExpressivePalette,
    private val prefs: PrefsManager,
    private val drawerLayout: DrawerLayout,
    private val getActiveSessionId: () -> String,
    private val onScenariosChanged: () -> Unit,
    private val onCooldownsReset: () -> Unit
) {
    private enum class Tab(val id: String, val label: String) {
        LOGS("logs", "Логи"),
        CONTEXT("context", "Контекст"),
        CONTROLS("controls", "Пульт")
    }

    private data class CooldownEntry(
        val title: String,
        val kind: String,
        val remainingSec: Long
    )

    private var currentTab: Tab = Tab.LOGS
    private var logFilter: NiobiLogTag = NiobiLogTag.ALL
    private var logsPaused: Boolean = false
    private val expandedEventIds = HashSet<Long>()
    private var isOpen: Boolean = false

    private var liveStatusBadge: TextView? = null
    private var mainTabsGroup: Md3eConnectedGroup? = null
    private var logsPage: LinearLayout? = null
    private var contextPage: ScrollView? = null
    private var controlsPage: ScrollView? = null

    // Вкладка «Логи»
    private var logFilterGroup: Md3eConnectedGroup? = null
    private var logCountTv: TextView? = null
    private var logPauseBtn: TextView? = null
    private var logsScroll: ScrollView? = null
    private var logsContainer: LinearLayout? = null
    private var lastRenderedLogRev: Long = -1L

    // Вкладка «Контекст»
    private var contextContainer: LinearLayout? = null

    // Вкладка «Пульт»
    private var thinkingGroup: Md3eConnectedGroup? = null
    private var autoSwitchRow: Md3eSwitchRow? = null
    private var smartRouterRow: Md3eSwitchRow? = null
    private var autoSendRow: Md3eSwitchRow? = null
    private var hideWaitsRow: Md3eSwitchRow? = null
    private var effectsRow: Md3eSwitchRow? = null
    private var scenariosRow: Md3eSwitchRow? = null
    private var cooldownHeaderTv: TextView? = null
    private var cooldownContainer: LinearLayout? = null
    private var resetCooldownsBtn: TextView? = null

    private var busCollectorJob: Job? = null
    private var tickerJob: Job? = null

    fun buildDrawerView(): LinearLayout {
        val density = activity.resources.displayMetrics.density
        val drawerWidth = minOf(dp(332), (activity.resources.displayMetrics.widthPixels * 0.88f).toInt())

        val drawer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            isClickable = true
            clipChildren = true
            clipToPadding = true
            setPadding(dp(14), dp(18), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadii = floatArrayOf(
                    dp(28).toFloat(), dp(28).toFloat(),
                    0f, 0f,
                    0f, 0f,
                    dp(28).toFloat(), dp(28).toFloat()
                )
            }
            layoutParams = DrawerLayout.LayoutParams(
                drawerWidth,
                DrawerLayout.LayoutParams.MATCH_PARENT,
                GravityCompat.END
            )
        }

        // Шапка инспектора
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(10))
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        titleCol.addView(TextView(activity).apply {
            text = "Инспектор"
            textSize = 19.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        liveStatusBadge = TextView(activity).apply {
            text = "Готов"
            textSize = 11.5f
            setTextColor(pal.onSurfaceVariant)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(liveStatusBadge)
        headerRow.addView(titleCol)

        val closeBtn = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.surfaceContainerHigh)
            }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            Md3eStyle.applySpringPress(this, 0.92f)
            setOnClickListener { drawerLayout.closeDrawer(GravityCompat.END) }
            addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_close)
                setColorFilter(pal.onSurfaceVariant)
                layoutParams = FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER)
            })
        }
        headerRow.addView(closeBtn)
        drawer.addView(headerRow)

        // Вкладки: [ Логи | Контекст | Пульт ]
        val tabs = Md3eConnectedGroup(activity, pal, fillWidth = true, buttonHeightDp = 38, textSizeSp = 12.5f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            setItems(
                Tab.values().map { Md3eConnectedGroup.SegmentItem(it.id, it.label) },
                initialSelectedId = currentTab.id
            )
            onItemSelected = { id, _ ->
                val next = Tab.values().firstOrNull { it.id == id } ?: Tab.LOGS
                switchTab(next)
            }
        }
        mainTabsGroup = tabs
        drawer.addView(tabs)

        val bodyHost = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            clipChildren = true
            clipToPadding = true
        }
        logsPage = buildLogsPage()
        contextPage = buildContextPage()
        controlsPage = buildControlsPage(density)

        bodyHost.addView(logsPage)
        bodyHost.addView(contextPage)
        bodyHost.addView(controlsPage)
        drawer.addView(bodyHost)

        applyTabVisibility()
        return drawer
    }

    private fun buildLogsPage(): LinearLayout {
        val page = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = true
            clipToPadding = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val filterScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val fg = Md3eConnectedGroup(activity, pal, fillWidth = false, buttonHeightDp = 31, textSizeSp = 11f).apply {
            setItems(
                NiobiLogTag.values().map { Md3eConnectedGroup.SegmentItem(it.id, it.label) },
                initialSelectedId = logFilter.id
            )
            onItemSelected = { id, _ ->
                logFilter = NiobiLogTag.fromId(id)
                renderLogs(forceScroll = !logsPaused)
            }
        }
        logFilterGroup = fg
        filterScroll.addView(fg)
        page.addView(filterScroll)

        // Панель действий над логами: счётчик + [Лайв/Пауза] [Копия] [Очистить]
        val actionBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(2), dp(3), dp(4), dp(8))
        }
        logCountTv = TextView(activity).apply {
            text = "0 соб."
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurfaceVariant)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        actionBar.addView(logCountTv)

        val pausePill = makeMiniPill("Лайв", pal.secondaryContainer, pal.onSecondaryContainer) {
            logsPaused = !logsPaused
            updatePausePillUi()
            if (!logsPaused) renderLogs(forceScroll = true)
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(5)
        }
        logPauseBtn = pausePill
        actionBar.addView(pausePill)

        actionBar.addView(makeMiniPill("Копия", pal.surfaceContainerHigh, pal.onSurface) {
            val txt = NiobiEventBus.exportText(logFilter)
            if (txt.isEmpty()) {
                Toast.makeText(activity, "Лента логов пуста", Toast.LENGTH_SHORT).show()
            } else {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Niobi Live Logs", txt))
                Toast.makeText(activity, "Логи скопированы", Toast.LENGTH_SHORT).show()
            }
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(5)
        })

        actionBar.addView(
            Md3eCircleIconButton(
                activity, pal, Md3eIcon.DELETE, sizeDp = 28, bgColor = pal.surfaceContainerHigh, iconColor = pal.onSurfaceVariant
            ).apply {
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                onButtonClick = {
                    expandedEventIds.clear()
                    NiobiEventBus.clear()
                    renderLogs(forceScroll = false)
                }
            }
        )
        page.addView(actionBar)

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = true
            clipToPadding = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(18).toFloat())
                }
            }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        scroll.addView(box)
        logsScroll = scroll
        logsContainer = box
        page.addView(scroll)
        return page
    }

    private fun buildContextPage(): ScrollView {
        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = true
            clipToPadding = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        scroll.addView(box)
        contextContainer = box
        return scroll
    }

    private fun buildControlsPage(density: Float): ScrollView {
        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = true
            clipToPadding = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = true
            clipToPadding = true
            setPadding(0, 0, 0, dp(12))
        }

        // 1. Thinking mode
        box.addView(sectionLabel("Режим размышлений (Thinking)", topDp = 0))
        val thGroup = Md3eConnectedGroup(activity, pal, fillWidth = true, buttonHeightDp = 38, textSizeSp = 12f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            setItems(
                listOf(
                    Md3eConnectedGroup.SegmentItem("auto", "Авто"),
                    Md3eConnectedGroup.SegmentItem("always", "Всегда"),
                    Md3eConnectedGroup.SegmentItem("off", "Выкл")
                ),
                initialSelectedId = prefs.thinkingMode
            )
            onItemSelected = { id, _ ->
                prefs.thinkingMode = id
                NiobiEventBus.emit(NiobiLogTag.UI, "Thinking -> $id")
            }
        }
        thinkingGroup = thGroup
        box.addView(thGroup)

        // 2. Быстрые тумблеры
        box.addView(sectionLabel("Быстрые переключатели", topDp = 2))
        val togglesGroup = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val swAutoProvider = Md3eSwitchRow(
            activity, pal,
            "Автопереключение провайдера",
            prefs.autoSwitchProvider,
            subtitle = "Фолбэк на резерв при 402/429/503"
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.autoSwitchProvider = checked
                NiobiEventBus.emit(NiobiLogTag.UI, "Автопереключение провайдера: ${if (checked) "вкл" else "выкл"}")
            }
        }
        val swAutoSend = Md3eSwitchRow(
            activity, pal,
            "Автоотправка в Агенте",
            prefs.autoSendMessages,
            subtitle = "Сразу жать «Отправить» после ввода"
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.autoSendMessages = checked
                NiobiEventBus.emit(NiobiLogTag.UI, "Автоотправка: ${if (checked) "вкл" else "выкл"}")
            }
        }
        val swHideWaits = Md3eSwitchRow(
            activity, pal,
            "Скрывать ожидания в отчёте",
            prefs.hideWaitsInReport
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.hideWaitsInReport = checked
                NiobiEventBus.emit(NiobiLogTag.UI, "Скрывать ожидания: ${if (checked) "вкл" else "выкл"}")
            }
        }
        val swEffects = Md3eSwitchRow(
            activity, pal,
            "Свечение и курсор агента",
            prefs.agentVisualEffectsEnabled
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.agentVisualEffectsEnabled = checked
                AgentAccessibilityService.instance?.refreshEffectsOverlayState()
                NiobiEventBus.emit(NiobiLogTag.UI, "Эффекты агента: ${if (checked) "вкл" else "выкл"}")
            }
        }
        val swScenarios = Md3eSwitchRow(
            activity, pal,
            "Быстрые сценарии Агента",
            prefs.showAgentScenarios,
            subtitle = "Панель чипов над полем ввода"
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.showAgentScenarios = checked
                onScenariosChanged()
                NiobiEventBus.emit(NiobiLogTag.UI, "Быстрые сценарии: ${if (checked) "вкл" else "выкл"}")
            }
        }
        val swSmartRouter = Md3eSwitchRow(
            activity, pal,
            "Умный авто-роутер",
            prefs.smartRouterEnabled,
            subtitle = "Самая быстрая модель выбирает tier, thinking и поиск"
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.smartRouterEnabled = checked
                NiobiEventBus.emit(NiobiLogTag.UI, "Умный авто-роутер: ${if (checked) "вкл" else "выкл"}")
            }
        }
        autoSwitchRow = swAutoProvider
        smartRouterRow = swSmartRouter
        autoSendRow = swAutoSend
        hideWaitsRow = swHideWaits
        effectsRow = swEffects
        scenariosRow = swScenarios
        togglesGroup.addView(swAutoProvider)
        togglesGroup.addView(swSmartRouter)
        togglesGroup.addView(swAutoSend)
        togglesGroup.addView(swHideWaits)
        togglesGroup.addView(swEffects)
        togglesGroup.addView(swScenarios)
        Md3eStyle.applySegmentedGroup(togglesGroup, pal.surfaceContainer, density)
        box.addView(togglesGroup)

        // 3. Радар активных кулдаунов + сброс в 1 тап
        val cdHeaderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(2), dp(2), dp(6))
        }
        cooldownHeaderTv = TextView(activity).apply {
            text = "Активные кулдауны"
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        cdHeaderRow.addView(cooldownHeaderTv)

        val resetBtn = makeMiniPill("Сбросить все", pal.primary, pal.onPrimary) {
            resetAllCooldowns()
        }.apply {
            visibility = View.GONE
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(5)
        }
        resetCooldownsBtn = resetBtn
        cdHeaderRow.addView(resetBtn)

        cdHeaderRow.addView(
            Md3eCircleIconButton(
                activity, pal, Md3eIcon.REFRESH, sizeDp = 28, bgColor = pal.surfaceContainerHigh, iconColor = pal.onSurfaceVariant
            ).apply {
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                onButtonClick = { renderCooldowns() }
            }
        )
        box.addView(cdHeaderRow)

        val cdBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        cooldownContainer = cdBox
        box.addView(cdBox)

        scroll.addView(box)
        return scroll
    }

    private fun switchTab(tab: Tab) {
        currentTab = tab
        applyTabVisibility()
        if (isOpen) {
            refreshCurrentTab(forceScrollLogs = !logsPaused)
        }
    }

    private fun applyTabVisibility() {
        logsPage?.visibility = if (currentTab == Tab.LOGS) View.VISIBLE else View.GONE
        contextPage?.visibility = if (currentTab == Tab.CONTEXT) View.VISIBLE else View.GONE
        controlsPage?.visibility = if (currentTab == Tab.CONTROLS) View.VISIBLE else View.GONE
    }

    fun onDrawerOpened() {
        isOpen = true
        updateLiveStatusBadge()
        syncControlsFromPrefs()
        refreshCurrentTab(forceScrollLogs = !logsPaused)
        startLiveLoops()
    }

    fun onDrawerClosed() {
        isOpen = false
        stopLiveLoops()
    }

    fun onSessionOrStateChanged() {
        if (!isOpen) return
        updateLiveStatusBadge()
        if (currentTab == Tab.CONTEXT) {
            renderContextTab()
        }
    }

    fun destroy() {
        isOpen = false
        stopLiveLoops()
    }

    private fun startLiveLoops() {
        if (busCollectorJob?.isActive != true) {
            busCollectorJob = activity.lifecycleScope.launch {
                NiobiEventBus.revision.collect { rev ->
                    if (!isOpen) return@collect
                    updateLiveStatusBadge()
                    if (currentTab == Tab.LOGS && !logsPaused && rev != lastRenderedLogRev) {
                        delay(150L)
                        if (isOpen && currentTab == Tab.LOGS && !logsPaused) {
                            renderLogs(forceScroll = true)
                        }
                    } else if (currentTab == Tab.CONTEXT) {
                        delay(220L)
                        if (isOpen && currentTab == Tab.CONTEXT) {
                            renderContextTab()
                        }
                    }
                }
            }
        }
        if (tickerJob?.isActive != true) {
            tickerJob = activity.lifecycleScope.launch {
                while (isActive && isOpen) {
                    delay(1000L)
                    if (!isOpen) break
                    updateLiveStatusBadge()
                    if (currentTab == Tab.CONTROLS) {
                        renderCooldowns()
                    }
                }
            }
        }
    }

    private fun stopLiveLoops() {
        busCollectorJob?.cancel()
        busCollectorJob = null
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun refreshCurrentTab(forceScrollLogs: Boolean) {
        when (currentTab) {
            Tab.LOGS -> renderLogs(forceScroll = forceScrollLogs)
            Tab.CONTEXT -> renderContextTab()
            Tab.CONTROLS -> {
                syncControlsFromPrefs()
                renderCooldowns()
            }
        }
    }

    private fun updateLiveStatusBadge() {
        val tv = liveStatusBadge ?: return
        val sid = getActiveSessionId()
        val hubRunning = sid.isNotBlank() && ChatStreamHub.isRunning(sid)
        val agentSt = AgentState.status.value
        val activeCooldowns = collectActiveCooldowns().size
        tv.text = when {
            agentSt == Status.RUNNING -> "Агент работает • шаг ${AgentState.stepCount}"
            agentSt == Status.PAUSED -> "Агент на паузе • шаг ${AgentState.stepCount}"
            agentSt == Status.AWAITING_APPROVAL -> "Агент ждёт подтверждения"
            agentSt == Status.WAITING_FOR_REPLY -> "Агент ждёт ответ в чате"
            hubRunning -> "Идёт генерация ответа…"
            activeCooldowns > 0 -> "Кулдаунов: $activeCooldowns • ${prefs.getActiveProviderDisplayLabel()}"
            else -> "${prefs.getActiveProviderDisplayLabel()} • ${prefs.getProviderModel(prefs.activeProvider)}"
        }
    }

    private fun updatePausePillUi() {
        val btn = logPauseBtn ?: return
        if (logsPaused) {
            btn.text = "Пауза"
            (btn.background as? GradientDrawable)?.setColor(pal.errorContainer)
            btn.setTextColor(pal.onErrorContainer)
        } else {
            btn.text = "Лайв"
            (btn.background as? GradientDrawable)?.setColor(pal.secondaryContainer)
            btn.setTextColor(pal.onSecondaryContainer)
        }
    }

    private fun tagColors(tag: NiobiLogTag): Pair<Int, Int> = when (tag) {
        NiobiLogTag.API -> pal.secondaryContainer to pal.onSecondaryContainer
        NiobiLogTag.SEARCH -> Md3eBadges.OK_BG to Md3eBadges.OK_FG
        NiobiLogTag.AGENT -> Md3eBadges.BUSY_BG to Md3eBadges.BUSY_FG
        NiobiLogTag.ERR -> Md3eBadges.BAD_BG to Md3eBadges.BAD_FG
        NiobiLogTag.UI, NiobiLogTag.ALL -> pal.surfaceContainerHigh to pal.onSurfaceVariant
    }

    private fun renderLogs(forceScroll: Boolean) {
        val box = logsContainer ?: return
        lastRenderedLogRev = NiobiEventBus.revision.value
        val events = NiobiEventBus.getSnapshot(logFilter, maxCount = 140)
        val counts = NiobiEventBus.getCounts()
        val errCnt = counts[NiobiLogTag.ERR] ?: 0
        logCountTv?.text = if (errCnt > 0 && logFilter == NiobiLogTag.ALL) {
            "${events.size} соб. • ош.: $errCnt"
        } else {
            "${events.size} соб."
        }
        updatePausePillUi()

        box.removeAllViews()
        if (events.isEmpty()) {
            val emptyTxt = if (logFilter == NiobiLogTag.ALL) {
                "Лента пока пуста.\nОтправь запрос в чат или запусти агента — все шаги, API-ответы, поиск и фолбэки появятся здесь в реальном времени."
            } else {
                "Событий с фильтром «${logFilter.label}» пока нет."
            }
            box.addView(makeInfoCard(emptyTxt))
            return
        }

        val density = activity.resources.displayMetrics.density
        val total = events.size
        events.forEachIndexed { idx, ev ->
            val isExpanded = ev.id in expandedEventIds
            val (tBg, tFg) = tagColors(ev.tag)

            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(11), dp(8), dp(11), dp(8))
                background = Md3eStyle.segmentedDrawable(
                    bgColor = if (ev.tag == NiobiLogTag.ERR) {
                        Md3eStyle.blendColors(pal.surfaceContainer, pal.errorContainer, 0.42f)
                    } else {
                        pal.surfaceContainer
                    },
                    index = idx,
                    count = total,
                    density = density,
                    outerDp = 18f,
                    innerDp = 5f
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = if (idx < total - 1) dp(3) else 0 }
                setOnClickListener {
                    if (ev.id in expandedEventIds) expandedEventIds.remove(ev.id) else expandedEventIds.add(ev.id)
                    renderLogs(forceScroll = false)
                }
                setOnLongClickListener {
                    val full = "[${NiobiEventBus.formatTime(ev.timestampMs)}] [${ev.tag.label}] ${ev.detail.ifBlank { ev.summary }}"
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Niobi Log", full))
                    Toast.makeText(activity, "Событие скопировано", Toast.LENGTH_SHORT).show()
                    true
                }
            }

            val metaRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(3))
            }
            metaRow.addView(TextView(activity).apply {
                text = ev.tag.label
                textSize = 9.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(tFg)
                setPadding(dp(6), dp(1), dp(6), dp(1))
                background = GradientDrawable().apply {
                    setColor(tBg)
                    cornerRadius = dp(8).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
            })
            metaRow.addView(TextView(activity).apply {
                text = NiobiEventBus.formatTime(ev.timestampMs)
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(pal.onSurfaceVariant)
            })
            if (ev.detail.isNotEmpty()) {
                metaRow.addView(View(activity).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
                metaRow.addView(TextView(activity).apply {
                    text = if (isExpanded) "▲" else "▼"
                    textSize = 9.5f
                    setTextColor(pal.onSurfaceVariant)
                })
            }
            row.addView(metaRow)

            row.addView(TextView(activity).apply {
                text = if (isExpanded && ev.detail.isNotEmpty()) ev.detail else ev.summary
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(pal.onSurface)
                if (!isExpanded) {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
            })
            box.addView(row)
        }

        if (forceScroll) {
            logsScroll?.post { logsScroll?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun renderContextTab() {
        val box = contextContainer ?: return
        val density = activity.resources.displayMetrics.density
        box.removeAllViews()

        val sid = getActiveSessionId()
        val session = if (sid.isNotBlank()) ChatHistoryStore.getSession(activity, sid) else null
        val msgs = session?.messages.orEmpty()
        val userCnt = msgs.count { it.role == "user" }
        val botCnt = msgs.count { it.role != "user" }
        val totalChars = msgs.sumOf { it.body.length } + prefs.userMemory.length
        val approxTokens = (totalChars / 3.4).toInt().coerceAtLeast(if (totalChars > 0) 1 else 0)
        val allAttachments = msgs.flatMap { it.attachments }

        // 1. Карточка сводки чата
        box.addView(sectionLabel("Текущий чат", topDp = 0))
        val statGroup = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        statGroup.addView(makeKeyValRow("Сессия", session?.title ?: "Новый чат"))
        statGroup.addView(makeKeyValRow("Сообщения", "$userCnt от тебя • $botCnt от Niobi"))
        statGroup.addView(makeKeyValRow("Контекст (~токены)", "~$approxTokens ток. ($totalChars симв.)"))
        statGroup.addView(
            makeKeyValRow(
                "Модель",
                "${prefs.getActiveProviderDisplayLabel()} • ${prefs.getProviderModel(prefs.activeProvider)}"
            )
        )
        Md3eStyle.applySegmentedGroup(statGroup, pal.surfaceContainer, density)
        box.addView(statGroup)

        // 2. Вложения текущего чата
        box.addView(sectionLabel("Медиа и файлы чата (${allAttachments.size})", topDp = 2))
        if (allAttachments.isEmpty()) {
            box.addView(makeInfoCard("В этом чате пока нет фото или файлов."))
        } else {
            val attScroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            val attRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            allAttachments.takeLast(24).reversed().forEach { att ->
                if (att.isImage && File(att.localPath).exists()) {
                    val holder = FrameLayout(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginEnd = dp(7) }
                        background = GradientDrawable().apply {
                            setColor(pal.surfaceContainerHigh)
                            cornerRadius = dp(14).toFloat()
                        }
                        outlineProvider = object : ViewOutlineProvider() {
                            override fun getOutline(view: View, outline: Outline) {
                                outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
                            }
                        }
                        clipToOutline = true
                        Md3eStyle.applySpringPress(this, 0.94f)
                        setOnClickListener { AttachmentManager.openAttachment(activity, att, pal) }
                    }
                    val iv = ImageView(activity).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    }
                    loadMiniThumbAsync(iv, att.localPath)
                    holder.addView(iv)
                    attRow.addView(holder)
                } else {
                    val chip = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(10), dp(8), dp(12), dp(8))
                        background = GradientDrawable().apply {
                            setColor(pal.surfaceContainer)
                            cornerRadius = dp(16).toFloat()
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            dp(64)
                        ).apply { marginEnd = dp(7) }
                        Md3eStyle.applySpringPress(this, 0.95f)
                        setOnClickListener { AttachmentManager.openAttachment(activity, att, pal) }
                    }
                    chip.addView(ImageView(activity).apply {
                        setImageResource(R.drawable.ic_attach_file)
                        setColorFilter(pal.primary)
                        layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(6) }
                    })
                    val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                    col.addView(TextView(activity).apply {
                        text = att.name
                        textSize = 12f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(pal.onSurface)
                        maxLines = 1
                        maxWidth = dp(126)
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                    })
                    col.addView(TextView(activity).apply {
                        text = AttachmentManager.formatSize(att.sizeBytes)
                        textSize = 10.5f
                        setTextColor(pal.onSurfaceVariant)
                    })
                    chip.addView(col)
                    attRow.addView(chip)
                }
            }
            attScroll.addView(attRow)
            box.addView(attScroll)
        }

        // 3. Зрение агента и Scratchpad
        val vision = NiobiEventBus.lastVisionFrame
        val scratch = AgentState.taskScratchpad.trim()
        if (vision != null || scratch.isNotEmpty()) {
            box.addView(sectionLabel("Зрение агента и заметки", topDp = 2))
            if (vision != null) {
                val vCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = GradientDrawable().apply {
                        setColor(pal.surfaceContainer)
                        cornerRadius = dp(18).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                    Md3eStyle.applySpringPress(this, 0.97f)
                    setOnClickListener { showVisionPreviewDialog(vision) }
                }
                vCard.addView(TextView(activity).apply {
                    text = "${vision.label} • ${NiobiEventBus.formatTime(vision.capturedAtMs)}"
                    textSize = 11.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(pal.onSurfaceVariant)
                    setPadding(0, 0, 0, dp(8))
                })
                val img = ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(150)
                    )
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                        }
                    }
                    clipToOutline = true
                }
                loadBase64PreviewAsync(img, vision.base64)
                vCard.addView(img)
                vCard.addView(TextView(activity).apply {
                    text = "Нажми, чтобы открыть кадр крупнее"
                    textSize = 11f
                    setTextColor(pal.primary)
                    setPadding(0, dp(6), 0, 0)
                })
                box.addView(vCard)
            }
            if (scratch.isNotEmpty()) {
                box.addView(makeInfoCard("Scratchpad задачи:\n$scratch"))
            }
        }

        // 4. Память о пользователе + быстрое редактирование
        val memHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(2), dp(6))
        }
        memHeader.addView(TextView(activity).apply {
            text = "Память агента"
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        memHeader.addView(makeMiniPill("Изменить", pal.secondaryContainer, pal.onSecondaryContainer) {
            showQuickMemoryDialog()
        })
        box.addView(memHeader)

        val memText = prefs.userMemory.trim()
        box.addView(
            makeInfoCard(
                if (memText.isEmpty()) "Память пока пуста — добавь контакты, приложения и предпочтения."
                else memText.take(600)
            )
        )
    }

    private fun syncControlsFromPrefs() {
        thinkingGroup?.selectById(prefs.thinkingMode, animate = false, notify = false)
        autoSwitchRow?.isChecked = prefs.autoSwitchProvider
        smartRouterRow?.isChecked = prefs.smartRouterEnabled
        autoSendRow?.isChecked = prefs.autoSendMessages
        hideWaitsRow?.isChecked = prefs.hideWaitsInReport
        effectsRow?.isChecked = prefs.agentVisualEffectsEnabled
        scenariosRow?.isChecked = prefs.showAgentScenarios
    }

    private fun collectActiveCooldowns(): List<CooldownEntry> {
        val now = System.currentTimeMillis()
        val out = mutableListOf<CooldownEntry>()

        GeminiApiClient.overloadedUntilMs.forEach { (k, until) ->
            val rem = (until - now) / 1000L
            if (rem > 0L) out.add(CooldownEntry(k.replace("|", " / "), "429 / 503", rem))
        }
        GeminiApiClient.modelBlockedUntilMs.forEach { (k, until) ->
            val rem = (until - now) / 1000L
            if (rem > 0L) out.add(CooldownEntry(k.replace("|", " / "), "404 / блок", rem))
        }
        GeminiApiClient.providerBlockedUntilMs.forEach { (k, until) ->
            val rem = (until - now) / 1000L
            if (rem > 0L) out.add(CooldownEntry(k, "Провайдер", rem))
        }
        GeminiApiClient.keyRateLimitedUntilMs.forEach { (k, until) ->
            val rem = (until - now) / 1000L
            if (rem > 0L) {
                val modelPart = k.substringBefore('|')
                val keyPart = k.substringAfter('|', "")
                val masked = if (keyPart.length >= 8) "${keyPart.take(4)}…${keyPart.takeLast(4)}" else "ключ"
                out.add(CooldownEntry("$modelPart ($masked)", "Ключ 429", rem))
            }
        }
        MultiProviderAdapter.visionDisabledKeys.forEach { (k, until) ->
            val rem = (until - now) / 1000L
            if (rem > 0L) out.add(CooldownEntry(k.take(28), "Без фото", rem))
        }
        return out.sortedByDescending { it.remainingSec }
    }

    private fun formatRemaining(sec: Long): String {
        val m = sec / 60L
        val s = sec % 60L
        return if (m > 0L) "${m}м ${s}с" else "${s}с"
    }

    private fun renderCooldowns() {
        val box = cooldownContainer ?: return
        val items = collectActiveCooldowns()
        cooldownHeaderTv?.text = if (items.isEmpty()) "Активные кулдауны" else "Активные кулдауны (${items.size})"
        resetCooldownsBtn?.visibility = if (items.isNotEmpty()) View.VISIBLE else View.GONE
        box.removeAllViews()

        if (items.isEmpty()) {
            box.addView(makeInfoCard("Все модели и ключи чистые — активных блокировок нет."))
            return
        }

        val density = activity.resources.displayMetrics.density
        val shown = items.take(18)
        shown.forEachIndexed { idx, entry ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = Md3eStyle.segmentedDrawable(
                    bgColor = pal.surfaceContainer,
                    index = idx,
                    count = shown.size,
                    density = density,
                    outerDp = 16f,
                    innerDp = 5f
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = if (idx < shown.lastIndex) dp(3) else 0 }
            }
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            col.addView(TextView(activity).apply {
                text = entry.title
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onSurface)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            col.addView(TextView(activity).apply {
                text = entry.kind
                textSize = 11f
                setTextColor(pal.onSurfaceVariant)
            })
            row.addView(col)

            val isHardBlock = entry.kind.contains("блок") || entry.kind.contains("Провайдер")
            row.addView(TextView(activity).apply {
                text = formatRemaining(entry.remainingSec)
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(if (isHardBlock) Md3eBadges.BAD_FG else Md3eBadges.BUSY_FG)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = GradientDrawable().apply {
                    setColor(if (isHardBlock) Md3eBadges.BAD_BG else Md3eBadges.BUSY_BG)
                    cornerRadius = dp(10).toFloat()
                }
            })
            box.addView(row)
        }
    }

    private fun resetAllCooldowns() {
        val before = collectActiveCooldowns().size
        GeminiApiClient.overloadedUntilMs.clear()
        GeminiApiClient.clearPersistentModelBlocks()
        GeminiApiClient.keyRateLimitedUntilMs.clear()
        GeminiApiClient.providerBlockedUntilMs.clear()
        MultiProviderAdapter.visionDisabledKeys.clear()
        GeminiChatClient.clearTransportAndSearchCooldowns()
        GeminiApiClient.clearAllStickyModels()
        NiobiEventBus.emit(NiobiLogTag.UI, "Сброшены все кулдауны ($before шт.)")
        renderCooldowns()
        updateLiveStatusBadge()
        onCooldownsReset()
        Toast.makeText(activity, "Кулдауны сброшены ($before)", Toast.LENGTH_SHORT).show()
    }

    private fun showQuickMemoryDialog() {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(26).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }
        card.addView(TextView(activity).apply {
            text = "Память агента о тебе"
            textSize = 17.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            setPadding(0, 0, 0, dp(10))
        })
        val input = EditText(activity).apply {
            setText(prefs.userMemory)
            setSelection(prefs.userMemory.length)
            setTextColor(pal.onSurface)
            setHintTextColor(pal.onSurfaceVariant)
            hint = "Контакты, приложения, привычки, стиль..."
            textSize = 13.5f
            minLines = 5
            maxLines = 10
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        card.addView(input)

        var dialog: AlertDialog? = null
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(makeMiniPill("Отмена", pal.surfaceContainerHigh, pal.onSurface, padH = 14, padV = 9) {
            dialog?.dismiss()
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8) })
        row.addView(makeMiniPill("Сохранить", pal.primary, pal.onPrimary, padH = 16, padV = 9) {
            prefs.userMemory = input.text?.toString()?.trim().orEmpty()
            NiobiEventBus.emit(NiobiLogTag.UI, "Память обновлена (${prefs.userMemory.length} симв.)")
            dialog?.dismiss()
            renderContextTab()
            Toast.makeText(activity, "Память сохранена", Toast.LENGTH_SHORT).show()
        })
        card.addView(row)
        dialog = AlertDialog.Builder(activity).setView(card).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun showVisionPreviewDialog(vision: VisionFrameSnapshot) {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(26).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }
        card.addView(TextView(activity).apply {
            text = "${vision.label} • ${NiobiEventBus.formatTime(vision.capturedAtMs)}"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            setPadding(0, 0, 0, dp(10))
        })
        val img = ImageView(activity).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.62f).toInt()
            )
        }
        loadBase64PreviewAsync(img, vision.base64)
        card.addView(img)
        var dialog: AlertDialog? = null
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        row.addView(makeMiniPill("Закрыть", pal.surfaceContainerHigh, pal.onSurface, padH = 16, padV = 9) {
            dialog?.dismiss()
        })
        card.addView(row)
        dialog = AlertDialog.Builder(activity).setView(card).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun loadMiniThumbAsync(iv: ImageView, path: String) {
        activity.lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                try {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(path, opts)
                    var sample = 1
                    while (opts.outWidth / sample > 240 || opts.outHeight / sample > 240) sample *= 2
                    BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
                } catch (_: Exception) {
                    null
                }
            }
            if (bmp != null && !activity.isFinishing && !activity.isDestroyed) {
                iv.setImageBitmap(bmp)
            }
        }
    }

    private fun loadBase64PreviewAsync(iv: ImageView, b64: String) {
        activity.lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                try {
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                } catch (_: Exception) {
                    null
                }
            }
            if (bmp != null && !activity.isFinishing && !activity.isDestroyed) {
                iv.setImageBitmap(bmp)
            }
        }
    }

    private fun sectionLabel(label: String, topDp: Int): TextView {
        return TextView(activity).apply {
            text = label
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            setPadding(dp(4), dp(topDp), dp(4), dp(6))
        }
    }

    private fun makeKeyValRow(key: String, value: String): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(TextView(activity).apply {
                text = key
                textSize = 12.5f
                setTextColor(pal.onSurfaceVariant)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(10) }
            })
            addView(TextView(activity).apply {
                text = value
                textSize = 12.5f
                gravity = Gravity.END
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onSurface)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
        }
    }

    private fun makeInfoCard(text: String): TextView {
        return TextView(activity).apply {
            this.text = text
            textSize = 12.2f
            setTextColor(pal.onSurfaceVariant)
            setLineSpacing(dp(2).toFloat(), 1.1f)
            setPadding(dp(13), dp(11), dp(13), dp(11))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainer)
                cornerRadius = dp(18).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
    }

    private fun makeMiniPill(
        label: String,
        bg: Int,
        fg: Int,
        padH: Int = 10,
        padV: Int = 5,
        onClick: () -> Unit
    ): TextView {
        return TextView(activity).apply {
            text = label
            textSize = 11.5f
            isSingleLine = true
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(fg)
            setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
            background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            Md3eStyle.applySpringPress(this, 0.94f)
            setOnClickListener { onClick() }
        }
    }

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()
}
