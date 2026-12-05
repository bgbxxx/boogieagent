package com.boogie.agent

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.switchmaterial.SwitchMaterial

class SettingsActivity : AppCompatActivity() {
    private var apiKeysSummaryTv: TextView? = null


    private lateinit var prefs: PrefsManager
    private var pendingExportJson: String = ""
    private var onBackupImported: (() -> Unit)? = null

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null || pendingExportJson.isBlank()) return@registerForActivityResult
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(pendingExportJson.toByteArray(Charsets.UTF_8)) }
            Toast.makeText(this, "Бэкап сохранён", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка экспорта: ${e.message}", Toast.LENGTH_LONG).show()
        } finally {
            pendingExportJson = ""
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val preview = BackupManager.parsePreview(raw).getOrElse { err ->
                Toast.makeText(this, "Некорректный файл: ${err.message}", Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            showImportConfirmDialog(preview)
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка чтения файла: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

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
        supportActionBar?.hide()

        val pal = DynamicTheme.getPalette(this)
        bgSurface = pal.bgSurface
        surfaceContainer = pal.surfaceContainer
        surfaceContainerHigh = pal.surfaceContainerHigh
        primaryColor = pal.primary
        onPrimaryColor = pal.onPrimary
        secondaryContainer = pal.secondaryContainer
        onSecondaryContainer = pal.onSecondaryContainer
        onSurface = pal.onSurface
        onSurfaceVariant = pal.onSurfaceVariant
        outlineVariant = pal.outlineVariant

        window.statusBarColor = bgSurface
        window.navigationBarColor = bgSurface
        prefs = PrefsManager(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgSurface)
            fitsSystemWindows = true
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        // Верхняя панель экрана настроек
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(14))
        }

        val backBtn = TextView(this).apply {
            text = "←"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(surfaceContainerHigh)
                setStroke(dp(1), outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                marginEnd = dp(12)
            }
            applySpringTouch(this)
            setOnClickListener { finish() }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "Настройки"
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
            letterSpacing = -0.02f
        })
        titleCol.addView(TextView(this).apply {
            text = "Niobi • модель, окна, память и бэкап"
            textSize = 12f
            setTextColor(primaryColor)
        })

        var onSaveClick: (() -> Unit)? = null

        val topSaveBtn = createPillButton("Сохранить", primaryColor, onPrimaryColor).apply {
            setOnClickListener { onSaveClick?.invoke() }
        }

        topBar.addView(backBtn)
        topBar.addView(titleCol)
        topBar.addView(topSaveBtn)
        root.addView(topBar)

        // Прокручиваемое тело настроек
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(24))
        }

        fun makeSection(title: String, subtitle: String? = null): LinearLayout {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = GradientDrawable().apply {
                    setColor(surfaceContainer)
                    cornerRadius = dp(24).toFloat()
                    setStroke(dp(1), outlineVariant)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(12)
                }
            }
            card.addView(TextView(this).apply {
                text = title
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(primaryColor)
                setPadding(0, 0, 0, if (subtitle != null) dp(2) else dp(10))
            })
            if (subtitle != null) {
                card.addView(TextView(this).apply {
                    text = subtitle
                    textSize = 12f
                    setTextColor(onSurfaceVariant)
                    setPadding(0, 0, 0, dp(10))
                })
            }
            return card
        }

        fun makeStyledEdit(hintText: String, initial: String, minL: Int = 1, maxL: Int = 1): EditText {
            return EditText(this).apply {
                hint = hintText
                setText(initial)
                setTextColor(onSurface)
                setHintTextColor(onSurfaceVariant)
                textSize = 14.5f
                minLines = minL
                maxLines = maxL
                gravity = if (minL > 1) Gravity.TOP or Gravity.START else Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable().apply {
                    setColor(surfaceContainerHigh)
                    cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), outlineVariant)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                if (maxL > 1) {
                    isVerticalScrollBarEnabled = true
                    overScrollMode = View.OVER_SCROLL_ALWAYS
                    scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
                    setOnTouchListener { v, event ->
                        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                        } else if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        false
                    }
                }
            }
        }

        // 1. Поведение
        val behaviorSec = makeSection("Поведение")
        val autoSendSwitch = SwitchMaterial(this).apply {
            text = "Отправлять сообщения без подтверждения"
            setTextColor(onSurface)
            textSize = 14.5f
            isChecked = prefs.autoSendMessages
            setPadding(0, dp(2), 0, dp(8))
        }
        val hideWaitsSwitch = SwitchMaterial(this).apply {
            text = "Скрывать ожидания в отчёте"
            setTextColor(onSurface)
            textSize = 14.5f
            isChecked = prefs.hideWaitsInReport
            setPadding(0, dp(2), 0, dp(2))
        }
        behaviorSec.addView(autoSendSwitch)
        behaviorSec.addView(hideWaitsSwitch)
        content.addView(behaviorSec)

        // 2. Режим открытия приложений
        val winSec = makeSection("Режим открытия приложений", "Как Niobi сворачивает целевое приложение во время работы")
        var selectedWinMode = WindowMode.fromId(prefs.windowModeId)
        val allWinModes = WindowMode.values()
        val winItemViews = mutableListOf<Pair<WindowMode, TextView>>()

        fun refreshWinPills() {
            winItemViews.forEach { (mode, tv) ->
                val active = mode == selectedWinMode
                tv.text = (if (active) "●  " else "○  ") + mode.label
                tv.setTextColor(if (active) onPrimaryColor else onSurface)
                (tv.background as? GradientDrawable)?.setColor(if (active) primaryColor else surfaceContainerHigh)
            }
        }

        allWinModes.forEach { mode ->
            val pill = TextView(this).apply {
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(6)
                }
                applySpringTouch(this)
                setOnClickListener {
                    selectedWinMode = mode
                    refreshWinPills()
                }
            }
            winItemViews.add(Pair(mode, pill))
            winSec.addView(pill)
        }
        refreshWinPills()
        content.addView(winSec)

        // 3. Модель Gemini с пресетами
        val modelSec = makeSection("Модель Gemini", "Выбери пресет или впиши название модели вручную")
        val modelPresets = listOf(
            "Быстрая" to "gemini-3.5-flash-lite",
            "Умная" to "gemini-3.8-flash",
            "Flash Latest" to "gemini-flash-latest",
            "Auto Lite" to "gemini-flash-lite-latest"
        )
        val presetScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 0, 0, dp(10))
        }
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val modelInput = makeStyledEdit("gemini-3.5-flash-lite", prefs.modelName, 1, 1)
        val presetChips = mutableListOf<Pair<String, TextView>>()

        fun refreshModelChips(currentModel: String) {
            val cur = currentModel.trim()
            val matchedAny = modelPresets.any { it.second.equals(cur, ignoreCase = true) }
            presetChips.forEach { (target, chip) ->
                val active = if (target == "custom") !matchedAny else target.equals(cur, ignoreCase = true)
                chip.setTextColor(if (active) onPrimaryColor else onSecondaryContainer)
                (chip.background as? GradientDrawable)?.setColor(if (active) primaryColor else secondaryContainer)
            }
        }

        modelPresets.forEach { (label, modelId) ->
            val chip = TextView(this).apply {
                text = label
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(8)
                }
                applySpringTouch(this)
                setOnClickListener {
                    modelInput.setText(modelId)
                    modelInput.setSelection(modelId.length)
                }
            }
            presetChips.add(Pair(modelId, chip))
            presetRow.addView(chip)
        }
        val customChip = TextView(this).apply {
            text = "Своя"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
            }
            applySpringTouch(this)
            setOnClickListener {
                modelInput.requestFocus()
                modelInput.setSelection(modelInput.text.length)
            }
        }
        presetChips.add(Pair("custom", customChip))
        presetRow.addView(customChip)
        presetScroll.addView(presetRow)

        modelInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                refreshModelChips(s?.toString() ?: "")
            }
        })
        refreshModelChips(prefs.modelName)

        modelSec.addView(presetScroll)
        modelSec.addView(modelInput)
        content.addView(modelSec)

        // 3.5. Режим размышлений (thinkingBudget)
        val thinkSec = makeSection("Режим размышлений", "Внутренний анализ перед действиями на моделях с поддержкой Thinking")
        var selectedThinkingMode = prefs.thinkingMode.takeIf { it in listOf("auto", "always", "off") } ?: "auto"
        val thinkingModes = listOf(
            "auto" to "Авто",
            "always" to "Всегда",
            "off" to "Выкл"
        )
        val thinkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val thinkingDescTv = TextView(this).apply {
            textSize = 12f
            setTextColor(onSurfaceVariant)
            setPadding(dp(2), dp(8), dp(2), 0)
        }
        val thinkingPills = mutableListOf<Pair<String, TextView>>()

        fun refreshThinkingPills() {
            thinkingPills.forEach { (id, tv) ->
                val active = id == selectedThinkingMode
                tv.setTextColor(if (active) onPrimaryColor else onSurface)
                (tv.background as? GradientDrawable)?.setColor(if (active) primaryColor else surfaceContainerHigh)
            }
            thinkingDescTv.text = when (selectedThinkingMode) {
                "always" -> "Думает на каждом шаге (1024–2048 ток.) — умнее, но ответы немного медленнее."
                "off" -> "Без размышлений (thinkingBudget = 0) — максимальная скорость отклика."
                else -> "Авто: думает (1024–2048 ток.) на Vision-экранах, в играх и при промахах; в простых меню — 0."
            }
        }

        thinkingModes.forEachIndexed { idx, (modeId, label) ->
            val pill = TextView(this).apply {
                text = label
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < thinkingModes.lastIndex) marginEnd = dp(8)
                }
                applySpringTouch(this)
                setOnClickListener {
                    selectedThinkingMode = modeId
                    refreshThinkingPills()
                }
            }
            thinkingPills.add(Pair(modeId, pill))
            thinkRow.addView(pill)
        }
        refreshThinkingPills()
        thinkSec.addView(thinkRow)
        thinkSec.addView(thinkingDescTv)
        content.addView(thinkSec)

        // 4. API-ключи
        val keysSec = makeSection(
            "API-ключи Gemini (${prefs.getApiKeysList().size} шт.)",
            "По одному ключу на строку — ротация при ошибке 429"
        )
        val keysInput = makeStyledEdit("AIza...", prefs.apiKeysRaw, 3, 6)
        keysSec.addView(keysInput)
        keysSec.visibility = android.view.View.GONE
        content.addView(keysSec)
        val kPal = DynamicTheme.getPalette(this)
        val apiKeysEntrySec = makeSection("Gemini API Keys", "Проверка, удаление, ручное и автополучение")
        val openKeysBtn = createPillButton("Gemini API Keys Settings", kPal.primary, kPal.onPrimary).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                startActivity(android.content.Intent(this@SettingsActivity, ApiKeysActivity::class.java))
            }
        }
        apiKeysSummaryTv = TextView(this).apply {
            textSize = 12f
            setTextColor(kPal.onSurfaceVariant)
            setPadding(dp(2), dp(8), dp(2), 0)
        }
        apiKeysEntrySec.addView(openKeysBtn)
        apiKeysEntrySec.addView(apiKeysSummaryTv)
        content.addView(apiKeysEntrySec)
        updateApiKeysSummary()

        // 5. Память агента
        val memSec = makeSection("Память агента о тебе", "Контекст, контакты, приоритетные приложения и привычки")
        val memInput = makeStyledEdit("Опиши себя, контакты и предпочтения...", prefs.userMemory, 6, 12)
        memSec.addView(memInput)
        content.addView(memSec)

        // 6. Резервное копирование
        val backupSec = makeSection(
            "Резервное копирование",
            "Экспорт и перенос настроек, памяти и истории чатов в один JSON-файл"
        )
        val includeKeysSwitch = SwitchMaterial(this).apply {
            text = "Включать API-ключи в бэкап"
            setTextColor(onSurface)
            textSize = 14.5f
            isChecked = prefs.backupIncludeApiKeys
            setPadding(0, dp(2), 0, dp(10))
            setOnCheckedChangeListener { _, checked -> prefs.backupIncludeApiKeys = checked }
        }
        val backupBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val exportBtn = createPillButton("Экспорт JSON", primaryColor, onPrimaryColor).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                val chosenModel = modelInput.text.toString().trim().ifEmpty { "gemini-3.5-flash-lite" }
                pendingExportJson = BackupManager.buildBackupJson(
                    context = this@SettingsActivity,
                    modelName = chosenModel,
                    windowModeId = selectedWinMode.id,
                    autoSendMessages = autoSendSwitch.isChecked,
                    hideWaitsInReport = hideWaitsSwitch.isChecked,
                    thinkingMode = selectedThinkingMode,
                    userMemory = memInput.text.toString(),
                    apiKeysRaw = keysInput.text.toString(),
                    includeApiKeys = includeKeysSwitch.isChecked
                )
                val ts = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                exportLauncher.launch("niobi_backup_$ts.json")
            }
        }
        val importBtn = createPillButton("Импорт JSON", secondaryContainer, onSecondaryContainer).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            }
        }
        backupBtnRow.addView(exportBtn)
        backupBtnRow.addView(importBtn)
        backupSec.addView(includeKeysSwitch)
        backupSec.addView(backupBtnRow)
        content.addView(backupSec)

        // 7. Система
        val sysSec = makeSection("Система и оболочка", "Оболочка: ${RomAdapter.current.fullDescription} • рекомендуемый режим: ${RomAdapter.current.recommendedWindowMode.shortLabel}")
        val rescanStatusTv = TextView(this).apply {
            textSize = 12.5f
            setTextColor(onSurfaceVariant)
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        val rescanBtn = createPillButton("Пересканировать систему", secondaryContainer, onSecondaryContainer).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                val info = SystemScanner.scanAndSave(this@SettingsActivity, prefs)
                rescanStatusTv.text = info
                rescanStatusTv.visibility = View.VISIBLE
                Toast.makeText(this@SettingsActivity, "Индекс системы обновлён", Toast.LENGTH_SHORT).show()
            }
        }
        val onboardingBtn = createPillButton("Открыть обучение", surfaceContainerHigh, onSurface).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                startActivity(android.content.Intent(this@SettingsActivity, OnboardingActivity::class.java))
            }
        }
        val oemBatteryBtn = createPillButton("Автозапуск и батарея (${RomAdapter.current.displayName})", surfaceContainerHigh, onSurface).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { RomAdapter.openBackgroundSettings(this@SettingsActivity) }
        }
        sysSec.addView(rescanBtn)
        sysSec.addView(oemBatteryBtn)
        sysSec.addView(onboardingBtn)
        sysSec.addView(rescanStatusTv)
        content.addView(sysSec)

        onBackupImported = {
            autoSendSwitch.isChecked = prefs.autoSendMessages
            hideWaitsSwitch.isChecked = prefs.hideWaitsInReport
            selectedWinMode = WindowMode.fromId(prefs.windowModeId)
            refreshWinPills()
            modelInput.setText(prefs.modelName)
            refreshModelChips(prefs.modelName)
            selectedThinkingMode = prefs.thinkingMode.takeIf { it in listOf("auto", "always", "off") } ?: "auto"
            refreshThinkingPills()
            keysInput.setText(prefs.apiKeysRaw)
            (keysSec.getChildAt(0) as? TextView)?.text = "API-ключи Gemini (${prefs.getApiKeysList().size} шт.)"
            memInput.setText(prefs.userMemory)
        }

        val saveAction = {
            val chosenModel = modelInput.text.toString().trim().ifEmpty { "gemini-3.5-flash-lite" }
            prefs.modelName = chosenModel
            prefs.thinkingMode = selectedThinkingMode
            // ключи управляются через ApiKeysActivity: prefs.apiKeysRaw = keysInput.text.toString()
            prefs.userMemory = memInput.text.toString()
            prefs.autoSendMessages = autoSendSwitch.isChecked
            prefs.hideWaitsInReport = hideWaitsSwitch.isChecked
            prefs.backupIncludeApiKeys = includeKeysSwitch.isChecked
            prefs.windowModeId = selectedWinMode.id
            AgentState.windowMode = selectedWinMode
            AgentAccessibilityService.instance?.onWindowModeChanged(selectedWinMode)
            OverlayService.instance?.refreshWindowModeButton()
            Toast.makeText(this, "Настройки сохранены", Toast.LENGTH_SHORT).show()
            finish()
        }
        onSaveClick = saveAction

        val bottomSaveBtn = createPillButton("Сохранить настройки", primaryColor, onPrimaryColor).apply {
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(13), dp(18), dp(13))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
            }
            setOnClickListener { saveAction() }
        }
        content.addView(bottomSaveBtn)

        topBar.setBackgroundColor(bgSurface)
        topBar.clipChildren = false
        topBar.clipToPadding = false

        var topSaveHidden = false
        fun updateTopSaveVisibility(animate: Boolean) {
            if (bottomSaveBtn.height == 0 || scroll.height == 0) return
            val scrollBottom = scroll.scrollY + scroll.height
            val shouldHide = scrollBottom >= bottomSaveBtn.top + dp(18)
            if (shouldHide == topSaveHidden) return
            topSaveHidden = shouldHide
            val offX = (topSaveBtn.width.coerceAtLeast(dp(110)) + dp(36)).toFloat()
            topSaveBtn.animate().cancel()
            if (!animate) {
                topSaveBtn.translationX = if (shouldHide) offX else 0f
                topSaveBtn.alpha = if (shouldHide) 0f else 1f
                topSaveBtn.scaleX = if (shouldHide) 0.85f else 1f
                topSaveBtn.scaleY = if (shouldHide) 0.85f else 1f
                topSaveBtn.isClickable = !shouldHide
                topSaveBtn.isEnabled = !shouldHide
                return
            }
            if (shouldHide) {
                topSaveBtn.isClickable = false
                topSaveBtn.isEnabled = false
                topSaveBtn.animate()
                    .translationX(offX)
                    .alpha(0f)
                    .scaleX(0.85f)
                    .scaleY(0.85f)
                    .setInterpolator(android.view.animation.AnticipateInterpolator(1.8f))
                    .setDuration(260L)
                    .start()
            } else {
                topSaveBtn.isClickable = true
                topSaveBtn.isEnabled = true
                topSaveBtn.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setInterpolator(OvershootInterpolator(1.6f))
                    .setDuration(320L)
                    .start()
            }
        }


        // Карточка «О приложении»: версия и ссылка на автора
        val aboutPal = DynamicTheme.getPalette(this)
        val aboutDp: (Int) -> Int = { v -> (v * resources.displayMetrics.density).toInt() }
        val currentVersionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Exception) {
            "?"
        }
        val aboutCard = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(aboutDp(16), aboutDp(14), aboutDp(16), aboutDp(14))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(aboutPal.surfaceContainer)
                cornerRadius = aboutDp(24).toFloat()
                setStroke(aboutDp(1), aboutPal.outlineVariant)
            }
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = aboutDp(6)
                bottomMargin = aboutDp(12)
            }
        }
        val versionField = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(aboutDp(14), aboutDp(10), aboutDp(14), aboutDp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(aboutPal.surfaceContainerHigh)
                cornerRadius = aboutDp(16).toFloat()
                setStroke(aboutDp(1), aboutPal.outlineVariant)
            }
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = aboutDp(10) }
        }
        versionField.addView(android.widget.TextView(this).apply {
            text = "Текущая версия"
            textSize = 13f
            setTextColor(aboutPal.onSurfaceVariant)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                0,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        })
        versionField.addView(android.widget.TextView(this).apply {
            text = "v$currentVersionName"
            textSize = 13f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(aboutPal.onSurface)
        })
        aboutCard.addView(versionField)
        val authorBtn = android.widget.TextView(this).apply {
            text = "Автор — boogiebeexxx ↗"
            textSize = 13.5f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setTextColor(aboutPal.onSecondaryContainer)
            gravity = android.view.Gravity.CENTER
            setPadding(aboutDp(16), aboutDp(11), aboutDp(16), aboutDp(11))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(aboutPal.secondaryContainer)
                cornerRadius = aboutDp(22).toFloat()
            }
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                try {
                    startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse("https://t.me/wybio")
                        ).apply {
                            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                } catch (_: Exception) {
                    android.widget.Toast.makeText(
                        this@SettingsActivity,
                        "Не удалось открыть ссылку",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        applySpringTouch(authorBtn)
        aboutCard.addView(authorBtn)
        content.addView(aboutCard)

        scroll.addView(content)
        root.addView(scroll)
        setContentView(root)
        scroll.setOnScrollChangeListener { _, _, _, _, _ -> updateTopSaveVisibility(true) }
        scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateTopSaveVisibility(true) }
        scroll.post { updateTopSaveVisibility(false) }
    }

    private fun showImportConfirmDialog(preview: BackupPreview) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(16))
            background = GradientDrawable().apply {
                setColor(bgSurface)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), outlineVariant)
            }
        }
        card.addView(TextView(this).apply {
            text = "Импорт бэкапа"
            textSize = 19f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
        })
        val summary = buildString {
            appendLine("В файле найдено:")
            if (preview.hasSettings) appendLine("• Настройки (модель, режим окна, тумблеры)")
            if (preview.hasMemory) appendLine("• Память агента")
            if (preview.apiKeysCount > 0) {
                appendLine("• API-ключи: ${preview.apiKeysCount} шт.")
            } else {
                appendLine("• API-ключи не включены (текущие сохранятся)")
            }
            append("• История чатов: ${preview.sessionsCount} шт.")
        }
        card.addView(TextView(this).apply {
            text = summary
            textSize = 14f
            setTextColor(onSurfaceVariant)
            setLineSpacing(dp(2).toFloat(), 1.1f)
            setPadding(0, dp(10), 0, dp(16))
        })
        var dialog: AlertDialog? = null
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(createPillButton("Отмена", surfaceContainerHigh, onSurface).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener { dialog?.dismiss() }
        })
        row.addView(createPillButton("Импортировать", primaryColor, onPrimaryColor).apply {
            setOnClickListener {
                BackupManager.applyBackup(this@SettingsActivity, prefs, preview.rawJson).onSuccess { msg ->
                    onBackupImported?.invoke()
                    Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(this@SettingsActivity, "Ошибка импорта: ${err.message}", Toast.LENGTH_LONG).show()
                }
                dialog?.dismiss()
            }
        })
        card.addView(row)
        dialog = AlertDialog.Builder(this).setView(card).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun createPillButton(label: String, bgColor: Int, fgColor: Int): TextView {
        return TextView(this).apply {
            text = label
            textSize = 13.5f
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

    override fun onResume() {
        super.onResume()
        updateApiKeysSummary()
    }

    private fun updateApiKeysSummary() {
        val cnt = PrefsManager(this).getApiKeysList().size
        apiKeysSummaryTv?.text = if (cnt == 0) {
            "Ключи не добавлены — нажми для автополучения или ввода"
        } else {
            "Добавлено ключей: $cnt • нажми для проверки и управления"
        }
    }
}
