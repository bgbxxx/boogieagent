package com.boogie.agent

import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class ApiKeysActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CAPTURED_KEY = "extra_captured_key"
        const val EXTRA_READ_CLIPBOARD = "extra_read_clipboard"
        const val EXTRA_PROVIDER_ID = "extra_provider_id"
        const val EXTRA_TAB = "extra_tab"
        const val EXTRA_SEARCH_PROVIDER_ID = "extra_search_provider_id"
        const val TAB_AI = "ai"
        const val TAB_SEARCH = "search"
    }

    private lateinit var prefs: PrefsManager
    private lateinit var pal: ExpressivePalette

    private lateinit var topSubtitleTv: TextView
    private lateinit var autoBtn: TextView
    private lateinit var autoHintTv: TextView
    private lateinit var checkAllBtn: TextView
    private lateinit var purgeInvalidBtn: TextView
    private lateinit var collapseTitleTv: TextView
    private lateinit var collapseSummaryTv: TextView
    private lateinit var collapseChevronTv: TextView
    private lateinit var keysListContainer: LinearLayout

    private val validationCache = linkedMapOf<String, KeyValidationResult>()
    private fun cacheKey(prov: AiProvider, key: String): String = "${prov.id}|$key"
    private fun searchCacheKey(prov: SearchProvider, key: String): String = "search|${prov.id}|$key"

    private var isListExpanded: Boolean = true
    private var isCheckingAll: Boolean = false
    private var pendingClipboardCheckFromIntent: Boolean = false
    private var isSearchTab: Boolean = false
    private var selectedProvider: AiProvider = AiProvider.GEMINI
    private var selectedSearchProvider: SearchProvider = SearchProvider.TAVILY
    private var awaitingSearchClipboardProvider: SearchProvider? = null

    private var modeSwitchGroup: Md3eConnectedGroup? = null
    private var contentRef: LinearLayout? = null
    private var providerCardTitleTv: TextView? = null
    private var actionsCardTitleTv: TextView? = null
    private var searchGuideCardRef: LinearLayout? = null
    private var searchGuideTitleTv: TextView? = null
    private var searchGuideBadgeTv: TextView? = null
    private var searchGuideStepsTv: TextView? = null

    private var providerGroup: Md3eConnectedGroup? = null
    private var makeActiveProvBtn: TextView? = null
    private var actionsCardRef: LinearLayout? = null
    private var listCardRef: LinearLayout? = null
    private var customEndpointsCard: LinearLayout? = null
    private var customEndpointsList: LinearLayout? = null
    private var customEndpointsSubtitleTv: TextView? = null
    private var statsCardRef: LinearLayout? = null
    private var statsSummaryTv: TextView? = null
    private var statsRouterInfoTv: TextView? = null
    private var statsTabGroup: Md3eConnectedGroup? = null
    private var statsShowModels: Boolean = false
    private var statsResetBtn: TextView? = null
    private var statsListContainer: LinearLayout? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        pal = DynamicTheme.getPalette(this)
        window.statusBarColor = pal.bgSurface
        window.navigationBarColor = pal.bgSurface
        prefs = PrefsManager(this)
        ProviderStatsStore.attachContext(this)
        selectedProvider = AiProvider.fromId(intent?.getStringExtra(EXTRA_PROVIDER_ID) ?: prefs.activeProviderId)
        selectedSearchProvider = SearchProvider.fromId(
            intent?.getStringExtra(EXTRA_SEARCH_PROVIDER_ID) ?: prefs.activeSearchProviderId
        )
        isSearchTab = intent?.getStringExtra(EXTRA_TAB)?.equals(TAB_SEARCH, ignoreCase = true) == true

        if (savedInstanceState != null) {
            isSearchTab = savedInstanceState.getBoolean("state_is_search_tab", isSearchTab)
            savedInstanceState.getString("state_search_prov_id")?.let {
                selectedSearchProvider = SearchProvider.fromId(it)
            }
            savedInstanceState.getString("state_awaiting_search_prov")?.let {
                awaitingSearchClipboardProvider = SearchProvider.fromId(it)
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bgSurface)
            fitsSystemWindows = true
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        // Верхняя панель
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(10))
        }

        val backBtn = TextView(this).apply {
            text = "←"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.surfaceContainerHigh)
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(12) }
            applySpringTouch(this)
            setOnClickListener { finish() }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "API-ключи и провайдеры"
            textSize = 21f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            letterSpacing = -0.02f
        })
        topSubtitleTv = TextView(this).apply {
            text = ""
            textSize = 12f
            setTextColor(pal.primary)
        }
        titleCol.addView(topSubtitleTv)

        topBar.addView(backBtn)
        topBar.addView(titleCol)
        root.addView(topBar)

        // MD3E Connected Button Group [ Нейросети | Поиск ]
        val modeGroup = Md3eConnectedGroup(this, pal, fillWidth = true, buttonHeightDp = 44, textSizeSp = 13.5f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val initSearchCnt = prefs.getAllSearchKeysCount()
        modeGroup.setItems(
            listOf(
                Md3eConnectedGroup.SegmentItem("ai", "Нейросети"),
                Md3eConnectedGroup.SegmentItem("search", if (initSearchCnt > 0) "Поиск ($initSearchCnt)" else "Поиск")
            ),
            initialSelectedId = if (isSearchTab) "search" else "ai"
        )
        modeGroup.onItemSelected = { id, _ ->
            switchModeTab(toSearch = (id == "search"))
        }
        modeSwitchGroup = modeGroup
        root.addView(modeGroup)

        // Прокручиваемое содержимое
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(24))
        }
        contentRef = content

        // Карточка действий (автополучение + ручное добавление + проверка)
        val actionsCard = makeCard()
        actionsCardRef = actionsCard
        actionsCardTitleTv = TextView(this).apply {
            text = "Добавление и проверка"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            setPadding(0, 0, 0, dp(8))
        }
        actionsCard.addView(actionsCardTitleTv)

        autoBtn = makePill("Получить через Google (Авто)", pal.primary, pal.onPrimary).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onAutoProvisionClick() }
        }
        actionsCard.addView(autoBtn)

        autoHintTv = TextView(this).apply {
            text = ""
            textSize = 12f
            setLineSpacing(dp(1).toFloat(), 1.08f)
            setTextColor(pal.onSurfaceVariant)
            setPadding(dp(2), dp(7), dp(2), dp(10))
        }
        actionsCard.addView(autoHintTv)

        val secondaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val addManualBtn = makePill("+ Вручную", pal.secondaryContainer, pal.onSecondaryContainer).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { showManualAddDialog() }
        }
        checkAllBtn = makePill("Проверить все", pal.surfaceContainerHigh, pal.onSurface).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { runCheckAllKeys() }
        }
        secondaryRow.addView(addManualBtn)
        secondaryRow.addView(checkAllBtn)
        actionsCard.addView(secondaryRow)

        purgeInvalidBtn = makePill("Удалить невалидные", pal.errorContainer, pal.onErrorContainer).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { removeAllInvalidKeys() }
        }
        actionsCard.addView(purgeInvalidBtn)
        content.addView(actionsCard)

        val providerCard = makeCard()
        val provTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        providerCardTitleTv = TextView(this).apply {
            text = "API-провайдер"
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        provTopRow.addView(providerCardTitleTv)
        makeActiveProvBtn = makePill("Сделать основным", pal.secondaryContainer, pal.onSecondaryContainer).apply {
            textSize = 12f
            setPadding(dp(11), dp(6), dp(11), dp(6))
            setOnClickListener {
                if (isSearchTab) {
                    prefs.activeSearchProvider = selectedSearchProvider
                    refreshProviderTabsUi()
                    Toast.makeText(
                        this@ApiKeysActivity,
                        "Основной поисковик: ${selectedSearchProvider.displayName}",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    prefs.activeProvider = selectedProvider
                    refreshProviderTabsUi()
                    Toast.makeText(
                        this@ApiKeysActivity,
                        "Основной провайдер: ${selectedProvider.displayName}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        provTopRow.addView(makeActiveProvBtn)
        providerCard.addView(provTopRow)

        val provScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
        }
        val pGroup = Md3eConnectedGroup(this, pal, fillWidth = false, buttonHeightDp = 40, textSizeSp = 12.5f)
        providerGroup = pGroup
        provScroll.addView(pGroup)
        providerCard.addView(provScroll)
        content.addView(providerCard, 0)

        val customCard = makeCard().apply {
            visibility = if (!isSearchTab && selectedProvider == AiProvider.CUSTOM) View.VISIBLE else View.GONE
        }
        val customHdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        val customHdrCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        customHdrCol.addView(TextView(this).apply {
            text = "Свои OpenAI-совместимые API"
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        customEndpointsSubtitleTv = TextView(this).apply {
            text = "UnoRouter, AnyAPI, Kilo Gateway, локальный сервер и др."
            textSize = 12f
            setTextColor(pal.onSurfaceVariant)
        }
        customHdrCol.addView(customEndpointsSubtitleTv)
        customHdr.addView(customHdrCol)
        customHdr.addView(makePill("+ Добавить", pal.primary, pal.onPrimary).apply {
            textSize = 12.5f
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { showCustomEndpointDialog(null) }
        })
        customCard.addView(customHdr)

        customEndpointsList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        customCard.addView(customEndpointsList)
        customEndpointsCard = customCard
        content.addView(customCard, 1)

        // Карточка гайда для выбранного поискового API
        val guideCard = makeCard().apply {
            visibility = if (isSearchTab) View.VISIBLE else View.GONE
        }
        val guideTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(7))
        }
        searchGuideTitleTv = TextView(this).apply {
            text = ""
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        searchGuideBadgeTv = TextView(this).apply {
            text = ""
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            setPadding(dp(9), dp(3), dp(9), dp(3))
            background = GradientDrawable().apply {
                setColor(pal.secondaryContainer)
                cornerRadius = dp(12).toFloat()
            }
        }
        guideTopRow.addView(searchGuideTitleTv)
        guideTopRow.addView(searchGuideBadgeTv)
        guideCard.addView(guideTopRow)

        searchGuideStepsTv = TextView(this).apply {
            text = ""
            textSize = 12.4f
            setLineSpacing(dp(2).toFloat(), 1.12f)
            setTextColor(pal.onSurfaceVariant)
        }
        guideCard.addView(searchGuideStepsTv)
        searchGuideCardRef = guideCard
        content.addView(guideCard, 2)

        // Карточка сворачиваемого списка ключей
        val listCard = makeCard().apply {
            layoutTransition = android.animation.LayoutTransition().apply {
                enableTransitionType(android.animation.LayoutTransition.CHANGING)
                setDuration(200L)
            }
        }
        listCardRef = listCard
        val collapseHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(4))
            applySpringTouch(this)
            setOnClickListener {
                isListExpanded = !isListExpanded
                applyCollapseState(animate = true)
            }
        }

        val headerTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        collapseTitleTv = TextView(this).apply {
            text = "Сохранённые ключи"
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        }
        collapseSummaryTv = TextView(this).apply {
            text = "Нажми, чтобы свернуть или раскрыть"
            textSize = 12f
            setTextColor(pal.onSurfaceVariant)
        }
        headerTextCol.addView(collapseTitleTv)
        headerTextCol.addView(collapseSummaryTv)

        collapseChevronTv = TextView(this).apply {
            text = "▾"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.surfaceContainerHigh)
            }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        }

        collapseHeader.addView(headerTextCol)
        collapseHeader.addView(collapseChevronTv)
        listCard.addView(collapseHeader)

        keysListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        listCard.addView(keysListContainer)
        content.addView(listCard)

        // Компактная карточка статистики провайдеров (MD3E)
        val statsCard = makeCard()
        val statsHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        val statsTitleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        statsTitleCol.addView(TextView(this).apply {
            text = "Статистика и скорость"
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        statsSummaryTv = TextView(this).apply {
            text = "Пока нет данных"
            textSize = 12f
            setTextColor(pal.onSurfaceVariant)
        }
        statsTitleCol.addView(statsSummaryTv)
        statsHeader.addView(statsTitleCol)
        statsResetBtn = makePill("Сбросить", pal.surfaceContainerHigh, pal.onSurfaceVariant).apply {
            textSize = 11.5f
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = View.GONE
            setOnClickListener {
                ProviderStatsStore.clear()
                refreshStatsCardUi()
                Toast.makeText(this@ApiKeysActivity, "Статистика очищена", Toast.LENGTH_SHORT).show()
            }
        }
        statsHeader.addView(statsResetBtn)
        statsCard.addView(statsHeader)

        statsRouterInfoTv = TextView(this).apply {
            text = ""
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            setPadding(dp(2), dp(2), dp(2), dp(6))
            visibility = View.GONE
        }
        statsCard.addView(statsRouterInfoTv)

        statsTabGroup = Md3eConnectedGroup(this, pal, fillWidth = true, buttonHeightDp = 34, textSizeSp = 12f).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2); bottomMargin = dp(6) }
            setItems(
                listOf(
                    Md3eConnectedGroup.SegmentItem("providers", "Провайдеры"),
                    Md3eConnectedGroup.SegmentItem("models", "Модели (TTFT)")
                ),
                initialSelectedId = "providers"
            )
            onItemSelected = { id, _ ->
                statsShowModels = (id == "models")
                refreshStatsCardUi()
            }
        }
        statsCard.addView(statsTabGroup)

        statsListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        statsCard.addView(statsListContainer)
        statsCardRef = statsCard
        content.addView(statsCard)

        scroll.addView(content)
        root.addView(scroll)
        setContentView(root)

        lifecycleScope.launch {
            AgentState.status.collect { updateAutoButtonState() }
        }

        handleIncomingIntent(intent)
        refreshUi()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("state_is_search_tab", isSearchTab)
        outState.putString("state_search_prov_id", selectedSearchProvider.id)
        awaitingSearchClipboardProvider?.let {
            outState.putString("state_awaiting_search_prov", it.id)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        updateAutoButtonState()
        consumePendingCapturedKey()
        refreshUi()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            consumePendingCapturedKey()
            if (awaitingSearchClipboardProvider != null) {
                tryImportSearchFromClipboard()
            } else if (pendingClipboardCheckFromIntent || AgentState.awaitingClipboardKey) {
                pendingClipboardCheckFromIntent = false
                tryImportFromClipboard()
            }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val tab = intent.getStringExtra(EXTRA_TAB)?.trim().orEmpty()
        if (tab.isNotEmpty()) {
            intent.removeExtra(EXTRA_TAB)
            isSearchTab = tab.equals(TAB_SEARCH, ignoreCase = true)
        }
        val searchProvId = intent.getStringExtra(EXTRA_SEARCH_PROVIDER_ID)?.trim().orEmpty()
        if (searchProvId.isNotEmpty()) {
            intent.removeExtra(EXTRA_SEARCH_PROVIDER_ID)
            selectedSearchProvider = SearchProvider.fromId(searchProvId)
        }
        val provId = intent.getStringExtra(EXTRA_PROVIDER_ID)?.trim().orEmpty()
        if (provId.isNotEmpty()) {
            intent.removeExtra(EXTRA_PROVIDER_ID)
            selectedProvider = AiProvider.fromId(provId)
        }
        val captured = intent.getStringExtra(EXTRA_CAPTURED_KEY)?.trim().orEmpty()
        if (captured.isNotEmpty()) {
            intent.removeExtra(EXTRA_CAPTURED_KEY)
            if (captured.startsWith("AIza") || captured.startsWith("AQ.")) {
                isSearchTab = false
                selectedProvider = AiProvider.GEMINI
            }
            AgentState.pendingCapturedKey = captured
            consumePendingCapturedKey()
        }
        if (intent.getBooleanExtra(EXTRA_READ_CLIPBOARD, false)) {
            intent.removeExtra(EXTRA_READ_CLIPBOARD)
            pendingClipboardCheckFromIntent = true
        }
        if (::autoBtn.isInitialized) {
            updateAutoButtonState()
            refreshUi()
        }
    }

    private fun consumePendingCapturedKey() {
        val captured = AgentState.pendingCapturedKey.trim()
        if (captured.isEmpty()) return
        AgentState.pendingCapturedKey = ""
        AgentState.awaitingClipboardKey = false
        AgentState.isKeyProvisioningActive = false
        if (captured.startsWith("AIza") || captured.startsWith("AQ.")) {
            isSearchTab = false
            selectedProvider = AiProvider.GEMINI
        }
        if (AgentState.status.value == Status.PROVISIONING_KEY || AgentState.status.value == Status.PAUSED) {
            AgentState.setStatus(Status.IDLE, "Готов к работе")
        }
        addKeysAndValidate(listOf(captured), sourceLabel = "Автополучение")
    }

    private fun tryImportSearchFromClipboard() {
        val sp = awaitingSearchClipboardProvider ?: return
        val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = cm.primaryClip ?: return
        val buf = StringBuilder()
        for (i in 0 until clip.itemCount) {
            clip.getItemAt(i)?.coerceToText(this)?.let { buf.appendLine(it.toString()) }
        }
        val extracted = sp.extractKeysFromText(buf.toString())
        val existing = prefs.getSearchProviderKeysList(sp).toSet()
        val fresh = extracted.filter { it !in existing }
        if (fresh.isNotEmpty()) {
            awaitingSearchClipboardProvider = null
            isSearchTab = true
            selectedSearchProvider = sp
            addSearchKeysAndValidate(fresh, sp, sourceLabel = "Автоподхват")
        } else if (extracted.isNotEmpty()) {
            awaitingSearchClipboardProvider = null
            Toast.makeText(this, "Скопированный ключ ${sp.shortName} уже есть в списке", Toast.LENGTH_SHORT).show()
        } else {
            awaitingSearchClipboardProvider = null
        }
    }

    private fun tryImportFromClipboard() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = cm.primaryClip ?: return
        val buf = StringBuilder()
        for (i in 0 until clip.itemCount) {
            clip.getItemAt(i)?.coerceToText(this)?.let { buf.appendLine(it.toString()) }
        }
        val extracted = selectedProvider.extractKeysFromText(buf.toString())
        val existing = prefs.getProviderKeysList(selectedProvider).toSet()
        val fresh = extracted.filter { it !in existing }

        if (fresh.isNotEmpty()) {
            AgentState.awaitingClipboardKey = false
            if (AgentState.status.value == Status.PROVISIONING_KEY) {
                AgentState.setStatus(Status.IDLE, "Готов к работе")
            }
            addKeysAndValidate(fresh, sourceLabel = "Буфер обмена")
        } else if (extracted.isNotEmpty()) {
            AgentState.awaitingClipboardKey = false
            Toast.makeText(this, "Скопированный ключ уже есть в списке", Toast.LENGTH_SHORT).show()
        } else if (AgentState.status.value != Status.PROVISIONING_KEY) {
            AgentState.awaitingClipboardKey = false
        }
    }

    private fun onAutoProvisionClick() {
        if (isSearchTab) {
            val sp = selectedSearchProvider
            awaitingSearchClipboardProvider = sp
            try {
                val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(sp.keysPageUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(browserIntent)
                Toast.makeText(
                    this,
                    "Создай и скопируй ключ ${sp.shortName}, затем вернись в Niobi — он добавится сам",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {
                awaitingSearchClipboardProvider = null
                Toast.makeText(this, "Не удалось открыть браузер", Toast.LENGTH_SHORT).show()
            }
            return
        }

        if (AgentState.isKeyProvisioningActive || AgentState.status.value == Status.PROVISIONING_KEY) {
            AgentAccessibilityService.instance?.stopKeyProvisioning()
            AgentState.awaitingClipboardKey = false
            Toast.makeText(this, "Автополучение остановлено", Toast.LENGTH_SHORT).show()
            updateAutoButtonState()
            return
        }

        if (selectedProvider != AiProvider.GEMINI) {
            if (selectedProvider.keysPageUrl.isBlank()) {
                Toast.makeText(this, "Для «Свой API» укажи Base URL выше и добавь ключ кнопкой «+ Вручную»", Toast.LENGTH_LONG).show()
                return
            }
            AgentState.awaitingClipboardKey = true
            try {
                val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(selectedProvider.keysPageUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(browserIntent)
                Toast.makeText(
                    this,
                    "Создай и скопируй ключ ${selectedProvider.shortName}, затем вернись в Niobi — он добавится сам",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {
                AgentState.awaitingClipboardKey = false
                Toast.makeText(this, "Не удалось открыть браузер", Toast.LENGTH_SHORT).show()
            }
            return
        }

        val svc = AgentAccessibilityService.instance
        if (svc != null) {
            var openedFromUi = false
            val aiStudioUri = android.net.Uri.parse(ApiKeyProvisioner.AI_STUDIO_KEY_URL)
            val browserPkgs = listOf(
                null,
                "com.brave.browser",
                "com.android.chrome",
                "com.yandex.browser",
                "org.mozilla.firefox",
                "com.microsoft.emmx",
                "com.opera.browser",
                "com.vivo.browser"
            )
            for (pkg in browserPkgs) {
                try {
                    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, aiStudioUri).apply {
                        addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (!pkg.isNullOrBlank()) setPackage(pkg)
                    }
                    this@ApiKeysActivity.startActivity(intent)
                    AgentState.addDetailedOnly("[KEYBOT] Браузер открыт из UI (pkg=${pkg ?: "default"})")
                    openedFromUi = true
                    break
                } catch (e: Exception) {
                    AgentState.addDetailedOnly("[KEYBOT] UI startActivity(${pkg ?: "default"}) err: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
            svc.startKeyProvisioning(browserAlreadyOpened = openedFromUi)
        } else {
            AgentState.awaitingClipboardKey = true
            try {
                val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(selectedProvider.keysPageUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(browserIntent)
                Toast.makeText(
                    this,
                    "Нажми Create API key → Copy и вернись в Niobi — ключ подхватится сам",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {
                AgentState.awaitingClipboardKey = false
                Toast.makeText(this, "Не удалось открыть браузер", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun updateAutoButtonState() {
        if (!::autoBtn.isInitialized) return
        if (isSearchTab) {
            val sp = selectedSearchProvider
            autoBtn.visibility = View.VISIBLE
            autoHintTv.visibility = View.VISIBLE
            autoBtn.text = "Получить ключ ${sp.shortName} (Автоподхват)"
            autoBtn.setTextColor(pal.onPrimary)
            (autoBtn.background as? GradientDrawable)?.setColor(pal.primary)
            autoHintTv.text = "Откроет страницу ключей ${sp.shortName} в браузере — создай и скопируй ключ (${sp.keyHint}), затем вернись в Niobi."
            return
        }
        if (selectedProvider != AiProvider.GEMINI) {
            if (selectedProvider.keysPageUrl.isBlank()) {
                autoBtn.visibility = View.GONE
                autoHintTv.visibility = View.GONE
                return
            }
            autoBtn.visibility = View.VISIBLE
            autoHintTv.visibility = View.VISIBLE
            autoBtn.text = "Открыть ${selectedProvider.displayName} (Автоподхват)"
            autoBtn.setTextColor(pal.onPrimary)
            (autoBtn.background as? GradientDrawable)?.setColor(pal.primary)
            autoHintTv.text = "Откроет страницу ключей ${selectedProvider.shortName} в браузере — скопируй ключ (${selectedProvider.keyHint}) и вернись в Niobi."
            return
        }
        autoBtn.visibility = View.VISIBLE
        autoHintTv.visibility = View.VISIBLE
        val provisioning = AgentState.isKeyProvisioningActive || AgentState.status.value == Status.PROVISIONING_KEY
        val isPaused = provisioning && AgentState.status.value == Status.PAUSED
        val hasAcc = AgentAccessibilityService.instance != null
        if (provisioning) {
            autoBtn.text = if (isPaused) "Остановить автополучение (на паузе)" else "Остановить автополучение"
            autoBtn.setTextColor(pal.onErrorContainer)
            (autoBtn.background as? GradientDrawable)?.setColor(pal.errorContainer)
            autoHintTv.text = if (isPaused) {
                "Автополучение на паузе — нажми «Дальше» на плавающем пульте, чтобы продолжить."
            } else {
                "Автопилот активен в браузере. На плавающем пульте доступны «Пауза», «Назад» и «Стоп»."
            }
        } else {
            autoBtn.text = if (hasAcc) "Получить ключ через Google (Авто)" else "Открыть Google AI Studio (Автоподхват)"
            autoBtn.setTextColor(pal.onPrimary)
            (autoBtn.background as? GradientDrawable)?.setColor(pal.primary)
            autoHintTv.text = if (hasAcc) {
                "Откроет Google AI Studio, создаст бесплатный ключ, скопирует и проверит его автоматически."
            } else {
                "Спец. возможности выключены: откроется AI Studio — нажми Create API key → Copy и вернись сюда, ключ добавится сам."
            }
        }
    }

    private fun addKeysAndValidate(candidates: List<String>, sourceLabel: String) {
        val prov = selectedProvider
        val minLen = if (prov == AiProvider.CUSTOM) 4 else 16
        val current = prefs.getProviderKeysList(prov).toMutableList()
        val added = mutableListOf<String>()
        for (raw in candidates) {
            val clean = raw.trim()
            if (clean.length >= minLen && clean !in current) {
                current.add(clean)
                added.add(clean)
            }
        }
        if (added.isEmpty()) {
            Toast.makeText(this, "Новых уникальных ключей не найдено", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.setProviderKeysRaw(prov, current.joinToString("\n"))
        isListExpanded = true
        refreshUi()

        val msg = if (added.size == 1) {
            "$sourceLabel: добавлен ${GeminiKeyValidator.maskShort(added.first())}"
        } else {
            "$sourceLabel: добавлено ключей — ${added.size}"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

        added.forEach { validateSingleKey(it, prov) }
    }

    private fun addSearchKeysAndValidate(candidates: List<String>, sp: SearchProvider, sourceLabel: String) {
        val current = prefs.getSearchProviderKeysList(sp).toMutableList()
        val added = mutableListOf<String>()
        for (raw in candidates) {
            val clean = raw.trim()
            if (clean.length >= 10 && clean !in current) {
                current.add(clean)
                added.add(clean)
            }
        }
        if (added.isEmpty()) {
            Toast.makeText(this, "Новых уникальных ключей не найдено", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.setSearchProviderKeysRaw(sp, current.joinToString("\n"))
        isListExpanded = true
        refreshUi()

        val msg = if (added.size == 1) {
            "$sourceLabel: добавлен ${sp.shortName} (${GeminiKeyValidator.maskShort(added.first())})"
        } else {
            "$sourceLabel: добавлено ключей ${sp.shortName} — ${added.size}"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

        added.forEach { validateSingleSearchKey(it, sp) }
    }

    private fun validateSingleKey(key: String, provider: AiProvider = selectedProvider) {
        val cKey = cacheKey(provider, key)
        validationCache[cKey] = KeyValidationResult(key, KeyCheckStatus.CHECKING, "Запрос к ${provider.shortName} API...")
        refreshUi()
        lifecycleScope.launch {
            val result = ProviderKeyValidator.validateKey(provider, key, prefs)
            validationCache[cKey] = result
            refreshUi()
        }
    }

    private fun validateSingleSearchKey(key: String, provider: SearchProvider = selectedSearchProvider) {
        val cKey = searchCacheKey(provider, key)
        validationCache[cKey] = KeyValidationResult(key, KeyCheckStatus.CHECKING, "Тестовый запрос к ${provider.shortName}...")
        refreshUi()
        lifecycleScope.launch {
            val result = SearchKeyValidator.validateKey(provider, key)
            validationCache[cKey] = result
            refreshUi()
        }
    }

    private fun runCheckAllKeys() {
        if (isCheckingAll) return
        if (isSearchTab) {
            val sp = selectedSearchProvider
            val keys = prefs.getSearchProviderKeysList(sp)
            if (keys.isEmpty()) {
                Toast.makeText(this, "Список ключей ${sp.shortName} пуст", Toast.LENGTH_SHORT).show()
                return
            }
            isCheckingAll = true
            checkAllBtn.text = "Проверяю..."
            checkAllBtn.alpha = 0.6f
            isListExpanded = true
            keys.forEach { k ->
                validationCache[searchCacheKey(sp, k)] = KeyValidationResult(k, KeyCheckStatus.CHECKING, "Тестовый запрос к ${sp.shortName}...")
            }
            refreshUi()
            lifecycleScope.launch {
                try {
                    val results = SearchKeyValidator.validateAll(sp, keys) { single ->
                        validationCache[searchCacheKey(sp, single.key)] = single
                        refreshUi()
                    }
                    val validCnt = results.count { it.status == KeyCheckStatus.VALID || it.status == KeyCheckStatus.RATE_LIMITED }
                    val invalidCnt = results.count { it.status == KeyCheckStatus.INVALID }
                    val summary = buildString {
                        append("${sp.shortName}: рабочих $validCnt/${results.size}")
                        if (invalidCnt > 0) append(" • невалидных: $invalidCnt")
                    }
                    Toast.makeText(this@ApiKeysActivity, summary, Toast.LENGTH_LONG).show()
                } finally {
                    isCheckingAll = false
                    if (!isFinishing && !isDestroyed) {
                        checkAllBtn.text = "Проверить все"
                        checkAllBtn.alpha = 1f
                        refreshUi()
                    }
                }
            }
            return
        }

        val prov = selectedProvider
        val keys = prefs.getProviderKeysList(prov)
        if (keys.isEmpty()) {
            Toast.makeText(this, "Список ключей пуст", Toast.LENGTH_SHORT).show()
            return
        }
        isCheckingAll = true
        checkAllBtn.text = "Проверяю..."
        checkAllBtn.alpha = 0.6f
        isListExpanded = true
        keys.forEach { k ->
            validationCache[cacheKey(prov, k)] = KeyValidationResult(k, KeyCheckStatus.CHECKING, "Запрос к ${prov.shortName} API...")
        }
        refreshUi()

        lifecycleScope.launch {
            try {
                val results = ProviderKeyValidator.validateAll(prov, keys, prefs) { single ->
                    validationCache[cacheKey(prov, single.key)] = single
                    refreshUi()
                }
                val validCnt = results.count { it.status == KeyCheckStatus.VALID || it.status == KeyCheckStatus.RATE_LIMITED }
                val invalidCnt = results.count { it.status == KeyCheckStatus.INVALID }
                val geoCnt = results.count { it.status == KeyCheckStatus.GEO_BLOCKED }
                val summary = buildString {
                    append("${prov.shortName}: рабочих $validCnt/${results.size}")
                    if (invalidCnt > 0) append(" • невалидных: $invalidCnt")
                    if (geoCnt > 0) append(" • нужен VPN: $geoCnt")
                }
                Toast.makeText(this@ApiKeysActivity, summary, Toast.LENGTH_LONG).show()
            } finally {
                isCheckingAll = false
                if (!isFinishing && !isDestroyed) {
                    checkAllBtn.text = "Проверить все"
                    checkAllBtn.alpha = 1f
                    refreshUi()
                }
            }
        }
    }

    private fun deleteKey(key: String) {
        if (isSearchTab) {
            val sp = selectedSearchProvider
            val updated = prefs.getSearchProviderKeysList(sp).filter { it != key }
            prefs.setSearchProviderKeysRaw(sp, updated.joinToString("\n"))
            validationCache.remove(searchCacheKey(sp, key))
            refreshUi()
            Toast.makeText(this, "Ключ ${sp.shortName} (${GeminiKeyValidator.maskShort(key)}) удалён", Toast.LENGTH_SHORT).show()
            return
        }
        val prov = selectedProvider
        val updated = prefs.getProviderKeysList(prov).filter { it != key }
        prefs.setProviderKeysRaw(prov, updated.joinToString("\n"))
        validationCache.remove(cacheKey(prov, key))
        refreshUi()
        Toast.makeText(this, "Ключ ${GeminiKeyValidator.maskShort(key)} удалён", Toast.LENGTH_SHORT).show()
    }

    private fun removeAllInvalidKeys() {
        if (isSearchTab) {
            val sp = selectedSearchProvider
            val current = prefs.getSearchProviderKeysList(sp)
            val invalidSet = current.filter { validationCache[searchCacheKey(sp, it)]?.status == KeyCheckStatus.INVALID }.toSet()
            if (invalidSet.isEmpty()) return
            val kept = current.filter { it !in invalidSet }
            prefs.setSearchProviderKeysRaw(sp, kept.joinToString("\n"))
            invalidSet.forEach { validationCache.remove(searchCacheKey(sp, it)) }
            refreshUi()
            Toast.makeText(this, "Удалено невалидных ключей: ${invalidSet.size}", Toast.LENGTH_SHORT).show()
            return
        }
        val prov = selectedProvider
        val current = prefs.getProviderKeysList(prov)
        val invalidSet = current.filter { validationCache[cacheKey(prov, it)]?.status == KeyCheckStatus.INVALID }.toSet()
        if (invalidSet.isEmpty()) return
        val kept = current.filter { it !in invalidSet }
        prefs.setProviderKeysRaw(prov, kept.joinToString("\n"))
        invalidSet.forEach { validationCache.remove(cacheKey(prov, it)) }
        refreshUi()
        Toast.makeText(this, "Удалено невалидных ключей: ${invalidSet.size}", Toast.LENGTH_SHORT).show()
    }

    private fun showManualAddDialog() {
        val sp = if (isSearchTab) selectedSearchProvider else null
        val shortName = sp?.shortName ?: selectedProvider.shortName
        val displayName = sp?.displayName ?: selectedProvider.displayName
        val guideSteps = sp?.guideSteps ?: selectedProvider.guideSteps
        val keysUrl = sp?.keysPageUrl ?: selectedProvider.keysPageUrl
        val keyHint = sp?.keyHint ?: selectedProvider.keyHint

        val scrollWrap = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }
        card.addView(TextView(this).apply {
            text = "Добавить ключ $shortName"
            textSize = 18.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })

        val guideCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(13), dp(11), dp(13), dp(11))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainer)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(12)
            }
        }
        guideCard.addView(TextView(this).apply {
            text = "Как получить ключ $displayName:"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            setPadding(0, 0, 0, dp(5))
        })
        guideCard.addView(TextView(this).apply {
            text = guideSteps.joinToString("\n")
            textSize = 12.2f
            setLineSpacing(dp(2).toFloat(), 1.06f)
            setTextColor(pal.onSurfaceVariant)
        })
        if (keysUrl.isNotBlank()) {
            guideCard.addView(makePill("Открыть $shortName ↗", pal.secondaryContainer, pal.onSecondaryContainer).apply {
                gravity = Gravity.CENTER
                textSize = 12.5f
                setPadding(dp(12), dp(8), dp(12), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(9) }
                setOnClickListener {
                    if (sp != null) awaitingSearchClipboardProvider = sp
                    try {
                        startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(keysUrl)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        )
                    } catch (_: Exception) {
                        if (sp != null) awaitingSearchClipboardProvider = null
                        Toast.makeText(this@ApiKeysActivity, "Не удалось открыть браузер", Toast.LENGTH_SHORT).show()
                    }
                }
            })
        }
        card.addView(guideCard)

        card.addView(TextView(this).apply {
            text = "Вставь ключ (или несколько — по одному на строку):"
            textSize = 12f
            setTextColor(pal.onSurfaceVariant)
            setPadding(dp(2), 0, dp(2), dp(6))
        })

        val input = EditText(this).apply {
            hint = keyHint
            setTextColor(pal.onSurface)
            setHintTextColor(pal.onSurfaceVariant)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(13), dp(10), dp(13), dp(10))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        card.addView(input)

        var dialog: AlertDialog? = null
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(makePill("Из буфера", pal.surfaceContainerHigh, pal.onSurface).apply {
            textSize = 12.5f
            setPadding(dp(11), dp(9), dp(11), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                val clipTxt = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(this@ApiKeysActivity)?.toString().orEmpty()
                if (clipTxt.isNotBlank()) {
                    val cur = input.text.toString()
                    val merged = if (cur.isBlank()) clipTxt else "$cur\n$clipTxt"
                    input.setText(merged)
                    input.setSelection(merged.length)
                } else {
                    Toast.makeText(this@ApiKeysActivity, "Буфер обмена пуст", Toast.LENGTH_SHORT).show()
                }
            }
        })
        btnRow.addView(makePill("Отмена", pal.surfaceContainerHigh, pal.onSurfaceVariant).apply {
            textSize = 12.5f
            setPadding(dp(11), dp(9), dp(11), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener { dialog?.dismiss() }
        })
        btnRow.addView(makePill("Добавить", pal.primary, pal.onPrimary).apply {
            textSize = 12.5f
            setPadding(dp(12), dp(9), dp(12), dp(9))
            setOnClickListener {
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) return@setOnClickListener
                dialog?.dismiss()
                if (sp != null) {
                    val extracted = sp.extractKeysFromText(raw)
                    val toAdd = extracted.ifEmpty {
                        raw.lines().map { it.trim() }.filter { it.length >= 10 }
                    }
                    addSearchKeysAndValidate(toAdd, sp, sourceLabel = "Добавлено вручную")
                } else {
                    val extracted = selectedProvider.extractKeysFromText(raw)
                    val toAdd = if (extracted.isNotEmpty()) {
                        extracted
                    } else {
                        raw.lines().map { it.trim() }.filter { it.length >= if (selectedProvider == AiProvider.CUSTOM) 4 else 16 }
                    }
                    addKeysAndValidate(toAdd, sourceLabel = "Добавлено вручную")
                }
            }
        })
        card.addView(btnRow)
        scrollWrap.addView(card)

        dialog = AlertDialog.Builder(this).setView(scrollWrap).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun applyCollapseState(animate: Boolean) {
        keysListContainer.visibility = if (isListExpanded) View.VISIBLE else View.GONE
        val targetRot = if (isListExpanded) 0f else -90f
        if (animate) {
            collapseChevronTv.animate().rotation(targetRot).setDuration(180L).start()
        } else {
            collapseChevronTv.rotation = targetRot
        }
    }

    private fun switchModeTab(toSearch: Boolean) {
        if (isSearchTab == toSearch) return
        val dir = if (toSearch) 1f else -1f
        isSearchTab = toSearch
        modeSwitchGroup?.selectById(if (toSearch) "search" else "ai", animate = true, notify = false)
        val box = contentRef
        if (box != null) {
            box.animate().cancel()
            box.animate()
                .alpha(0f)
                .translationX(-dir * dp(22).toFloat())
                .setDuration(95L)
                .withEndAction {
                    updateAutoButtonState()
                    refreshUi()
                    box.translationX = dir * dp(24).toFloat()
                    box.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .setDuration(210L)
                        .setInterpolator(android.view.animation.DecelerateInterpolator(1.7f))
                        .start()
                }
                .start()
        } else {
            updateAutoButtonState()
            refreshUi()
        }
    }

    private fun refreshModeSwitchUi() {
        val searchCnt = prefs.getAllSearchKeysCount()
        modeSwitchGroup?.updateItemLabel("search", if (searchCnt > 0) "Поиск ($searchCnt)" else "Поиск")
        modeSwitchGroup?.selectById(if (isSearchTab) "search" else "ai", animate = false, notify = false)
    }

    private fun refreshStatsCardUi() {
        val card = statsCardRef ?: return
        val listBox = statsListContainer ?: return
        if (isSearchTab) {
            card.visibility = View.GONE
            return
        }
        card.visibility = View.VISIBLE
        val entries = ProviderStatsStore.getSnapshot()
        val modelEntries = ProviderStatsStore.getModelSnapshot()
        val topRouter = FastChatRouter.resolveEffectiveTopRouter(prefs)
        listBox.removeAllViews()

        if (prefs.smartRouterEnabled && (topRouter != null || prefs.routerSelectionMode == "manual")) {
            statsRouterInfoTv?.visibility = View.VISIBLE
            statsRouterInfoTv?.text = "⚡ Активный роутер: ${FastChatRouter.describeCurrentRouter(prefs)}"
        } else {
            statsRouterInfoTv?.visibility = View.GONE
        }

        if (entries.isEmpty() && modelEntries.isEmpty()) {
            statsSummaryTv?.text = "Пока нет данных — статистика копится во время чата, роутинга и работы агента"
            statsResetBtn?.visibility = View.GONE
            statsTabGroup?.visibility = View.GONE
            listBox.visibility = View.GONE
            return
        }
        val totalOk = entries.sumOf { it.successCount }
        val totalErr = entries.sumOf { it.errorCount }
        val totalFb = entries.sumOf { it.fallbackCount }
        val totalRouter = entries.sumOf { it.routerCalls }
        statsSummaryTv?.text = buildString {
            append("Ответов: $totalOk")
            if (totalErr > 0) append(" • ошибок: $totalErr")
            if (totalFb > 0) append(" • фолбэков: $totalFb")
            if (totalRouter > 0) append(" • роутер: $totalRouter")
        }
        statsResetBtn?.visibility = View.VISIBLE
        statsTabGroup?.visibility = if (modelEntries.isNotEmpty()) View.VISIBLE else View.GONE
        statsTabGroup?.updateItemLabel("models", "Модели (${modelEntries.size})")
        listBox.visibility = View.VISIBLE

        val density = resources.displayMetrics.density
        fun latencyColors(ms: Long): Pair<Int, Int> = when {
            ms in 1L..1600L -> Color.parseColor("#B5F1CC") to Color.parseColor("#0F3822")
            ms in 1601L..4200L -> Color.parseColor("#FFE4A3") to Color.parseColor("#4D3400")
            ms > 4200L -> pal.secondaryContainer to pal.onSecondaryContainer
            else -> pal.surfaceContainer to pal.onSurfaceVariant
        }

        if (statsShowModels && modelEntries.isNotEmpty()) {
            val shown = modelEntries.take(10)
            shown.forEachIndexed { idx, ms ->
                val isRouterTop = topRouter != null &&
                    topRouter.provider.id == ms.providerId &&
                    topRouter.customEndpoint?.id.orEmpty() == ms.customEndpointId &&
                    topRouter.model.equals(ms.model, ignoreCase = true)
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = Md3eStyle.segmentedDrawable(
                        bgColor = pal.surfaceContainerHigh,
                        index = idx,
                        count = shown.size,
                        density = density,
                        outerDp = 16f,
                        innerDp = 5f,
                        strokeColor = if (isRouterTop) pal.primary else null
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = if (idx < shown.lastIndex) dp(3) else 0 }
                }
                val leftCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                }
                val prefix = if (isRouterTop) "⚡ " else ""
                leftCol.addView(TextView(this).apply {
                    text = "$prefix${ms.providerLabel} • ${ms.model}"
                    textSize = 12.8f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(if (isRouterTop) pal.primary else pal.onSurface)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                })
                val metaTxt = buildString {
                    append("✓ ${ms.successCount}")
                    if (ms.errorCount > 0) append(" • ✕ ${ms.errorCount}")
                    if (ms.totalCalls >= 2) append(" (${ms.successRatePct}%)")
                    if (ms.charsPerSec > 0) append(" • ${ms.charsPerSec} зн/с")
                    if (ms.minTtftMs > 0L) append(" • min ${ProviderStatsStore.formatLatency(ms.minTtftMs)}")
                    if (ms.routerCalls > 0) append(" • ⚡${ms.routerCalls}")
                }
                leftCol.addView(TextView(this).apply {
                    text = metaTxt
                    textSize = 11.2f
                    setTextColor(pal.onSurfaceVariant)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                })
                row.addView(leftCol)

                val ttft = ms.ewmaTtftMs
                val (latBg, latFg) = latencyColors(ttft)
                row.addView(TextView(this).apply {
                    text = ProviderStatsStore.formatLatency(ttft)
                    textSize = 11.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(latFg)
                    setPadding(dp(9), dp(4), dp(9), dp(4))
                    background = GradientDrawable().apply {
                        setColor(latBg)
                        cornerRadius = dp(12).toFloat()
                    }
                })
                listBox.addView(row)
            }
            return
        }

        val shown = entries.take(8)
        shown.forEachIndexed { idx, st ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = Md3eStyle.segmentedDrawable(
                    bgColor = pal.surfaceContainerHigh,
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
            val leftCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            val titleTxt = if (st.lastModel.isNotBlank()) "${st.providerName} • ${st.lastModel}" else st.providerName
            leftCol.addView(TextView(this).apply {
                text = titleTxt
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onSurface)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            val metaTxt = buildString {
                append("✓ ${st.successCount}")
                if (st.errorCount > 0) append(" • ✕ ${st.errorCount}")
                if (st.totalCalls >= 2) append(" (${st.successRatePct}%)")
                if (st.charsPerSec > 0) append(" • ${st.charsPerSec} зн/с")
                if (st.avgLatencyMs > 0L && st.avgTtftMs > 0L && st.avgLatencyMs > st.avgTtftMs + 250L) {
                    append(" • отв ${ProviderStatsStore.formatLatency(st.avgLatencyMs)}")
                }
                if (st.fallbackCount > 0) append(" • ↻ ${st.fallbackCount}")
                if (st.routerCalls > 0) append(" • ⚡${st.routerCalls}")
            }
            leftCol.addView(TextView(this).apply {
                text = metaTxt
                textSize = 11.2f
                setTextColor(pal.onSurfaceVariant)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(leftCol)

            val showMs = st.avgTtftMs
            val (latBg, latFg) = latencyColors(showMs)
            row.addView(TextView(this).apply {
                text = ProviderStatsStore.formatLatency(showMs)
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(latFg)
                setPadding(dp(9), dp(4), dp(9), dp(4))
                background = GradientDrawable().apply {
                    setColor(latBg)
                    cornerRadius = dp(12).toFloat()
                }
            })
            listBox.addView(row)
        }
    }

    private fun refreshUi() {
        refreshModeSwitchUi()
        refreshProviderTabsUi()
        refreshStatsCardUi()

        if (isSearchTab) {
            val sp = selectedSearchProvider
            searchGuideTitleTv?.text = "Как получить ключ ${sp.displayName}"
            searchGuideBadgeTv?.text = sp.limitBadge
            searchGuideStepsTv?.text = sp.guideSteps.joinToString("\n")
            providerCardTitleTv?.text = "Поисковый API"
            actionsCardTitleTv?.text = "Подключение ${sp.shortName}"

            val keys = prefs.getSearchProviderKeysList(sp)
            val totalSearch = prefs.getAllSearchKeysCount()
            topSubtitleTv.text = when {
                totalSearch == 0 -> "Ключи поиска не заданы • работает встроенный поиск"
                keys.isEmpty() -> "Для ${sp.shortName} пока нет ключей • всего поисковых: $totalSearch"
                else -> "${sp.shortName}: ${keys.size} • всего поисковых: $totalSearch • фолбэк на встроенный"
            }

            collapseTitleTv.text = "Сохранённые ключи (${keys.size})"
            val validCnt = keys.count {
                val st = validationCache[searchCacheKey(sp, it)]?.status
                st == KeyCheckStatus.VALID || st == KeyCheckStatus.RATE_LIMITED
            }
            val invalidCnt = keys.count { validationCache[searchCacheKey(sp, it)]?.status == KeyCheckStatus.INVALID }
            collapseSummaryTv.text = when {
                keys.isEmpty() -> "Пока пусто — добавь ключ выше (или оставь встроенный поиск)"
                validCnt > 0 || invalidCnt > 0 -> "Рабочих: $validCnt • невалидных: $invalidCnt • тап для сворачивания"
                else -> if (isListExpanded) "Нажми, чтобы свернуть список" else "Список свёрнут — нажми, чтобы раскрыть"
            }

            if (invalidCnt > 0) {
                purgeInvalidBtn.text = "Удалить невалидные ($invalidCnt)"
                purgeInvalidBtn.visibility = View.VISIBLE
            } else {
                purgeInvalidBtn.visibility = View.GONE
            }

            keysListContainer.removeAllViews()
            if (keys.isEmpty()) {
                keysListContainer.addView(TextView(this).apply {
                    text = "Нет сохранённых ключей ${sp.shortName}."
                    textSize = 13.5f
                    setTextColor(pal.onSurfaceVariant)
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(14), dp(12), dp(8))
                })
            } else {
                val density = resources.displayMetrics.density
                keys.forEachIndexed { idx, key ->
                    keysListContainer.addView(
                        buildKeyRow(
                            index = idx + 1,
                            totalCount = keys.size,
                            key = key,
                            density = density,
                            res = validationCache[searchCacheKey(sp, key)],
                            onCheck = { validateSingleSearchKey(key, sp) }
                        )
                    )
                }
            }
            applyCollapseState(animate = false)
            return
        }

        providerCardTitleTv?.text = "API-провайдер"
        actionsCardTitleTv?.text = "Добавление и проверка"

        if (selectedProvider == AiProvider.CUSTOM) {
            val eps = prefs.getCustomEndpoints()
            topSubtitleTv.text = if (eps.isEmpty()) {
                "Нет сохранённых шлюзов • нажми «+ Добавить»"
            } else {
                "Слотов: ${eps.size} • активный: ${prefs.getActiveCustomEndpoint()?.name ?: "—"}"
            }
            return
        }
        val keys = prefs.getProviderKeysList(selectedProvider)
        topSubtitleTv.text = when (keys.size) {
            0 -> "Ключи не добавлены • добавь вручную или через авторежим"
            1 -> "1 ключ • добавь ещё для ротации при 429"
            else -> "${keys.size} ключей • автоматическая ротация при 429/503"
        }

        collapseTitleTv.text = "Сохранённые ключи (${keys.size})"
        val validCnt = keys.count {
            val st = validationCache[cacheKey(selectedProvider, it)]?.status
            st == KeyCheckStatus.VALID || st == KeyCheckStatus.RATE_LIMITED
        }
        val invalidCnt = keys.count { validationCache[cacheKey(selectedProvider, it)]?.status == KeyCheckStatus.INVALID }
        collapseSummaryTv.text = when {
            keys.isEmpty() -> "Пока пусто — добавь первый ключ выше"
            validCnt > 0 || invalidCnt > 0 -> "Рабочих: $validCnt • невалидных: $invalidCnt • тап для сворачивания"
            else -> if (isListExpanded) "Нажми, чтобы свернуть список" else "Список свёрнут — нажми, чтобы раскрыть"
        }

        if (invalidCnt > 0) {
            purgeInvalidBtn.text = "Удалить невалидные ($invalidCnt)"
            purgeInvalidBtn.visibility = View.VISIBLE
        } else {
            purgeInvalidBtn.visibility = View.GONE
        }

        keysListContainer.removeAllViews()
        if (keys.isEmpty()) {
            keysListContainer.addView(TextView(this).apply {
                text = "Нет сохранённых ключей ${selectedProvider.shortName}."
                textSize = 13.5f
                setTextColor(pal.onSurfaceVariant)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(14), dp(12), dp(8))
            })
        } else {
            val density = resources.displayMetrics.density
            keys.forEachIndexed { idx, key ->
                keysListContainer.addView(
                    buildKeyRow(
                        index = idx + 1,
                        totalCount = keys.size,
                        key = key,
                        density = density,
                        res = validationCache[cacheKey(selectedProvider, key)],
                        onCheck = { validateSingleKey(key) }
                    )
                )
            }
        }
        applyCollapseState(animate = false)
    }

    private fun buildKeyRow(
        index: Int,
        totalCount: Int,
        key: String,
        density: Float,
        res: KeyValidationResult?,
        onCheck: () -> Unit
    ): LinearLayout {
        val status = res?.status ?: KeyCheckStatus.UNKNOWN

        val (badgeBg, badgeFg) = when (status) {
            KeyCheckStatus.VALID -> Color.parseColor("#B5F1CC") to Color.parseColor("#0F3822")
            KeyCheckStatus.RATE_LIMITED -> Color.parseColor("#FFE4A3") to Color.parseColor("#4D3400")
            KeyCheckStatus.GEO_BLOCKED -> Color.parseColor("#FFD8B8") to Color.parseColor("#542800")
            KeyCheckStatus.INVALID -> Color.parseColor("#F2B8B5") to Color.parseColor("#601410")
            KeyCheckStatus.CHECKING -> pal.secondaryContainer to pal.onSecondaryContainer
            else -> pal.surfaceContainer to pal.onSurfaceVariant
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(11), dp(10), dp(11))
            background = Md3eStyle.segmentedDrawable(
                bgColor = pal.surfaceContainerHigh,
                index = index - 1,
                count = totalCount,
                density = density,
                outerDp = 18f,
                innerDp = 5f,
                strokeColor = if (status == KeyCheckStatus.INVALID) Color.parseColor("#F2B8B5") else null
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = if (index < totalCount) dp(3) else 0 }
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }

        val keyTv = TextView(this).apply {
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            text = GeminiKeyValidator.formatBlurredKey(key, pal.onSurface, density)
            textSize = 13.5f
            typeface = Typeface.MONOSPACE
            setTextColor(pal.onSurface)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        infoCol.addView(keyTv)

        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        metaRow.addView(TextView(this).apply {
            text = "#$index"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurfaceVariant)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
        })
        metaRow.addView(TextView(this).apply {
            text = status.badgeText
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(badgeFg)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply {
                setColor(badgeBg)
                cornerRadius = dp(10).toFloat()
            }
        })
        infoCol.addView(metaRow)

        val detailStr = res?.detail.orEmpty()
        if (detailStr.isNotBlank()) {
            infoCol.addView(TextView(this).apply {
                text = detailStr
                textSize = 11.5f
                setTextColor(pal.onSurfaceVariant)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, 0)
            })
        }

        row.clipChildren = false
        row.clipToPadding = false
        val checkBtn = Md3eCircleIconButton(
            this, pal, Md3eIcon.REFRESH, sizeDp = 34, bgColor = pal.secondaryContainer, iconColor = pal.onSecondaryContainer
        ).apply {
            isSpinning = (status == KeyCheckStatus.CHECKING)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(6) }
            onButtonClick = { onCheck() }
        }

        val delBtn = Md3eCircleIconButton(
            this, pal, Md3eIcon.DELETE, sizeDp = 34, bgColor = pal.surfaceContainer, iconColor = pal.onSurfaceVariant
        ).apply {
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            onButtonClick = { deleteKey(key) }
        }

        row.addView(infoCol)
        row.addView(checkBtn)
        row.addView(delBtn)
        return row
    }

    private fun makeCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainer)
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
    }

    private fun makePill(label: String, bgColor: Int, fgColor: Int): TextView {
        return TextView(this).apply {
            text = label
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(fgColor)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(22).toFloat()
            }
            applySpringTouch(this)
        }
    }

    private fun applySpringTouch(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(85).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f)
                    .setInterpolator(OvershootInterpolator(2.1f))
                    .setDuration(210).start()
            }
            false
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun refreshProviderTabsUi() {
        val group = providerGroup ?: return

        if (isSearchTab) {
            val segItems = SearchProvider.values().map { sp ->
                val isActive = sp == prefs.activeSearchProvider
                val cnt = prefs.getSearchProviderKeysList(sp).size
                val label = buildString {
                    if (isActive) append("● ")
                    append(sp.shortName)
                    if (cnt > 0) append(" ($cnt)")
                }
                Md3eConnectedGroup.SegmentItem("s:${sp.id}", label, mutedText = cnt == 0)
            }
            val expectedIds = segItems.map { it.id }
            val selKey = "s:${selectedSearchProvider.id}"
            if (group.currentIds() != expectedIds) {
                group.setItems(segItems, initialSelectedId = selKey)
                group.onItemSelected = { id, _ ->
                    val sp = SearchProvider.fromId(id.removePrefix("s:"))
                    if (selectedSearchProvider != sp) {
                        selectedSearchProvider = sp
                        updateAutoButtonState()
                        refreshUi()
                    }
                }
            } else {
                segItems.forEach { group.updateItemLabel(it.id, it.label, it.mutedText) }
                group.selectById(selKey, animate = true, notify = false)
            }

            searchGuideCardRef?.visibility = View.VISIBLE
            customEndpointsCard?.visibility = View.GONE
            actionsCardRef?.visibility = View.VISIBLE
            listCardRef?.visibility = View.VISIBLE
            val actBtn = makeActiveProvBtn
            if (actBtn != null) {
                val isAct = selectedSearchProvider == prefs.activeSearchProvider
                actBtn.text = if (isAct) "Основной ✓" else "Сделать основным"
                actBtn.isEnabled = !isAct
                actBtn.alpha = if (isAct) 0.65f else 1f
            }
            return
        }

        val segItems = AiProvider.values().map { prov ->
            val isActive = prov == prefs.activeProvider
            val cnt = if (prov == AiProvider.CUSTOM) prefs.getCustomEndpoints().count { it.isReady() } else prefs.getProviderKeysList(prov).size
            val label = buildString {
                if (isActive) append("● ")
                append(prov.shortName)
                if (cnt > 0) append(" ($cnt)")
            }
            Md3eConnectedGroup.SegmentItem("a:${prov.id}", label, mutedText = cnt == 0)
        }
        val expectedIds = segItems.map { it.id }
        val selKey = "a:${selectedProvider.id}"
        if (group.currentIds() != expectedIds) {
            group.setItems(segItems, initialSelectedId = selKey)
            group.onItemSelected = { id, _ ->
                val prov = AiProvider.fromId(id.removePrefix("a:"))
                if (selectedProvider != prov) {
                    selectedProvider = prov
                    updateAutoButtonState()
                    refreshUi()
                }
            }
        } else {
            segItems.forEach { group.updateItemLabel(it.id, it.label, it.mutedText) }
            group.selectById(selKey, animate = true, notify = false)
        }

        val isCustom = selectedProvider == AiProvider.CUSTOM
        searchGuideCardRef?.visibility = View.GONE
        customEndpointsCard?.visibility = if (isCustom) View.VISIBLE else View.GONE
        actionsCardRef?.visibility = if (isCustom) View.GONE else View.VISIBLE
        listCardRef?.visibility = if (isCustom) View.GONE else View.VISIBLE
        if (isCustom) refreshCustomEndpointsUi()
        val actBtn = makeActiveProvBtn
        if (actBtn != null) {
            val isAct = selectedProvider == prefs.activeProvider
            actBtn.text = if (isAct) "Основной ✓" else "Сделать основным"
            actBtn.isEnabled = !isAct
            actBtn.alpha = if (isAct) 0.65f else 1f
        }
    }

    private fun refreshCustomEndpointsUi() {
        val listBox = customEndpointsList ?: return
        listBox.removeAllViews()
        val eps = prefs.getCustomEndpoints()
        val activeId = prefs.getActiveCustomEndpoint()?.id
        customEndpointsSubtitleTv?.text = if (eps.isEmpty()) {
            "Добавь один или несколько шлюзов (UnoRouter, AnyAPI, Kilo и др.)"
        } else {
            "Слотов: ${eps.size} • активный участвует основным, отмеченные «Авто» — резервом"
        }
        if (eps.isEmpty()) {
            listBox.addView(TextView(this).apply {
                text = "Пока нет кастомных API. Нажми «+ Добавить» сверху."
                textSize = 13.5f
                setTextColor(pal.onSurfaceVariant)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(14), dp(12), dp(8))
            })
            return
        }
        val density = resources.displayMetrics.density
        eps.forEachIndexed { epIdx, ep ->
            val isAct = ep.id == activeId
            val cKey = "custom_ep|${ep.id}"
            val res = validationCache[cKey]
            val status = res?.status ?: KeyCheckStatus.UNKNOWN
            val (badgeBg, badgeFg) = when (status) {
                KeyCheckStatus.VALID -> Color.parseColor("#B5F1CC") to Color.parseColor("#0F3822")
                KeyCheckStatus.RATE_LIMITED -> Color.parseColor("#FFE4A3") to Color.parseColor("#4D3400")
                KeyCheckStatus.GEO_BLOCKED -> Color.parseColor("#FFD8B8") to Color.parseColor("#542800")
                KeyCheckStatus.INVALID -> Color.parseColor("#F2B8B5") to Color.parseColor("#601410")
                KeyCheckStatus.CHECKING -> pal.secondaryContainer to pal.onSecondaryContainer
                else -> pal.surfaceContainer to pal.onSurfaceVariant
            }

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(13), dp(11), dp(11), dp(11))
                background = Md3eStyle.segmentedDrawable(
                    bgColor = pal.surfaceContainerHigh,
                    index = epIdx,
                    count = eps.size,
                    density = density,
                    outerDp = 18f,
                    innerDp = 5f,
                    strokeColor = if (isAct) pal.primary else null
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = if (epIdx < eps.lastIndex) dp(3) else 0 }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            titleCol.addView(TextView(this).apply {
                text = if (isAct) "● ${ep.name}" else ep.name
                textSize = 14.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(if (isAct) pal.primary else pal.onSurface)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            titleCol.addView(TextView(this).apply {
                text = ep.normalizedBaseUrl().ifEmpty { "Base URL не задан" }
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(pal.onSurfaceVariant)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            if (ep.apiKey.isNotBlank()) {
                titleCol.addView(TextView(this).apply {
                    setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    text = GeminiKeyValidator.formatBlurredKey(ep.apiKey, pal.onSurfaceVariant, density)
                    textSize = 11.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(pal.onSurfaceVariant)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(0, dp(2), 0, 0)
                })
            }
            topRow.addView(titleCol)

            topRow.clipChildren = false
            topRow.clipToPadding = false
            val checkBtn = Md3eCircleIconButton(
                this, pal, Md3eIcon.REFRESH, sizeDp = 32, bgColor = pal.secondaryContainer, iconColor = pal.onSecondaryContainer
            ).apply {
                isSpinning = (status == KeyCheckStatus.CHECKING)
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(5) }
                onButtonClick = { validateCustomEndpointRow(ep) }
            }
            val editBtn = Md3eCircleIconButton(
                this, pal, Md3eIcon.EDIT, sizeDp = 32, bgColor = pal.surfaceContainer, iconColor = pal.onSurfaceVariant
            ).apply {
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(5) }
                onButtonClick = { showCustomEndpointDialog(ep) }
            }
            val delBtn = Md3eCircleIconButton(
                this, pal, Md3eIcon.DELETE, sizeDp = 32, bgColor = pal.surfaceContainer, iconColor = pal.onSurfaceVariant
            ).apply {
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
                onButtonClick = {
                    prefs.deleteCustomEndpoint(ep.id)
                    validationCache.remove(cKey)
                    refreshUi()
                    Toast.makeText(this@ApiKeysActivity, "Слот «${ep.name}» удалён", Toast.LENGTH_SHORT).show()
                }
            }
            topRow.addView(checkBtn)
            topRow.addView(editBtn)
            topRow.addView(delBtn)
            card.addView(topRow)

            val chipsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, 0)
            }
            chipsRow.addView(makePill(
                if (isAct) "Выбран ✓" else "Выбрать",
                if (isAct) pal.primary else pal.surfaceContainer,
                if (isAct) pal.onPrimary else pal.onSurface
            ).apply {
                textSize = 11.5f
                setPadding(dp(10), dp(5), dp(10), dp(5))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    prefs.setActiveCustomEndpoint(ep.id)
                    prefs.activeProvider = AiProvider.CUSTOM
                    refreshUi()
                    Toast.makeText(this@ApiKeysActivity, "Активный шлюз: ${ep.name}", Toast.LENGTH_SHORT).show()
                }
            })
            chipsRow.addView(makePill(
                if (ep.enabledInAuto) "Авто ✓" else "Авто ✕",
                if (ep.enabledInAuto) pal.secondaryContainer else pal.surfaceContainer,
                if (ep.enabledInAuto) pal.onSecondaryContainer else pal.onSurfaceVariant
            ).apply {
                textSize = 11.5f
                setPadding(dp(10), dp(5), dp(10), dp(5))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    prefs.upsertCustomEndpoint(ep.copy(enabledInAuto = !ep.enabledInAuto))
                    refreshUi()
                }
            })
            if (status != KeyCheckStatus.UNKNOWN) {
                chipsRow.addView(TextView(this).apply {
                    text = status.badgeText
                    textSize = 11f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(badgeFg)
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                    background = GradientDrawable().apply {
                        setColor(badgeBg)
                        cornerRadius = dp(10).toFloat()
                    }
                })
            }
            card.addView(chipsRow)

            val detailStr = res?.detail.orEmpty()
            if (detailStr.isNotBlank()) {
                card.addView(TextView(this).apply {
                    text = detailStr
                    textSize = 11.5f
                    setTextColor(pal.onSurfaceVariant)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(5), 0, 0)
                })
            }
            listBox.addView(card)
        }
    }

    private fun validateCustomEndpointRow(ep: CustomEndpoint) {
        val cKey = "custom_ep|${ep.id}"
        validationCache[cKey] = KeyValidationResult(ep.apiKey, KeyCheckStatus.CHECKING, "Запрос к ${ep.name}...")
        refreshCustomEndpointsUi()
        lifecycleScope.launch {
            val res = ProviderKeyValidator.validateCustomEndpoint(ep)
            validationCache[cKey] = res
            refreshCustomEndpointsUi()
        }
    }

    private fun showCustomEndpointDialog(existing: CustomEndpoint?) {
        val scrollWrap = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }
        card.addView(TextView(this).apply {
            text = if (existing == null) "Новый OpenAI-совместимый API" else "Редактировать «${existing.name}»"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            setPadding(0, 0, 0, dp(10))
        })

        fun makeInput(hintText: String, initial: String, mono: Boolean = false): EditText {
            return EditText(this).apply {
                hint = hintText
                setText(initial)
                setTextColor(pal.onSurface)
                setHintTextColor(pal.onSurfaceVariant)
                textSize = 13.5f
                if (mono) typeface = Typeface.MONOSPACE
                isSingleLine = true
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = GradientDrawable().apply {
                    setColor(pal.surfaceContainerHigh)
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), pal.outlineVariant)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
        }

        fun addLbl(t: String) {
            card.addView(TextView(this).apply {
                text = t
                textSize = 12f
                setTextColor(pal.onSurfaceVariant)
                setPadding(dp(2), 0, dp(2), dp(4))
            })
        }

        addLbl("Название (например, UnoRouter, AnyAPI, Kilo):")
        val nameIn = makeInput("UnoRouter", existing?.name.orEmpty(), mono = false)
        card.addView(nameIn)

        addLbl("Base URL:")
        val urlIn = makeInput("https://api.unorouter.com/v1", existing?.baseUrl.orEmpty(), mono = true)
        card.addView(urlIn)

        addLbl("API-ключ (для бесплатных шлюзов без ключа — любую заглушку от 4 симв.):")
        val keyIn = makeInput("sk-... или free-key", existing?.apiKey.orEmpty(), mono = true)
        card.addView(keyIn)

        var dialog: AlertDialog? = null
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(4), 0, 0)
        }
        btnRow.addView(makePill("Ключ из буфера", pal.surfaceContainerHigh, pal.onSurface).apply {
            textSize = 12f
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                val clipTxt = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(this@ApiKeysActivity)?.toString()?.trim().orEmpty()
                if (clipTxt.isNotBlank()) {
                    if (clipTxt.startsWith("http://", ignoreCase = true) || clipTxt.startsWith("https://", ignoreCase = true)) {
                        urlIn.setText(clipTxt)
                    } else {
                        keyIn.setText(clipTxt)
                    }
                } else {
                    Toast.makeText(this@ApiKeysActivity, "Буфер обмена пуст", Toast.LENGTH_SHORT).show()
                }
            }
        })
        btnRow.addView(makePill("Отмена", pal.surfaceContainerHigh, pal.onSurfaceVariant).apply {
            textSize = 12f
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener { dialog?.dismiss() }
        })
        btnRow.addView(makePill("Сохранить", pal.primary, pal.onPrimary).apply {
            textSize = 12.5f
            setPadding(dp(13), dp(8), dp(13), dp(8))
            setOnClickListener {
                val rawUrl = urlIn.text.toString().trim()
                val normUrl = AiProvider.normalizeCustomBaseUrl(rawUrl)
                val rawKey = keyIn.text.toString().trim()
                if (normUrl.isEmpty()) {
                    Toast.makeText(this@ApiKeysActivity, "Укажи корректный Base URL", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (rawKey.length < 4) {
                    Toast.makeText(this@ApiKeysActivity, "Укажи ключ (минимум 4 символа)", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val finalName = nameIn.text.toString().trim().ifEmpty { CustomEndpoint.deriveNameFromUrl(normUrl) }
                val updated = (existing ?: CustomEndpoint(name = finalName, baseUrl = normUrl, apiKey = rawKey)).copy(
                    name = finalName,
                    baseUrl = normUrl,
                    apiKey = rawKey
                )
                prefs.upsertCustomEndpoint(updated, makeActive = (existing == null))
                dialog?.dismiss()
                refreshUi()
                validateCustomEndpointRow(updated)
            }
        })
        card.addView(btnRow)
        scrollWrap.addView(card)

        dialog = AlertDialog.Builder(this).setView(scrollWrap).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }
}
