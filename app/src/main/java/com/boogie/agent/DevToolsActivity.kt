package com.boogie.agent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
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
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class DevToolsActivity : AppCompatActivity() {

    private companion object {
        const val DEV_APK_DIRECT_URL = "https://github.com/bgbxxx/niobi/releases/download/dev/Niobi_dev.apk"
        const val DEV_APK_ENC_DIRECT_URL = "https://github.com/bgbxxx/niobi/releases/download/dev/Niobi_dev.apk.enc"
    }

    private data class ActiveBlockEntry(
        val id: String,
        val title: String,
        val kind: String,
        val remainingSec: Long,
        val onRemove: () -> Unit
    )

    private lateinit var prefs: PrefsManager
    private lateinit var pal: ExpressivePalette
    private var saveScrollState: ((Bundle) -> Unit)? = null
    private var refreshDynamicRows: (() -> Unit)? = null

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
            text = "dev settings"
            textSize = 21f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            letterSpacing = -0.02f
        })
        titleCol.addView(TextView(this).apply {
            text = "Niobi Dev • каналы, API, агент и диагностика"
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

        fun makeActionRow(
            title: String,
            subtitle: String? = null,
            trailing: String = "›",
            trailingColor: Int = pal.onSurfaceVariant,
            onClick: () -> Unit
        ): Triple<LinearLayout, TextView, TextView?> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                minimumHeight = dp(54)
                setPadding(dp(16), dp(12), dp(16), dp(12))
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
                textSize = 14.2f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onSurface)
            }
            col.addView(titleTv)
            val subTv = if (subtitle != null) {
                TextView(this).apply {
                    text = subtitle
                    textSize = 12f
                    setTextColor(pal.onSurfaceVariant)
                    setPadding(0, dp(2), 0, 0)
                }.also { col.addView(it) }
            } else null
            row.addView(col)
            if (trailing.isNotEmpty()) {
                row.addView(TextView(this).apply {
                    text = trailing
                    textSize = if (trailing == "›") 20f else 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(trailingColor)
                })
            }
            Md3eStyle.applySpringPress(row, 0.985f)
            row.setOnClickListener { onClick() }
            return Triple(row, titleTv, subTv)
        }

        fun makeKeyValRow(key: String, value: String, mono: Boolean = false, onClick: (() -> Unit)? = null): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(15), dp(11), dp(15), dp(11))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                addView(TextView(this@DevToolsActivity).apply {
                    text = key
                    textSize = 13f
                    setTextColor(pal.onSurfaceVariant)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(12) }
                })
                addView(TextView(this@DevToolsActivity).apply {
                    text = value
                    textSize = if (mono) 12f else 13f
                    gravity = Gravity.END
                    typeface = if (mono) Typeface.MONOSPACE else Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(pal.onSurface)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                if (onClick != null) {
                    Md3eStyle.applySpringPress(this, 0.985f)
                    setOnClickListener { onClick() }
                }
            }
        }

        fun copyText(label: String, text: String, toastMsg: String) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
        }

        // 1. Канал обновлений
        content.addView(Md3eStyle.makeSectionHeader(this, "Канал обновлений", pal, topMarginDp = 4))
        val channelGroup = Md3eConnectedGroup(this, pal, fillWidth = true, buttonHeightDp = 42, textSizeSp = 13f).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setItems(
                listOf(
                    Md3eConnectedGroup.SegmentItem("stable", "Стабильный (latest)"),
                    Md3eConnectedGroup.SegmentItem("dev", "Тестовый (dev)")
                ),
                initialSelectedId = prefs.updateChannel
            )
        }
        val channelDescTv = makeCaption("", topDp = 6, bottomDp = 8)
        lateinit var forceCheckSubTv: TextView

        fun refreshChannelLabels() {
            val isDev = prefs.updateChannel == "dev"
            channelDescTv.text = if (isDev) {
                "Тестовый (dev): каждый пуш в main собирает пререлиз dev, не ломая стабильный latest у остальных пользователей."
            } else {
                "Стабильный (latest): обновляется только по тегу v*, [release] в коммите или ручному запуску в Actions."
            }
            forceCheckSubTv.text = "Канал: ${if (isDev) "dev (пререлиз)" else "latest (стабильный)"} • мимо ETag-кэша"
        }

        channelGroup.onItemSelected = { id, _ ->
            prefs.updateChannel = id
            UpdateChecker.clearCache(this)
            refreshChannelLabels()
            NiobiEventBus.emit(NiobiLogTag.UI, "Dev: канал обновлений -> $id")
        }
        content.addView(channelGroup)
        content.addView(channelDescTv)

        val updActionsGroup = makeSegmentGroup()
        lateinit var forceCheckTitleTv: TextView
        var checkingNow = false
        val (forceCheckRow, fcTitle, fcSub) = makeActionRow(
            title = "Проверить обновления сейчас",
            subtitle = "",
            trailing = "›"
        ) {
            if (checkingNow) return@makeActionRow
            checkingNow = true
            forceCheckTitleTv.text = "Проверяю GitHub Releases..."
            UpdateChecker.checkAndShow(this@DevToolsActivity, forceRefresh = true) {
                if (!isFinishing && !isDestroyed) {
                    checkingNow = false
                    forceCheckTitleTv.text = "Проверить обновления сейчас"
                }
            }
        }
        forceCheckTitleTv = fcTitle
        forceCheckSubTv = fcSub!!
        refreshChannelLabels()

        lateinit var devKeySubTv: TextView
        val (devKeyRow, _, dkSub) = makeActionRow(
            title = "Ключ доступа к Dev APK",
            subtitle = "Не задан • нужен для расшифровки .apk.enc",
            trailing = "›"
        ) {
            showDevApkKeyDialog()
        }
        devKeySubTv = dkSub!!

        lateinit var copyDevUrlSubTv: TextView
        val (copyDevUrlRow, _, cduSub) = makeActionRow(
            title = "Скопировать прямую ссылку Dev APK",
            subtitle = "releases/download/dev/Niobi_dev.apk",
            trailing = "⧉",
            trailingColor = pal.primary
        ) {
            val isEnc = prefs.devApkSecretKey.isNotBlank()
            val targetUrl = if (isEnc) DEV_APK_ENC_DIRECT_URL else DEV_APK_DIRECT_URL
            val label = if (isEnc) "Niobi_dev.apk.enc" else "Niobi_dev.apk"
            copyText("Niobi Dev APK URL", targetUrl, "Ссылка на $label скопирована")
        }
        copyDevUrlSubTv = cduSub!!

        updActionsGroup.addView(forceCheckRow)
        updActionsGroup.addView(devKeyRow)
        updActionsGroup.addView(copyDevUrlRow)
        Md3eStyle.applySegmentedGroup(updActionsGroup, pal.surfaceContainer, density)
        content.addView(updActionsGroup)

        // 2. Отладка API и роутинга (Шаг 3)
        content.addView(Md3eStyle.makeSectionHeader(this, "API и роутинг", pal))
        val apiDebugGroup = makeSegmentGroup()

        val verboseSwitch = Md3eSwitchRow(
            this, pal,
            "Verbose HTTP/SSE логи",
            prefs.devVerboseHttpLogs,
            subtitle = "Пишет в EventBus сырые ошибки JSON, promptFeedback и finishReason"
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.devVerboseHttpLogs = checked
                NiobiEventBus.emit(NiobiLogTag.UI, "Dev: Verbose HTTP/SSE -> ${if (checked) "on" else "off"}")
            }
        }

        val strictModelSwitch = Md3eSwitchRow(
            this, pal,
            "Strict Model (без фолбэков)",
            prefs.devStrictModelMode,
            subtitle = "Жёстко фиксирует активного провайдера и модель — без переходов на резерв"
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.devStrictModelMode = checked
                NiobiEventBus.emit(NiobiLogTag.UI, "Dev: Strict Model -> ${if (checked) "on" else "off"}")
            }
        }

        val timeoutMulRow = Md3eSliderRow(
            ctx = this,
            pal = pal,
            title = "Множитель таймаутов OkHttp",
            minValue = 0.50f,
            maxValue = 3.00f,
            step = 0.25f,
            initialValue = prefs.devTimeoutMultiplier,
            formatValue = { v -> String.format(Locale.US, "%.2fx", v) },
            subtitle = "Масштабирует connect/read/call таймауты на лету под медленный VPN"
        ).apply {
            setOnSliderChanged { v, _ ->
                prefs.devTimeoutMultiplier = v
            }
        }

        lateinit var blocksSubTv: TextView
        lateinit var blocksBadgeTv: TextView
        val blocksManagerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            minimumHeight = dp(56)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            Md3eStyle.applySpringPress(this, 0.985f)
            setOnClickListener { showBlocksManagerDialog() }
        }
        val blocksCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        blocksCol.addView(TextView(this).apply {
            text = "Менеджер банов и кулдаунов"
            textSize = 14.2f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        blocksSubTv = TextView(this).apply {
            text = "Активных блокировок нет"
            textSize = 12f
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(2), 0, 0)
        }
        blocksCol.addView(blocksSubTv)
        blocksManagerRow.addView(blocksCol)
        blocksBadgeTv = TextView(this).apply {
            text = "0"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(9), dp(3), dp(9), dp(3))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(11).toFloat()
            }
            setTextColor(pal.onSurfaceVariant)
        }
        blocksManagerRow.addView(blocksBadgeTv)

        apiDebugGroup.addView(verboseSwitch)
        apiDebugGroup.addView(strictModelSwitch)
        apiDebugGroup.addView(timeoutMulRow)
        apiDebugGroup.addView(blocksManagerRow)
        Md3eStyle.applySegmentedGroup(apiDebugGroup, pal.surfaceContainer, density)
        content.addView(apiDebugGroup)

        // 3. UI-агент и оверлеи (Шаг 3)
        content.addView(Md3eStyle.makeSectionHeader(this, "UI-агент и оверлеи", pal))
        val agentDebugGroup = makeSegmentGroup()

        val (delayedSnapRow, _, _) = makeActionRow(
            title = "Отложенный снимок экрана агента (3 сек)",
            subtitle = "Сверни Niobi в нужное приложение — служба снимет UI-дамп JSON и кадр с сеткой",
            trailing = "⏱",
            trailingColor = pal.primary
        ) {
            val ok = AgentDebugSnapshotHolder.scheduleDelayedCapture(this, delaySec = 3) {
                if (!isFinishing && !isDestroyed) {
                    refreshDynamicRows?.invoke()
                }
            }
            if (ok) {
                Toast.makeText(this, "Сверни Niobi — снимок через 3 сек…", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Сначала включи Спец. возможности для Niobi", Toast.LENGTH_LONG).show()
            }
        }

        lateinit var lastSnapSubTv: TextView
        val (lastSnapRow, _, lsSub) = makeActionRow(
            title = "Последний снимок агента",
            subtitle = "Снимок ещё не делался",
            trailing = "›"
        ) {
            showAgentSnapshotDialog()
        }
        lastSnapSubTv = lsSub!!

        lateinit var assistCtxSubTv: TextView
        val (assistCtxRow, _, acSub) = makeActionRow(
            title = "Инспектор AssistContextHolder",
            subtitle = "Последний захваченный экран жеста помощника",
            trailing = "›"
        ) {
            showAssistContextDialog()
        }
        assistCtxSubTv = acSub!!

        val cometTestTile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        cometTestTile.addView(TextView(this).apply {
            text = "Тест-триггеры фоновой кометы"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        cometTestTile.addView(TextView(this).apply {
            text = "Проверяет замыкание обводки и двойную вспышку в обоих состояниях"
            textSize = 11.8f
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(2), 0, dp(10))
        })
        val cometBtnsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val cometOkBtn = TextView(this).apply {
            text = "Комета: ответ"
            textSize = 12.8f
            isSingleLine = true
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onPrimary)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(11), dp(10), dp(11))
            background = Md3eStyle.connectedHorizontalDrawable(pal.primary, 0, 2, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) }
            applySpringTouch(this)
            setOnClickListener {
                if (!AssistBackgroundManager.runPreview(this@DevToolsActivity, simulateError = false)) {
                    Toast.makeText(this@DevToolsActivity, "Выдай право «Поверх других окон» или Спец. возможности", Toast.LENGTH_LONG).show()
                }
            }
        }
        val cometErrBtn = TextView(this).apply {
            text = "Комета: ошибка"
            textSize = 12.8f
            isSingleLine = true
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onErrorContainer)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(11), dp(10), dp(11))
            background = Md3eStyle.connectedHorizontalDrawable(pal.errorContainer, 1, 2, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            applySpringTouch(this)
            setOnClickListener {
                if (!AssistBackgroundManager.runPreview(this@DevToolsActivity, simulateError = true)) {
                    Toast.makeText(this@DevToolsActivity, "Выдай право «Поверх других окон» или Спец. возможности", Toast.LENGTH_LONG).show()
                }
            }
        }
        cometBtnsRow.addView(cometOkBtn)
        cometBtnsRow.addView(cometErrBtn)
        cometTestTile.addView(cometBtnsRow)

        agentDebugGroup.addView(delayedSnapRow)
        agentDebugGroup.addView(lastSnapRow)
        agentDebugGroup.addView(assistCtxRow)
        agentDebugGroup.addView(cometTestTile)
        Md3eStyle.applySegmentedGroup(agentDebugGroup, pal.surfaceContainer, density)
        content.addView(agentDebugGroup)

        // 4. Краши и сводный Debug-отчёт (визуально выровненная тройка кнопок)
        content.addView(Md3eStyle.makeSectionHeader(this, "Краши и Debug-отчёт", pal))
        val crashGroup = makeSegmentGroup()
        lateinit var crashSubTv: TextView
        lateinit var crashBadgeTv: TextView

        val crashRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            minimumHeight = dp(56)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            Md3eStyle.applySpringPress(this, 0.985f)
            setOnClickListener { showCrashViewerDialog() }
        }
        val crashCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        crashCol.addView(TextView(this).apply {
            text = "Логи падений (Crash Catcher)"
            textSize = 14.2f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        crashSubTv = TextView(this).apply {
            text = "Крашей не зафиксировано"
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(2), 0, 0)
        }
        crashCol.addView(crashSubTv)
        crashRow.addView(crashCol)
        crashBadgeTv = TextView(this).apply {
            text = "0"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(9), dp(3), dp(9), dp(3))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(11).toFloat()
            }
            setTextColor(pal.onSurfaceVariant)
        }
        crashRow.addView(crashBadgeTv)

        val debugReportTile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        debugReportTile.addView(TextView(this).apply {
            text = "Сводный Debug-отчёт"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        debugReportTile.addView(TextView(this).apply {
            text = "Паспорт, кулдауны, prefs без секретов, EventBus, агент и последний краш"
            textSize = 11.8f
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(2), 0, dp(10))
        })
        val debugBtnsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val exportReportBtn = TextView(this).apply {
            text = "Экспорт"
            textSize = 12.8f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onPrimary)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(11), dp(8), dp(11))
            background = Md3eStyle.connectedHorizontalDrawable(pal.primary, 0, 3, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) }
            applySpringTouch(this)
            setOnClickListener { exportDebugReport(shareAfter = false) }
        }
        val shareReportBtn = TextView(this).apply {
            text = "Поделиться"
            textSize = 12.8f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(11), dp(8), dp(11))
            background = Md3eStyle.connectedHorizontalDrawable(pal.secondaryContainer, 1, 3, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) }
            applySpringTouch(this)
            setOnClickListener { exportDebugReport(shareAfter = true) }
        }
        val copyReportBtn = TextView(this).apply {
            text = "Копия"
            textSize = 12.8f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(11), dp(8), dp(11))
            background = Md3eStyle.connectedHorizontalDrawable(pal.secondaryContainer, 2, 3, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            applySpringTouch(this)
            setOnClickListener {
                lifecycleScope.launch {
                    val txt = withContext(Dispatchers.IO) { NiobiCrashReporter.buildFullDebugReport(this@DevToolsActivity) }
                    if (!isFinishing && !isDestroyed) {
                        copyText("Niobi Debug Report", txt, "Debug-отчёт скопирован (${txt.length} симв.)")
                    }
                }
            }
        }
        debugBtnsRow.addView(exportReportBtn)
        debugBtnsRow.addView(shareReportBtn)
        debugBtnsRow.addView(copyReportBtn)
        debugReportTile.addView(debugBtnsRow)

        val (testCrashRow, _, _) = makeActionRow(
            title = "Тестовый краш (проверить перехватчик)",
            subtitle = "Уронит процесс и сохранит стектрейс в последний краш",
            trailing = "!",
            trailingColor = Md3eBadges.BAD_BG
        ) {
            showTestCrashConfirmDialog()
        }

        crashGroup.addView(crashRow)
        crashGroup.addView(debugReportTile)
        crashGroup.addView(testCrashRow)
        Md3eStyle.applySegmentedGroup(crashGroup, pal.surfaceContainer, density)
        content.addView(crashGroup)

        // 5. SharedPreferences и точечный сброс флагов
        content.addView(Md3eStyle.makeSectionHeader(this, "SharedPreferences и сбросы", pal))
        val prefsGroup = makeSegmentGroup()
        lateinit var prefsViewerSubTv: TextView
        val (prefsViewerRow, _, pvSub) = makeActionRow(
            title = "Просмотрщик SharedPreferences",
            subtitle = "Файлы, ключи и точечное удаление (секреты скрыты)",
            trailing = "›"
        ) {
            showSharedPrefsViewerDialog()
        }
        prefsViewerSubTv = pvSub!!

        val (resetOnboardingRow, _, _) = makeActionRow(
            title = "Показать обучение при запуске",
            subtitle = "Сбрасывает флаг onboarding без потери данных",
            trailing = "↻",
            trailingColor = pal.primary
        ) {
            val n = NiobiCrashReporter.removeKeysMatching(this) { it.contains("onboarding", ignoreCase = true) }
            Toast.makeText(this, "Флаг обучения сброшен (ключей: $n)", Toast.LENGTH_SHORT).show()
            refreshDynamicRows?.invoke()
        }

        val (resetScannedModelsRow, _, _) = makeActionRow(
            title = "Сбросить кэш сканера моделей",
            subtitle = "Очищает сохранённые списки моделей всех провайдеров",
            trailing = "↻",
            trailingColor = pal.primary
        ) {
            val n = NiobiCrashReporter.removeKeysMatching(this) { it.contains("scanned_model", ignoreCase = true) }
            Toast.makeText(this, "Кэш сканера очищен (ключей: $n)", Toast.LENGTH_SHORT).show()
            refreshDynamicRows?.invoke()
        }

        val (resetSystemIndexRow, _, _) = makeActionRow(
            title = "Сбросить индекс системы",
            subtitle = "Сбрасывает кэш приложений — перескан пойдёт на старте",
            trailing = "↻",
            trailingColor = pal.primary
        ) {
            val n = NiobiCrashReporter.removeKeysMatching(this) { k ->
                k.contains("system_scanned", ignoreCase = true) ||
                    k.contains("cached_apps", ignoreCase = true) ||
                    k.contains("system_profile", ignoreCase = true)
            }
            Toast.makeText(this, "Индекс системы сброшен (ключей: $n)", Toast.LENGTH_SHORT).show()
            refreshDynamicRows?.invoke()
        }

        val (clearUpdCacheRow, _, _) = makeActionRow(
            title = "Сбросить кэш обновлений",
            subtitle = "Очищает ETag и таймер автопроверки на старте",
            trailing = "↻",
            trailingColor = pal.primary
        ) {
            UpdateChecker.clearCache(this)
            Toast.makeText(this, "Кэш обновлений сброшен", Toast.LENGTH_SHORT).show()
            refreshDynamicRows?.invoke()
        }

        prefsGroup.addView(prefsViewerRow)
        prefsGroup.addView(resetOnboardingRow)
        prefsGroup.addView(resetScannedModelsRow)
        prefsGroup.addView(resetSystemIndexRow)
        prefsGroup.addView(clearUpdCacheRow)
        Md3eStyle.applySegmentedGroup(prefsGroup, pal.surfaceContainer, density)
        content.addView(prefsGroup)

        // 6. Паспорт сборки
        content.addView(Md3eStyle.makeSectionHeader(this, "Паспорт сборки", pal))
        val certSha256 = NiobiCrashReporter.computeSigningSha256(this)
        val certShort = if (certSha256.length > 18) "${certSha256.take(16)}…${certSha256.takeLast(6)}" else certSha256
        val a11yOk = AgentAccessibilityService.instance != null
        val overlayOk = Settings.canDrawOverlays(this)
        val notifOk = isNotificationListenerEnabled()
        val servicesSummary = "A11y:${if (a11yOk) "✓" else "✕"} • Оверлей:${if (overlayOk) "✓" else "✕"} • Увед:${if (notifOk) "✓" else "✕"}"
        val totalKeys = prefs.getTotalConfiguredKeysCount()

        val passportGroup = makeSegmentGroup()
        passportGroup.addView(makeKeyValRow("Версия", "v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})", mono = true))
        passportGroup.addView(makeKeyValRow("Пакет", packageName, mono = true))
        passportGroup.addView(makeKeyValRow("Подпись SHA-256", certShort, mono = true) {
            copyText("Niobi SHA-256", certSha256, "Полный SHA-256 подписи скопирован")
        })
        passportGroup.addView(makeKeyValRow("Устройство", "${Build.MANUFACTURER} ${Build.MODEL}"))
        passportGroup.addView(makeKeyValRow("Система / ROM", "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) • ${RomAdapter.current.fullDescription}"))
        passportGroup.addView(makeKeyValRow("Индекс и окно", "${if (prefs.isSystemScanned) "Просканирован" else "Не сканирован"} • ${WindowMode.fromId(prefs.windowModeId).shortLabel}"))
        passportGroup.addView(makeKeyValRow("API-ключи", "$totalKeys шт."))
        passportGroup.addView(makeKeyValRow("Службы", servicesSummary))
        Md3eStyle.applySegmentedGroup(passportGroup, pal.surfaceContainer, density)
        content.addView(passportGroup)

        val copyPassportBtn = TextView(this).apply {
            text = "Скопировать паспорт сборки"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(pal.secondaryContainer)
                cornerRadius = dp(20).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            applySpringTouch(this)
            setOnClickListener {
                val report = buildString {
                    appendLine("Niobi Build Passport")
                    appendLine("version: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
                    appendLine("package: $packageName")
                    appendLine("sha256: $certSha256")
                    appendLine("channel: ${UpdateChecker.getActiveChannel(this@DevToolsActivity).id}")
                    appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL}")
                    appendLine("os: Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
                    appendLine("rom: ${RomAdapter.current.fullDescription}")
                    appendLine("windowMode: ${prefs.windowModeId} | scanned=${prefs.isSystemScanned}")
                    appendLine("apiKeysTotal: $totalKeys")
                    append("services: $servicesSummary")
                }
                copyText("Niobi Build Passport", report, "Паспорт сборки скопирован")
            }
        }
        content.addView(copyPassportBtn)

        // 7. Видимость раздела разработчика
        content.addView(Md3eStyle.makeSectionHeader(this, "Режим разработчика", pal))
        val visGroup = makeSegmentGroup()
        val showDevSwitch = Md3eSwitchRow(
            this, pal,
            "Показывать раздел в Настройках",
            prefs.devModeEnabled,
            subtitle = "При выключении раздел скроется, а обновления и dev-флаги вернутся к стандарту. Вернуть можно комбо в пасхалке."
        ).apply {
            setOnCheckedChangeListener { _, checked ->
                prefs.devModeEnabled = checked
                Toast.makeText(this@DevToolsActivity, if (checked) "dev on" else "dev off", Toast.LENGTH_SHORT).show()
            }
        }
        visGroup.addView(showDevSwitch)
        Md3eStyle.applySegmentedGroup(visGroup, pal.surfaceContainer, density)
        content.addView(visGroup)

        refreshDynamicRows = {
            // Ключ шифрования Dev APK
            val devKey = prefs.devApkSecretKey.trim()
            if (devKey.isEmpty()) {
                devKeySubTv.text = "Не задан • нужен для расшифровки .apk.enc"
                copyDevUrlSubTv.text = "releases/download/dev/Niobi_dev.apk"
            } else {
                devKeySubTv.text = "Задан (${DevApkCrypto.maskKey(devKey)}) • AES-256-GCM"
                copyDevUrlSubTv.text = "releases/download/dev/Niobi_dev.apk.enc"
            }

            // Краши
            val crashes = NiobiCrashReporter.listCrashes(this)
            val unread = NiobiCrashReporter.hasUnreadCrash(this)
            if (crashes.isEmpty()) {
                crashSubTv.text = "Крашей не зафиксировано"
                crashBadgeTv.text = "0"
                (crashBadgeTv.background as? GradientDrawable)?.setColor(pal.surfaceContainerHigh)
                crashBadgeTv.setTextColor(pal.onSurfaceVariant)
            } else {
                crashSubTv.text = crashes.first().summary
                crashBadgeTv.text = if (unread) "NEW • ${crashes.size}" else crashes.size.toString()
                (crashBadgeTv.background as? GradientDrawable)?.setColor(if (unread) Md3eBadges.BAD_BG else pal.secondaryContainer)
                crashBadgeTv.setTextColor(if (unread) Md3eBadges.BAD_FG else pal.onSecondaryContainer)
            }

            // Активные баны / кулдауны
            val blocks = collectActiveBlocks()
            if (blocks.isEmpty()) {
                blocksSubTv.text = "Все модели и ключи чистые"
                blocksBadgeTv.text = "0"
                (blocksBadgeTv.background as? GradientDrawable)?.setColor(pal.surfaceContainerHigh)
                blocksBadgeTv.setTextColor(pal.onSurfaceVariant)
            } else {
                blocksSubTv.text = "Активных банов/кулдаунов: ${blocks.size} • тап для точечного снятия"
                blocksBadgeTv.text = blocks.size.toString()
                (blocksBadgeTv.background as? GradientDrawable)?.setColor(Md3eBadges.BUSY_BG)
                blocksBadgeTv.setTextColor(Md3eBadges.BUSY_FG)
            }

            // Последний снимок агента
            val snap = AgentDebugSnapshotHolder.latest
            lastSnapSubTv.text = if (snap == null) {
                "Снимок ещё не делался"
            } else {
                val kb = String.format(Locale.US, "%.1f", snap.uiDumpJson.length / 1024.0)
                val imgTag = if (snap.screenshotBase64 != null) " + сетка" else ""
                "${snap.packageName.ifBlank { "экран" }} • ${snap.nodeCount} нод • ${kb} КБ$imgTag • ${NiobiEventBus.formatTime(snap.capturedAtMs)}"
            }

            // AssistContextHolder
            val aCtx = AssistContextHolder.peekLatest()
            val (aBmp, aBmpTs) = AssistScreenshotHolder.peekInfo()
            assistCtxSubTv.text = if (aCtx == null && aBmp == null) {
                "Пусто — вызови помощника жестом"
            } else {
                val pkgPart = aCtx?.packageName?.ifBlank { "неизвестно" } ?: "нет текста"
                val txtLen = aCtx?.screenText?.length ?: 0
                val imgPart = if (aBmp != null) " • фото ${aBmp.width}×${aBmp.height}" else ""
                val tsMs = aCtx?.capturedAtMs ?: aBmpTs
                val ageSec = if (tsMs > 0L) ((System.currentTimeMillis() - tsMs) / 1000L).coerceAtLeast(0L) else 0L
                "$pkgPart • ${txtLen} симв.$imgPart • ${ageSec}с назад"
            }

            // SharedPreferences
            val prefNames = NiobiCrashReporter.listSharedPrefsNames(this)
            val totalPrefKeys = prefNames.sumOf { NiobiCrashReporter.readPrefsEntries(this, it).size }
            prefsViewerSubTv.text = "Файлов: ${prefNames.size} • ключей: $totalPrefKeys (секреты скрыты)"
        }
        refreshDynamicRows?.invoke()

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

    override fun onResume() {
        super.onResume()
        GeminiApiClient.attachBlockCache(this)
        refreshDynamicRows?.invoke()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        saveScrollState?.invoke(outState)
    }

    override fun onDestroy() {
        AssistBackgroundManager.stopPreviewIfRunning()
        super.onDestroy()
    }

    private fun collectActiveBlocks(): List<ActiveBlockEntry> {
        val now = System.currentTimeMillis()
        val out = mutableListOf<ActiveBlockEntry>()

        GeminiApiClient.modelBlockedUntilMs.forEach { (k, until) ->
            val rem = (until - now) / 1000L
            if (rem > 0L) {
                out.add(ActiveBlockEntry("blk:$k", k.replace("|", " / "), "404 / limit:0", rem) {
                    GeminiApiClient.unblockModel(k)
                    GeminiApiClient.overloadedUntilMs.remove(k.substringAfter('|', k))
                })
            }
        }
        GeminiApiClient.overloadedUntilMs.forEach { (k, until) ->
            val rem = (until - now) / 1000L
            if (rem > 0L) {
                out.add(ActiveBlockEntry("ovl:$k", k.replace("|", " / "), "429 / 503", rem) {
                    GeminiApiClient.overloadedUntilMs.remove(k)
                })
            }
        }
        GeminiApiClient.providerBlockedUntilMs.forEach { (k, until) ->
            val rem = (until - now) / 1000L
            if (rem > 0L) {
                out.add(ActiveBlockEntry("prv:$k", k, "Провайдер", rem) {
                    GeminiApiClient.providerBlockedUntilMs.remove(k)
                })
            }
        }
        GeminiApiClient.keyRateLimitedUntilMs.forEach { (k, until) ->
            val rem = (until - now) / 1000L
            if (rem > 0L) {
                val modelPart = k.substringBefore('|')
                val keyPart = k.substringAfter('|', "")
                val masked = if (keyPart.length >= 8) "${keyPart.take(4)}…${keyPart.takeLast(4)}" else "ключ"
                out.add(ActiveBlockEntry("key:$k", "$modelPart ($masked)", "Ключ 429", rem) {
                    GeminiApiClient.keyRateLimitedUntilMs.remove(k)
                })
            }
        }
        MultiProviderAdapter.visionDisabledKeys.forEach { (k, until) ->
            val rem = (until - now) / 1000L
            if (rem > 0L) {
                out.add(ActiveBlockEntry("vis:$k", k.take(28), "Без фото", rem) {
                    MultiProviderAdapter.visionDisabledKeys.remove(k)
                })
            }
        }
        return out.sortedByDescending { it.remainingSec }
    }

    private fun formatRemaining(sec: Long): String {
        val h = sec / 3600L
        val m = (sec % 3600L) / 60L
        val s = sec % 60L
        return when {
            h > 0L -> "${h}ч ${m}м"
            m > 0L -> "${m}м ${s}с"
            else -> "${s}с"
        }
    }

    private fun showDevApkKeyDialog() {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }
        card.addView(TextView(this).apply {
            text = "Ключ доступа к Dev APK"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        card.addView(TextView(this).apply {
            text = "Укажи тот же ключ, что записан в GitHub Secret NIOBI_DEV_APK_KEY. Без него зашифрованный dev-файл (.apk.enc) нельзя установить."
            textSize = 12.2f
            setTextColor(pal.onSurfaceVariant)
            setLineSpacing(dp(1).toFloat(), 1.08f)
            setPadding(0, dp(6), 0, dp(10))
        })

        val keyEt = EditText(this).apply {
            hint = "Вставь или сгенерируй ключ..."
            setText(prefs.devApkSecretKey)
            setTextColor(pal.onSurface)
            setHintTextColor(pal.onSurfaceVariant)
            textSize = 13.5f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        card.addView(keyEt)

        val genRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        genRow.addView(makeDialogPill("Сгенерировать и скопировать", pal.secondaryContainer, pal.onSecondaryContainer) {
            val fresh = DevApkCrypto.generateRandomKey()
            keyEt.setText(fresh)
            keyEt.setSelection(fresh.length)
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("NIOBI_DEV_APK_KEY", fresh))
            Toast.makeText(this, "Ключ скопирован — добавь его в GitHub Secret NIOBI_DEV_APK_KEY", Toast.LENGTH_LONG).show()
        })
        card.addView(genRow)

        var dlg: AlertDialog? = null
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        if (prefs.devApkSecretKey.isNotBlank()) {
            row.addView(makeDialogPill("Сбросить", pal.errorContainer, pal.onErrorContainer) {
                prefs.devApkSecretKey = ""
                UpdateChecker.clearCache(this)
                refreshDynamicRows?.invoke()
                dlg?.dismiss()
                Toast.makeText(this, "Ключ Dev APK очищен", Toast.LENGTH_SHORT).show()
            }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6) })
        }
        row.addView(makeDialogPill("Отмена", pal.surfaceContainerHigh, pal.onSurface) {
            dlg?.dismiss()
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6) })
        row.addView(makeDialogPill("Сохранить", pal.primary, pal.onPrimary) {
            val cleaned = keyEt.text?.toString().orEmpty().trim()
            prefs.devApkSecretKey = cleaned
            UpdateChecker.clearCache(this)
            refreshDynamicRows?.invoke()
            dlg?.dismiss()
            Toast.makeText(
                this,
                if (cleaned.isNotEmpty()) "Ключ Dev APK сохранён" else "Ключ Dev APK очищен",
                Toast.LENGTH_SHORT
            ).show()
        })
        card.addView(row)

        dlg = AlertDialog.Builder(this).setView(card).create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
    }

    private fun showBlocksManagerDialog() {
        val density = resources.displayMetrics.density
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
            text = "Баны и кулдауны моделей"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        val subTv = TextView(this).apply {
            text = "Нажми на любую запись, чтобы снять блокировку точечно"
            textSize = 12f
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(3), 0, dp(10))
        }
        card.addView(subTv)

        val sv = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.44f).toInt()
            ).apply { bottomMargin = dp(12) }
        }
        val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sv.addView(listCol)
        card.addView(sv)

        lateinit var renderBlocks: () -> Unit
        renderBlocks = {
            listCol.removeAllViews()
            val items = collectActiveBlocks()
            if (items.isEmpty()) {
                listCol.addView(TextView(this).apply {
                    text = "Все модели и ключи чистые — активных банов нет."
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setTextColor(pal.onSurfaceVariant)
                    setPadding(dp(12), dp(26), dp(12), dp(26))
                })
            } else {
                val total = items.size
                items.forEachIndexed { idx, entry ->
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(12), dp(9), dp(12), dp(9))
                        background = Md3eStyle.segmentedDrawable(
                            bgColor = pal.surfaceContainer,
                            index = idx,
                            count = total,
                            density = density,
                            outerDp = 16f,
                            innerDp = 5f
                        )
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = if (idx < total - 1) dp(3) else 0 }
                        Md3eStyle.applySpringPress(this, 0.98f)
                        setOnClickListener {
                            entry.onRemove()
                            NiobiEventBus.emit(NiobiLogTag.UI, "Dev: снят блок ${entry.title} (${entry.kind})")
                            Toast.makeText(this@DevToolsActivity, "Снято: ${entry.title}", Toast.LENGTH_SHORT).show()
                            renderBlocks()
                            refreshDynamicRows?.invoke()
                        }
                    }
                    val col = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(8)
                        }
                    }
                    col.addView(TextView(this).apply {
                        text = entry.title
                        textSize = 12.5f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(pal.onSurface)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                    })
                    col.addView(TextView(this).apply {
                        text = "${entry.kind} • осталось ${formatRemaining(entry.remainingSec)}"
                        textSize = 11f
                        setTextColor(pal.onSurfaceVariant)
                    })
                    row.addView(col)
                    row.addView(TextView(this).apply {
                        text = "Снять"
                        textSize = 11f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(pal.onSecondaryContainer)
                        setPadding(dp(9), dp(4), dp(9), dp(4))
                        background = GradientDrawable().apply {
                            setColor(pal.secondaryContainer)
                            cornerRadius = dp(10).toFloat()
                        }
                    })
                    listCol.addView(row)
                }
            }
        }
        renderBlocks()

        var dlg: AlertDialog? = null
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(makeDialogPill("Сбросить все", pal.errorContainer, pal.onErrorContainer) {
            GeminiApiClient.overloadedUntilMs.clear()
            GeminiApiClient.clearPersistentModelBlocks()
            GeminiApiClient.keyRateLimitedUntilMs.clear()
            GeminiApiClient.providerBlockedUntilMs.clear()
            MultiProviderAdapter.visionDisabledKeys.clear()
            GeminiChatClient.clearTransportAndSearchCooldowns()
            GeminiApiClient.clearAllStickyModels()
            NiobiEventBus.emit(NiobiLogTag.UI, "Dev: сброшены все кулдауны и блокировки моделей")
            renderBlocks()
            refreshDynamicRows?.invoke()
            Toast.makeText(this, "Все баны и кулдауны сброшены", Toast.LENGTH_SHORT).show()
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8) })
        row.addView(makeDialogPill("Закрыть", pal.surfaceContainerHigh, pal.onSurface) {
            dlg?.dismiss()
        })
        card.addView(row)

        dlg = AlertDialog.Builder(this).setView(card).create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
    }

    private fun showAgentSnapshotDialog() {
        val snap = AgentDebugSnapshotHolder.latest
        if (snap == null) {
            Toast.makeText(this, "Сначала сделай отложенный снимок (3 сек)", Toast.LENGTH_SHORT).show()
            return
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
            text = "Снимок экрана агента"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        card.addView(TextView(this).apply {
            text = "${snap.packageName.ifBlank { "unknown" }} • нод: ${snap.nodeCount} • ${snap.uiDumpJson.length} симв. • ${NiobiEventBus.formatTime(snap.capturedAtMs)}"
            textSize = 11.8f
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(3), 0, dp(10))
        })

        val b64 = snap.screenshotBase64
        if (!b64.isNullOrBlank()) {
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(160)
                ).apply { bottomMargin = dp(10) }
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
                    }
                }
                clipToOutline = true
                Md3eStyle.applySpringPress(this, 0.97f)
                setOnClickListener { showZoomBase64Dialog("Кадр зрения с сеткой", b64) }
            }
            loadBase64ImageAsync(img, b64)
            card.addView(img)
        }

        val sv = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainer)
                cornerRadius = dp(18).toFloat()
            }
            setPadding(dp(11), dp(9), dp(11), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.34f).toInt()
            ).apply { bottomMargin = dp(12) }
        }
        sv.addView(TextView(this).apply {
            text = snap.uiDumpJson.take(12000)
            textSize = 10.8f
            typeface = Typeface.MONOSPACE
            setTextColor(pal.onSurface)
            setTextIsSelectable(true)
        })
        card.addView(sv)

        var dlg: AlertDialog? = null
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(makeDialogPill("Копия JSON", pal.primary, pal.onPrimary) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Niobi UI Dump", snap.uiDumpJson))
            Toast.makeText(this, "UI-дамп скопирован (${snap.uiDumpJson.length} симв.)", Toast.LENGTH_SHORT).show()
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8) })
        row.addView(makeDialogPill("Закрыть", pal.surfaceContainerHigh, pal.onSurface) {
            dlg?.dismiss()
        })
        card.addView(row)

        dlg = AlertDialog.Builder(this).setView(card).create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
    }

    private fun showAssistContextDialog() {
        val ctx = AssistContextHolder.peekLatest()
        val (bmp, bmpTs) = AssistScreenshotHolder.peekInfo()
        if (ctx == null && bmp == null) {
            Toast.makeText(this, "AssistContextHolder пуст — вызови помощника жестом", Toast.LENGTH_SHORT).show()
            return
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
            text = "AssistContextHolder"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })

        val summary = buildString {
            if (ctx != null) {
                val age = ((System.currentTimeMillis() - ctx.capturedAtMs) / 1000L).coerceAtLeast(0L)
                appendLine("Пакет: ${ctx.packageName.ifBlank { "—" }} (${ctx.activityName.ifBlank { "—" }})")
                if (ctx.webUrl.isNotBlank()) appendLine("URL: ${ctx.webUrl}")
                appendLine("Возраст: ${age}с | HomeScreen=${ctx.isHomeScreen} | Текст=${ctx.screenText.length} симв.")
            }
            if (bmp != null) {
                val bAge = ((System.currentTimeMillis() - bmpTs) / 1000L).coerceAtLeast(0L)
                append("Скриншот: ${bmp.width}×${bmp.height} (${bAge}с назад)")
            } else {
                append("Скриншот: отсутствует")
            }
        }.trim()
        card.addView(TextView(this).apply {
            text = summary
            textSize = 11.8f
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(4), 0, dp(10))
        })

        if (bmp != null && !bmp.isRecycled) {
            card.addView(ImageView(this).apply {
                setImageBitmap(bmp)
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(140)
                ).apply { bottomMargin = dp(10) }
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
                    }
                }
                clipToOutline = true
            })
        }

        val fullPrompt = ctx?.formatForPrompt().orEmpty().ifBlank { "(текст экрана не захвачен)" }
        val sv = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainer)
                cornerRadius = dp(18).toFloat()
            }
            setPadding(dp(11), dp(9), dp(11), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.30f).toInt()
            ).apply { bottomMargin = dp(12) }
        }
        sv.addView(TextView(this).apply {
            text = fullPrompt
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(pal.onSurface)
            setTextIsSelectable(true)
        })
        card.addView(sv)

        var dlg: AlertDialog? = null
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(makeDialogPill("Копия", pal.primary, pal.onPrimary) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Assist Context", "$summary\n\n$fullPrompt"))
            Toast.makeText(this, "Контекст скопирован", Toast.LENGTH_SHORT).show()
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8) })
        row.addView(makeDialogPill("Закрыть", pal.surfaceContainerHigh, pal.onSurface) {
            dlg?.dismiss()
        })
        card.addView(row)

        dlg = AlertDialog.Builder(this).setView(card).create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
    }

    private fun showZoomBase64Dialog(title: String, b64: String) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(26).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            setPadding(0, 0, 0, dp(10))
        })
        val img = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.62f).toInt()
            )
        }
        loadBase64ImageAsync(img, b64)
        card.addView(img)
        var dlg: AlertDialog? = null
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        row.addView(makeDialogPill("Закрыть", pal.surfaceContainerHigh, pal.onSurface) { dlg?.dismiss() })
        card.addView(row)
        dlg = AlertDialog.Builder(this).setView(card).create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
    }

    private fun loadBase64ImageAsync(iv: ImageView, b64: String) {
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                try {
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                } catch (_: Exception) {
                    null
                }
            }
            if (bmp != null && !isFinishing && !isDestroyed) {
                iv.setImageBitmap(bmp)
            }
        }
    }

    private fun exportDebugReport(shareAfter: Boolean) {
        Toast.makeText(this, "Собираю Debug-отчёт...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                NiobiCrashReporter.exportDebugReportToDownloads(this@DevToolsActivity)
            }
            if (isFinishing || isDestroyed) return@launch
            res.onSuccess { (fileName, uri) ->
                Toast.makeText(this@DevToolsActivity, "Сохранено в Загрузки: $fileName", Toast.LENGTH_LONG).show()
                if (shareAfter && uri != null) {
                    try {
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            putExtra(Intent.EXTRA_SUBJECT, fileName)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(shareIntent, "Отправить Debug-отчёт"))
                    } catch (_: Exception) {
                        Toast.makeText(this@DevToolsActivity, "Не удалось открыть меню «Поделиться»", Toast.LENGTH_SHORT).show()
                    }
                }
            }.onFailure { err ->
                Toast.makeText(this@DevToolsActivity, "Ошибка экспорта: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showCrashViewerDialog() {
        val crashes = NiobiCrashReporter.listCrashes(this)
        NiobiCrashReporter.markCrashRead(this)
        refreshDynamicRows?.invoke()

        if (crashes.isEmpty()) {
            Toast.makeText(this, "Сохранённых крашей нет", Toast.LENGTH_SHORT).show()
            return
        }

        var selectedIdx = 0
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
            text = "Логи падений (${crashes.size})"
            textSize = 18.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        val sumTv = TextView(this).apply {
            text = crashes[0].summary
            textSize = 12f
            setTextColor(Md3eBadges.BAD_BG)
            setPadding(0, dp(4), 0, dp(8))
        }
        card.addView(sumTv)

        val logTv = TextView(this).apply {
            text = crashes[0].content
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(pal.onSurface)
            setTextIsSelectable(true)
        }

        if (crashes.size > 1) {
            val pickScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            val pickGroup = Md3eConnectedGroup(this, pal, fillWidth = false, buttonHeightDp = 32, textSizeSp = 11.5f).apply {
                setItems(
                    crashes.mapIndexed { idx, _ ->
                        Md3eConnectedGroup.SegmentItem(idx.toString(), if (idx == 0) "Последний" else "#${idx + 1}")
                    },
                    initialSelectedId = "0"
                )
                onItemSelected = { id, _ ->
                    val idx = id.toIntOrNull()?.coerceIn(0, crashes.lastIndex) ?: 0
                    selectedIdx = idx
                    sumTv.text = crashes[idx].summary
                    logTv.text = crashes[idx].content
                }
            }
            pickScroll.addView(pickGroup)
            card.addView(pickScroll)
        }

        val sv = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainer)
                cornerRadius = dp(18).toFloat()
            }
            setPadding(dp(11), dp(10), dp(11), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.44f).toInt()
            ).apply { bottomMargin = dp(12) }
        }
        sv.addView(logTv)
        card.addView(sv)

        var dlg: AlertDialog? = null
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(makeDialogPill("Очистить", pal.errorContainer, pal.onErrorContainer) {
            NiobiCrashReporter.clearCrashes(this)
            refreshDynamicRows?.invoke()
            dlg?.dismiss()
            Toast.makeText(this, "Логи крашей очищены", Toast.LENGTH_SHORT).show()
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6) })
        btnRow.addView(makeDialogPill("Копия", pal.primary, pal.onPrimary) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Niobi Crash", crashes[selectedIdx].content))
            Toast.makeText(this, "Стектрейс скопирован", Toast.LENGTH_SHORT).show()
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6) })
        btnRow.addView(makeDialogPill("Закрыть", pal.surfaceContainerHigh, pal.onSurface) {
            dlg?.dismiss()
        })
        card.addView(btnRow)

        dlg = AlertDialog.Builder(this).setView(card).create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
    }

    private fun showTestCrashConfirmDialog() {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }
        card.addView(TextView(this).apply {
            text = "Запустить тестовый краш?"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        card.addView(TextView(this).apply {
            text = "Приложение закроется с искусственным RuntimeException. После повторного запуска стектрейс появится в разделе «Логи падений»."
            textSize = 13.2f
            setTextColor(pal.onSurfaceVariant)
            setLineSpacing(dp(2).toFloat(), 1.1f)
            setPadding(0, dp(8), 0, dp(16))
        })
        var dlg: AlertDialog? = null
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(makeDialogPill("Отмена", pal.surfaceContainerHigh, pal.onSurface) {
            dlg?.dismiss()
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8) })
        row.addView(makeDialogPill("Уронить", pal.errorContainer, pal.onErrorContainer) {
            dlg?.dismiss()
            throw RuntimeException("Niobi Dev Test Crash (synthetic verification)")
        })
        card.addView(row)
        dlg = AlertDialog.Builder(this).setView(card).create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
    }

    private fun showSharedPrefsViewerDialog() {
        val prefNames = NiobiCrashReporter.listSharedPrefsNames(this)
        if (prefNames.isEmpty()) {
            Toast.makeText(this, "Файлы SharedPreferences не найдены", Toast.LENGTH_SHORT).show()
            return
        }
        val density = resources.displayMetrics.density
        var selectedFile = prefNames.first()
        var query = ""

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
            text = "SharedPreferences"
            textSize = 18.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            setPadding(0, 0, 0, dp(8))
        })

        val tabScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val tabGroup = Md3eConnectedGroup(this, pal, fillWidth = false, buttonHeightDp = 34, textSizeSp = 11.5f)
        tabScroll.addView(tabGroup)
        card.addView(tabScroll)

        val searchEt = EditText(this).apply {
            hint = "Фильтр по ключу или значению..."
            setTextColor(pal.onSurface)
            setHintTextColor(pal.onSurfaceVariant)
            textSize = 13.5f
            isSingleLine = true
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        card.addView(searchEt)

        val countTv = TextView(this).apply {
            textSize = 11.5f
            setTextColor(pal.onSurfaceVariant)
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        card.addView(countTv)

        val listScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.44f).toInt()
            ).apply { bottomMargin = dp(10) }
        }
        val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listScroll.addView(listCol)
        card.addView(listScroll)

        lateinit var renderEntries: () -> Unit

        fun showEntryDetailDialog(item: PrefItem) {
            val dCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(18), dp(18), dp(16))
                background = GradientDrawable().apply {
                    setColor(pal.bgSurface)
                    cornerRadius = dp(26).toFloat()
                    setStroke(dp(1), pal.outlineVariant)
                }
            }
            dCard.addView(TextView(this).apply {
                text = item.key
                textSize = 15f
                typeface = Typeface.MONOSPACE
                setTextColor(pal.primary)
            })
            dCard.addView(TextView(this).apply {
                text = "${item.prefsFile}.xml • ${item.typeLabel}${if (item.isSensitive) " • секрет скрыт" else ""}"
                textSize = 11.5f
                setTextColor(pal.onSurfaceVariant)
                setPadding(0, dp(3), 0, dp(10))
            })
            val shownVal = if (item.isSensitive) {
                NiobiCrashReporter.formatMaskedValue(item.rawValue)
            } else {
                item.rawValue.take(4000)
            }
            val valScroll = ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                background = GradientDrawable().apply {
                    setColor(pal.surfaceContainer)
                    cornerRadius = dp(16).toFloat()
                }
                setPadding(dp(11), dp(9), dp(11), dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
            valScroll.addView(TextView(this).apply {
                text = shownVal
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(pal.onSurface)
                setTextIsSelectable(!item.isSensitive)
            })
            dCard.addView(valScroll)

            var dDlg: AlertDialog? = null
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            row.addView(makeDialogPill("Удалить ключ", pal.errorContainer, pal.onErrorContainer) {
                NiobiCrashReporter.removePrefKey(this, item.prefsFile, item.key)
                dDlg?.dismiss()
                renderEntries()
                refreshDynamicRows?.invoke()
                Toast.makeText(this, "Удалён ключ: ${item.key}", Toast.LENGTH_SHORT).show()
            }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6) })
            if (!item.isSensitive) {
                row.addView(makeDialogPill("Копия", pal.secondaryContainer, pal.onSecondaryContainer) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText(item.key, item.rawValue))
                    Toast.makeText(this, "Значение скопировано", Toast.LENGTH_SHORT).show()
                }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6) })
            }
            row.addView(makeDialogPill("Закрыть", pal.surfaceContainerHigh, pal.onSurface) {
                dDlg?.dismiss()
            })
            dCard.addView(row)
            dDlg = AlertDialog.Builder(this).setView(dCard).create()
            dDlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            dDlg.show()
        }

        renderEntries = {
            listCol.removeAllViews()
            val all = NiobiCrashReporter.readPrefsEntries(this, selectedFile)
            val q = query.trim().lowercase()
            val filtered = if (q.isEmpty()) {
                all
            } else {
                all.filter { item ->
                    item.key.lowercase().contains(q) ||
                        (!item.isSensitive && item.rawValue.lowercase().contains(q))
                }
            }
            countTv.text = "${selectedFile}.xml • показано ${filtered.size} из ${all.size}"
            if (filtered.isEmpty()) {
                listCol.addView(TextView(this).apply {
                    text = "Ничего не найдено"
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setTextColor(pal.onSurfaceVariant)
                    setPadding(dp(12), dp(22), dp(12), dp(22))
                })
            } else {
                val total = filtered.size
                filtered.forEachIndexed { idx, item ->
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(11), dp(8), dp(11), dp(8))
                        background = Md3eStyle.segmentedDrawable(
                            bgColor = pal.surfaceContainer,
                            index = idx,
                            count = total,
                            density = density,
                            outerDp = 16f,
                            innerDp = 5f
                        )
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = if (idx < total - 1) dp(3) else 0 }
                        Md3eStyle.applySpringPress(this, 0.985f)
                        setOnClickListener { showEntryDetailDialog(item) }
                    }
                    val topLine = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    topLine.addView(TextView(this).apply {
                        text = item.key
                        textSize = 12.2f
                        typeface = Typeface.MONOSPACE
                        setTextColor(pal.onSurface)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(6)
                        }
                    })
                    topLine.addView(TextView(this).apply {
                        text = item.typeLabel
                        textSize = 9.5f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(if (item.isSensitive) Md3eBadges.BUSY_FG else pal.onSecondaryContainer)
                        setPadding(dp(6), dp(1), dp(6), dp(1))
                        background = GradientDrawable().apply {
                            setColor(if (item.isSensitive) Md3eBadges.BUSY_BG else pal.secondaryContainer)
                            cornerRadius = dp(7).toFloat()
                        }
                    })
                    row.addView(topLine)

                    val preview = if (item.isSensitive) {
                        NiobiCrashReporter.formatMaskedValue(item.rawValue)
                    } else {
                        item.rawValue.replace("\n", " ").take(140)
                    }
                    row.addView(TextView(this).apply {
                        text = preview
                        textSize = 11.2f
                        typeface = Typeface.MONOSPACE
                        setTextColor(pal.onSurfaceVariant)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(3), 0, 0)
                    })
                    listCol.addView(row)
                }
            }
        }

        tabGroup.setItems(
            prefNames.map { Md3eConnectedGroup.SegmentItem(it, it.removePrefix("niobi_")) },
            initialSelectedId = selectedFile
        )
        tabGroup.onItemSelected = { id, _ ->
            selectedFile = id
            renderEntries()
        }
        searchEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty()
                renderEntries()
            }
        })
        renderEntries()

        var dlg: AlertDialog? = null
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        footer.addView(makeDialogPill("Закрыть", pal.surfaceContainerHigh, pal.onSurface) {
            dlg?.dismiss()
        })
        card.addView(footer)

        dlg = AlertDialog.Builder(this).setView(card).create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
    }

    private fun makeDialogPill(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(fg)
            setPadding(dp(13), dp(8), dp(13), dp(8))
            background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(18).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            applySpringTouch(this)
            setOnClickListener { onClick() }
        }
    }

    private fun isNotificationListenerEnabled(): Boolean = try {
        (Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: "").contains(packageName)
    } catch (_: Exception) {
        false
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
