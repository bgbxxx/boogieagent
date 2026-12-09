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
    private var isListExpanded: Boolean = true
    private var isCheckingAll: Boolean = false
    private var pendingClipboardCheckFromIntent: Boolean = false
    private var selectedProvider: AiProvider = AiProvider.GEMINI
    private var providerChipsRow: LinearLayout? = null
    private var makeActiveProvBtn: TextView? = null
    private var customUrlCard: LinearLayout? = null
    private var customUrlInput: EditText? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        pal = DynamicTheme.getPalette(this)
        window.statusBarColor = pal.bgSurface
        window.navigationBarColor = pal.bgSurface
        prefs = PrefsManager(this)
        selectedProvider = AiProvider.fromId(intent?.getStringExtra(EXTRA_PROVIDER_ID) ?: prefs.activeProviderId)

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
            setPadding(0, dp(2), 0, dp(14))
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

        // Прокручиваемое содержимое
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(24))
        }

        // Карточка действий (автополучение + ручное добавление + проверка)
        val actionsCard = makeCard()
        actionsCard.addView(TextView(this).apply {
            text = "Добавление и проверка"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            setPadding(0, 0, 0, dp(8))
        })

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
        provTopRow.addView(TextView(this).apply {
            text = "API-провайдер"
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        makeActiveProvBtn = makePill("Сделать основным", pal.secondaryContainer, pal.onSecondaryContainer).apply {
            textSize = 12f
            setPadding(dp(11), dp(6), dp(11), dp(6))
            setOnClickListener {
                prefs.activeProvider = selectedProvider
                refreshProviderTabsUi()
                Toast.makeText(this@ApiKeysActivity, "Основной провайдер: ${selectedProvider.displayName}", Toast.LENGTH_SHORT).show()
            }
        }
        provTopRow.addView(makeActiveProvBtn)
        providerCard.addView(provTopRow)

        val provScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        providerChipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        provScroll.addView(providerChipsRow)
        providerCard.addView(provScroll)
        content.addView(providerCard, 0)

        val urlCard = makeCard().apply {
            visibility = if (selectedProvider == AiProvider.CUSTOM) View.VISIBLE else View.GONE
        }
        urlCard.addView(TextView(this).apply {
            text = "Base URL (OpenAI-совместимый API)"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            setPadding(0, 0, 0, dp(6))
        })
        val urlInput = EditText(this).apply {
            hint = "https://api.example.com/v1"
            setText(prefs.customProviderBaseUrl)
            setTextColor(pal.onSurface)
            setHintTextColor(pal.onSurfaceVariant)
            textSize = 13.5f
            typeface = Typeface.MONOSPACE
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
            ).apply { bottomMargin = dp(8) }
        }
        urlCard.addView(urlInput)
        urlCard.addView(makePill("Сохранить Base URL", pal.primary, pal.onPrimary).apply {
            gravity = Gravity.END
            textSize = 12.5f
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener {
                val cleaned = urlInput.text.toString().trim()
                prefs.customProviderBaseUrl = cleaned
                val eff = AiProvider.CUSTOM.effectiveBaseUrl(prefs)
                Toast.makeText(
                    this@ApiKeysActivity,
                    if (eff.isNotEmpty()) "Сохранён URL: $eff" else "Base URL очищен",
                    Toast.LENGTH_SHORT
                ).show()
            }
        })
        customUrlCard = urlCard
        customUrlInput = urlInput
        content.addView(urlCard, 1)

        // Карточка сворачиваемого списка ключей
        val listCard = makeCard()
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

        scroll.addView(content)
        root.addView(scroll)
        setContentView(root)

        lifecycleScope.launch {
            AgentState.status.collect { updateAutoButtonState() }
        }

        handleIncomingIntent(intent)
        refreshUi()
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
            if (pendingClipboardCheckFromIntent || AgentState.awaitingClipboardKey) {
                pendingClipboardCheckFromIntent = false
                tryImportFromClipboard()
            }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val captured = intent.getStringExtra(EXTRA_CAPTURED_KEY)?.trim().orEmpty()
        if (captured.isNotEmpty()) {
            intent.removeExtra(EXTRA_CAPTURED_KEY)
            AgentState.pendingCapturedKey = captured
            consumePendingCapturedKey()
        }
        if (intent.getBooleanExtra(EXTRA_READ_CLIPBOARD, false)) {
            intent.removeExtra(EXTRA_READ_CLIPBOARD)
            pendingClipboardCheckFromIntent = true
        }
    }

    private fun consumePendingCapturedKey() {
        val captured = AgentState.pendingCapturedKey.trim()
        if (captured.isEmpty()) return
        AgentState.pendingCapturedKey = ""
        AgentState.awaitingClipboardKey = false
        AgentState.isKeyProvisioningActive = false
        if (AgentState.status.value == Status.PROVISIONING_KEY || AgentState.status.value == Status.PAUSED) {
            AgentState.setStatus(Status.IDLE, "Готов к работе")
        }
        addKeysAndValidate(listOf(captured), sourceLabel = "Автополучение")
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
        if (AgentState.isKeyProvisioningActive || AgentState.status.value == Status.PROVISIONING_KEY) {
            AgentAccessibilityService.instance?.stopKeyProvisioning()
            AgentState.awaitingClipboardKey = false
            Toast.makeText(this, "Автополучение остановлено", Toast.LENGTH_SHORT).show()
            updateAutoButtonState()
            return
        }

        if (selectedProvider != AiProvider.GEMINI) {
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
            // Полуавтомат без Accessibility: открываем AI Studio в браузере и перехватываем буфер при возврате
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
        if (selectedProvider != AiProvider.GEMINI) {
            autoBtn.text = "Открыть ${selectedProvider.displayName} (Автоподхват)"
            autoBtn.setTextColor(pal.onPrimary)
            (autoBtn.background as? GradientDrawable)?.setColor(pal.primary)
            autoHintTv.text = "Откроет страницу ключей ${selectedProvider.shortName} в браузере — скопируй ключ (${selectedProvider.keyHint}) и вернись в Niobi."
            return
        }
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
        val current = prefs.getProviderKeysList(selectedProvider).toMutableList()
        val added = mutableListOf<String>()
        for (raw in candidates) {
            val clean = raw.trim()
            if (clean.length >= 16 && clean !in current) {
                current.add(clean)
                added.add(clean)
            }
        }
        if (added.isEmpty()) {
            Toast.makeText(this, "Новых уникальных ключей не найдено", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.setProviderKeysRaw(selectedProvider, current.joinToString("\n"))
        isListExpanded = true
        refreshUi()

        val msg = if (added.size == 1) {
            "$sourceLabel: добавлен ${GeminiKeyValidator.maskShort(added.first())}"
        } else {
            "$sourceLabel: добавлено ключей — ${added.size}"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

        added.forEach { validateSingleKey(it) }
    }

    private fun validateSingleKey(key: String) {
        validationCache[key] = KeyValidationResult(key, KeyCheckStatus.CHECKING, "Запрос к ${selectedProvider.shortName} API...")
        refreshUi()
        lifecycleScope.launch {
            val result = ProviderKeyValidator.validateKey(selectedProvider, key, prefs)
            validationCache[key] = result
            refreshUi()
        }
    }

    private fun runCheckAllKeys() {
        val keys = prefs.getProviderKeysList(selectedProvider)
        if (keys.isEmpty()) {
            Toast.makeText(this, "Список ключей пуст", Toast.LENGTH_SHORT).show()
            return
        }
        if (isCheckingAll) return
        isCheckingAll = true
        checkAllBtn.text = "Проверяю..."
        checkAllBtn.alpha = 0.6f
        isListExpanded = true
        keys.forEach { k ->
            validationCache[k] = KeyValidationResult(k, KeyCheckStatus.CHECKING, "Запрос к ${selectedProvider.shortName} API...")
        }
        refreshUi()

        lifecycleScope.launch {
            try {
                val results = ProviderKeyValidator.validateAll(selectedProvider, keys, prefs) { single ->
                    validationCache[single.key] = single
                    refreshUi()
                }
                val validCnt = results.count { it.status == KeyCheckStatus.VALID || it.status == KeyCheckStatus.RATE_LIMITED }
                val invalidCnt = results.count { it.status == KeyCheckStatus.INVALID }
                val geoCnt = results.count { it.status == KeyCheckStatus.GEO_BLOCKED }
                val summary = buildString {
                    append("Рабочих: $validCnt/${results.size}")
                    if (invalidCnt > 0) append(" • невалидных: $invalidCnt")
                    if (geoCnt > 0) append(" • нужен VPN: $geoCnt")
                }
                Toast.makeText(this@ApiKeysActivity, summary, Toast.LENGTH_LONG).show()
            } finally {
                isCheckingAll = false
                checkAllBtn.text = "Проверить все"
                checkAllBtn.alpha = 1f
                refreshUi()
            }
        }
    }

    private fun deleteKey(key: String) {
        val updated = prefs.getProviderKeysList(selectedProvider).filter { it != key }
        prefs.setProviderKeysRaw(selectedProvider, updated.joinToString("\n"))
        validationCache.remove(key)
        refreshUi()
        Toast.makeText(this, "Ключ ${GeminiKeyValidator.maskShort(key)} удалён", Toast.LENGTH_SHORT).show()
    }

    private fun removeAllInvalidKeys() {
        val current = prefs.getProviderKeysList(selectedProvider)
        val invalidSet = current.filter { validationCache[it]?.status == KeyCheckStatus.INVALID }.toSet()
        if (invalidSet.isEmpty()) return
        val kept = current.filter { it !in invalidSet }
        prefs.setProviderKeysRaw(selectedProvider, kept.joinToString("\n"))
        invalidSet.forEach { validationCache.remove(it) }
        refreshUi()
        Toast.makeText(this, "Удалено невалидных ключей: ${invalidSet.size}", Toast.LENGTH_SHORT).show()
    }

    private fun showManualAddDialog() {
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
            text = "Добавить ключ ${selectedProvider.shortName}"
            textSize = 18.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })

        // Компактная карточка с инструкцией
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
            text = "Как получить ключ ${selectedProvider.displayName}:"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            setPadding(0, 0, 0, dp(5))
        })
        guideCard.addView(TextView(this).apply {
            text = selectedProvider.guideSteps.joinToString("\n")
            textSize = 12.2f
            setLineSpacing(dp(2).toFloat(), 1.06f)
            setTextColor(pal.onSurfaceVariant)
        })
        guideCard.addView(makePill("Открыть ${selectedProvider.shortName} ↗", pal.secondaryContainer, pal.onSecondaryContainer).apply {
            gravity = Gravity.CENTER
            textSize = 12.5f
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(9) }
            setOnClickListener {
                try {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(selectedProvider.keysPageUrl)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                } catch (_: Exception) {
                    Toast.makeText(this@ApiKeysActivity, "Не удалось открыть браузер", Toast.LENGTH_SHORT).show()
                }
            }
        })
        card.addView(guideCard)

        card.addView(TextView(this).apply {
            text = "Вставь ключ (или несколько — по одному на строку):"
            textSize = 12f
            setTextColor(pal.onSurfaceVariant)
            setPadding(dp(2), 0, dp(2), dp(6))
        })

        val input = EditText(this).apply {
            hint = selectedProvider.keyHint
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
                val extracted = selectedProvider.extractKeysFromText(raw)
                val toAdd = if (extracted.isNotEmpty()) {
                    extracted
                } else {
                    raw.lines().map { it.trim() }.filter { it.length >= 16 }
                }
                dialog?.dismiss()
                addKeysAndValidate(toAdd, sourceLabel = "Добавлено вручную")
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

    private fun refreshUi() {
        refreshProviderTabsUi()
        val keys = prefs.getProviderKeysList(selectedProvider)
        topSubtitleTv.text = when (keys.size) {
            0 -> "Ключи не добавлены • добавь вручную или через авторежим"
            1 -> "1 ключ • добавь ещё для ротации при 429"
            else -> "${keys.size} ключей • автоматическая ротация при 429/503"
        }

        collapseTitleTv.text = "Сохранённые ключи (${keys.size})"
        val validCnt = keys.count {
            val st = validationCache[it]?.status
            st == KeyCheckStatus.VALID || st == KeyCheckStatus.RATE_LIMITED
        }
        val invalidCnt = keys.count { validationCache[it]?.status == KeyCheckStatus.INVALID }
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
                text = "Нет сохранённых ключей Gemini."
                textSize = 13.5f
                setTextColor(pal.onSurfaceVariant)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(14), dp(12), dp(8))
            })
        } else {
            val density = resources.displayMetrics.density
            keys.forEachIndexed { idx, key ->
                keysListContainer.addView(buildKeyRow(idx + 1, key, density))
            }
        }
        applyCollapseState(animate = false)
    }

    private fun buildKeyRow(index: Int, key: String, density: Float): LinearLayout {
        val res = validationCache[key]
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
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(18).toFloat()
                setStroke(
                    dp(1),
                    if (status == KeyCheckStatus.INVALID) Color.parseColor("#F2B8B5") else pal.outlineVariant
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }

        val keyTv = TextView(this).apply {
            // Software-слой гарантирует корректный рендер BlurMaskFilter на любых GPU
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

        val checkBtn = TextView(this).apply {
            text = "↻"
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.secondaryContainer)
            }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(6) }
            applySpringTouch(this)
            setOnClickListener { validateSingleKey(key) }
        }

        val delBtn = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.surfaceContainer)
            }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            applySpringTouch(this)
            setOnClickListener { deleteKey(key) }
        }
        delBtn.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_delete)
            setColorFilter(pal.onSurfaceVariant)
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
        })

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
        val row = providerChipsRow ?: return
        row.removeAllViews()
        AiProvider.values().forEach { prov ->
            val isSel = prov == selectedProvider
            val isActive = prov == prefs.activeProvider
            val cnt = prefs.getProviderKeysList(prov).size
            val label = buildString {
                if (isActive) append("● ")
                append(prov.shortName)
                if (cnt > 0) append(" ($cnt)")
            }
            val chip = TextView(this).apply {
                text = label
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", if (isSel) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(
                    when {
                        isSel -> pal.onPrimary
                        cnt > 0 -> pal.onSecondaryContainer
                        else -> pal.onSurfaceVariant
                    }
                )
                setPadding(dp(12), dp(7), dp(12), dp(7))
                background = GradientDrawable().apply {
                    setColor(
                        when {
                            isSel -> pal.primary
                            cnt > 0 -> pal.secondaryContainer
                            else -> pal.surfaceContainerHigh
                        }
                    )
                    cornerRadius = dp(16).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                applySpringTouch(this)
                setOnClickListener {
                    if (selectedProvider == prov) return@setOnClickListener
                    selectedProvider = prov
                    updateAutoButtonState()
                    refreshUi()
                }
            }
            row.addView(chip)
        }
        customUrlCard?.visibility = if (selectedProvider == AiProvider.CUSTOM) View.VISIBLE else View.GONE
        customUrlInput?.let { inp ->
            val cur = prefs.customProviderBaseUrl
            if (inp.text.toString().trim() != cur && !inp.hasFocus()) {
                inp.setText(cur)
            }
        }
        val actBtn = makeActiveProvBtn
        if (actBtn != null) {
            val isAct = selectedProvider == prefs.activeProvider
            actBtn.text = if (isAct) "Основной ✓" else "Сделать основным"
            actBtn.isEnabled = !isAct
            actBtn.alpha = if (isAct) 0.65f else 1f
        }
    }
}
