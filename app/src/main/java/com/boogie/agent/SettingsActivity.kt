package com.boogie.agent

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    private var apiKeysSummaryTv: TextView? = null
    private var onResumeSyncProviders: (() -> Unit)? = null
    private var saveDraftState: ((Bundle) -> Unit)? = null

    private lateinit var prefs: PrefsManager
    private lateinit var pal: ExpressivePalette

    private data class ExportParams(
        val modelName: String,
        val windowModeId: String,
        val autoSendMessages: Boolean,
        val hideWaitsInReport: Boolean,
        val thinkingMode: String,
        val userMemory: String,
        val apiKeysRaw: String,
        val includeApiKeys: Boolean
    )

    private var pendingExportParams: ExportParams? = null
    private var onBackupImported: (() -> Unit)? = null

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val params = pendingExportParams
        pendingExportParams = null
        if (uri == null || params == null) return@registerForActivityResult
        Toast.makeText(this, "Собираю ZIP-бэкап...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                BackupManager.exportBackupZipToUri(
                    context = this@SettingsActivity,
                    uri = uri,
                    modelName = params.modelName,
                    windowModeId = params.windowModeId,
                    autoSendMessages = params.autoSendMessages,
                    hideWaitsInReport = params.hideWaitsInReport,
                    userMemory = params.userMemory,
                    apiKeysRaw = params.apiKeysRaw,
                    includeApiKeys = params.includeApiKeys,
                    thinkingMode = params.thinkingMode
                )
            }
            if (isFinishing || isDestroyed) return@launch
            res.onSuccess { (mediaCount, mediaBytes) ->
                val msg = if (mediaCount > 0) {
                    "ZIP-бэкап сохранён (медиа: $mediaCount, ${AttachmentManager.formatSize(mediaBytes)})"
                } else {
                    "ZIP-бэкап сохранён"
                }
                Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_LONG).show()
            }.onFailure { err ->
                Toast.makeText(this@SettingsActivity, "Ошибка экспорта: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val previewRes = withContext(Dispatchers.IO) {
                BackupManager.parsePreviewFromUri(this@SettingsActivity, uri)
            }
            if (isFinishing || isDestroyed) {
                previewRes.getOrNull()?.cleanupTemp()
                return@launch
            }
            val preview = previewRes.getOrElse { err ->
                Toast.makeText(this@SettingsActivity, "Некорректный файл: ${err.message}", Toast.LENGTH_LONG).show()
                return@launch
            }
            showImportConfirmDialog(preview)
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

        pal = DynamicTheme.getPalette(this)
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
        val density = resources.displayMetrics.density

        val root = FrameLayout(this).apply {
            setBackgroundColor(bgSurface)
            fitsSystemWindows = true
        }

        // Верхняя панель экрана настроек (поверх прогрессивного блюра)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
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

        val scroll = ElasticScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_ALWAYS
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val content = ObservableBlurContainer(this).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            setPadding(dp(16), dp(86), dp(16), dp(68))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val topBlurView = ProgressiveBlurView(this, BlurEdge.TOP, content, bgSurface).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(96),
                Gravity.TOP
            )
        }
        val bottomBlurView = ProgressiveBlurView(this, BlurEdge.BOTTOM, content, bgSurface).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(66),
                Gravity.BOTTOM
            )
        }
        content.onFrameDrawn = {
            topBlurView.invalidateThrottled()
            bottomBlurView.invalidateThrottled()
        }
        scroll.onOverscrollChanged = {
            topBlurView.invalidateNow()
            bottomBlurView.invalidateNow()
        }

        fun makeSegmentGroup(): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }
            }
        }

        fun makeCaption(textStr: String = "", topDp: Int = 7, bottomDp: Int = 4): TextView {
            return TextView(this).apply {
                text = textStr
                textSize = 12.2f
                setTextColor(onSurfaceVariant)
                setLineSpacing(dp(1).toFloat(), 1.08f)
                setPadding(dp(4), dp(topDp), dp(4), dp(bottomDp))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
        }

        fun makeActionRow(
            title: String,
            subtitle: String? = null,
            trailing: String = "›",
            trailingColor: Int = onSurfaceVariant,
            trailingMono: Boolean = false,
            onClick: () -> Unit
        ): Triple<LinearLayout, TextView, TextView?> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                minimumHeight = dp(56)
                setPadding(dp(16), dp(13), dp(16), dp(13))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(12)
                }
            }
            val titleTv = TextView(this).apply {
                text = title
                textSize = 14.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(onSurface)
            }
            col.addView(titleTv)
            val subTv = if (subtitle != null) {
                TextView(this).apply {
                    text = subtitle
                    textSize = 12f
                    setTextColor(onSurfaceVariant)
                    setPadding(0, dp(2), 0, 0)
                }.also { col.addView(it) }
            } else {
                null
            }
            row.addView(col)
            row.clipChildren = false
            row.clipToPadding = false
            if (trailing.isNotEmpty()) {
                row.addView(TextView(this).apply {
                    text = trailing
                    textSize = if (trailing == "›") 20f else 13f
                    typeface = if (trailingMono) Typeface.MONOSPACE else Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(trailingColor)
                })
            }
            Md3eStyle.applySpringPress(row, 0.985f)
            row.setOnClickListener { onClick() }
            return Triple(row, titleTv, subTv)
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
                setPadding(dp(16), dp(13), dp(16), dp(13))
                background = GradientDrawable().apply {
                    setColor(surfaceContainer)
                    cornerRadius = dp(20).toFloat()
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

        // 1. Поведение (сегментированные плитки + плоские MD3E тумблеры)
        content.addView(Md3eStyle.makeSectionHeader(this, "Поведение", pal, topMarginDp = 4))
        val behaviorGroup = makeSegmentGroup()
        val autoSendSwitch = Md3eSwitchRow(
            this, pal,
            "Отправлять сообщения без подтверждения",
            prefs.autoSendMessages,
            subtitle = "Сразу жмёт «Отправить» после ввода текста в чате"
        )
        val hideWaitsSwitch = Md3eSwitchRow(
            this, pal,
            "Скрывать ожидания в отчёте",
            prefs.hideWaitsInReport,
            subtitle = "Не засоряет лог шагов паузами ожидания"
        )
        val showScenariosSwitch = Md3eSwitchRow(
            this, pal,
            "Показывать быстрые сценарии",
            prefs.showAgentScenarios,
            subtitle = "Панель чипов-макросов в режиме Агента — можно скрыть полностью"
        ).apply {
            setOnCheckedChangeListener { _, checked -> prefs.showAgentScenarios = checked }
        }
        lateinit var scenariosSubTv: TextView
        fun formatScenariosSubtitle(): String {
            val cnt = prefs.getAgentScenarios().size
            return if (cnt == 0) "Список пуст — панель скрыта • нажми, чтобы добавить"
            else "Сохранено: $cnt • добавление, правка и удаление"
        }
        val (scenariosEditRow, _, sSub) = makeActionRow(
            title = "Быстрые сценарии Агента",
            subtitle = formatScenariosSubtitle(),
            trailing = "›"
        ) {
            showAgentScenariosDialog {
                scenariosSubTv.text = formatScenariosSubtitle()
            }
        }
        scenariosSubTv = sSub!!
        behaviorGroup.addView(autoSendSwitch)
        behaviorGroup.addView(hideWaitsSwitch)
        behaviorGroup.addView(showScenariosSwitch)
        behaviorGroup.addView(scenariosEditRow)
        Md3eStyle.applySegmentedGroup(behaviorGroup, surfaceContainer, density)
        content.addView(behaviorGroup)

        // 1.5. Оформление (выбор цветовой схемы + чистый чёрный AMOLED)
        content.addView(Md3eStyle.makeSectionHeader(this, "Оформление", pal))
        var selectedThemePreset = ThemePreset.fromId(prefs.themePresetId)
        val themeScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val themeGroup = Md3eConnectedGroup(this, pal, fillWidth = false, buttonHeightDp = 42, textSizeSp = 13f)
        val themeDescTv = makeCaption(selectedThemePreset.description, topDp = 6, bottomDp = 8)
        themeGroup.setItems(
            ThemePreset.values().map { Md3eConnectedGroup.SegmentItem(it.id, it.label) },
            initialSelectedId = selectedThemePreset.id
        )
        themeGroup.onItemSelected = { id, _ ->
            val next = ThemePreset.fromId(id)
            if (next != selectedThemePreset) {
                selectedThemePreset = next
                prefs.themePresetId = next.id
                themeDescTv.text = next.description
                scroll.postDelayed({
                    if (!isFinishing && !isDestroyed) {
                        recreate()
                    }
                }, 170L)
            }
        }
        themeScroll.addView(themeGroup)
        content.addView(themeScroll)
        content.addView(themeDescTv)

        val themeOptionsGroup = makeSegmentGroup()
        val amoledSwitch = Md3eSwitchRow(
            this, pal,
            "Чистый чёрный фон (AMOLED)",
            prefs.amoledBlackBg,
            subtitle = "Глубокий #000000 фон для экономии OLED-экрана"
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.amoledBlackBg = checked
                scroll.postDelayed({
                    if (!isFinishing && !isDestroyed) {
                        recreate()
                    }
                }, 190L)
            }
        }
        themeOptionsGroup.addView(amoledSwitch)
        Md3eStyle.applySegmentedGroup(themeOptionsGroup, surfaceContainer, density)
        content.addView(themeOptionsGroup)

        // 2. Режим открытия приложений (горизонтальная Connected Button Group)
        content.addView(Md3eStyle.makeSectionHeader(this, "Режим открытия приложений", pal))
        var selectedWinMode = WindowMode.fromId(prefs.windowModeId)
        val allWinModes = WindowMode.values().toList()
        val winScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val winGroup = Md3eConnectedGroup(this, pal, fillWidth = false, buttonHeightDp = 44, textSizeSp = 13f)
        val winDescTv = makeCaption()
        fun refreshWinDesc() {
            winDescTv.text = "${selectedWinMode.label} — как Niobi сворачивает целевое приложение во время работы"
        }
        winGroup.setItems(
            allWinModes.map { Md3eConnectedGroup.SegmentItem(it.id, it.shortLabel) },
            initialSelectedId = selectedWinMode.id
        )
        winGroup.onItemSelected = { id, _ ->
            selectedWinMode = WindowMode.fromId(id)
            refreshWinDesc()
        }
        winScroll.addView(winGroup)
        refreshWinDesc()
        content.addView(winScroll)
        content.addView(winDescTv)

        // 3. Модель активного провайдера
        val modelSecTitleTv = Md3eStyle.makeSectionHeader(this, "Модель (${prefs.getActiveProviderDisplayLabel()})", pal)
        content.addView(modelSecTitleTv)

        val modelSecWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = android.animation.LayoutTransition().apply {
                setAnimateParentHierarchy(false)
                setDuration(180L)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val geminiPresets = listOf(
            "Быстрая" to "gemini-3.5-flash-lite",
            "Умная" to "gemini-3.8-flash",
            "Flash Latest" to "gemini-flash-latest",
            "Auto Lite" to "gemini-flash-lite-latest"
        )
        var activePresets: List<Pair<String, String>> = geminiPresets

        val presetScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            setPadding(0, dp(4), 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val presetGroup = Md3eConnectedGroup(this, pal, fillWidth = false, buttonHeightDp = 40, textSizeSp = 12.5f)
        presetScroll.addView(presetGroup)

        val modelInput = makeStyledEdit(prefs.activeProvider.defaultModel, prefs.getProviderModel(prefs.activeProvider), 1, 1).apply {
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(8)
        }

        fun refreshModelChips(currentModel: String, animate: Boolean = true) {
            val cur = currentModel.trim()
            val matched = activePresets.firstOrNull { it.second.equals(cur, ignoreCase = true) }
            val targetId = matched?.second ?: "custom"
            presetGroup.selectById(targetId, animate = animate, notify = false)
        }

        fun rebuildProviderPresets(prov: AiProvider) {
            modelSecTitleTv.text = "Модель (${prefs.getActiveProviderDisplayLabel()})"
            modelInput.hint = prov.defaultModel
            val scanned = prefs.getScannedModelsList(prov)
            activePresets = if (prov == AiProvider.GEMINI) {
                geminiPresets
            } else {
                (scanned.ifEmpty { prov.defaultModels }).take(5).map { id ->
                    val shortLbl = id.substringAfterLast("/").take(20)
                    shortLbl to id
                }
            }
            val segItems = activePresets.map { (label, modelId) ->
                Md3eConnectedGroup.SegmentItem(modelId, label)
            } + Md3eConnectedGroup.SegmentItem("custom", "Своя")
            val cur = modelInput.text?.toString()?.trim().orEmpty()
            val matched = activePresets.firstOrNull { it.second.equals(cur, ignoreCase = true) }
            presetGroup.setItems(segItems, initialSelectedId = matched?.second ?: "custom")
            presetGroup.onItemSelected = { targetId, _ ->
                if (targetId == "custom") {
                    modelInput.requestFocus()
                    modelInput.setSelection(modelInput.text.length)
                } else {
                    modelInput.setText(targetId)
                    modelInput.setSelection(targetId.length)
                }
            }
        }

        modelInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                refreshModelChips(s?.toString() ?: "", animate = true)
            }
        })
        rebuildProviderPresets(prefs.activeProvider)

        var selectedModelMode = prefs.modelSelectionMode.takeIf { it in listOf("auto", "manual") } ?: "auto"
        val modelModeGroup = Md3eConnectedGroup(this, pal, fillWidth = true, buttonHeightDp = 44, textSizeSp = 13.5f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val modelModeDescTv = makeCaption(topDp = 7, bottomDp = 6)

        fun refreshModelModeUi(animateGroup: Boolean = false) {
            if (animateGroup) modelModeGroup.selectById(selectedModelMode, animate = true, notify = false)
            else modelModeGroup.selectById(selectedModelMode, animate = false, notify = false)
            val isManual = selectedModelMode == "manual"
            presetScroll.visibility = if (isManual) View.VISIBLE else View.GONE
            modelInput.visibility = if (isManual) View.VISIBLE else View.GONE
            modelModeDescTv.text = if (isManual) {
                "Вручную: основной всегда используется выбранная ниже модель (при 503/429 сработает резерв)."
            } else {
                "Авто: Niobi сам выбирает лучшую доступную модель из ключа с учётом лимитов и перегрузок."
            }
        }

        modelModeGroup.setItems(
            listOf(
                Md3eConnectedGroup.SegmentItem("auto", "Авто-выбор"),
                Md3eConnectedGroup.SegmentItem("manual", "Вручную")
            ),
            initialSelectedId = selectedModelMode
        )
        modelModeGroup.onItemSelected = { mId, _ ->
            selectedModelMode = mId
            prefs.modelSelectionMode = mId
            refreshModelModeUi(animateGroup = false)
        }

        val scanRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(2))
        }
        lateinit var pickScannedBtn: TextView
        fun refreshScannedCountBtn() {
            val cnt = prefs.getScannedModelsList(prefs.activeProvider).size
            pickScannedBtn.text = if (cnt > 0) "Доступные ($cnt)" else "Список пуст"
            pickScannedBtn.alpha = if (cnt > 0) 1f else 0.55f
        }
        val scanModelsBtn = TextView(this).apply {
            text = "Сканировать"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSecondaryContainer)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = Md3eStyle.connectedHorizontalDrawable(secondaryContainer, 0, 2, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(3)
            }
            applySpringTouch(this)
            setOnClickListener {
                text = "Сканирую..."
                isEnabled = false
                ModelScanner.scanAsync(prefs, prefs.activeProvider) { models, err ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        text = "Сканировать"
                        isEnabled = true
                        refreshScannedCountBtn()
                        if (err != null) {
                            Toast.makeText(this@SettingsActivity, "Ошибка сканера: $err", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this@SettingsActivity, "Найдено моделей: ${models.size}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        pickScannedBtn = TextView(this).apply {
            text = "Доступные"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = Md3eStyle.connectedHorizontalDrawable(surfaceContainerHigh, 1, 2, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            applySpringTouch(this)
            setOnClickListener {
                ModelPickerDialog.show(this@SettingsActivity, prefs) {
                    selectedModelMode = prefs.modelSelectionMode
                    modelInput.setText(prefs.getProviderModel(prefs.activeProvider))
                    rebuildProviderPresets(prefs.activeProvider)
                    refreshModelModeUi()
                    refreshScannedCountBtn()
                    updateApiKeysSummary()
                }
            }
        }
        refreshScannedCountBtn()
        scanRow.addView(scanModelsBtn)
        scanRow.addView(pickScannedBtn)

        modelSecWrap.addView(modelModeGroup)
        modelSecWrap.addView(modelModeDescTv)
        modelSecWrap.addView(presetScroll)
        modelSecWrap.addView(modelInput)
        modelSecWrap.addView(scanRow)
        modelInput.setText(prefs.getProviderModel(prefs.activeProvider))
        refreshModelModeUi()
        content.addView(modelSecWrap)

        // 3.5. Режим размышлений (Connected Button Group 1-в-1 как на референсе)
        content.addView(Md3eStyle.makeSectionHeader(this, "Режим размышлений", pal))
        var selectedThinkingMode = prefs.thinkingMode.takeIf { it in listOf("auto", "always", "off") } ?: "auto"
        val thinkGroup = Md3eConnectedGroup(this, pal, fillWidth = true, buttonHeightDp = 44, textSizeSp = 13.5f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val thinkingDescTv = makeCaption()
        fun refreshThinkingDesc() {
            thinkingDescTv.text = when (selectedThinkingMode) {
                "always" -> "Думает на каждом шаге (1024–2048 ток.) — умнее, но ответы немного медленнее."
                "off" -> "Без размышлений (thinkingBudget = 0) — максимальная скорость отклика."
                else -> "Авто: думает (1024–2048 ток.) на Vision-экранах, в играх и при промахах; в простых меню — 0."
            }
        }
        thinkGroup.setItems(
            listOf(
                Md3eConnectedGroup.SegmentItem("auto", "Авто"),
                Md3eConnectedGroup.SegmentItem("always", "Всегда"),
                Md3eConnectedGroup.SegmentItem("off", "Выкл")
            ),
            initialSelectedId = selectedThinkingMode
        )
        thinkGroup.onItemSelected = { modeId, _ ->
            selectedThinkingMode = modeId
            refreshThinkingDesc()
        }
        refreshThinkingDesc()
        content.addView(thinkGroup)
        content.addView(thinkingDescTv)

        // 4. API-ключи и провайдеры (сегментированная группа карточек)
        content.addView(Md3eStyle.makeSectionHeader(this, "API-ключи и провайдеры", pal))
        val keysGroup = makeSegmentGroup()
        val (keysNavRow, _, keysSubTv) = makeActionRow(
            title = "Управление ключами и шлюзами",
            subtitle = "Проверка, удаление, ручное и автополучение",
            trailing = "›"
        ) {
            startActivity(Intent(this@SettingsActivity, ApiKeysActivity::class.java))
        }
        apiKeysSummaryTv = keysSubTv

        val autoSwitchProviderRow = Md3eSwitchRow(
            this, pal,
            "Автопереключение провайдера",
            prefs.autoSwitchProvider,
            subtitle = "Переходить на резерв при лимитах или сбоях"
        )

        val exclTile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(13))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        exclTile.addView(TextView(this).apply {
            text = "Участвуют в автопереключении (тап — исключить)"
            textSize = 12f
            setTextColor(onSurfaceVariant)
            setPadding(0, 0, 0, dp(8))
        })
        val exclScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val exclRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        exclScroll.addView(exclRow)
        exclTile.addView(exclScroll)

        fun refreshAutoProviderChips() {
            exclRow.removeAllViews()
            val enabledGlobal = prefs.autoSwitchProvider
            exclScroll.alpha = if (enabledGlobal) 1f else 0.45f
            AiProvider.values().forEach { prov ->
                val excluded = prefs.isProviderExcludedFromAuto(prov)
                val chip = TextView(this).apply {
                    text = if (excluded) "✕ ${prov.shortName}" else "✓ ${prov.shortName}"
                    textSize = 12.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(if (excluded) onSurfaceVariant else onPrimaryColor)
                    setPadding(dp(13), dp(8), dp(13), dp(8))
                    background = GradientDrawable().apply {
                        setColor(if (excluded) surfaceContainerHigh else primaryColor)
                        cornerRadius = dp(if (excluded) 10 else 20).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(4) }
                    Md3eStyle.applySpringPress(this, 0.94f)
                    setOnClickListener {
                        prefs.setProviderExcludedFromAuto(prov, !excluded)
                        refreshAutoProviderChips()
                    }
                }
                exclRow.addView(chip)
            }
        }
        autoSwitchProviderRow.setOnCheckedChangeListener { _, checked ->
            prefs.autoSwitchProvider = checked
            refreshAutoProviderChips()
        }
        refreshAutoProviderChips()

        keysGroup.addView(keysNavRow)
        keysGroup.addView(autoSwitchProviderRow)
        keysGroup.addView(exclTile)
        Md3eStyle.applySegmentedGroup(keysGroup, surfaceContainer, density)
        content.addView(keysGroup)
        updateApiKeysSummary()

        onResumeSyncProviders = {
            selectedModelMode = prefs.modelSelectionMode.takeIf { it in listOf("auto", "manual") } ?: "auto"
            modelInput.setText(prefs.getProviderModel(prefs.activeProvider))
            rebuildProviderPresets(prefs.activeProvider)
            refreshModelModeUi()
            refreshScannedCountBtn()
            autoSwitchProviderRow.isChecked = prefs.autoSwitchProvider
            refreshAutoProviderChips()
        }

        // 5. Память агента
        content.addView(Md3eStyle.makeSectionHeader(this, "Память агента о тебе", pal))
        val memInput = makeStyledEdit("Опиши себя, контакты и предпочтения...", prefs.userMemory, 5, 11)
        content.addView(memInput)
        content.addView(makeCaption("Контекст, контакты, приоритетные приложения и привычки"))

        // 6. Резервное копирование
        content.addView(Md3eStyle.makeSectionHeader(this, "Резервное копирование", pal))
        val backupGroup = makeSegmentGroup()
        val includeKeysSwitch = Md3eSwitchRow(
            this, pal,
            "Включать API-ключи в бэкап",
            prefs.backupIncludeApiKeys,
            subtitle = "Настройки, память, чаты и медиа в один ZIP-архив"
        ).apply {
            setOnCheckedChangeListener { _, checked -> prefs.backupIncludeApiKeys = checked }
        }
        val backupActionsTile = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val exportBtn = TextView(this).apply {
            text = "Экспорт ZIP"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onPrimaryColor)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = Md3eStyle.connectedHorizontalDrawable(primaryColor, 0, 2, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(3)
            }
            applySpringTouch(this)
            setOnClickListener {
                val curProv = prefs.activeProvider
                val chosenModel = modelInput.text.toString().trim().ifEmpty { prefs.getProviderModel(curProv) }
                pendingExportParams = ExportParams(
                    modelName = chosenModel,
                    windowModeId = selectedWinMode.id,
                    autoSendMessages = autoSendSwitch.isChecked,
                    hideWaitsInReport = hideWaitsSwitch.isChecked,
                    thinkingMode = selectedThinkingMode,
                    userMemory = memInput.text.toString(),
                    apiKeysRaw = prefs.apiKeysRaw,
                    includeApiKeys = includeKeysSwitch.isChecked
                )
                val ts = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                exportLauncher.launch("niobi_backup_$ts.zip")
            }
        }
        val importBtn = TextView(this).apply {
            text = "Импорт"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSecondaryContainer)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = Md3eStyle.connectedHorizontalDrawable(secondaryContainer, 1, 2, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            applySpringTouch(this)
            setOnClickListener {
                importLauncher.launch(arrayOf("application/zip", "application/json", "text/plain", "*/*"))
            }
        }
        backupActionsTile.addView(exportBtn)
        backupActionsTile.addView(importBtn)
        backupGroup.addView(includeKeysSwitch)
        backupGroup.addView(backupActionsTile)
        Md3eStyle.applySegmentedGroup(backupGroup, surfaceContainer, density)
        content.addView(backupGroup)

        // 7. Система и оболочка (единая сегментированная стопка карточек)
        content.addView(Md3eStyle.makeSectionHeader(this, "Система и оболочка", pal))
        val sysGroup = makeSegmentGroup()
        val visualEffectsSwitch = Md3eSwitchRow(
            this, pal,
            "Свечение и призрачный курсор",
            prefs.agentVisualEffectsEnabled,
            subtitle = "Визуальные эффекты во время работы агента"
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.agentVisualEffectsEnabled = checked
                AgentAccessibilityService.instance?.refreshEffectsOverlayState()
            }
        }

        lateinit var rescanTitleTv: TextView
        var rescanSubTv: TextView? = null
        var isRescanning = false
        lateinit var rescanIconBtn: Md3eCircleIconButton
        val runRescan = {
            if (!isRescanning) {
                isRescanning = true
                rescanIconBtn.isSpinning = true
                rescanTitleTv.text = "Сканирую систему..."
                lifecycleScope.launch {
                    val info = withContext(Dispatchers.IO) { SystemScanner.scanAndSave(this@SettingsActivity, prefs) }
                    if (!isFinishing && !isDestroyed) {
                        isRescanning = false
                        rescanIconBtn.isSpinning = false
                        rescanTitleTv.text = "Пересканировать систему"
                        rescanSubTv?.text = info
                        Toast.makeText(this@SettingsActivity, "Индекс системы обновлён", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        val (rescanRow, rTitle, rSub) = makeActionRow(
            title = "Пересканировать систему",
            subtitle = "${RomAdapter.current.fullDescription} • рек.: ${RomAdapter.current.recommendedWindowMode.shortLabel}",
            trailing = ""
        ) { runRescan() }
        rescanIconBtn = Md3eCircleIconButton(
            this, pal, Md3eIcon.REFRESH, sizeDp = 34, bgColor = surfaceContainerHigh, iconColor = primaryColor
        ).apply {
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            onButtonClick = { runRescan() }
        }
        rescanRow.addView(rescanIconBtn)
        rescanTitleTv = rTitle
        rescanSubTv = rSub

        val (oemBatteryRow, _, _) = makeActionRow(
            title = "Автозапуск и батарея",
            subtitle = RomAdapter.current.displayName
        ) {
            RomAdapter.openBackgroundSettings(this@SettingsActivity)
        }
        val (onboardingRow, _, _) = makeActionRow(
            title = "Открыть обучение",
            subtitle = "Пошаговая настройка разрешений и режимов"
        ) {
            startActivity(Intent(this@SettingsActivity, OnboardingActivity::class.java))
        }
        val (faqRow, _, _) = makeActionRow(
            title = "FAQ и подсказки",
            subtitle = "Ответы по режимам, VPN, шлюзам и ошибкам"
        ) {
            showFaqDialog()
        }

        lateinit var updateTitleTv: TextView
        var isCheckingUpd = false
        val (updateRow, uTitle, _) = makeActionRow(
            title = "Проверить обновления",
            subtitle = "Установлена сборка v${BuildConfig.VERSION_NAME}"
        ) {
            if (isCheckingUpd) return@makeActionRow
            isCheckingUpd = true
            updateTitleTv.text = "Проверяю GitHub Releases..."
            UpdateChecker.checkAndShow(this@SettingsActivity) {
                if (!isFinishing && !isDestroyed) {
                    isCheckingUpd = false
                    updateTitleTv.text = "Проверить обновления"
                }
            }
        }
        updateTitleTv = uTitle

        sysGroup.addView(visualEffectsSwitch)
        sysGroup.addView(rescanRow)
        sysGroup.addView(oemBatteryRow)
        sysGroup.addView(onboardingRow)
        sysGroup.addView(faqRow)
        sysGroup.addView(updateRow)
        Md3eStyle.applySegmentedGroup(sysGroup, surfaceContainer, density)
        content.addView(sysGroup)

        onBackupImported = {
            autoSendSwitch.isChecked = prefs.autoSendMessages
            hideWaitsSwitch.isChecked = prefs.hideWaitsInReport
            showScenariosSwitch.isChecked = prefs.showAgentScenarios
            scenariosSubTv.text = formatScenariosSubtitle()
            selectedWinMode = WindowMode.fromId(prefs.windowModeId)
            winGroup.selectById(selectedWinMode.id, animate = false, notify = false)
            refreshWinDesc()
            selectedThinkingMode = prefs.thinkingMode.takeIf { it in listOf("auto", "always", "off") } ?: "auto"
            thinkGroup.selectById(selectedThinkingMode, animate = false, notify = false)
            refreshThinkingDesc()
            memInput.setText(prefs.userMemory)
            visualEffectsSwitch.isChecked = prefs.agentVisualEffectsEnabled
            onResumeSyncProviders?.invoke()
            updateApiKeysSummary()
            val curSig = DynamicTheme.getThemeSignature(this)
            val expectedSig = "${selectedThemePreset.id}|${amoledSwitch.isChecked}"
            if (curSig != expectedSig) {
                recreate()
            }
        }

        val saveAction = {
            val curProv = prefs.activeProvider
            val chosenModel = modelInput.text.toString().trim().ifEmpty { curProv.defaultModel }
            prefs.setProviderModel(curProv, chosenModel)
            prefs.modelSelectionMode = selectedModelMode
            prefs.thinkingMode = selectedThinkingMode
            prefs.userMemory = memInput.text.toString()
            prefs.autoSendMessages = autoSendSwitch.isChecked
            prefs.hideWaitsInReport = hideWaitsSwitch.isChecked
            prefs.showAgentScenarios = showScenariosSwitch.isChecked
            prefs.backupIncludeApiKeys = includeKeysSwitch.isChecked
            prefs.agentVisualEffectsEnabled = visualEffectsSwitch.isChecked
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
            setPadding(dp(18), dp(14), dp(18), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(16)
                bottomMargin = dp(6)
            }
            setOnClickListener { saveAction() }
        }
        content.addView(bottomSaveBtn)

        // 8. О приложении (сегментированная пара карточек, сохраняет пасхалку 7 тапов)
        content.addView(Md3eStyle.makeSectionHeader(this, "О приложении", pal, topMarginDp = 12))
        val aboutGroup = makeSegmentGroup()
        val currentVersionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Exception) {
            "?"
        }
        var verTapCount = 0
        var lastVerTapMs = 0L
        val (versionRow, _, _) = makeActionRow(
            title = "Текущая версия",
            subtitle = null,
            trailing = "v$currentVersionName",
            trailingColor = primaryColor,
            trailingMono = true
        ) {}
        versionRow.setOnClickListener { v ->
            val nowTap = SystemClock.uptimeMillis()
            if (nowTap - lastVerTapMs > 1800L) verTapCount = 0
            lastVerTapMs = nowTap
            verTapCount++
            if (verTapCount in 4..6) v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (verTapCount >= 7) {
                verTapCount = 0
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                startActivity(Intent(this@SettingsActivity, EasterEggActivity::class.java))
            }
        }
        val openAuthorLink = {
            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/wybio")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            } catch (_: Exception) {
                Toast.makeText(this@SettingsActivity, "Не удалось открыть ссылку", Toast.LENGTH_SHORT).show()
            }
        }
        val (authorRow, _, _) = makeActionRow(
            title = "Автор — boogiebeexxx",
            subtitle = "t.me/wybio",
            trailing = ""
        ) { openAuthorLink() }
        authorRow.addView(
            Md3eCircleIconButton(
                this, pal, Md3eIcon.ARROW_UP_RIGHT, sizeDp = 34, bgColor = surfaceContainerHigh, iconColor = primaryColor
            ).apply {
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
                onButtonClick = { openAuthorLink() }
            }
        )
        aboutGroup.addView(versionRow)
        aboutGroup.addView(authorRow)
        Md3eStyle.applySegmentedGroup(aboutGroup, surfaceContainer, density)
        content.addView(aboutGroup)

        topBar.background = null
        topBar.clipChildren = false
        topBar.clipToPadding = false

        var topSaveHidden = false
        fun updateTopSaveVisibility(animate: Boolean) {
            if (bottomSaveBtn.height == 0 || scroll.height == 0) return
            val scrollBottom = scroll.scrollY + scroll.height
            val shouldHide = scrollBottom >= bottomSaveBtn.top + dp(56)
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
                    .scaleX(0.92f)
                    .scaleY(0.92f)
                    .setInterpolator(DecelerateInterpolator(2.0f))
                    .setDuration(240L)
                    .start()
            } else {
                topSaveBtn.isClickable = true
                topSaveBtn.isEnabled = true
                topSaveBtn.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setInterpolator(OvershootInterpolator(1.25f))
                    .setDuration(270L)
                    .start()
            }
        }

        fun syncSettingsPadding() {
            val topBarH = topBar.height
            if (topBarH > 0) {
                val targetTopBlurH = topBarH + dp(38)
                val lp = topBlurView.layoutParams
                if (lp.height != targetTopBlurH) {
                    lp.height = targetTopBlurH
                    topBlurView.layoutParams = lp
                }
            }
            val topPad = (topBarH + dp(12)).coerceAtLeast(dp(74))
            val botPad = dp(92)
            if (content.paddingTop != topPad || content.paddingBottom != botPad) {
                content.setPadding(dp(16), topPad, dp(16), botPad)
            }
            topBlurView.invalidateThrottled()
            bottomBlurView.invalidateThrottled()
        }

        scroll.addView(content)
        root.addView(scroll)
        root.addView(topBlurView)
        root.addView(bottomBlurView)
        root.addView(topBar)
        setContentView(root)

        topBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncSettingsPadding() }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            topBlurView.invalidateThrottled()
            bottomBlurView.invalidateThrottled()
        }
        scroll.setOnScrollChangeListener { _, _, _, _, _ ->
            updateTopSaveVisibility(true)
            topBlurView.invalidateNow()
            bottomBlurView.invalidateNow()
        }
        scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateTopSaveVisibility(true)
            topBlurView.invalidateThrottled()
            bottomBlurView.invalidateThrottled()
        }
        if (savedInstanceState != null) {
            savedInstanceState.getString("draft_model")?.let { modelInput.setText(it) }
            savedInstanceState.getString("draft_memory")?.let { memInput.setText(it) }
            savedInstanceState.getString("draft_win_mode")?.let {
                selectedWinMode = WindowMode.fromId(it)
                winGroup.selectById(selectedWinMode.id, animate = false, notify = false)
                refreshWinDesc()
            }
            savedInstanceState.getString("draft_think_mode")?.let {
                selectedThinkingMode = it
                thinkGroup.selectById(selectedThinkingMode, animate = false, notify = false)
                refreshThinkingDesc()
            }
            if (savedInstanceState.containsKey("draft_auto_send")) {
                autoSendSwitch.isChecked = savedInstanceState.getBoolean("draft_auto_send")
            }
            if (savedInstanceState.containsKey("draft_hide_waits")) {
                hideWaitsSwitch.isChecked = savedInstanceState.getBoolean("draft_hide_waits")
            }
        }
        saveDraftState = { out ->
            out.putInt("draft_scroll_y", scroll.scrollY)
            out.putString("draft_model", modelInput.text?.toString().orEmpty())
            out.putString("draft_memory", memInput.text?.toString().orEmpty())
            out.putString("draft_win_mode", selectedWinMode.id)
            out.putString("draft_think_mode", selectedThinkingMode)
            out.putBoolean("draft_auto_send", autoSendSwitch.isChecked)
            out.putBoolean("draft_hide_waits", hideWaitsSwitch.isChecked)
        }
        val restoreScrollY = savedInstanceState?.getInt("draft_scroll_y", 0) ?: 0
        scroll.post {
            syncSettingsPadding()
            if (restoreScrollY > 0) scroll.scrollTo(0, restoreScrollY)
            updateTopSaveVisibility(false)
        }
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
            if (preview.mediaCount > 0) {
                append("\n• Медиафайлы: ${preview.mediaCount} шт. (${AttachmentManager.formatSize(preview.mediaBytes)})")
            }
        }
        card.addView(TextView(this).apply {
            text = summary
            textSize = 14f
            setTextColor(onSurfaceVariant)
            setLineSpacing(dp(2).toFloat(), 1.1f)
            setPadding(0, dp(10), 0, dp(16))
        })
        var dialog: AlertDialog? = null
        var importStarted = false
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(createPillButton("Отмена", surfaceContainerHigh, onSurface).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener {
                preview.cleanupTemp()
                dialog?.dismiss()
            }
        })
        row.addView(createPillButton("Импортировать", primaryColor, onPrimaryColor).apply {
            setOnClickListener {
                importStarted = true
                dialog?.dismiss()
                Toast.makeText(this@SettingsActivity, "Восстанавливаю бэкап...", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    val res = withContext(Dispatchers.IO) {
                        BackupManager.applyBackupPreview(this@SettingsActivity, prefs, preview)
                    }
                    if (isFinishing || isDestroyed) return@launch
                    res.onSuccess { msg ->
                        onBackupImported?.invoke()
                        Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_LONG).show()
                    }.onFailure { err ->
                        Toast.makeText(this@SettingsActivity, "Ошибка импорта: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        })
        card.addView(row)
        dialog = AlertDialog.Builder(this).setView(card).create()
        dialog.setOnCancelListener { if (!importStarted) preview.cleanupTemp() }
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
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.96f).scaleY(0.96f)
                        .setInterpolator(DecelerateInterpolator(1.8f)).setDuration(105).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f)
                        .setInterpolator(OvershootInterpolator(1.35f))
                        .setDuration(210).start()
                }
            }
            false
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        saveDraftState?.invoke(outState)
    }

    override fun onResume() {
        super.onResume()
        onResumeSyncProviders?.invoke()
        updateApiKeysSummary()
    }

    private fun updateApiKeysSummary() {
        val p = PrefsManager(this)
        val total = p.getTotalConfiguredKeysCount()
        val activeLabel = p.getActiveProviderDisplayLabel()
        val breakdown = AiProvider.values().mapNotNull { prov ->
            val c = if (prov == AiProvider.CUSTOM) p.getCustomEndpoints().count { it.isReady() } else p.getProviderKeysList(prov).size
            if (c > 0) "${prov.shortName}: $c" else null
        }.joinToString(", ")
        apiKeysSummaryTv?.text = if (total == 0) {
            "Ключи не добавлены — нажми для настройки провайдеров"
        } else {
            "Основной: $activeLabel • ключей/слотов: $total ($breakdown)"
        }
    }

    private fun showAgentScenariosDialog(onUpdated: () -> Unit) {
        val density = resources.displayMetrics.density
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = GradientDrawable().apply {
                setColor(bgSurface)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), outlineVariant)
            }
        }
        card.addView(TextView(this).apply {
            text = "Быстрые сценарии Агента"
            textSize = 18.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
        })
        card.addView(TextView(this).apply {
            text = "Чипы над полем ввода в режиме Агента. Можно отредактировать, удалить все или полностью выключить панель тумблером."
            textSize = 12.2f
            setTextColor(onSurfaceVariant)
            setPadding(0, dp(4), 0, dp(10))
        })

        val listScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.38f).toInt()
            )
        }
        val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listScroll.addView(listCol)
        card.addView(listScroll)

        var dialog: AlertDialog? = null
        lateinit var renderList: () -> Unit

        fun openEditor(editIndex: Int?) {
            val currentList = prefs.getAgentScenarios().toMutableList()
            val existing = editIndex?.let { currentList.getOrNull(it) }
            val eCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(18), dp(18), dp(16))
                background = GradientDrawable().apply {
                    setColor(bgSurface)
                    cornerRadius = dp(26).toFloat()
                    setStroke(dp(1), outlineVariant)
                }
            }
            eCard.addView(TextView(this).apply {
                text = if (existing == null) "Новый сценарий" else "Редактировать сценарий"
                textSize = 17.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(onSurface)
                setPadding(0, 0, 0, dp(10))
            })
            val labelEt = EditText(this).apply {
                hint = "Короткое название на чипе (например, Будильник 7:30)"
                setText(existing?.label.orEmpty())
                setTextColor(onSurface)
                setHintTextColor(onSurfaceVariant)
                textSize = 14f
                isSingleLine = true
                setPadding(dp(13), dp(10), dp(13), dp(10))
                background = GradientDrawable().apply {
                    setColor(surfaceContainerHigh)
                    cornerRadius = dp(16).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            val promptEt = EditText(this).apply {
                hint = "Текст задачи, который подставится в поле ввода..."
                setText(existing?.prompt.orEmpty())
                setTextColor(onSurface)
                setHintTextColor(onSurfaceVariant)
                textSize = 14f
                minLines = 3
                maxLines = 5
                gravity = Gravity.TOP or Gravity.START
                setPadding(dp(13), dp(10), dp(13), dp(10))
                background = GradientDrawable().apply {
                    setColor(surfaceContainerHigh)
                    cornerRadius = dp(16).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(14) }
            }
            eCard.addView(labelEt)
            eCard.addView(promptEt)

            var eDlg: AlertDialog? = null
            val eBtns = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            eBtns.addView(createPillButton("Отмена", surfaceContainerHigh, onSurface).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                setOnClickListener { eDlg?.dismiss() }
            })
            eBtns.addView(createPillButton("Сохранить", primaryColor, onPrimaryColor).apply {
                setOnClickListener {
                    val lbl = labelEt.text?.toString()?.trim().orEmpty()
                    val pr = promptEt.text?.toString().orEmpty()
                    if (lbl.isEmpty() || pr.isBlank()) {
                        Toast.makeText(this@SettingsActivity, "Заполни название и текст задачи", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    val item = AgentScenario(lbl, pr)
                    if (editIndex != null && editIndex in currentList.indices) {
                        currentList[editIndex] = item
                    } else {
                        currentList.add(item)
                    }
                    prefs.saveAgentScenarios(currentList)
                    eDlg?.dismiss()
                    renderList()
                    onUpdated()
                }
            })
            eCard.addView(eBtns)
            eDlg = AlertDialog.Builder(this).setView(eCard).create()
            eDlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            eDlg.show()
        }

        renderList = {
            listCol.removeAllViews()
            val items = prefs.getAgentScenarios()
            if (items.isEmpty()) {
                listCol.addView(TextView(this).apply {
                    text = "Сценариев нет — панель чипов скрыта.\nНажми «+ Добавить» или «Сбросить»."
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setTextColor(onSurfaceVariant)
                    setPadding(dp(12), dp(24), dp(12), dp(24))
                })
            } else {
                items.forEachIndexed { idx, sc ->
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(13), dp(10), dp(8), dp(10))
                        background = Md3eStyle.segmentedDrawable(
                            bgColor = surfaceContainer,
                            index = idx,
                            count = items.size,
                            density = density,
                            outerDp = 18f,
                            innerDp = 5f
                        )
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = if (idx < items.lastIndex) dp(3) else 0 }
                    }
                    val col = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(8)
                        }
                    }
                    col.addView(TextView(this).apply {
                        text = sc.label
                        textSize = 13.5f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(onSurface)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    col.addView(TextView(this).apply {
                        text = sc.prompt.trim()
                        textSize = 11.5f
                        setTextColor(onSurfaceVariant)
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(0, dp(2), 0, 0)
                    })
                    row.addView(col)

                    row.clipChildren = false
                    row.clipToPadding = false
                    val editBtn = Md3eCircleIconButton(
                        this, pal, Md3eIcon.EDIT, sizeDp = 32, bgColor = surfaceContainerHigh, iconColor = onSurfaceVariant
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(5) }
                        onButtonClick = { openEditor(idx) }
                    }
                    val delBtn = Md3eCircleIconButton(
                        this, pal, Md3eIcon.DELETE, sizeDp = 32, bgColor = surfaceContainerHigh, iconColor = onSurfaceVariant
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
                        onButtonClick = {
                            val next = prefs.getAgentScenarios().toMutableList()
                            if (idx in next.indices) {
                                next.removeAt(idx)
                                prefs.saveAgentScenarios(next)
                                renderList()
                                onUpdated()
                            }
                        }
                    }
                    row.addView(editBtn)
                    row.addView(delBtn)
                    listCol.addView(row)
                }
            }
        }
        renderList()

        val topBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(6))
        }
        topBtns.addView(TextView(this).apply {
            text = "+ Добавить"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onPrimaryColor)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = Md3eStyle.connectedHorizontalDrawable(primaryColor, 0, 2, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) }
            Md3eStyle.applySpringPress(this, 0.96f)
            setOnClickListener { openEditor(null) }
        })
        topBtns.addView(TextView(this).apply {
            text = "Очистить все"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSecondaryContainer)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = Md3eStyle.connectedHorizontalDrawable(secondaryContainer, 1, 2, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            Md3eStyle.applySpringPress(this, 0.96f)
            setOnClickListener {
                prefs.saveAgentScenarios(emptyList())
                renderList()
                onUpdated()
            }
        })
        card.addView(topBtns)

        val bottomBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        bottomBtns.addView(createPillButton("По умолчанию", surfaceContainerHigh, onSurfaceVariant).apply {
            textSize = 12.5f
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener {
                prefs.resetAgentScenariosToDefault()
                renderList()
                onUpdated()
            }
        })
        bottomBtns.addView(createPillButton("Готово", surfaceContainerHigh, onSurface).apply {
            textSize = 12.5f
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { dialog?.dismiss() }
        })
        card.addView(bottomBtns)

        dialog = AlertDialog.Builder(this).setView(card).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun showFaqDialog() {
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background = GradientDrawable().apply {
                setColor(bgSurface)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), outlineVariant)
            }
        }
        card.addView(TextView(this).apply {
            text = "FAQ и подсказки Niobi"
            textSize = 19f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
            setPadding(0, 0, 0, dp(10))
        })

        val items = listOf(
            "Чем отличаются режимы Агент и Чат?" to
                "Иконка с галстуком — Агент (управляет смартфоном через Accessibility). Иконка диалога — прямой Чат с ИИ без кликов по экрану (поддерживает Markdown, код, таблицы, формулы, файлы и память).",
            "HTTP 403 / геоблок / google.com/sorry" to
                "Для Google Gemini, AI Studio и импорта публичных ссылок нужен VPN/прокси. Если при импорте вылезла страница sorry/index — пройди капчу прямо в окне импорта или зафиксируй один выходной узел VPN без ротации IP.",
            "HTTP 402 или 429 на провайдере" to
                "402 означает, что на аккаунте провайдера нет активного тарифа (например, Mistral). Niobi сам пропустит его и переключится на резервный провайдер, а лишний провайдер можно исключить чипом в Настройках.",
            "Несколько «Своих API» одновременно" to
                "В «API-ключи и провайдеры → Свой API» можно добавить сразу несколько OpenAI-совместимых шлюзов (UnoRouter, AnyAPI, Kilo Gateway и др.), отдельно сканировать их модели и включать/выключать участие в автопереключении.",
            "Подробности ответа и действия" to
                "Нажми на любой ответ в чате, чтобы увидеть использованную модель, время ответа, поисковые запросы, перегенерировать ответ, скопировать логи или удалить сообщение. Удержание включает мультивыбор."
        )

        val faqGroup = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        items.forEach { (q, a) ->
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            box.addView(TextView(this).apply {
                text = q
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(primaryColor)
                setPadding(0, 0, 0, dp(4))
            })
            box.addView(TextView(this).apply {
                text = a
                textSize = 12.5f
                setLineSpacing(dp(2).toFloat(), 1.07f)
                setTextColor(onSurfaceVariant)
            })
            faqGroup.addView(box)
        }
        Md3eStyle.applySegmentedGroup(faqGroup, surfaceContainer, resources.displayMetrics.density, gapDp = 3, outerDp = 18f, innerDp = 5f)
        card.addView(faqGroup)

        var dlg: AlertDialog? = null
        card.addView(createPillButton("Понятно", primaryColor, onPrimaryColor).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
            setOnClickListener { dlg?.dismiss() }
        })
        scroll.addView(card)
        val created = AlertDialog.Builder(this).setView(scroll).create()
        dlg = created
        created.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        created.show()
    }
}
