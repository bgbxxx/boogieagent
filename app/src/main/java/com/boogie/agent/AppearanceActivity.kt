package com.boogie.agent

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale
import kotlin.math.roundToInt

class AppearanceActivity : AppCompatActivity() {

    private lateinit var prefs: PrefsManager
    private lateinit var pal: ExpressivePalette
    private var saveScrollState: ((Bundle) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()

        pal = DynamicTheme.getPalette(this)
        prefs = PrefsManager(this)
        val density = resources.displayMetrics.density

        window.statusBarColor = pal.bgSurface
        window.navigationBarColor = pal.bgSurface

        val root = FrameLayout(this).apply {
            setBackgroundColor(pal.bgSurface)
            fitsSystemWindows = true
        }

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
            setTextColor(pal.onSurface)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.surfaceContainerHigh)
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
            text = "Оформление"
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            letterSpacing = -0.02f
        })
        titleCol.addView(TextView(this).apply {
            text = "Цвета, AMOLED, эффекты и комета"
            textSize = 12f
            setTextColor(pal.primary)
        })
        topBar.addView(backBtn)
        topBar.addView(titleCol)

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
            layoutParams = LinearLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val topBlurView = ProgressiveBlurView(this, BlurEdge.TOP, content, pal.bgSurface).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(96),
                Gravity.TOP
            )
        }
        val bottomBlurView = ProgressiveBlurView(this, BlurEdge.BOTTOM, content, pal.bgSurface).apply {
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

        fun makeSegmentGroup(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }

        fun makeCaption(textStr: String, topDp: Int = 6, bottomDp: Int = 6): TextView = TextView(this).apply {
            text = textStr
            textSize = 12.2f
            setTextColor(pal.onSurfaceVariant)
            setLineSpacing(dp(1).toFloat(), 1.08f)
            setPadding(dp(4), dp(topDp), dp(4), dp(bottomDp))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // 1. Цвет приложения и AMOLED
        content.addView(Md3eStyle.makeSectionHeader(this, "Цвет приложения", pal, topMarginDp = 4))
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
                    if (!isFinishing && !isDestroyed) recreate()
                }, 170L)
            }
        }
        themeScroll.addView(themeGroup)
        content.addView(themeScroll)
        content.addView(themeDescTv)

        val amoledGroup = makeSegmentGroup()
        val amoledSwitch = Md3eSwitchRow(
            this, pal,
            "Чистый чёрный фон (AMOLED)",
            prefs.amoledBlackBg,
            subtitle = "Глубокий #000000 фон для экономии OLED-экрана"
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.amoledBlackBg = checked
                scroll.postDelayed({
                    if (!isFinishing && !isDestroyed) recreate()
                }, 190L)
            }
        }
        amoledGroup.addView(amoledSwitch)
        Md3eStyle.applySegmentedGroup(amoledGroup, pal.surfaceContainer, density)
        content.addView(amoledGroup)

        // 2. Визуальные эффекты агента
        content.addView(Md3eStyle.makeSectionHeader(this, "Эффекты агента", pal))
        val agentFxGroup = makeSegmentGroup()
        val visualEffectsSwitch = Md3eSwitchRow(
            this, pal,
            "Свечение и призрачный курсор",
            prefs.agentVisualEffectsEnabled,
            subtitle = "Свечение краёв экрана и курсор во время работы агента"
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.agentVisualEffectsEnabled = checked
                AgentAccessibilityService.instance?.refreshEffectsOverlayState()
            }
        }
        agentFxGroup.addView(visualEffectsSwitch)
        Md3eStyle.applySegmentedGroup(agentFxGroup, pal.surfaceContainer, density)
        content.addView(agentFxGroup)

        // 3. Комета фонового размышления Niobi
        content.addView(Md3eStyle.makeSectionHeader(this, "Комета фонового размышления", pal))
        val cometToggleGroup = makeSegmentGroup()
        lateinit var cometDetailsBox: LinearLayout
        val cometEnabledSwitch = Md3eSwitchRow(
            this, pal,
            "Комета фонового размышления Niobi",
            prefs.assistCometEnabled,
            subtitle = "Световой фрагмент по краю экрана, пока помощник ждёт ответ в фоне"
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.assistCometEnabled = checked
                cometDetailsBox.visibility = if (checked) View.VISIBLE else View.GONE
                if (!checked) AssistBackgroundManager.stopPreviewIfRunning()
            }
        }
        cometToggleGroup.addView(cometEnabledSwitch)
        Md3eStyle.applySegmentedGroup(cometToggleGroup, pal.surfaceContainer, density)
        content.addView(cometToggleGroup)

        cometDetailsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (prefs.assistCometEnabled) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        // Направление движения
        cometDetailsBox.addView(makeCaption("Направление движения", topDp = 2, bottomDp = 5))
        val dirGroup = Md3eConnectedGroup(this, pal, fillWidth = true, buttonHeightDp = 42, textSizeSp = 13f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            setItems(
                listOf(
                    Md3eConnectedGroup.SegmentItem("cw", "По часовой"),
                    Md3eConnectedGroup.SegmentItem("ccw", "Против часовой")
                ),
                initialSelectedId = if (prefs.assistCometClockwise) "cw" else "ccw"
            )
            onItemSelected = { id, _ ->
                prefs.assistCometClockwise = (id == "cw")
            }
        }
        cometDetailsBox.addView(dirGroup)

        // Режим скорости: угловая / линейная
        cometDetailsBox.addView(makeCaption("Режим скорости", topDp = 2, bottomDp = 5))
        val speedModeDescTv = makeCaption("", topDp = 5, bottomDp = 8)
        fun updateSpeedModeDesc(mode: String) {
            speedModeDescTv.text = if (mode == "angular") {
                "Угловая: постоянная угловая скорость из центра — быстрее пролетает верх/низ и плавнее идёт вдоль боков."
            } else {
                "Линейная: строго одинаковая скорость вдоль всего периметра экрана."
            }
        }
        val speedModeGroup = Md3eConnectedGroup(this, pal, fillWidth = true, buttonHeightDp = 42, textSizeSp = 13f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setItems(
                listOf(
                    Md3eConnectedGroup.SegmentItem("angular", "Угловая"),
                    Md3eConnectedGroup.SegmentItem("linear", "Линейная")
                ),
                initialSelectedId = prefs.assistCometSpeedMode
            )
            onItemSelected = { id, _ ->
                prefs.assistCometSpeedMode = id
                updateSpeedModeDesc(id)
            }
        }
        updateSpeedModeDesc(prefs.assistCometSpeedMode)
        cometDetailsBox.addView(speedModeGroup)
        cometDetailsBox.addView(speedModeDescTv)

        // Ползунки и опции кометы в сегментированной MD3E-стопке
        val cometParamsGroup = makeSegmentGroup()

        val speedRow = Md3eSliderRow(
            ctx = this,
            pal = pal,
            title = "Скорость кометы",
            minValue = 0.12f,
            maxValue = 0.90f,
            step = 0.02f,
            initialValue = prefs.assistCometSpeed,
            formatValue = { v -> String.format(Locale.US, "%.2f об/с", v) }
        ).apply {
            setOnSliderChanged { v, _ -> prefs.assistCometSpeed = v }
        }

        val thicknessRow = Md3eSliderRow(
            ctx = this,
            pal = pal,
            title = "Толщина линии",
            minValue = 1.5f,
            maxValue = 6.5f,
            step = 0.25f,
            initialValue = prefs.assistCometThicknessDp,
            formatValue = { v -> String.format(Locale.US, "%.1f dp", v) }
        ).apply {
            setOnSliderChanged { v, _ -> prefs.assistCometThicknessDp = v }
        }

        val lengthRow = Md3eSliderRow(
            ctx = this,
            pal = pal,
            title = "Длина хвоста",
            minValue = 0.10f,
            maxValue = 0.60f,
            step = 0.02f,
            initialValue = prefs.assistCometTailFraction,
            formatValue = { v -> "${(v * 100f).roundToInt()}%" }
        ).apply {
            setOnSliderChanged { v, _ -> prefs.assistCometTailFraction = v }
        }

        val flashSpeedRow = Md3eSliderRow(
            ctx = this,
            pal = pal,
            title = "Скорость двойной вспышки",
            minValue = 0.40f,
            maxValue = 2.20f,
            step = 0.05f,
            initialValue = prefs.assistCometFlashSpeed,
            formatValue = { v -> String.format(Locale.US, "%.2fx", v) },
            subtitle = "Срабатывает в момент замыкания круга"
        ).apply {
            setOnSliderChanged { v, _ -> prefs.assistCometFlashSpeed = v }
        }

        val glowSwitch = Md3eSwitchRow(
            this, pal,
            "Свечение кометы",
            prefs.assistCometGlowEnabled,
            subtitle = "Мягкий ореол вокруг линии — выключи для чёткой тонкой полосы"
        ).apply {
            setOnCheckedChangeListener { _, checked -> prefs.assistCometGlowEnabled = checked }
        }

        val pulseSwitch = Md3eSwitchRow(
            this, pal,
            "Пульсация в полёте",
            prefs.assistCometPulseEnabled,
            subtitle = "Плавное дыхание яркости и толщины во время ожидания"
        ).apply {
            setOnCheckedChangeListener { _, checked -> prefs.assistCometPulseEnabled = checked }
        }

        cometParamsGroup.addView(speedRow)
        cometParamsGroup.addView(thicknessRow)
        cometParamsGroup.addView(lengthRow)
        cometParamsGroup.addView(flashSpeedRow)
        cometParamsGroup.addView(glowSwitch)
        cometParamsGroup.addView(pulseSwitch)
        Md3eStyle.applySegmentedGroup(cometParamsGroup, pal.surfaceContainer, density)
        cometDetailsBox.addView(cometParamsGroup)

        // Связанная пара кнопок: [ Тест кометы | Сбросить ]
        val testActionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val testBtn = TextView(this).apply {
            text = "Тест кометы"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onPrimary)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = Md3eStyle.connectedHorizontalDrawable(pal.primary, 0, 2, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f).apply {
                marginEnd = dp(3)
            }
            applySpringTouch(this)
            setOnClickListener {
                val started = AssistBackgroundManager.runPreview(this@AppearanceActivity)
                if (!started) {
                    Toast.makeText(
                        this@AppearanceActivity,
                        "Выдай право «Поверх других окон» или включи Спец. возможности",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        val resetCometBtn = TextView(this).apply {
            text = "Сбросить"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = Md3eStyle.connectedHorizontalDrawable(pal.secondaryContainer, 1, 2, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f)
            applySpringTouch(this)
            setOnClickListener {
                prefs.resetAssistCometSettings()
                dirGroup.selectById(if (prefs.assistCometClockwise) "cw" else "ccw", animate = true, notify = false)
                speedModeGroup.selectById(prefs.assistCometSpeedMode, animate = true, notify = false)
                updateSpeedModeDesc(prefs.assistCometSpeedMode)
                speedRow.setValue(prefs.assistCometSpeed, animate = true)
                thicknessRow.setValue(prefs.assistCometThicknessDp, animate = true)
                lengthRow.setValue(prefs.assistCometTailFraction, animate = true)
                flashSpeedRow.setValue(prefs.assistCometFlashSpeed, animate = true)
                glowSwitch.isChecked = prefs.assistCometGlowEnabled
                pulseSwitch.isChecked = prefs.assistCometPulseEnabled
                Toast.makeText(this@AppearanceActivity, "Параметры кометы сброшены", Toast.LENGTH_SHORT).show()
            }
        }
        testActionsRow.addView(testBtn)
        testActionsRow.addView(resetCometBtn)
        cometDetailsBox.addView(testActionsRow)

        content.addView(cometDetailsBox)

        fun syncPadding() {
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
            val botPad = dp(84)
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

        topBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncPadding() }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            topBlurView.invalidateThrottled()
            bottomBlurView.invalidateThrottled()
        }
        scroll.setOnScrollChangeListener { _, _, _, _, _ ->
            topBlurView.invalidateNow()
            bottomBlurView.invalidateNow()
        }

        saveScrollState = { out -> out.putInt("scroll_y", scroll.scrollY) }
        val restoreY = savedInstanceState?.getInt("scroll_y", 0) ?: 0
        scroll.post {
            syncPadding()
            if (restoreY > 0) scroll.scrollTo(0, restoreY)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        saveScrollState?.invoke(outState)
    }

    override fun onDestroy() {
        AssistBackgroundManager.stopPreviewIfRunning()
        super.onDestroy()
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
}
