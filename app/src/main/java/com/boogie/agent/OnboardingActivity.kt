package com.boogie.agent

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import kotlin.math.abs

class OnboardingActivity : AppCompatActivity() {

    private lateinit var prefs: PrefsManager
    private lateinit var pal: ExpressivePalette
    private lateinit var stepCounterTv: TextView
    private lateinit var slideHost: FrameLayout
    private lateinit var dotsRow: LinearLayout
    private lateinit var backBtn: TextView
    private lateinit var nextBtn: TextView

    private val totalPages = 5
    private var currentPage = 0
    private val dotViews = mutableListOf<View>()

    private var touchSlop = 0
    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var swipeTracking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        pal = DynamicTheme.getPalette(this)
        window.statusBarColor = pal.bgSurface
        window.navigationBarColor = pal.bgSurface
        prefs = PrefsManager(this)
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.bgSurface)
            fitsSystemWindows = true
            setPadding(dp(18), dp(14), dp(18), dp(18))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(12))
        }

        val brandWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        brandWrap.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_monochrome)
            setColorFilter(pal.primary)
            scaleX = 1.2f
            scaleY = 1.2f
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(8) }
        })
        stepCounterTv = TextView(this).apply {
            text = "Шаг 1 из $totalPages"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurfaceVariant)
        }
        brandWrap.addView(stepCounterTv)

        val skipBtn = makePill("Пропустить", pal.surfaceContainerHigh, pal.onSurfaceVariant).apply {
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { completeOnboarding() }
        }

        topBar.addView(brandWrap)
        topBar.addView(skipBtn)
        root.addView(topBar)

        slideHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            clipChildren = false
        }
        root.addView(slideHost)

        dotsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(14))
            layoutTransition = android.animation.LayoutTransition().apply {
                enableTransitionType(android.animation.LayoutTransition.CHANGING)
                setDuration(200L)
            }
        }
        for (i in 0 until totalPages) {
            val dot = View(this).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setColor(pal.outlineVariant)
                }
                layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                setOnClickListener {
                    if (i != currentPage) showPage(i, forward = i > currentPage, animate = true)
                }
            }
            dotViews.add(dot)
            dotsRow.addView(dot)
        }
        root.addView(dotsRow)

        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        backBtn = makePill("Назад", pal.surfaceContainerHigh, pal.onSurface).apply {
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(13), dp(18), dp(13))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(10) }
            setOnClickListener {
                if (currentPage > 0) showPage(currentPage - 1, forward = false, animate = true)
            }
        }

        nextBtn = makePill("Далее", pal.primary, pal.onPrimary).apply {
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(13), dp(20), dp(13))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                if (currentPage < totalPages - 1) showPage(currentPage + 1, forward = true, animate = true)
                else completeOnboarding()
            }
        }

        navRow.addView(backBtn)
        navRow.addView(nextBtn)
        root.addView(navRow)
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentPage > 0) showPage(currentPage - 1, forward = false, animate = true)
                else completeOnboarding()
            }
        })

        showPage(0, forward = true, animate = false)
    }

    override fun onResume() {
        super.onResume()
        if (currentPage == 2 || currentPage == 3) {
            showPage(currentPage, forward = true, animate = false)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeStartX = ev.rawX; swipeStartY = ev.rawY; swipeTracking = true
            }
            MotionEvent.ACTION_POINTER_DOWN -> swipeTracking = false
            MotionEvent.ACTION_MOVE -> {
                if (swipeTracking) {
                    val dx = ev.rawX - swipeStartX
                    val dy = ev.rawY - swipeStartY
                    if (abs(dy) > dp(28) && abs(dy) > abs(dx)) {
                        swipeTracking = false
                    } else if (abs(dx) > maxOf(dp(52), touchSlop * 3) && abs(dx) > abs(dy) * 1.6f) {
                        swipeTracking = false
                        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        if (dx < 0 && currentPage < totalPages - 1) {
                            showPage(currentPage + 1, forward = true, animate = true); return true
                        } else if (dx > 0 && currentPage > 0) {
                            showPage(currentPage - 1, forward = false, animate = true); return true
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> swipeTracking = false
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun completeOnboarding() {
        prefs.hasSeenOnboarding = true
        finish()
    }

    private fun showPage(index: Int, forward: Boolean, animate: Boolean) {
        currentPage = index.coerceIn(0, totalPages - 1)
        stepCounterTv.text = "Шаг ${currentPage + 1} из $totalPages"
        backBtn.visibility = if (currentPage == 0) View.GONE else View.VISIBLE
        nextBtn.text = if (currentPage == totalPages - 1) "Начать работу" else "Далее"

        dotViews.forEachIndexed { i, dot ->
            val active = i == currentPage
            val lp = dot.layoutParams as LinearLayout.LayoutParams
            lp.width = if (active) dp(24) else dp(8)
            dot.layoutParams = lp
            (dot.background as? GradientDrawable)?.setColor(if (active) pal.primary else pal.outlineVariant)
        }

        val nextView = buildPageScroll(currentPage)
        if (animate && slideHost.childCount > 0) {
            val prevViews = (0 until slideHost.childCount).map { slideHost.getChildAt(it) }
            val exitOffset = (if (forward) -dp(28) else dp(28)).toFloat()
            prevViews.forEach { oldV ->
                oldV.animate().cancel()
                oldV.animate()
                    .alpha(0f)
                    .translationX(exitOffset)
                    .setInterpolator(DecelerateInterpolator(1.8f))
                    .setDuration(160L)
                    .withEndAction { slideHost.removeView(oldV) }
                    .start()
            }
            slideHost.addView(nextView)
            val offset = (if (forward) dp(36) else -dp(36)).toFloat()
            nextView.alpha = 0f
            nextView.translationX = offset
            nextView.animate()
                .alpha(1f)
                .translationX(0f)
                .setInterpolator(DecelerateInterpolator(2.0f))
                .setDuration(220L)
                .start()
        } else {
            slideHost.removeAllViews()
            slideHost.addView(nextView)
        }
    }

    private fun buildPageScroll(page: Int): ScrollView {
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(12))
        }
        when (page) {
            0 -> populateSlideWelcome(body)
            1 -> populateSlideChatAndMedia(body)
            2 -> populateSlideKeysAndMemory(body)
            3 -> populateSlidePermissions(body)
            else -> populateSlideOverlayAndTips(body)
        }
        scroll.addView(body)
        return scroll
    }

    private fun addHeroHeader(parent: LinearLayout, iconRes: Int, title: String, subtitle: String) {
        val iconCircle = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.secondaryContainer)
            }
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply { bottomMargin = dp(16) }
        }
        iconCircle.addView(ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(pal.primary)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        })
        parent.addView(iconCircle)

        parent.addView(TextView(this).apply {
            text = title
            textSize = 24f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            letterSpacing = -0.02f
            setPadding(0, 0, 0, dp(6))
        })

        parent.addView(TextView(this).apply {
            text = subtitle
            textSize = 14.5f
            setLineSpacing(dp(2).toFloat(), 1.1f)
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, 0, 0, dp(16))
        })
    }

    private fun addFeatureCard(parent: LinearLayout, badge: String, title: String, desc: String) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainer)
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val topLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        topLine.addView(TextView(this).apply {
            text = badge
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setColor(pal.secondaryContainer)
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(10) }
        })
        topLine.addView(TextView(this).apply {
            text = title
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })

        card.addView(topLine)
        card.addView(TextView(this).apply {
            text = desc
            textSize = 13.5f
            setLineSpacing(dp(2).toFloat(), 1.08f)
            setTextColor(pal.onSurfaceVariant)
        })
        parent.addView(card)
    }

    private fun populateSlideWelcome(parent: LinearLayout) {
        addHeroHeader(
            parent,
            R.drawable.ic_launcher_monochrome,
            "Добро пожаловать в Niobi",
            "Автономный ИИ-агент и прямой чат с поддержкой нескольких провайдеров (Gemini, Groq, NVIDIA, OpenRouter, Свои API)."
        )
        addFeatureCard(
            parent,
            "Агент",
            "Управление смартфоном",
            "Открывает приложения, ищет информацию, ставит будильники и общается в мессенджерах прямо за тебя."
        )
        addFeatureCard(
            parent,
            "Чат",
            "Переключение в одно нажатие",
            "Иконка слева от поля ввода меняет режим: галстук — Агент, диалог — прямой Чат с ИИ без кликов по экрану."
        )
        addFeatureCard(
            parent,
            "Жест",
            "История и чаты под рукой",
            "Свайп вправо из любой точки главного экрана открывает боковое меню со всеми сессиями, импортом и настройками."
        )
    }

    private fun populateSlideChatAndMedia(parent: LinearLayout) {
        addHeroHeader(
            parent,
            R.drawable.ic_chat,
            "Чат, медиа и импорт",
            "Прямой чат работает как полноценный ИИ-клиент с файлами, форматированием и переносом переписок."
        )
        addFeatureCard(
            parent,
            "Медиа",
            "Фото и файлы через «+»",
            "Кнопка «+» возле поля ввода открывает встроенный медиа-пикер: прикрепляй фото, скриншоты и документы к запросам."
        )
        addFeatureCard(
            parent,
            "Markdown",
            "Код, таблицы и ссылки",
            "Ответы отображаются с блоками кода (кнопка «Копировать»), таблицами, цитатами и кликабельными ссылками."
        )
        addFeatureCard(
            parent,
            "Действия",
            "Тап, удержание и импорт",
            "Нажми на ответ для просмотра модели, логов и перегенерации; удерживай для мультивыбора. Чаты из Gemini можно импортировать по публичной ссылке."
        )
    }

    private fun populateSlideKeysAndMemory(parent: LinearLayout) {
        val keysCount = prefs.getTotalConfiguredKeysCount()
        addHeroHeader(
            parent,
            R.drawable.ic_settings,
            "API-ключи и память",
            "При чистой установке ключи и память не зашиты в приложение — настрой провайдеров один раз или восстанови JSON-бэкап."
        )

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(13), dp(16), dp(13))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainer)
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), if (keysCount > 0) Color.parseColor("#B5F1CC") else pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        statusCard.addView(TextView(this).apply {
            text = if (keysCount > 0) "Добавлено API-ключей: $keysCount шт." else "API-ключи пока не добавлены"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        statusCard.addView(TextView(this).apply {
            text = if (keysCount > 0) "Готово" else "Нужно"
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(if (keysCount > 0) Color.parseColor("#0F3822") else Color.parseColor("#601410"))
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = GradientDrawable().apply {
                setColor(if (keysCount > 0) Color.parseColor("#B5F1CC") else Color.parseColor("#F2B8B5"))
                cornerRadius = dp(14).toFloat()
            }
        })
        parent.addView(statusCard)

        addFeatureCard(
            parent,
            "Провайдеры",
            "Ротация и автопереключение",
            "Добавляй несколько ключей, сканируй модели и подключай «Свои API» — при 402/429 Niobi сам переключится на резерв. Внутри есть инструкции и автополучение."
        )
        addFeatureCard(
            parent,
            "Память",
            "Контакты, привычки и бэкап",
            "Укажи в памяти приоритетные приложения и контакты (@username) — агент найдёт нужный чат за шаг. Настройки и историю можно перенести через JSON-бэкап."
        )

        parent.addView(makePill("API-ключи и провайдеры", pal.primary, pal.onPrimary).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(8) }
            setOnClickListener { startActivity(Intent(this@OnboardingActivity, ApiKeysActivity::class.java)) }
        })
        parent.addView(makePill("Открыть Настройки", pal.secondaryContainer, pal.onSecondaryContainer).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
            setOnClickListener { startActivity(Intent(this@OnboardingActivity, SettingsActivity::class.java)) }
        })
    }

    private fun populateSlidePermissions(parent: LinearLayout) {
        addHeroHeader(
            parent,
            R.drawable.ic_settings,
            "Системные права",
            "Для режима «Чат» права не нужны. Для режима «Агент» выдай разрешения ниже — статусы обновятся автоматически."
        )

        fun addPermItem(title: String, desc: String, granted: Boolean?, onClick: () -> Unit) {
            val strokeColor = if (granted == true) Color.parseColor("#B5F1CC") else pal.outlineVariant
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(15), dp(13), dp(15), dp(13))
                background = GradientDrawable().apply {
                    setColor(pal.surfaceContainer)
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), strokeColor)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
                applySpringTouch(this)
                setOnClickListener { onClick() }
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                }
            }
            col.addView(TextView(this).apply {
                text = title
                textSize = 14.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onSurface)
            })
            col.addView(TextView(this).apply {
                text = desc
                textSize = 12.5f
                setTextColor(pal.onSurfaceVariant)
            })
            row.addView(col)

            val (badgeText, badgeBg, badgeFg) = when (granted) {
                true -> Triple("Вкл", Color.parseColor("#B5F1CC"), Color.parseColor("#0F3822"))
                false -> Triple("Включить", Color.parseColor("#F2B8B5"), Color.parseColor("#601410"))
                null -> Triple("Открыть", pal.secondaryContainer, pal.onSecondaryContainer)
            }
            row.addView(TextView(this).apply {
                text = badgeText
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(badgeFg)
                setPadding(dp(11), dp(6), dp(11), dp(6))
                background = GradientDrawable().apply {
                    setColor(badgeBg)
                    cornerRadius = dp(14).toFloat()
                }
            })
            parent.addView(row)
        }

        addPermItem(
            "Спец. возможности",
            "Чтение интерфейса экрана и выполнение нажатий",
            AgentAccessibilityService.instance != null
        ) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }

        addPermItem(
            "Поверх других окон",
            "Плавающий пульт «Пауза / Назад / Стоп»",
            Settings.canDrawOverlays(this)
        ) { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }

        addPermItem(
            "Доступ к уведомлениям",
            "Реакция на входящие сообщения в фоновом режиме",
            isNotificationListenerEnabled()
        ) { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }

        addPermItem(
            "Автозапуск и батарея (${RomAdapter.current.displayName})",
            "Чтобы система не выгружала службу агента в фоне",
            null
        ) { RomAdapter.openBackgroundSettings(this) }
    }

    private fun populateSlideOverlayAndTips(parent: LinearLayout) {
        addHeroHeader(
            parent,
            R.drawable.ic_mic,
            "Пульт, эффекты и голос",
            "Полный контроль над агентом в любой момент и полезные инструменты в Настройках."
        )
        addFeatureCard(
            parent,
            "Пульт",
            "Окна и управление на лету",
            "Плавающий пульт тянется куда удобно: доступны «Пауза / Дальше», «Назад» (откат), «Стоп» и смена режима окна прямо посреди задачи."
        )
        addFeatureCard(
            parent,
            "Эффекты",
            "Свечение краёв и курсор",
            "Во время работы агента края экрана мягко пульсируют в цвете темы, а призрачный курсор показывает все тапы и свайпы (можно выключить в Настройках)."
        )
        addFeatureCard(
            parent,
            "Голос и FAQ",
            "Диктовка, шторка и обновления",
            "Используй микрофон или плитку «Niobi Голос» в шторке. В Настройках всегда доступны FAQ, проверка обновлений из GitHub и повторный запуск обучения."
        )
    }

    private fun isNotificationListenerEnabled(): Boolean = try {
        (Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: "").contains(packageName)
    } catch (_: Exception) { false }

    private fun makePill(label: String, bgColor: Int, fgColor: Int): TextView {
        return TextView(this).apply {
            text = label
            textSize = 14f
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
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(85).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f)
                    .setInterpolator(OvershootInterpolator(2.1f))
                    .setDuration(210).start()
            }
            false
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
