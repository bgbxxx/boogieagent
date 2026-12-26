package com.boogie.agent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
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

class DevToolsActivity : AppCompatActivity() {

    private companion object {
        const val DEV_APK_DIRECT_URL = "https://github.com/bgbxxx/boogieagent/releases/download/dev/Niobi_dev.apk"
        const val SHIZUKU_INSTALL_CMD =
            "curl -L -o /data/local/tmp/niobi.apk $DEV_APK_DIRECT_URL && pm install -r /data/local/tmp/niobi.apk && rm -f /data/local/tmp/niobi.apk"
    }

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
            text = "Niobi Dev • каналы, краши, отчёты и prefs"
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

        val (copyDevUrlRow, _, _) = makeActionRow(
            title = "Скопировать прямую ссылку Dev APK",
            subtitle = "releases/download/dev/Niobi_dev.apk",
            trailing = "⧉",
            trailingColor = pal.primary
        ) {
            copyText("Niobi Dev APK URL", DEV_APK_DIRECT_URL, "Ссылка на Niobi_dev.apk скопирована")
        }

        val (copyShizukuCmdRow, _, _) = makeActionRow(
            title = "Команда установки через aShell / Shizuku",
            subtitle = "Скачивает Niobi_dev.apk и ставит через pm install -r без Play Защиты",
            trailing = "⧉",
            trailingColor = pal.primary
        ) {
            copyText("Niobi Shizuku Install", SHIZUKU_INSTALL_CMD, "Команда для aShell скопирована")
        }

        updActionsGroup.addView(forceCheckRow)
        updActionsGroup.addView(copyDevUrlRow)
        updActionsGroup.addView(copyShizukuCmdRow)
        Md3eStyle.applySegmentedGroup(updActionsGroup, pal.surfaceContainer, density)
        content.addView(updActionsGroup)

        // 2. Краши и сводный Debug-отчёт (Шаг 2)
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
            text = "Экспорт .txt"
            textSize = 12.8f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onPrimary)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = Md3eStyle.connectedHorizontalDrawable(pal.primary, 0, 3, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f).apply { marginEnd = dp(3) }
            applySpringTouch(this)
            setOnClickListener { exportDebugReport(shareAfter = false) }
        }
        val shareReportBtn = TextView(this).apply {
            text = "Поделиться"
            textSize = 12.8f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = Md3eStyle.connectedHorizontalDrawable(pal.secondaryContainer, 1, 3, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f).apply { marginEnd = dp(3) }
            applySpringTouch(this)
            setOnClickListener { exportDebugReport(shareAfter = true) }
        }
        val copyReportBtn = TextView(this).apply {
            text = "Копия"
            textSize = 12.8f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = Md3eStyle.connectedHorizontalDrawable(pal.surfaceContainerHigh, 2, 3, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f)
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

        // 3. SharedPreferences и точечный сброс флагов (Шаг 2)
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

        val (clearBlocksRow, _, _) = makeActionRow(
            title = "Сбросить все кулдауны и баны моделей",
            subtitle = "Снимает 429/503 и персистентные 404/limit:0 блокировки",
            trailing = "↻",
            trailingColor = pal.primary
        ) {
            GeminiApiClient.overloadedUntilMs.clear()
            GeminiApiClient.clearPersistentModelBlocks()
            GeminiApiClient.keyRateLimitedUntilMs.clear()
            GeminiApiClient.providerBlockedUntilMs.clear()
            MultiProviderAdapter.visionDisabledKeys.clear()
            NiobiEventBus.emit(NiobiLogTag.UI, "Dev: сброшены все кулдауны и блокировки моделей")
            Toast.makeText(this, "Все кулдауны и баны сброшены", Toast.LENGTH_SHORT).show()
            refreshDynamicRows?.invoke()
        }

        prefsGroup.addView(prefsViewerRow)
        prefsGroup.addView(resetOnboardingRow)
        prefsGroup.addView(resetScannedModelsRow)
        prefsGroup.addView(resetSystemIndexRow)
        prefsGroup.addView(clearUpdCacheRow)
        prefsGroup.addView(clearBlocksRow)
        Md3eStyle.applySegmentedGroup(prefsGroup, pal.surfaceContainer, density)
        content.addView(prefsGroup)

        // 4. Паспорт сборки
        content.addView(Md3eStyle.makeSectionHeader(this, "Паспорт сборки", pal))
        val certSha256 = NiobiCrashReporter.computeSigningSha256(this)
        val certShort = if (certSha256.length > 18) "${certSha256.take(16)}…${certSha256.takeLast(6)}" else certSha256
        val a11yOk = AgentAccessibilityService.instance != null
        val overlayOk = Settings.canDrawOverlays(this)
        val notifOk = isNotificationListenerEnabled()
        val servicesSummary = "A11y:${if (a11yOk) "✓" else "✕"} • Оверлей:${if (overlayOk) "✓" else "✕"} • Увед:${if (notifOk) "✓" else "✕"}"
        val activeProvModel = "${prefs.getActiveProviderDisplayLabel()} • ${prefs.getProviderModel(prefs.activeProvider)}"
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
        passportGroup.addView(makeKeyValRow("ИИ и ключи", "$activeProvModel ($totalKeys кл.)"))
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
                    appendLine("provider: $activeProvModel | keys=$totalKeys")
                    append("services: $servicesSummary")
                }
                copyText("Niobi Build Passport", report, "Паспорт сборки скопирован")
            }
        }
        content.addView(copyPassportBtn)

        // 5. Видимость раздела разработчика
        content.addView(Md3eStyle.makeSectionHeader(this, "Режим разработчика", pal))
        val visGroup = makeSegmentGroup()
        val showDevSwitch = Md3eSwitchRow(
            this, pal,
            "Показывать раздел в Настройках",
            prefs.devModeEnabled,
            subtitle = "При выключении раздел скроется, а обновления вернутся на latest. Вернуть можно комбинацией в пасхалке."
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
        refreshDynamicRows?.invoke()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        saveScrollState?.invoke(outState)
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
