package com.boogie.agent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.security.MessageDigest
import java.util.Locale

class DevToolsActivity : AppCompatActivity() {

    private companion object {
        const val DEV_APK_DIRECT_URL = "https://github.com/bgbxxx/boogieagent/releases/download/dev/Niobi_dev.apk"
        const val SHIZUKU_INSTALL_CMD =
            "curl -L -o /data/local/tmp/niobi.apk $DEV_APK_DIRECT_URL && pm install -r /data/local/tmp/niobi.apk && rm -f /data/local/tmp/niobi.apk"
    }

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
            text = "Для разработчиков"
            textSize = 21f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            letterSpacing = -0.02f
        })
        titleCol.addView(TextView(this).apply {
            text = "Niobi Dev • каналы, билд и отладка"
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

        // 2. Паспорт сборки
        content.addView(Md3eStyle.makeSectionHeader(this, "Паспорт сборки", pal))
        val certSha256 = computeSigningSha256()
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

        // 3. Быстрые сбросы
        content.addView(Md3eStyle.makeSectionHeader(this, "Быстрые действия", pal))
        val quickGroup = makeSegmentGroup()
        val (clearUpdCacheRow, _, _) = makeActionRow(
            title = "Сбросить кэш обновлений",
            subtitle = "Очищает ETag и таймер автопроверки на старте",
            trailing = "↻",
            trailingColor = pal.primary
        ) {
            UpdateChecker.clearCache(this)
            Toast.makeText(this, "Кэш обновлений сброшен", Toast.LENGTH_SHORT).show()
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
        }
        quickGroup.addView(clearUpdCacheRow)
        quickGroup.addView(clearBlocksRow)
        Md3eStyle.applySegmentedGroup(quickGroup, pal.surfaceContainer, density)
        content.addView(quickGroup)

        // 4. Видимость раздела разработчика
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
                if (!checked) {
                    Toast.makeText(this@DevToolsActivity, "Раздел разработчика скрыт", Toast.LENGTH_SHORT).show()
                }
            }
        }
        visGroup.addView(showDevSwitch)
        Md3eStyle.applySegmentedGroup(visGroup, pal.surfaceContainer, density)
        content.addView(visGroup)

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

    private fun isNotificationListenerEnabled(): Boolean = try {
        (Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: "").contains(packageName)
    } catch (_: Exception) {
        false
    }

    @Suppress("DEPRECATION")
    private fun computeSigningSha256(): String {
        return try {
            val sigBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val pi = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                val si = pi.signingInfo
                val sigs = if (si?.hasMultipleSigners() == true) si.apkContentsSigners else si?.signingCertificateHistory
                sigs?.firstOrNull()?.toByteArray()
            } else {
                val pi = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
                pi.signatures?.firstOrNull()?.toByteArray()
            } ?: return "н/д"
            val digest = MessageDigest.getInstance("SHA-256").digest(sigBytes)
            digest.joinToString(":") { b -> String.format(Locale.US, "%02X", b.toInt() and 0xFF) }
        } catch (_: Exception) {
            "н/д"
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
}
