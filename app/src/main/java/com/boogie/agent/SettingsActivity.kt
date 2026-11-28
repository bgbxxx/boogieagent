package com.boogie.agent

import android.graphics.Typeface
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

    private lateinit var prefs: PrefsManager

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
            text = "Niobi • модель, окна и память"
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

        // 4. API-ключи
        val keysSec = makeSection(
            "API-ключи Gemini (${prefs.getApiKeysList().size} шт.)",
            "По одному ключу на строку — ротация при ошибке 429"
        )
        val keysInput = makeStyledEdit("AIza...", prefs.apiKeysRaw, 3, 6)
        keysSec.addView(keysInput)
        content.addView(keysSec)

        // 5. Память агента
        val memSec = makeSection("Память агента о тебе", "Контекст, контакты, приоритетные приложения и привычки")
        val memInput = makeStyledEdit("Опиши себя, контакты и предпочтения...", prefs.userMemory, 6, 12)
        memSec.addView(memInput)
        content.addView(memSec)

        // 6. Система
        val sysSec = makeSection("Индекс приложений", "Обнови список, если установил новые программы")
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
        sysSec.addView(rescanBtn)
        sysSec.addView(rescanStatusTv)
        content.addView(sysSec)

        val saveAction = {
            val chosenModel = modelInput.text.toString().trim().ifEmpty { "gemini-3.5-flash-lite" }
            prefs.modelName = chosenModel
            prefs.apiKeysRaw = keysInput.text.toString()
            prefs.userMemory = memInput.text.toString()
            prefs.autoSendMessages = autoSendSwitch.isChecked
            prefs.hideWaitsInReport = hideWaitsSwitch.isChecked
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

        scroll.addView(content)
        root.addView(scroll)
        setContentView(root)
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
}
