package com.boogie.agent

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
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
    private fun blendColors(c1: Int, c2: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val inv = 1f - t
        val a = (Color.alpha(c1) * inv + Color.alpha(c2) * t).toInt().coerceIn(0, 255)
        val r = (Color.red(c1) * inv + Color.red(c2) * t).toInt().coerceIn(0, 255)
        val g = (Color.green(c1) * inv + Color.green(c2) * t).toInt().coerceIn(0, 255)
        val b = (Color.blue(c1) * inv + Color.blue(c2) * t).toInt().coerceIn(0, 255)
        return Color.argb(a, r, g, b)
    }

    private inner class Md3eToggleView(
        ctx: Context,
        initialChecked: Boolean
    ) : View(ctx) {
        private var checkedState: Boolean = initialChecked
        private var progress: Float = if (initialChecked) 1f else 0f
        private var animator: ValueAnimator? = null
        private val d = resources.displayMetrics.density

        private val trackFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val trackDepthPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val trackRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * d
        }
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val thumbOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val thumbInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val thumbHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.9f * d
        }
        private val trackRect = RectF()
        private val rimRect = RectF()

        fun isCheckedNow(): Boolean = checkedState

        fun setCheckedState(checked: Boolean, animate: Boolean) {
            if (checkedState == checked && animator == null) return
            checkedState = checked
            val target = if (checked) 1f else 0f
            animator?.cancel()
            if (!animate) {
                progress = target
                invalidate()
                return
            }
            animator = ValueAnimator.ofFloat(progress, target).apply {
                duration = 230L
                interpolator = OvershootInterpolator(0.85f)
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension((56f * d).toInt(), (32f * d).toInt())
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (h > 0) {
                val pad = 1.0f * d
                trackDepthPaint.shader = LinearGradient(
                    0f, pad, 0f, h - pad,
                    intArrayOf(Color.argb(42, 0, 0, 0), Color.argb(0, 0, 0, 0), Color.argb(18, 255, 255, 255)),
                    floatArrayOf(0f, 0.42f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
        }

        override fun onDetachedFromWindow() {
            animator?.cancel()
            animator = null
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val cp = progress.coerceIn(0f, 1f)
            val offTrack = blendColors(surfaceContainerHigh, outlineVariant, 0.42f)
            val onTrack = primaryColor
            val trackColor = blendColors(offTrack, onTrack, cp)
            val rimColor = blendColors(trackColor, Color.BLACK, 0.24f)

            val pad = 1.0f * d
            trackRect.set(pad, pad, w - pad, h - pad)
            val radius = trackRect.height() / 2f

            // Основной скруглённый трек
            trackFillPaint.color = trackColor
            canvas.drawRoundRect(trackRect, radius, radius, trackFillPaint)

            // Лёгкая внутренняя тень трека сверху вниз для мягкой глубины
            canvas.drawRoundRect(trackRect, radius, radius, trackDepthPaint)

            // Чёткий тёмный контур по краю трека (как на референсе)
            val rimInset = pad + trackRimPaint.strokeWidth / 2f
            rimRect.set(rimInset, rimInset, w - rimInset, h - rimInset)
            trackRimPaint.color = rimColor
            canvas.drawRoundRect(rimRect, rimRect.height() / 2f, rimRect.height() / 2f, trackRimPaint)

            // Геометрия объёмного круглого бегунка
            val thumbR = (h / 2f) - 3.3f * d
            val minCx = h / 2f
            val maxCx = w - h / 2f
            val cx = (minCx + (maxCx - minCx) * progress).coerceIn(minCx - 1.5f * d, maxCx + 1.5f * d)
            val cy = h / 2f

            // Мягкая аппаратная тень под бегунком
            val shY = cy + 1.6f * d
            val shR = thumbR + 3.2f * d
            shadowPaint.shader = RadialGradient(
                cx, shY, shR,
                intArrayOf(
                    Color.argb(105, 0, 0, 0),
                    Color.argb(58, 0, 0, 0),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.66f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, shY, shR, shadowPaint)

            // Внешнее кольцо бегунка в тонах MD3E
            val thumbOff = blendColors(onSurface, onSurfaceVariant, 0.25f)
            val thumbOn = blendColors(Color.WHITE, onSecondaryContainer, 0.16f)
            val thumbBase = blendColors(thumbOff, thumbOn, cp)
            thumbOuterPaint.color = thumbBase
            canvas.drawCircle(cx, cy, thumbR, thumbOuterPaint)

            // Внутренний мягкий рельеф диска бегунка (эффект как на примере)
            val innerR = thumbR * 0.80f
            thumbInnerPaint.shader = LinearGradient(
                cx, cy - innerR, cx, cy + innerR,
                blendColors(thumbBase, Color.BLACK, 0.08f),
                blendColors(thumbBase, Color.WHITE, 0.35f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, innerR, thumbInnerPaint)

            // Тонкий световой блик по внешнему ободку
            thumbHighlightPaint.color = Color.argb(130, 255, 255, 255)
            canvas.drawCircle(cx, cy, thumbR - 0.45f * d, thumbHighlightPaint)
        }
    }

    private inner class Md3eSwitchRow(
        ctx: Context,
        label: String,
        initialChecked: Boolean,
        bottomPadDp: Int = 6
    ) : LinearLayout(ctx) {
        private val toggle = Md3eToggleView(ctx, initialChecked)
        private var onChanged: ((View, Boolean) -> Unit)? = null

        var isChecked: Boolean
            get() = toggle.isCheckedNow()
            set(value) {
                toggle.setCheckedState(value, animate = false)
            }

        fun setOnCheckedChangeListener(listener: (View, Boolean) -> Unit) {
            onChanged = listener
        }

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(0, dp(4), 0, dp(bottomPadDp))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

            addView(TextView(ctx).apply {
                text = label
                setTextColor(onSurface)
                textSize = 14.5f
                layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(12)
                }
            })
            addView(toggle)

            setOnClickListener {
                val next = !toggle.isCheckedNow()
                toggle.setCheckedState(next, animate = true)
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onChanged?.invoke(this, next)
            }
        }
    }


    private lateinit var prefs: PrefsManager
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

        val root = FrameLayout(this).apply {
            setBackgroundColor(bgSurface)
            fitsSystemWindows = true
        }

        // Верхняя панель экрана настроек (лежит поверх прогрессивного блюра)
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

        // Прокручиваемое тело настроек (уходит под верхнее и нижнее размытие)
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
            topBlurView.invalidateNow()
            bottomBlurView.invalidateNow()
        }
        scroll.onOverscrollChanged = {
            topBlurView.invalidateNow()
            bottomBlurView.invalidateNow()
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
        val autoSendSwitch = Md3eSwitchRow(
            this,
            "Отправлять сообщения без подтверждения",
            prefs.autoSendMessages,
            bottomPadDp = 10
        )
        val hideWaitsSwitch = Md3eSwitchRow(
            this,
            "Скрывать ожидания в отчёте",
            prefs.hideWaitsInReport,
            bottomPadDp = 2
        )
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

        // 3. Модель активного провайдера с пресетами
        val modelSec = makeSection(
            "Модель (${prefs.activeProvider.shortName})",
            "Выбери пресет или впиши название модели вручную"
        ).apply {
            layoutTransition = android.animation.LayoutTransition().apply {
                enableTransitionType(android.animation.LayoutTransition.CHANGING)
                setDuration(200L)
            }
        }
        val modelSecTitleTv = modelSec.getChildAt(0) as? TextView
        val geminiPresets = listOf(
            "Быстрая" to "gemini-3.5-flash-lite",
            "Умная" to "gemini-3.8-flash",
            "Flash Latest" to "gemini-flash-latest",
            "Auto Lite" to "gemini-flash-lite-latest"
        )
        var activePresets: List<Pair<String, String>> = geminiPresets
        val presetScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 0, 0, dp(10))
        }
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        presetScroll.addView(presetRow)
        val modelInput = makeStyledEdit(prefs.activeProvider.defaultModel, prefs.getProviderModel(prefs.activeProvider), 1, 1)
        val presetChips = mutableListOf<Pair<String, TextView>>()

        fun refreshModelChips(currentModel: String) {
            val cur = currentModel.trim()
            val matchedAny = activePresets.any { it.second.equals(cur, ignoreCase = true) }
            presetChips.forEach { (target, chip) ->
                val active = if (target == "custom") !matchedAny else target.equals(cur, ignoreCase = true)
                chip.setTextColor(if (active) onPrimaryColor else onSecondaryContainer)
                (chip.background as? GradientDrawable)?.setColor(if (active) primaryColor else secondaryContainer)
            }
        }

        fun rebuildProviderPresets(prov: AiProvider) {
            modelSecTitleTv?.text = "Модель (${prefs.getActiveProviderDisplayLabel()})"
            modelInput.hint = prov.defaultModel
            val scanned = prefs.getScannedModelsList(prov)
            activePresets = if (prov == AiProvider.GEMINI) {
                geminiPresets
            } else {
                (scanned.ifEmpty { prov.defaultModels }).take(5).map { id ->
                    val shortLbl = id.substringAfterLast("/").take(22)
                    shortLbl to id
                }
            }
            presetRow.removeAllViews()
            presetChips.clear()
            activePresets.forEach { (label, modelId) ->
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
                    ).apply { marginEnd = dp(8) }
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
            refreshModelChips(modelInput.text?.toString() ?: "")
        }

        modelInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                refreshModelChips(s?.toString() ?: "")
            }
        })
        rebuildProviderPresets(prefs.activeProvider)

        var selectedModelMode = prefs.modelSelectionMode.takeIf { it in listOf("auto", "manual") } ?: "auto"
        val modelModeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val modelModeDescTv = TextView(this).apply {
            textSize = 12f
            setTextColor(onSurfaceVariant)
            setPadding(dp(2), 0, dp(2), dp(10))
        }
        val modelModePills = mutableListOf<Pair<String, TextView>>()

        fun refreshModelModeUi() {
            modelModePills.forEach { (id, tv) ->
                val active = id == selectedModelMode
                tv.setTextColor(if (active) onPrimaryColor else onSurface)
                (tv.background as? GradientDrawable)?.setColor(if (active) primaryColor else surfaceContainerHigh)
            }
            val isManual = selectedModelMode == "manual"
            presetScroll.visibility = if (isManual) View.VISIBLE else View.GONE
            modelInput.visibility = if (isManual) View.VISIBLE else View.GONE
            modelModeDescTv.text = if (isManual) {
                "Вручную: основной всегда используется выбранная ниже модель (при 503/429 сработает резерв)."
            } else {
                "Авто: Niobi сам выбирает лучшую доступную модель из ключа с учётом лимитов и перегрузок."
            }
        }

        listOf("auto" to "Авто-выбор", "manual" to "Вручную").forEachIndexed { idx, (mId, mLabel) ->
            val pill = TextView(this).apply {
                text = mLabel
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = GradientDrawable().apply { cornerRadius = dp(18).toFloat() }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx == 0) marginEnd = dp(8)
                }
                applySpringTouch(this)
                setOnClickListener {
                    selectedModelMode = mId
                    prefs.modelSelectionMode = mId
                    refreshModelModeUi()
                }
            }
            modelModePills.add(mId to pill)
            modelModeRow.addView(pill)
        }

        val scanRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        lateinit var pickScannedBtn: TextView
        fun refreshScannedCountBtn() {
            val cnt = prefs.getScannedModelsList(prefs.activeProvider).size
            pickScannedBtn.text = if (cnt > 0) "Доступные ($cnt)" else "Список пуст"
            pickScannedBtn.alpha = if (cnt > 0) 1f else 0.55f
        }
        val scanModelsBtn = createPillButton("Сканировать модели", secondaryContainer, onSecondaryContainer).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                text = "Сканирую..."
                isEnabled = false
                ModelScanner.scanAsync(prefs, prefs.activeProvider) { models, err ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        text = "Сканировать модели"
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
        pickScannedBtn = createPillButton("Доступные", surfaceContainerHigh, onSurface).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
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

        modelSec.addView(modelModeRow)
        modelSec.addView(modelModeDescTv)
        modelSec.addView(presetScroll)
        modelSec.addView(modelInput)
        modelSec.addView(scanRow)
        modelInput.setText(prefs.getProviderModel(prefs.activeProvider))
        refreshModelModeUi()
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

        // 4. API-ключи и провайдеры
        val kPal = DynamicTheme.getPalette(this)
        val apiKeysEntrySec = makeSection("API-ключи и провайдеры", "Проверка, удаление, ручное и автополучение")
        val openKeysBtn = createPillButton("API-ключи и провайдеры", kPal.primary, kPal.onPrimary).apply {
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

        val pPal = DynamicTheme.getPalette(this)
        val autoSwitchProviderRow = Md3eSwitchRow(
            this,
            "Автопереключение провайдера при лимитах/сбоях",
            prefs.autoSwitchProvider,
            bottomPadDp = 8
        ).apply {
            (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(10)
        }
        val exclTitleTv = TextView(this).apply {
            text = "Участвуют в автопереключении (нажми, чтобы исключить):"
            textSize = 12f
            setTextColor(onSurfaceVariant)
            setPadding(dp(2), dp(2), dp(2), dp(8))
        }
        val exclScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val exclRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        exclScroll.addView(exclRow)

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
                    setTextColor(if (excluded) onSurfaceVariant else onSecondaryContainer)
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    background = GradientDrawable().apply {
                        setColor(if (excluded) surfaceContainerHigh else secondaryContainer)
                        cornerRadius = dp(16).toFloat()
                        if (excluded) setStroke(dp(1), pPal.outlineVariant)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(6) }
                    applySpringTouch(this)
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

        apiKeysEntrySec.addView(autoSwitchProviderRow)
        apiKeysEntrySec.addView(exclTitleTv)
        apiKeysEntrySec.addView(exclScroll)
        content.addView(apiKeysEntrySec)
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
        val memSec = makeSection("Память агента о тебе", "Контекст, контакты, приоритетные приложения и привычки")
        val memInput = makeStyledEdit("Опиши себя, контакты и предпочтения...", prefs.userMemory, 6, 12)
        memSec.addView(memInput)
        content.addView(memSec)

        // 6. Резервное копирование
        val backupSec = makeSection(
            "Резервное копирование",
            "Экспорт настроек, ключей (нейросетей и поиска), памяти, чатов и медиа в один ZIP-архив (импорт старых JSON тоже поддерживается)"
        )
        val includeKeysSwitch = Md3eSwitchRow(
            this,
            "Включать API-ключи в бэкап",
            prefs.backupIncludeApiKeys,
            bottomPadDp = 12
        ).apply {
            setOnCheckedChangeListener { _, checked -> prefs.backupIncludeApiKeys = checked }
        }
        val backupBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val exportBtn = createPillButton("Экспорт ZIP", primaryColor, onPrimaryColor).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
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
        val importBtn = createPillButton("Импорт", secondaryContainer, onSecondaryContainer).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                importLauncher.launch(arrayOf("application/zip", "application/json", "text/plain", "*/*"))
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
                isEnabled = false
                text = "Сканирую систему..."
                lifecycleScope.launch {
                    val info = withContext(Dispatchers.IO) { SystemScanner.scanAndSave(this@SettingsActivity, prefs) }
                    if (!isFinishing && !isDestroyed) {
                        isEnabled = true
                        text = "Пересканировать систему"
                        rescanStatusTv.text = info
                        rescanStatusTv.visibility = View.VISIBLE
                        Toast.makeText(this@SettingsActivity, "Индекс системы обновлён", Toast.LENGTH_SHORT).show()
                    }
                }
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
        val updateBtn = createPillButton("Проверить обновления (v${BuildConfig.VERSION_NAME})", surfaceContainerHigh, onSurface).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                text = "Проверяю GitHub Releases..."
                isEnabled = false
                UpdateChecker.checkAndShow(this@SettingsActivity) {
                    if (!isFinishing && !isDestroyed) {
                        text = "Проверить обновления (v${BuildConfig.VERSION_NAME})"
                        isEnabled = true
                    }
                }
            }
        }
        val visualEffectsSwitch = Md3eSwitchRow(
            this,
            "Свечение экрана и призрачный курсор агента",
            prefs.agentVisualEffectsEnabled
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.agentVisualEffectsEnabled = checked
                AgentAccessibilityService.instance?.refreshEffectsOverlayState()
            }
        }
        sysSec.addView(visualEffectsSwitch)
        sysSec.addView(rescanBtn)
        sysSec.addView(oemBatteryBtn)
        val faqBtn = createPillButton("FAQ и подсказки", surfaceContainerHigh, onSurface).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { showFaqDialog() }
        }
        sysSec.addView(onboardingBtn)
        sysSec.addView(faqBtn)
        sysSec.addView(updateBtn)
        sysSec.addView(rescanStatusTv)
        content.addView(sysSec)

        onBackupImported = {
            autoSendSwitch.isChecked = prefs.autoSendMessages
            hideWaitsSwitch.isChecked = prefs.hideWaitsInReport
            selectedWinMode = WindowMode.fromId(prefs.windowModeId)
            refreshWinPills()
            selectedThinkingMode = prefs.thinkingMode.takeIf { it in listOf("auto", "always", "off") } ?: "auto"
            refreshThinkingPills()
            memInput.setText(prefs.userMemory)
            visualEffectsSwitch.isChecked = prefs.agentVisualEffectsEnabled
            onResumeSyncProviders?.invoke()
            updateApiKeysSummary()
        }

        val saveAction = {
            val curProv = prefs.activeProvider
            val chosenModel = modelInput.text.toString().trim().ifEmpty { curProv.defaultModel }
            prefs.setProviderModel(curProv, chosenModel)
            prefs.modelSelectionMode = selectedModelMode
            prefs.thinkingMode = selectedThinkingMode
            // ключи управляются через ApiKeysActivity: prefs.apiKeysRaw = keysInput.text.toString()
            prefs.userMemory = memInput.text.toString()
            prefs.autoSendMessages = autoSendSwitch.isChecked
            prefs.hideWaitsInReport = hideWaitsSwitch.isChecked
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
            setPadding(dp(18), dp(13), dp(18), dp(13))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(14)
            }
            setOnClickListener { saveAction() }
        }
        content.addView(bottomSaveBtn)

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
        var verTapCount = 0
        var lastVerTapMs = 0L
        versionField.isClickable = true
        versionField.setOnClickListener { v ->
            val nowTap = android.os.SystemClock.uptimeMillis()
            if (nowTap - lastVerTapMs > 1800L) verTapCount = 0
            lastVerTapMs = nowTap
            verTapCount++
            if (verTapCount in 4..6) v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            if (verTapCount >= 7) {
                verTapCount = 0
                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                startActivity(android.content.Intent(this@SettingsActivity, EasterEggActivity::class.java))
            }
        }
        applySpringTouch(versionField)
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
        scroll.post {
            syncSettingsPadding()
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
        var importStarted = false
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
            "Ключи не добавлены — нажми для настройки провайдеров и API-ключей"
        } else {
            "Основной: $activeLabel • ключей/слотов: $total ($breakdown)"
        }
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
                "Иконка с галстуком — Агент (управляет смартфоном через Accessibility). Иконка диалога — прямой Чат с ИИ без кликов по экрану (поддерживает Markdown, код, таблицы, файлы и память).",
            "HTTP 403 / геоблок / google.com/sorry" to
                "Для Google Gemini, AI Studio и импорта публичных ссылок нужен VPN/прокси. Если при импорте вылезла страница sorry/index — пройди капчу прямо в окне импорта или зафиксируй один выходной узел VPN без ротации IP.",
            "HTTP 402 или 429 на провайдере" to
                "402 означает, что на аккаунте провайдера нет активного тарифа (например, Mistral). Niobi сам пропустит его и переключится на резервный провайдер, а лишний провайдер можно исключить чипом в Настройках.",
            "Несколько «Своих API» одновременно" to
                "В «API-ключи и провайдеры → Свой API» можно добавить сразу несколько OpenAI-совместимых шлюзов (UnoRouter, AnyAPI, Kilo Gateway и др.), отдельно сканировать их модели и включать/выключать участие в автопереключении.",
            "Подробности ответа и действия" to
                "Нажми на любой ответ в чате, чтобы увидеть использованную модель, время ответа, поисковые запросы, перегенерировать ответ, скопировать логи или удалить сообщение. Удержание включает мультивыбор."
        )

        items.forEach { (q, a) ->
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(13), dp(10), dp(13), dp(10))
                background = GradientDrawable().apply {
                    setColor(surfaceContainer)
                    cornerRadius = dp(16).toFloat()
                    setStroke(dp(1), outlineVariant)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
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
            card.addView(box)
        }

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
