package com.boogie.agent

import kotlinx.coroutines.flow.first

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_LAUNCH_VOICE = "launch_voice"
        const val EXTRA_OPEN_SESSION_ID = "open_session_id"
    }

    private data class MessageMeta(
        val modelUsed: String = "",
        val latencyMs: Long = 0L,
        val isFallback: Boolean = false,
        val searchQueries: List<String> = emptyList(),
        val stepsCount: Int = 0
    )

    private class CardHooks(
        val freezeLogs: (String) -> Unit,
        val updateMeta: (MessageMeta) -> Unit,
        val bindMessageId: (String) -> Unit,
        val renderMarkdown: (String) -> Unit,
        val resetBody: () -> Unit
    )

    private data class AgentCardCreated(
        val headerTv: TextView,
        val bodyTv: TextView,
        val hooks: CardHooks
    )

    private data class MessageItemRef(
        val id: Int,
        val getMessageId: () -> String,
        val isUser: Boolean,
        val timestamp: Long,
        val attachments: List<ChatAttachment>,
        val rowView: LinearLayout,
        val bubbleView: View,
        val checkBoxView: ImageView,
        val getHeader: () -> String,
        val getBody: () -> String,
        val hasLogs: Boolean,
        val getLogs: () -> String,
        val getMeta: () -> MessageMeta
    )

    private class MaxWidthLinearLayout(ctx: Context, private val maxW: Int) : LinearLayout(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val mode = MeasureSpec.getMode(widthMeasureSpec)
            val size = MeasureSpec.getSize(widthMeasureSpec)
            val capped = if (mode == MeasureSpec.UNSPECIFIED) {
                MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST)
            } else {
                MeasureSpec.makeMeasureSpec(minOf(size, maxW), mode)
            }
            super.onMeasure(capped, heightMeasureSpec)
        }
    }

    private lateinit var prefs: PrefsManager
    private lateinit var pal: ExpressivePalette
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var drawerController: DrawerController
    private lateinit var contentRoot: FrameLayout
    private lateinit var mainLayer: FrameLayout
    private lateinit var focusOverlay: FrameLayout
    private lateinit var chatContainer: ObservableBlurContainer
    private lateinit var scrollView: ScrollView
    private lateinit var topOverlay: FrameLayout
    private lateinit var bottomOverlay: FrameLayout
    private lateinit var topBlurView: ProgressiveBlurView
    private lateinit var bottomBlurView: ProgressiveBlurView
    private lateinit var normalTopBar: LinearLayout
    private lateinit var selectionTopBar: LinearLayout
    private lateinit var selectionCountTv: TextView
    private lateinit var goalInput: EditText
    private lateinit var subtitleTv: TextView
    private lateinit var modeToggleBtn: LinearLayout
    private lateinit var modeToggleIcon: ImageView
    private lateinit var runBtn: LinearLayout
    private lateinit var chipsScrollRef: View
    private lateinit var controlBarRef: View
    private lateinit var inputDockRef: View
    private lateinit var attachmentsPreviewScroll: HorizontalScrollView
    private lateinit var attachmentsPreviewRow: LinearLayout
    private val pendingAttachments = mutableListOf<ChatAttachment>()
    private var pendingCameraFile: java.io.File? = null

    private var isChatMode: Boolean = false
    private var isChatStreaming: Boolean = false
    private var isAgentActive: Boolean = false
    private var isFocusMenuOpen: Boolean = false
    private var focusHiddenBubble: View? = null
    private var focusBlurAnimator: android.animation.ValueAnimator? = null
    private var currentFocusBlurRadius: Float = 0f

    private var isSelectionMode: Boolean = false
    private val selectedMessageIds = linkedSetOf<Int>()
    private val messageItems = mutableListOf<MessageItemRef>()
    private var nextMessageItemId = 1

    private var activeSessionId: String = ""
    private var activeTaskSessionId: String? = null
    private var activeTaskReplaceLastReport: Boolean = false
    private var hasPlaceholderCard: Boolean = false
    private var activeLiveHeaderTv: TextView? = null
    private var activeLiveBodyTv: TextView? = null
    private var activeLiveHooks: CardHooks? = null
    private var activeTypewriter: CloudRevealController? = null
    private var autoScrollPausedByUser: Boolean = false
    private var scrollListenerAttached: Boolean = false
    private var lastAutoScrollY: Int = 0
    private var activeChatJob: kotlinx.coroutines.Job? = null
    private var attachedHubCollector: kotlinx.coroutines.Job? = null
    private var attachedHubSessionId: String? = null
    private var runBtnIcon: ImageView? = null

    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var swipeTracking = false

    private val speechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) appendDictatedText(spoken)
        }
    }

    private val pickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (!uris.isNullOrEmpty()) importAttachmentUris(uris)
    }

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        openMediaPickerSheet()
    }

    private fun hasGalleryPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_MEDIA_IMAGES) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
                androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_MEDIA_IMAGES) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    private fun isPartialGalleryAccess(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_MEDIA_IMAGES) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun requestGalleryPermissionAndOpen() {
        val perms = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
                android.Manifest.permission.READ_MEDIA_IMAGES,
                android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                android.Manifest.permission.READ_MEDIA_IMAGES
            )
            else -> arrayOf(
                android.Manifest.permission.READ_EXTERNAL_STORAGE
            )
        }
        mediaPermissionLauncher.launch(perms)
    }

    private fun openMediaPickerSheet() {
        hideKeyboard()
        val remaining = (6 - pendingAttachments.size).coerceAtLeast(0)
        MediaPickerSheet.show(
            activity = this,
            pal = pal,
            hasGalleryAccess = hasGalleryPermission(),
            maxSelectable = remaining,
            isPartialAccess = isPartialGalleryAccess(),
            onRequestGalleryPermission = { requestGalleryPermissionAndOpen() },
            onPickFiles = {
                try {
                    pickFilesLauncher.launch(arrayOf("*/*"))
                } catch (_: Exception) {
                    Toast.makeText(this, "Не удалось открыть выбор файлов", Toast.LENGTH_SHORT).show()
                }
            },
            onTakePhoto = {
                try {
                    val (uri, file) = AttachmentManager.createTempCameraTarget(this)
                    pendingCameraFile = file
                    takePhotoLauncher.launch(uri)
                } catch (_: Exception) {
                    pendingCameraFile = null
                    Toast.makeText(this, "Камера недоступна", Toast.LENGTH_SHORT).show()
                }
            },
            onDone = { uris ->
                if (uris.isNotEmpty()) importAttachmentUris(uris)
            }
        )
    }

    private val takePhotoLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { ok ->
        val camFile = pendingCameraFile
        pendingCameraFile = null
        if (ok && camFile != null) {
            lifecycleScope.launch {
                val att = withContext(Dispatchers.IO) { AttachmentManager.importCameraFile(this@MainActivity, camFile) }
                if (att != null) {
                    if (pendingAttachments.size >= 6) {
                        Toast.makeText(this@MainActivity, "Максимум 6 вложений за раз", Toast.LENGTH_SHORT).show()
                    } else {
                        pendingAttachments.add(att)
                        refreshPendingAttachmentsUi()
                    }
                } else {
                    Toast.makeText(this@MainActivity, "Не удалось обработать фото", Toast.LENGTH_SHORT).show()
                }
            }
        } else {
            camFile?.delete()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pal = DynamicTheme.getPalette(this)
        window.statusBarColor = pal.bgSurface
        window.navigationBarColor = pal.bgSurface
        prefs = PrefsManager(this)
        AgentState.windowMode = WindowMode.fromId(prefs.windowModeId)
        AgentState.hideWaitsInReport = prefs.hideWaitsInReport
        UpdateChecker.cleanupAfterUpdate(this)

        drawerLayout = DrawerLayout(this).apply {
            setScrimColor(Color.argb(145, 0, 0, 0))
            layoutParams = DrawerLayout.LayoutParams(
                DrawerLayout.LayoutParams.MATCH_PARENT,
                DrawerLayout.LayoutParams.MATCH_PARENT
            )
        }

        contentRoot = FrameLayout(this).apply {
            setBackgroundColor(pal.bgSurface)
            fitsSystemWindows = true
            layoutParams = DrawerLayout.LayoutParams(
                DrawerLayout.LayoutParams.MATCH_PARENT,
                DrawerLayout.LayoutParams.MATCH_PARENT
            )
        }

        mainLayer = FrameLayout(this).apply {
            setBackgroundColor(pal.bgSurface)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Chat Feed на всю высоту (уходит под шапку и под нижнюю панель)
        scrollView = ElasticScrollView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_ALWAYS
        }
        chatContainer = ObservableBlurContainer(this).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            setPadding(0, dp(88), 0, dp(116))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        scrollView.addView(chatContainer)

        // =====================================================================
        // TOP OVERLAY (Прогрессивный блюр + обычная шапка / панель мультивыбора)
        // =====================================================================
        topOverlay = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        topBlurView = ProgressiveBlurView(this, BlurEdge.TOP, chatContainer, pal.bgSurface).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(88),
                Gravity.TOP
            )
        }

        normalTopBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val menuBtn = createIconCircleButton(R.drawable.ic_menu, pal.surfaceContainerHigh, pal.onSurface, 40, 20).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(10)
            setOnClickListener { drawerLayout.openDrawer(GravityCompat.START) }
        }

        val brandIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_monochrome)
            setColorFilter(pal.primary)
            scaleX = 1.25f
            scaleY = 1.25f
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(8) }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            applySpringTouch(this)
            setOnClickListener {
                ModelPickerDialog.show(this@MainActivity, prefs) {
                    refreshModelSubtitle()
                }
            }
        }
        titleCol.addView(TextView(this).apply {
            text = "Niobi"
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            letterSpacing = -0.02f
        })
        subtitleTv = TextView(this).apply {
            text = formatActiveModelLabel(withArrow = true)
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(pal.primary)
        }
        titleCol.addView(subtitleTv)

        val permsBtn = createPillButton("Права", pal.secondaryContainer, pal.onSecondaryContainer).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener { showPermissionsDialog() }
        }

        val newChatQuickBtn = createIconCircleButton(R.drawable.ic_add, pal.primary, pal.onPrimary, 40, 20).apply {
            setOnClickListener { startNewSession() }
        }

        normalTopBar.addView(menuBtn)
        normalTopBar.addView(brandIcon)
        normalTopBar.addView(titleCol)
        normalTopBar.addView(permsBtn)
        normalTopBar.addView(newChatQuickBtn)

        // Панель мультивыбора (как в exteraGram: [X] выбрано N ... [Копировать] [Логи])
        selectionTopBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(10))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val closeSelBtn = createIconCircleButton(R.drawable.ic_close, pal.surfaceContainerHigh, pal.onSurface, 40, 20).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(12)
            setOnClickListener { exitSelectionMode() }
        }

        selectionCountTv = TextView(this).apply {
            text = "выбрано 0"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val copySelectedTextsBtn = createIconCircleButton(R.drawable.ic_copy, pal.surfaceContainerHigh, pal.onSurface, 40, 19).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
            contentDescription = "Скопировать текст выбранных"
            setOnClickListener { copySelectedMessagesText() }
        }

        val exportSelectedLogsBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(9), dp(16), dp(9))
            background = GradientDrawable().apply {
                setColor(pal.primary)
                cornerRadius = dp(20).toFloat()
            }
            applySpringTouch(this)
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_logs)
                setColorFilter(pal.onPrimary)
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(6) }
            })
            addView(TextView(this@MainActivity).apply {
                text = "Логи"
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onPrimary)
            })
            setOnClickListener { exportSelectedMessagesLogs() }
        }

        selectionTopBar.addView(closeSelBtn)
        selectionTopBar.addView(selectionCountTv)
        selectionTopBar.addView(copySelectedTextsBtn)
        selectionTopBar.addView(exportSelectedLogsBtn)

        topOverlay.addView(normalTopBar)
        topOverlay.addView(selectionTopBar)

        // =====================================================================
        // BOTTOM OVERLAY (Прогрессивный блюр + безрамочное поле ввода, Вариант 2)
        // =====================================================================
        bottomOverlay = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }
        bottomBlurView = ProgressiveBlurView(this, BlurEdge.BOTTOM, chatContainer, pal.bgSurface).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(96),
                Gravity.BOTTOM
            )
        }

        val bottomContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // Control Bar (только во время активного выполнения задачи агентом)
        val controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
            visibility = View.GONE
        }
        controlBarRef = controlBar

        fun makeCtrlBtn(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(fg)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(18).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
                applySpringTouch(this)
                setOnClickListener { onClick() }
            }
        }

        val ctrlStopBtn = makeCtrlBtn("Стоп", pal.errorContainer, pal.onErrorContainer) {
            AgentAccessibilityService.instance?.stopAgent("Нажата кнопка СТОП в приложении")
        }
        val ctrlPauseBtn = makeCtrlBtn("Пауза", pal.secondaryContainer, pal.onSecondaryContainer) {
            AgentAccessibilityService.instance?.pauseAgent()
        }
        val ctrlBackBtn = makeCtrlBtn("Назад", pal.surfaceContainerHigh, pal.onSurface) {
            AgentAccessibilityService.instance?.undoLastAction()
        }
        val ctrlNextBtn = makeCtrlBtn("Дальше", pal.primary, pal.onPrimary) {
            AgentAccessibilityService.instance?.resumeOrStepForward()
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = 0 }

        controlBar.addView(ctrlStopBtn)
        controlBar.addView(ctrlPauseBtn)
        controlBar.addView(ctrlBackBtn)
        controlBar.addView(ctrlNextBtn)

        // Quick Chips (в режиме Агента)
        val chipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            setPadding(0, 0, 0, dp(8))
        }
        val chipsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val presets = listOf(
            "Погода в ExteraGram" to "Зайди в Chrome, найди погоду на завтра, потом открой ExteraGram и напиши ",
            "Написать в ВК" to "Открой ВКонтакте, найди диалог с  и напиши ",
            "Написать в Telegram" to "Открой Telegram, найди чат  и отправь ",
            "Поставить будильник" to "Поставь будильник на 07:30"
        )

        goalInput = EditText(this).apply {
            hint = "Опиши задачу для смартфона..."
            setHintTextColor(Color.argb(175, Color.red(pal.onSurfaceVariant), Color.green(pal.onSurfaceVariant), Color.blue(pal.onSurfaceVariant)))
            setTextColor(pal.onSurface)
            textSize = 15.5f
            background = null
            maxLines = 4
            setPadding(dp(10), dp(10), dp(8), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        presets.forEach { (label, template) ->
            val chip = TextView(this).apply {
                text = label
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(pal.onSecondaryContainer)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.argb(215, Color.red(pal.surfaceContainerHigh), Color.green(pal.surfaceContainerHigh), Color.blue(pal.surfaceContainerHigh)))
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), pal.outlineVariant)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                setOnClickListener {
                    goalInput.setText(template)
                    goalInput.setSelection(template.length)
                    goalInput.requestFocus()
                }
            }
            applySpringTouch(chip)
            chipsRow.addView(chip)
        }
        chipsScroll.addView(chipsRow)
        chipsScrollRef = chipsScroll

        // Безрамочная нижняя строка: [Иконка Агент/Чат] [Прозрачный EditText] [Микрофон] [Стрелка ↑]
        val inputDock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = null
        }

        modeToggleIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_agent_tie)
            setColorFilter(pal.onSecondaryContainer)
            layoutParams = LinearLayout.LayoutParams(dp(21), dp(21))
        }
        modeToggleBtn = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.secondaryContainer)
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(4) }
            contentDescription = "Режим Агент / Чат"
            applySpringTouch(this)
            addView(modeToggleIcon)
            setOnClickListener {
                if (isChatStreaming) {
                    cancelActiveChatStream()
                    Toast.makeText(this@MainActivity, "Генерация остановлена", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (!isChatMode && isAgentActive) {
                    AgentAccessibilityService.instance?.pauseAgent()
                    return@setOnClickListener
                }
                isChatMode = !isChatMode
                animateModeToggle()
                updateModeUi()
            }
        }

        val micBtn = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            contentDescription = "Голосовой ввод"
            applySpringTouch(this)
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_mic)
                setColorFilter(pal.onSurfaceVariant)
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            })
            setOnClickListener { launchVoiceDictation() }
        }

        val attachBtn = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.surfaceContainerHigh)
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(4) }
            contentDescription = "Прикрепить фото или файл"
            applySpringTouch(this)
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_add)
                setColorFilter(pal.onSurfaceVariant)
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
            })
            setOnClickListener {
                if (hasGalleryPermission()) {
                    openMediaPickerSheet()
                } else {
                    requestGalleryPermissionAndOpen()
                }
            }
        }

        attachmentsPreviewScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            clipToPadding = false
            setPadding(dp(2), 0, dp(2), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        attachmentsPreviewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        attachmentsPreviewScroll.addView(attachmentsPreviewRow)

        runBtn = createIconCircleButton(R.drawable.ic_arrow_up, pal.primary, pal.onPrimary, 40, 21).apply {
            runBtnIcon = getChildAt(0) as? ImageView
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(4)
            contentDescription = "Отправить"
            visibility = View.GONE
            scaleX = 0.5f
            scaleY = 0.5f
            alpha = 0f
            setOnClickListener {
                if (isChatStreaming) {
                    Toast.makeText(this@MainActivity, "Дождись завершения текущего ответа", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val prompt = goalInput.text.toString().trim()
                val atts = pendingAttachments.toList()
                if (prompt.isEmpty() && atts.isEmpty()) return@setOnClickListener
                if (!isChatMode && AgentAccessibilityService.instance == null) {
                    Toast.makeText(this@MainActivity, "Сначала включи Спец. возможности!", Toast.LENGTH_LONG).show()
                    showPermissionsDialog()
                    return@setOnClickListener
                }
                pendingAttachments.clear()
                refreshPendingAttachmentsUi()
                if (isChatMode) {
                    sendDirectChatMessage(prompt, atts)
                } else {
                    launchAgentGoal(prompt, atts)
                }
            }
        }

        goalInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!(isChatMode && isChatStreaming)) {
                    updateSendButtonVisibility(!s.isNullOrBlank() || pendingAttachments.isNotEmpty())
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        inputDock.addView(modeToggleBtn)
        inputDock.addView(attachBtn)
        inputDock.addView(goalInput)
        inputDock.addView(micBtn)
        inputDock.addView(runBtn)
        inputDockRef = inputDock

        bottomContent.addView(controlBar)
        bottomContent.addView(chipsScroll)
        bottomContent.addView(attachmentsPreviewScroll)
        bottomContent.addView(inputDock)
        bottomOverlay.addView(bottomContent)

        // Собираем слои: лента -> отдельные блюр-зоны -> шапка и нижняя панель поверх них
        mainLayer.addView(scrollView)
        mainLayer.addView(topBlurView)
        mainLayer.addView(bottomBlurView)
        mainLayer.addView(topOverlay)
        mainLayer.addView(bottomOverlay)

        // Оверлей фокуса при коротком тапе на сообщение
        focusOverlay = FrameLayout(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        contentRoot.addView(mainLayer)
        contentRoot.addView(focusOverlay)

        // Синхронизация прогрессивного блюра со скроллом и анимациями ленты
        chatContainer.onFrameDrawn = {
            topBlurView.invalidateNow()
            bottomBlurView.invalidateNow()
        }
        (scrollView as? ElasticScrollView)?.onOverscrollChanged = {
            topBlurView.invalidateNow()
            bottomBlurView.invalidateNow()
        }
        scrollView.setOnScrollChangeListener { _, _, _, _, _ ->
            topBlurView.invalidateNow()
            bottomBlurView.invalidateNow()
        }
        val syncFeedPadding = {
            val topBarH = topOverlay.height
            val botBarH = bottomOverlay.height
            if (topBarH > 0) {
                val targetTopBlurH = topBarH + dp(38)
                val lp = topBlurView.layoutParams
                if (lp.height != targetTopBlurH) {
                    lp.height = targetTopBlurH
                    topBlurView.layoutParams = lp
                }
            }
            if (botBarH > 0) {
                val targetBotBlurH = botBarH + dp(38)
                val lp = bottomBlurView.layoutParams
                if (lp.height != targetBotBlurH) {
                    lp.height = targetBotBlurH
                    bottomBlurView.layoutParams = lp
                }
            }
            val topPad = (topBarH + dp(14)).coerceAtLeast(dp(74))
            val botPad = (botBarH + dp(16)).coerceAtLeast(dp(74))
            if (chatContainer.paddingTop != topPad || chatContainer.paddingBottom != botPad) {
                chatContainer.setPadding(0, topPad, 0, botPad)
            }
            topBlurView.invalidateThrottled()
            bottomBlurView.invalidateThrottled()
        }
        topOverlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncFeedPadding() }
        bottomOverlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncFeedPadding() }
        mainLayer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            topBlurView.invalidateThrottled()
            bottomBlurView.invalidateThrottled()
        }

        drawerController = DrawerController(
            activity = this,
            pal = pal,
            drawerLayout = drawerLayout,
            onNewChat = { startNewSession() },
            onSelectSession = { selectSession(it) },
            onDeleteSession = { performDeleteSession(it) },
            onOpenSettings = { startActivity(Intent(this, SettingsActivity::class.java)) },
            onExportSessionLogs = { exportSessionLogs(it) },
            onImportGeminiLink = { showImportGeminiLinkDialog() }
        )

        drawerLayout.addView(contentRoot)
        drawerLayout.addView(drawerController.buildDrawerView(formatActiveModelLabel(withArrow = false)))
        setContentView(drawerLayout)
        attachDrawerKeyboardHider()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isFocusMenuOpen -> dismissFocusOverlay()
                    isSelectionMode -> exitSelectionMode()
                    drawerLayout.isDrawerOpen(GravityCompat.START) -> drawerLayout.closeDrawer(GravityCompat.START)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        val openSidFromIntent = intent?.getStringExtra(EXTRA_OPEN_SESSION_ID)?.trim().orEmpty()
        if (openSidFromIntent.isNotEmpty()) {
            intent?.removeExtra(EXTRA_OPEN_SESSION_ID)
        }
        val initialSession = if (openSidFromIntent.isNotEmpty()) {
            ChatHistoryStore.getSession(this, openSidFromIntent) ?: ChatHistoryStore.createNewSession(this)
        } else {
            ChatHistoryStore.createNewSession(this)
        }
        activeSessionId = initialSession.id
        prefs.lastSessionId = activeSessionId
        if (openSidFromIntent.isNotEmpty()) {
            isChatMode = true
        }
        renderSession(initialSession)
        drawerController.refreshSessions(activeSessionId)
        window.decorView.post { if (!isFinishing && !isDestroyed) UpdateChecker.checkOnLaunchIfDue(this) }
        updateModeUi()
        if (openSidFromIntent.isNotEmpty()) {
            attachHubStreamIfActive(activeSessionId)
        }

        lifecycleScope.launch {
            AgentState.status.collect { st ->
                val active = st == Status.RUNNING || st == Status.PAUSED || st == Status.AWAITING_APPROVAL || st == Status.WAITING_FOR_REPLY
                isAgentActive = active
                controlBar.visibility = if (!isChatMode && active) View.VISIBLE else View.GONE
                ctrlStopBtn.isEnabled = active
                ctrlPauseBtn.isEnabled = st == Status.RUNNING
                ctrlBackBtn.isEnabled = active
                ctrlNextBtn.isEnabled = st == Status.PAUSED || st == Status.AWAITING_APPROVAL || st == Status.RUNNING
            }
        }

        lifecycleScope.launch {
            AgentState.logs.collect { stepList ->
                val bodyTv = activeLiveBodyTv
                if (bodyTv != null && stepList.isNotEmpty() && activeTaskSessionId == activeSessionId) {
                    val hasRealAction = stepList.any { entry ->
                        val low = entry.trim().lowercase()
                        low.isNotEmpty() &&
                            !low.startsWith("принял задачу") &&
                            !low.startsWith("думаю") &&
                            !low.startsWith("анализирую") &&
                            !low.startsWith("подготовка") &&
                            !low.startsWith("отправляю запрос")
                    }
                    if (!hasRealAction) return@collect
                    activeTypewriter?.cancel()
                    activeTypewriter = null
                    activeLiveHeaderTv?.text = "Выполнение задачи..."
                    bodyTv.text = buildString {
                        appendLine("Выполняю задачу...")
                        appendLine()
                        appendLine("--- Лог действий (в реальном времени) ---")
                        stepList.forEachIndexed { idx, s -> appendLine("${idx + 1}. $s") }
                    }
                    scrollToBottom()
                }
            }
        }

        lifecycleScope.launch {
            AgentState.finalReport.collect { taskReport ->
                if (taskReport != null && taskReport.report.isNotBlank()) {
                    val extSid = if (activeTaskSessionId == null) AssistContextHolder.consumeTaskSessionId() else null
                    val targetSid = activeTaskSessionId ?: extSid ?: activeSessionId
                    val cardHeader = if (taskReport.suggestSwitchToChat) "Niobi" else "Отчёт о выполнении"
                    val savedMsg = if (activeTaskReplaceLastReport) {
                        ChatHistoryStore.replaceLastAgentReport(
                            context = this@MainActivity,
                            sessionId = targetSid,
                            header = cardHeader,
                            body = taskReport.report,
                            detailedLogs = taskReport.detailedLogs,
                            modelUsed = taskReport.modelUsed,
                            latencyMs = taskReport.latencyMs,
                            stepsCount = taskReport.stepsCount
                        )
                    } else {
                        ChatHistoryStore.appendAgentReport(
                            context = this@MainActivity,
                            sessionId = targetSid,
                            header = cardHeader,
                            body = taskReport.report,
                            detailedLogs = taskReport.detailedLogs,
                            modelUsed = taskReport.modelUsed,
                            latencyMs = taskReport.latencyMs,
                            stepsCount = taskReport.stepsCount
                        )
                    }
                    val reportMeta = MessageMeta(
                        modelUsed = taskReport.modelUsed,
                        latencyMs = taskReport.latencyMs,
                        stepsCount = taskReport.stepsCount
                    )
                    activeTaskReplaceLastReport = false
                    if (targetSid == activeSessionId) {
                        val bTv = activeLiveBodyTv
                        val hTv = activeLiveHeaderTv
                        val savedHooks = activeLiveHooks
                        val targetBodyTv: TextView
                        val targetHooks: CardHooks?
                        if (bTv != null && hTv != null) {
                            hTv.text = cardHeader
                            savedHooks?.freezeLogs?.invoke(taskReport.detailedLogs)
                            savedHooks?.updateMeta?.invoke(reportMeta)
                            savedMsg?.let { savedHooks?.bindMessageId?.invoke(it.id) }
                            activeLiveHeaderTv = null
                            activeLiveBodyTv = null
                            activeLiveHooks = null
                            val tw = startTypewriter(bTv, showCursor = false)
                            tw.updateTarget(taskReport.report)
                            tw.streamCompleted = true
                            lifecycleScope.launch {
                                tw.finishAndAwait()
                                if (!tw.wasCanceled && !isFinishing && !isDestroyed && activeSessionId == targetSid) {
                                    savedHooks?.renderMarkdown?.invoke(taskReport.report)
                                    scrollToBottomIfNearEnd()
                                }
                            }
                            targetBodyTv = bTv
                            targetHooks = savedHooks
                        } else {
                            if (hasPlaceholderCard) {
                                clearChatViews()
                                hasPlaceholderCard = false
                            }
                            val created = createAgentCardViews(
                                header = cardHeader,
                                body = "",
                                showCopyLogs = true,
                                initialFrozenLogs = taskReport.detailedLogs,
                                messageId = savedMsg?.id.orEmpty(),
                                timestamp = savedMsg?.timestamp ?: System.currentTimeMillis(),
                                initialMeta = reportMeta
                            )
                            val tw = startTypewriter(created.bodyTv, showCursor = false)
                            tw.updateTarget(taskReport.report)
                            tw.streamCompleted = true
                            lifecycleScope.launch {
                                tw.finishAndAwait()
                                if (!tw.wasCanceled && !isFinishing && !isDestroyed && activeSessionId == targetSid) {
                                    created.hooks.renderMarkdown(taskReport.report)
                                    scrollToBottomIfNearEnd()
                                }
                            }
                            targetBodyTv = created.bodyTv
                            targetHooks = created.hooks
                        }
                        if (taskReport.suggestSwitchToChat) {
                            (targetBodyTv.parent as? LinearLayout)?.let { card ->
                                attachModeSwitchBar(
                                    card = card,
                                    targetIsAgent = false,
                                    promptToRun = taskReport.suggestedChatPrompt,
                                    cardHooks = targetHooks
                                )
                            }
                        }
                    }
                    activeTaskSessionId = null
                    drawerController.refreshSessions(activeSessionId)
                    AgentState.consumeReport()
                }
            }
        }

        lifecycleScope.launch {
            var seenRev = AgentState.historyRevision.value
            AgentState.historyRevision.collect { rev ->
                if (rev != seenRev) {
                    seenRev = rev
                    val cur = ChatHistoryStore.getOrCreateActiveSession(this@MainActivity, activeSessionId)
                    activeSessionId = cur.id
                    prefs.lastSessionId = activeSessionId
                    if (activeLiveBodyTv == null && !isChatStreaming) renderSession(cur)
                    drawerController.refreshSessions(activeSessionId)
                }
            }
        }

        handleShareIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_LAUNCH_VOICE, false) == true) {
            intent.removeExtra(EXTRA_LAUNCH_VOICE)
            window.decorView.post { launchVoiceDictation() }
        } else if (!prefs.hasSeenOnboarding) {
            window.decorView.post {
                startActivity(Intent(this, OnboardingActivity::class.java))
            }
        }
    }

    private fun updateSendButtonVisibility(show: Boolean) {
        if (show) {
            val targetAlpha = if (isChatStreaming) 0.5f else 1f
            val wasHidden = runBtn.visibility != View.VISIBLE
            runBtn.animate().cancel()
            if (wasHidden) {
                runBtn.visibility = View.VISIBLE
                runBtn.scaleX = 0.55f
                runBtn.scaleY = 0.55f
                runBtn.alpha = 0f
            }
            if (wasHidden || runBtn.alpha < targetAlpha - 0.02f || runBtn.scaleX < 0.98f) {
                runBtn.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(targetAlpha)
                    .setDuration(210L)
                    .setInterpolator(OvershootInterpolator(1.25f))
                    .start()
            }
        } else {
            if (runBtn.visibility == View.VISIBLE) {
                runBtn.animate().cancel()
                runBtn.animate()
                    .scaleX(0.72f)
                    .scaleY(0.72f)
                    .alpha(0f)
                    .setDuration(150L)
                    .setInterpolator(AccelerateInterpolator(1.6f))
                    .withEndAction { runBtn.visibility = View.GONE }
                    .start()
            }
        }
    }

    private fun animateModeToggle() {
        modeToggleIcon.animate().cancel()
        modeToggleIcon.scaleX = 0.65f
        modeToggleIcon.scaleY = 0.65f
        modeToggleIcon.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(240L)
            .setInterpolator(OvershootInterpolator(2.0f))
            .start()
    }

    private fun hideKeyboardForDrawer() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager ?: return
            val target = currentFocus ?: (if (::goalInput.isInitialized) goalInput else window.decorView)
            if (::goalInput.isInitialized && goalInput.hasFocus()) {
                goalInput.clearFocus()
            } else {
                target.clearFocus()
            }
            val token = target.windowToken ?: window.decorView.windowToken
            imm.hideSoftInputFromWindow(token, 0)
        } catch (_: Throwable) {}
    }

    private fun attachDrawerKeyboardHider() {
        if (!::drawerLayout.isInitialized) return
        drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            private var lastOffset = 0f

            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {
                if (lastOffset == 0f && slideOffset > 0f) {
                    hideKeyboardForDrawer()
                }
                lastOffset = slideOffset
            }

            override fun onDrawerOpened(drawerView: View) {
                if (::goalInput.isInitialized && goalInput.hasFocus()) {
                    hideKeyboardForDrawer()
                }
            }

            override fun onDrawerClosed(drawerView: View) {
                lastOffset = 0f
            }
        })
    }

    private fun updateModeUi() {
        if (isChatMode) {
            goalInput.hint = "Спроси Niobi о чём угодно..."
            chipsScrollRef.visibility = View.GONE
            controlBarRef.visibility = View.GONE
        } else {
            goalInput.hint = "Опиши задачу для смартфона..."
            chipsScrollRef.visibility = View.VISIBLE
            controlBarRef.visibility = if (isAgentActive) View.VISIBLE else View.GONE
        }
        val showPause = isChatStreaming || (!isChatMode && isAgentActive)
        if (showPause) {
            modeToggleIcon.setImageResource(R.drawable.ic_pause)
            modeToggleIcon.setColorFilter(pal.onErrorContainer)
            (modeToggleBtn.background as? GradientDrawable)?.setColor(pal.errorContainer)
            modeToggleBtn.contentDescription = if (isChatStreaming) "Остановить ответ" else "Пауза агента"
        } else if (isChatMode) {
            modeToggleIcon.setImageResource(R.drawable.ic_chat)
            modeToggleIcon.setColorFilter(pal.onPrimary)
            (modeToggleBtn.background as? GradientDrawable)?.setColor(pal.primary)
            modeToggleBtn.contentDescription = "Режим Агент / Чат"
        } else {
            modeToggleIcon.setImageResource(R.drawable.ic_agent_tie)
            modeToggleIcon.setColorFilter(pal.onSecondaryContainer)
            (modeToggleBtn.background as? GradientDrawable)?.setColor(pal.secondaryContainer)
            modeToggleBtn.contentDescription = "Режим Агент / Чат"
        }
        updateRunBtnAppearance()
    }

    private fun clearChatViews() {
        if (isFocusMenuOpen) dismissFocusOverlay(immediate = true)
        if (isSelectionMode) exitSelectionMode()
        chatContainer.removeAllViews()
        messageItems.clear()
    }

    private fun launchAgentGoal(
        goal: String,
        attachments: List<ChatAttachment> = emptyList(),
        reuseCard: LinearLayout? = null,
        reuseHooks: CardHooks? = null,
        appendUser: Boolean = true
    ) {
        if (AgentAccessibilityService.instance == null) {
            Toast.makeText(this, "Сначала включи Спец. возможности!", Toast.LENGTH_LONG).show()
            showPermissionsDialog()
            return
        }
        val effectiveGoal = goal.trim().ifEmpty {
            if (attachments.isNotEmpty()) "Проанализируй прикреплённые материалы и выполни задачу" else return
        }
        startOverlayIfPermitted()
        goalInput.setText("")
        if (hasPlaceholderCard) {
            clearChatViews()
            hasPlaceholderCard = false
        }
        activeTaskSessionId = activeSessionId
        val reusedHeader = reuseCard?.getChildAt(0) as? TextView
        val reusedBody = reuseCard?.getChildAt(1) as? TextView
        if (reuseCard != null && reusedHeader != null && reusedBody != null) {
            activeTaskReplaceLastReport = true
            reuseCard.findViewWithTag<View>("gen_attachments_box")?.let { reuseCard.removeView(it) }
            reuseHooks?.resetBody?.invoke()
            reusedHeader.text = "Niobi"
            reusedBody.text = ""
            activeLiveHeaderTv = reusedHeader
            activeLiveBodyTv = reusedBody
            activeLiveHooks = reuseHooks
            startTypewriter(reusedBody, showCursor = true)
        } else {
            activeTaskReplaceLastReport = false
            if (appendUser) {
                val savedUser = ChatHistoryStore.appendUserMessage(this, activeSessionId, goal.trim(), attachments)
                appendUserBubble(goal.trim(), attachments, messageId = savedUser.id, timestamp = savedUser.timestamp)
            }
            startLiveReportCard()
        }
        drawerController.refreshSessions(activeSessionId)
        val histMsgs = ChatHistoryStore.getSession(this, activeSessionId)?.messages.orEmpty()
            .let { list -> if (list.lastOrNull()?.let { it.role == "user" && it.body.trim() == goal.trim() } == true) list.dropLast(1) else list }
            .takeLast(6)
        if (histMsgs.isNotEmpty()) {
            val chatBlock = buildString {
                appendLine("[КОНТЕКСТ ПРЕДЫДУЩЕЙ ПЕРЕПИСКИ В ЧАТЕ NIOBI]")
                appendLine("Используй факты и договорённости из этой переписки, если задача ссылается на «это», «про деревья», «го так» и т.п. Не копируй слова согласия пользователя в текст сообщения собеседнику.")
                for (m in histMsgs) {
                    val who = if (m.role == "user") "Пользователь" else "Niobi"
                    appendLine("$who: ${m.body.take(450)}")
                }
            }.trim().take(2200)
            AssistContextHolder.setOverlayChatContext(chatBlock)
        }
        AgentAccessibilityService.instance?.startGoal(effectiveGoal, attachments = attachments)
    }

    private fun sendDirectChatMessage(
        prompt: String,
        attachments: List<ChatAttachment> = emptyList(),
        reuseCard: LinearLayout? = null,
        reuseHooks: CardHooks? = null,
        appendUser: Boolean = true
    ) {
        if (isChatStreaming) {
            Toast.makeText(this, "Дождись завершения текущего ответа", Toast.LENGTH_SHORT).show()
            return
        }
        val targetSessionId = activeSessionId
        val rawHistory = ChatHistoryStore.getSession(this, targetSessionId)?.messages?.toList().orEmpty()
        val reusedHeader = reuseCard?.getChildAt(0) as? TextView
        val reusedBody = reuseCard?.getChildAt(1) as? TextView
        val isReusing = reuseCard != null && reusedHeader != null && reusedBody != null
        val priorHistory = if (isReusing && rawHistory.lastOrNull()?.role != "user") {
            rawHistory.dropLast(1)
        } else {
            rawHistory
        }

        goalInput.setText("")
        if (hasPlaceholderCard) {
            clearChatViews()
            hasPlaceholderCard = false
        }

        val headerTv: TextView
        val bodyTv: TextView
        val cardHooks: CardHooks?
        val initialProvLabel = prefs.getActiveProviderDisplayLabel()
        if (isReusing) {
            reuseCard!!.findViewWithTag<View>("gen_attachments_box")?.let { reuseCard.removeView(it) }
            reuseHooks?.resetBody?.invoke()
            reusedHeader!!.text = initialProvLabel
            reusedBody!!.text = ""
            headerTv = reusedHeader
            bodyTv = reusedBody
            cardHooks = reuseHooks
        } else {
            if (appendUser) {
                val savedUser = ChatHistoryStore.appendUserMessage(this, targetSessionId, prompt, attachments)
                appendUserBubble(prompt, attachments, messageId = savedUser.id, timestamp = savedUser.timestamp)
                drawerController.refreshSessions(targetSessionId)
            }
            val created = createAgentCardViews(initialProvLabel, "", showCopyLogs = true, isDirectChat = true)
            headerTv = created.headerTv
            bodyTv = created.bodyTv
            cardHooks = created.hooks
        }

        val tw = startTypewriter(bodyTv, showCursor = true)
        isChatStreaming = true
        animateModeToggle()
        updateModeUi()

        var lastStreamSnapshot = ""
        activeChatJob = lifecycleScope.launch {
            try {
                val res = GeminiChatClient.streamReply(
                    context = this@MainActivity,
                    prefs = prefs,
                    history = priorHistory,
                    userPrompt = prompt,
                    attachments = attachments,
                    onDelta = { snapshot ->
                        lastStreamSnapshot = snapshot
                        if (activeSessionId == targetSessionId) {
                            tw.updateTarget(snapshot)
                        }
                    }
                )
                val cardTitle = if (res.isError) "Ошибка ${res.providerName}" else res.providerName
                val savedMsg = if (isReusing) {
                    ChatHistoryStore.replaceLastAgentReport(
                        context = this@MainActivity,
                        sessionId = targetSessionId,
                        header = cardTitle,
                        body = res.reply,
                        detailedLogs = res.detailedLogs,
                        attachments = res.generatedAttachments,
                        modelUsed = res.modelUsed,
                        latencyMs = res.latencyMs,
                        isFallback = res.isFallback,
                        searchQueries = res.searchQueries
                    )
                } else {
                    ChatHistoryStore.appendAgentReport(
                        context = this@MainActivity,
                        sessionId = targetSessionId,
                        header = cardTitle,
                        body = res.reply,
                        detailedLogs = res.detailedLogs,
                        attachments = res.generatedAttachments,
                        modelUsed = res.modelUsed,
                        latencyMs = res.latencyMs,
                        isFallback = res.isFallback,
                        searchQueries = res.searchQueries
                    )
                }
                val replyMeta = MessageMeta(
                    modelUsed = res.modelUsed,
                    latencyMs = res.latencyMs,
                    isFallback = res.isFallback,
                    searchQueries = res.searchQueries
                )
                if (activeSessionId == targetSessionId) {
                    headerTv.text = cardTitle
                    cardHooks?.freezeLogs?.invoke(res.detailedLogs)
                    cardHooks?.updateMeta?.invoke(replyMeta)
                    savedMsg?.let { cardHooks?.bindMessageId?.invoke(it.id) }
                    if (res.memoryApplied.isNotBlank()) {
                        Toast.makeText(this@MainActivity, "Память: ${res.memoryApplied}", Toast.LENGTH_SHORT).show()
                    }
                    tw.updateTarget(res.reply)
                    tw.finishAndAwait()
                    if (!tw.wasCanceled && activeSessionId == targetSessionId) {
                        cardHooks?.renderMarkdown?.invoke(res.reply)
                        scrollToBottomIfNearEnd()
                    }
                    if (res.generatedAttachments.isNotEmpty()) {
                        (bodyTv.parent as? LinearLayout)?.let { card ->
                            attachGeneratedAttachmentsToCard(card, res.generatedAttachments)
                        }
                        scrollToBottom()
                    }
                    if (res.suggestSwitchToAgent && !res.isError) {
                        (bodyTv.parent as? LinearLayout)?.let { card ->
                            attachModeSwitchBar(
                                card = card,
                                targetIsAgent = true,
                                promptToRun = res.suggestedAgentGoal.ifBlank { prompt },
                                attachmentsToPass = attachments,
                                cardHooks = cardHooks
                            )
                        }
                    }
                } else {
                    tw.cancel()
                }
                drawerController.refreshSessions(activeSessionId)
            } catch (_: kotlinx.coroutines.CancellationException) {
                tw.cancel()
                val partial = lastStreamSnapshot
                    .replace(CloudRevealController.BREATHE_MARK_STR, "")
                    .replace(CloudRevealController.DOTS_MARK_STR, "")
                    .trim()
                val isOnlyStatus = partial == "Ищу в интернете…" || partial == "•••"
                val hasRealPartial = partial.isNotEmpty() && !isOnlyStatus
                val stoppedBody = if (hasRealPartial) "$partial\n\n(остановлено)" else "(Генерация остановлена)"
                val liveLogs = GeminiChatClient.getLiveLogSnapshot()
                val savedStopped = if (isReusing) {
                    ChatHistoryStore.replaceLastAgentReport(
                        context = this@MainActivity,
                        sessionId = targetSessionId,
                        header = initialProvLabel,
                        body = stoppedBody,
                        detailedLogs = liveLogs
                    )
                } else {
                    ChatHistoryStore.appendAgentReport(
                        context = this@MainActivity,
                        sessionId = targetSessionId,
                        header = initialProvLabel,
                        body = stoppedBody,
                        detailedLogs = liveLogs
                    )
                }
                if (!isFinishing && !isDestroyed && activeSessionId == targetSessionId) {
                    if (hasRealPartial) {
                        cardHooks?.renderMarkdown?.invoke(stoppedBody)
                    } else {
                        bodyTv.text = stoppedBody
                    }
                    cardHooks?.freezeLogs?.invoke(liveLogs)
                    savedStopped?.let { cardHooks?.bindMessageId?.invoke(it.id) }
                    drawerController.refreshSessions(activeSessionId)
                }
            } finally {
                activeChatJob = null
                val wasStreaming = isChatStreaming
                isChatStreaming = false
                if (wasStreaming) animateModeToggle()
                updateModeUi()
            }
        }
    }

    private fun updateRunBtnAppearance() {
        if (!::runBtn.isInitialized) return
        (runBtn.background as? GradientDrawable)?.setColor(pal.primary)
        runBtnIcon?.setImageResource(R.drawable.ic_arrow_up)
        runBtnIcon?.setColorFilter(pal.onPrimary)
        runBtn.contentDescription = "Отправить"
        runBtn.alpha = 1f
        val canSend = !isChatStreaming && (!goalInput.text.isNullOrBlank() || pendingAttachments.isNotEmpty())
        updateSendButtonVisibility(canSend)
    }

    private fun detachHubStream(resetStreamingUi: Boolean = true) {
        attachedHubCollector?.cancel()
        attachedHubCollector = null
        attachedHubSessionId = null
        if (resetStreamingUi && activeChatJob == null && isChatStreaming) {
            activeTypewriter?.cancel()
            activeTypewriter = null
            isChatStreaming = false
            animateModeToggle()
            updateModeUi()
        }
    }

    private fun cancelLocalChatJobOnly() {
        val job = activeChatJob
        activeChatJob = null
        job?.cancel()
        detachHubStream(resetStreamingUi = false)
        if (job != null || isChatStreaming) {
            activeTypewriter?.cancel()
            activeTypewriter = null
            isChatStreaming = false
            animateModeToggle()
            updateModeUi()
        }
    }

    private fun attachHubStreamIfActive(sessionId: String) {
        if (sessionId.isBlank() || activeSessionId != sessionId) return
        if (attachedHubSessionId == sessionId && attachedHubCollector?.isActive == true) return
        val flow = ChatStreamHub.getStreamFlow(sessionId) ?: return
        val initial = flow.value
        if (initial.status != HubStreamStatus.RUNNING) {
            if (initial.status == HubStreamStatus.COMPLETED && initial.savedMessageId.isNotBlank()) {
                val alreadyShown = messageItems.any { it.getMessageId() == initial.savedMessageId }
                if (!alreadyShown) {
                    ChatHistoryStore.getSession(this, sessionId)?.let { renderSession(it) }
                }
            }
            return
        }
        if (activeChatJob?.isActive == true) return

        detachHubStream(resetStreamingUi = false)
        if (hasPlaceholderCard) {
            clearChatViews()
            hasPlaceholderCard = false
        }
        isChatMode = true
        val created = createAgentCardViews(
            initial.header.ifBlank { prefs.getActiveProviderDisplayLabel() },
            "",
            showCopyLogs = true,
            isDirectChat = true
        )
        val tw = startTypewriter(created.bodyTv, showCursor = true)
        if (initial.snapshot.isNotEmpty()) {
            tw.updateTarget(initial.snapshot)
        }
        attachedHubSessionId = sessionId
        isChatStreaming = true
        animateModeToggle()
        updateModeUi()

        attachedHubCollector = lifecycleScope.launch {
            try {
                val finalState = flow.first { state ->
                    if (state.status == HubStreamStatus.RUNNING) {
                        if (activeSessionId == sessionId) {
                            if (state.header.isNotBlank()) created.headerTv.text = state.header
                            if (state.snapshot.isNotEmpty()) tw.updateTarget(state.snapshot)
                        }
                        false
                    } else {
                        true
                    }
                }
                when (finalState.status) {
                    HubStreamStatus.COMPLETED -> {
                        val res = finalState.result
                        if (res != null && activeSessionId == sessionId) {
                            val cardTitle = if (res.isError) "Ошибка ${res.providerName}" else res.providerName
                            created.headerTv.text = cardTitle
                            created.hooks.freezeLogs(res.detailedLogs)
                            created.hooks.updateMeta(
                                MessageMeta(
                                    modelUsed = res.modelUsed,
                                    latencyMs = res.latencyMs,
                                    isFallback = res.isFallback,
                                    searchQueries = res.searchQueries
                                )
                            )
                            if (finalState.savedMessageId.isNotBlank()) {
                                created.hooks.bindMessageId(finalState.savedMessageId)
                            }
                            if (res.memoryApplied.isNotBlank()) {
                                Toast.makeText(this@MainActivity, "Память: ${res.memoryApplied}", Toast.LENGTH_SHORT).show()
                            }
                            tw.updateTarget(finalState.snapshot)
                            tw.finishAndAwait()
                            if (!tw.wasCanceled && activeSessionId == sessionId) {
                                created.hooks.renderMarkdown(finalState.snapshot)
                                scrollToBottomIfNearEnd()
                                if (res.generatedAttachments.isNotEmpty()) {
                                    (created.bodyTv.parent as? LinearLayout)?.let { card ->
                                        attachGeneratedAttachmentsToCard(card, res.generatedAttachments)
                                    }
                                    scrollToBottom()
                                }
                                if (res.suggestSwitchToAgent && !res.isError) {
                                    (created.bodyTv.parent as? LinearLayout)?.let { card ->
                                        attachModeSwitchBar(
                                            card = card,
                                            targetIsAgent = true,
                                            promptToRun = res.suggestedAgentGoal.ifBlank { finalState.userDisplayPrompt },
                                            attachmentsToPass = finalState.attachments,
                                            cardHooks = created.hooks
                                        )
                                    }
                                }
                            }
                        } else {
                            tw.cancel()
                        }
                        drawerController.refreshSessions(activeSessionId)
                    }
                    HubStreamStatus.CANCELED -> {
                        tw.cancel()
                        if (activeSessionId == sessionId && finalState.snapshot.isNotBlank()) {
                            val hasRealPartial = finalState.snapshot != "(Генерация остановлена)"
                            if (hasRealPartial) {
                                created.hooks.renderMarkdown(finalState.snapshot)
                            } else {
                                created.bodyTv.text = finalState.snapshot
                            }
                            created.hooks.freezeLogs(finalState.detailedLogs)
                            if (finalState.savedMessageId.isNotBlank()) {
                                created.hooks.bindMessageId(finalState.savedMessageId)
                            }
                            drawerController.refreshSessions(activeSessionId)
                        }
                    }
                    HubStreamStatus.FAILED -> {
                        tw.cancel()
                        if (activeSessionId == sessionId) {
                            created.headerTv.text = "Ошибка"
                            created.bodyTv.text = finalState.snapshot.ifBlank { "Не удалось получить ответ" }
                            created.hooks.freezeLogs(finalState.detailedLogs)
                            if (finalState.savedMessageId.isNotBlank()) {
                                created.hooks.bindMessageId(finalState.savedMessageId)
                            }
                            drawerController.refreshSessions(activeSessionId)
                        }
                    }
                    HubStreamStatus.RUNNING -> Unit
                }
            } finally {
                if (attachedHubSessionId == sessionId) {
                    attachedHubSessionId = null
                    attachedHubCollector = null
                    val wasStreaming = isChatStreaming
                    isChatStreaming = false
                    if (wasStreaming && !isFinishing && !isDestroyed) {
                        animateModeToggle()
                        updateModeUi()
                    }
                }
            }
        }
    }

    private fun cancelActiveChatStream() {
        val hubSid = attachedHubSessionId
        if (hubSid != null) {
            ChatStreamHub.cancel(hubSid, savePartial = true)
            activeTypewriter?.cancel()
            activeTypewriter = null
            isChatStreaming = false
            animateModeToggle()
            updateModeUi()
            return
        }
        val job = activeChatJob
        activeChatJob = null
        if (job != null || isChatStreaming) {
            job?.cancel()
            GeminiChatClient.cancelActiveChatRequests()
            activeTypewriter?.cancel()
            activeTypewriter = null
            isChatStreaming = false
            animateModeToggle()
            updateModeUi()
        }
    }

    private fun formatActiveModelLabel(withArrow: Boolean): String {
        val prov = prefs.activeProvider
        val provLabel = prefs.getActiveProviderDisplayLabel()
        val model = prefs.getProviderModel(prov)
        val core = if (prefs.modelSelectionMode == "auto") "$provLabel • Авто" else "$provLabel • $model"
        return if (withArrow) "$core ▾" else core
    }

    private fun loadThumbAsync(iv: ImageView, localPath: String, maxSizePx: Int, fallbackBg: Int? = null) {
        iv.tag = localPath
        iv.setImageDrawable(null)
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                AttachmentManager.loadThumbnail(localPath, maxSizePx)
            }
            if (iv.tag == localPath && !isFinishing && !isDestroyed) {
                if (bmp != null) {
                    iv.setImageBitmap(bmp)
                } else if (fallbackBg != null) {
                    iv.setBackgroundColor(fallbackBg)
                }
            }
        }
    }

    private fun startTypewriter(bodyTv: TextView, showCursor: Boolean): CloudRevealController {
        activeTypewriter?.cancel()
        autoScrollPausedByUser = false
        attachSmartAutoScrollListener()
        val controller = CloudRevealController(
            scope = lifecycleScope,
            bodyTv = bodyTv,
            baseTextColor = pal.onSurface,
            cloudTintColor = pal.primary,
            density = resources.displayMetrics.density,
            waitingIndicator = showCursor,
            onContentGrew = {
                scrollToBottomIfNearEnd()
                topBlurView.invalidateThrottled()
                bottomBlurView.invalidateThrottled()
            }
        ).start()
        activeTypewriter = controller
        return controller
    }

    private fun isPointInsideView(view: View, rawX: Float, rawY: Float): Boolean {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val x = rawX.toInt()
        val y = rawY.toInt()
        return x >= loc[0] && x <= loc[0] + view.width && y >= loc[1] && y <= loc[1] + view.height
    }

    private fun isPointInHorizontallyScrollableView(view: View, rawX: Float, rawY: Float): Boolean {
        if (view.visibility != View.VISIBLE || !isPointInsideView(view, rawX, rawY)) return false
        if (view is HorizontalScrollView && (view.canScrollHorizontally(-1) || view.canScrollHorizontally(1))) {
            return true
        }
        if (view is android.view.ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                if (isPointInHorizontallyScrollableView(view.getChildAt(i), rawX, rawY)) return true
            }
        }
        return false
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (::drawerLayout.isInitialized &&
            !drawerLayout.isDrawerOpen(GravityCompat.START) &&
            !isFocusMenuOpen &&
            !isSelectionMode
        ) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val inBottom = ::bottomOverlay.isInitialized && isPointInsideView(bottomOverlay, ev.rawX, ev.rawY)
                    val hasSelection = (currentFocus as? TextView)?.hasSelection() == true
                    val inHScroll = isPointInHorizontallyScrollableView(drawerLayout, ev.rawX, ev.rawY)
                    swipeTracking = !inBottom && !hasSelection && !inHScroll
                    swipeStartX = ev.rawX
                    swipeStartY = ev.rawY
                }
                MotionEvent.ACTION_POINTER_DOWN -> swipeTracking = false
                MotionEvent.ACTION_MOVE -> {
                    if (swipeTracking) {
                        val dx = ev.rawX - swipeStartX
                        val dy = ev.rawY - swipeStartY
                        val hasSelection = (currentFocus as? TextView)?.hasSelection() == true
                        val isLongHold = (ev.eventTime - ev.downTime) > 300L
                        if (hasSelection || isLongHold || kotlin.math.abs(dy) > dp(24) || dx < -dp(20)) {
                            swipeTracking = false
                        } else if (dx > dp(44) && dx > kotlin.math.abs(dy) * 1.5f) {
                            swipeTracking = false
                            val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                            super.dispatchTouchEvent(cancel)
                            cancel.recycle()
                            drawerLayout.openDrawer(GravityCompat.START)
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> swipeTracking = false
            }
        } else {
            swipeTracking = false
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
        val openSid = intent.getStringExtra(EXTRA_OPEN_SESSION_ID)
        if (!openSid.isNullOrBlank()) {
            intent.removeExtra(EXTRA_OPEN_SESSION_ID)
            window.decorView.post {
                isChatMode = true
                updateModeUi()
                if (openSid == activeSessionId) {
                    val cur = ChatHistoryStore.getSession(this, openSid)
                    if (cur != null && !isChatStreaming) {
                        renderSession(cur)
                    }
                    attachHubStreamIfActive(openSid)
                    drawerController.refreshSessions(activeSessionId)
                } else {
                    selectSession(openSid)
                }
            }
        }
        if (intent.getBooleanExtra(EXTRA_LAUNCH_VOICE, false)) {
            intent.removeExtra(EXTRA_LAUNCH_VOICE)
            window.decorView.post { launchVoiceDictation() }
        }
    }

    private fun refreshModelSubtitle() {
        if (::subtitleTv.isInitialized) subtitleTv.text = formatActiveModelLabel(withArrow = true)
        if (::drawerController.isInitialized) drawerController.updateModelSubtitle(formatActiveModelLabel(withArrow = false))
    }

    override fun onDestroy() {
        focusBlurAnimator?.cancel()
        focusBlurAnimator = null
        activeTypewriter?.cancel()
        cancelActiveChatStream()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refreshModelSubtitle()
        val latestSid = prefs.lastSessionId
        if (latestSid.isNotBlank() && latestSid != activeSessionId && !isChatStreaming && activeLiveBodyTv == null) {
            ChatHistoryStore.getSession(this, latestSid)?.let { sess ->
                activeSessionId = sess.id
                renderSession(sess)
            }
        }
        if (activeLiveBodyTv == null && activeSessionId.isNotBlank()) {
            attachHubStreamIfActive(activeSessionId)
        }
        if (::drawerController.isInitialized) {
            drawerController.refreshSessions(activeSessionId)
        }
    }

    private fun startNewSession() {
        cancelLocalChatJobOnly()
        activeTypewriter?.cancel()
        activeLiveHeaderTv = null
        activeLiveBodyTv = null
        activeLiveHooks = null
        val fresh = ChatHistoryStore.createNewSession(this)
        activeSessionId = fresh.id
        prefs.lastSessionId = activeSessionId
        renderSession(fresh)
        drawerController.refreshSessions(activeSessionId)
    }

    private fun selectSession(sessionId: String) {
        if (sessionId == activeSessionId) {
            attachHubStreamIfActive(sessionId)
            return
        }
        val target = ChatHistoryStore.getSession(this, sessionId) ?: return
        cancelLocalChatJobOnly()
        activeTypewriter?.cancel()
        activeLiveHeaderTv = null
        activeLiveBodyTv = null
        activeLiveHooks = null
        activeSessionId = target.id
        prefs.lastSessionId = activeSessionId
        renderSession(target)
        attachHubStreamIfActive(target.id)
        drawerController.refreshSessions(activeSessionId)
    }

    private fun performDeleteSession(sessionId: String) {
        ChatStreamHub.cancel(sessionId, savePartial = false)
        ChatHistoryStore.deleteSession(this, sessionId)
        if (sessionId == activeSessionId) {
            cancelLocalChatJobOnly()
            activeTypewriter?.cancel()
            activeLiveHeaderTv = null
            activeLiveBodyTv = null
            activeLiveHooks = null
            val next = ChatHistoryStore.getOrCreateActiveSession(this, "")
            activeSessionId = next.id
            prefs.lastSessionId = activeSessionId
            renderSession(next)
        }
        drawerController.refreshSessions(activeSessionId)
    }

    private fun renderSession(session: ChatSession) {
        clearChatViews()
        hasPlaceholderCard = false
        if (session.messages.isEmpty()) {
            hasPlaceholderCard = true
            if (!prefs.isSystemScanned) {
                val (_, bodyTv, _) = createAgentCardViews("Первичное сканирование системы...", "Собираю список приложений и параметры экрана...", false)
                lifecycleScope.launch {
                    val scanReport = withContext(Dispatchers.IO) { SystemScanner.scanAndSave(this@MainActivity, prefs) }
                    if (!isFinishing && !isDestroyed && hasPlaceholderCard) {
                        bodyTv.text = scanReport
                        (bodyTv.parent as? LinearLayout)?.let { card ->
                            (card.getChildAt(0) as? TextView)?.text = "Первичное сканирование системы завершено"
                        }
                    }
                }
            } else {
                appendAgentCard(
                    "Готов к работе",
                    "Переключай режим иконкой слева внизу: значок с галстуком — Агент (управляет смартфоном), иконка диалога — прямой Чат с ИИ. Нажми на любое сообщение для действий или удерживай для выбора нескольких."
                )
            }
            return
        }
        session.messages.forEach { msg ->
            if (msg.role == "user") {
                appendUserBubble(
                    text = msg.body,
                    attachments = msg.attachments,
                    animate = false,
                    messageId = msg.id,
                    timestamp = msg.timestamp
                )
            } else {
                appendAgentCard(
                    header = msg.header.ifBlank { "Отчёт о выполнении" },
                    body = msg.body,
                    showCopyLogs = msg.detailedLogs.isNotBlank(),
                    frozenLogs = msg.detailedLogs,
                    animate = false,
                    attachments = msg.attachments,
                    messageId = msg.id,
                    timestamp = msg.timestamp,
                    initialMeta = MessageMeta(
                        modelUsed = msg.modelUsed,
                        latencyMs = msg.latencyMs,
                        isFallback = msg.isFallback,
                        searchQueries = msg.searchQueries,
                        stepsCount = msg.stepsCount
                    )
                )
            }
        }
    }

    private fun launchVoiceDictation() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Niobi: продиктуй текст...")
        }
        try {
            speechLauncher.launch(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Голосовой ввод недоступен на устройстве", Toast.LENGTH_SHORT).show()
        }
    }

    private fun appendDictatedText(spoken: String) {
        val existing = goalInput.text?.toString() ?: ""
        if (existing.isBlank()) {
            goalInput.setText(spoken)
            goalInput.setSelection(spoken.length)
        } else {
            val s1 = goalInput.selectionStart.coerceIn(0, existing.length)
            val s2 = goalInput.selectionEnd.coerceIn(0, existing.length)
            val start = minOf(s1, s2)
            val end = maxOf(s1, s2)
            val before = existing.substring(0, start)
            val after = existing.substring(end)
            val lead = if (before.isNotEmpty() && !before.last().isWhitespace()) " " else ""
            val trail = if (after.isNotEmpty() && !after.first().isWhitespace()) " " else ""
            val inserted = lead + spoken + trail
            val updated = before + inserted + after
            goalInput.setText(updated)
            goalInput.setSelection((before + inserted).length.coerceAtMost(updated.length))
        }
        goalInput.requestFocus()
    }

    private fun createIconCircleButton(iconRes: Int, bgColor: Int, tintColor: Int, sizeDp: Int, iconSizeDp: Int): LinearLayout {
        val btn = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(bgColor)
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            applySpringTouch(this)
        }
        btn.addView(ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(tintColor)
            layoutParams = LinearLayout.LayoutParams(dp(iconSizeDp), dp(iconSizeDp))
        })
        return btn
    }

    private fun createPillButton(label: String, bgColor: Int, fgColor: Int): TextView {
        return TextView(this).apply {
            text = label
            textSize = 13f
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

    private fun createSelectionCheckbox(): ImageView {
        return ImageView(this).apply {
            visibility = if (isSelectionMode) View.VISIBLE else View.GONE
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                marginEnd = dp(10)
            }
            styleCheckbox(this, selected = false)
        }
    }

    private fun styleCheckbox(iv: ImageView, selected: Boolean) {
        if (selected) {
            iv.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.primary)
            }
            iv.setImageResource(R.drawable.ic_check)
            iv.setColorFilter(pal.onPrimary)
        } else {
            iv.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(2), Color.argb(145, Color.red(pal.onSurfaceVariant), Color.green(pal.onSurfaceVariant), Color.blue(pal.onSurfaceVariant)))
            }
            iv.setImageDrawable(null)
        }
    }

    private fun bindMessageInteractions(ref: MessageItemRef) {
        val handleTap = {
            if (isSelectionMode) {
                toggleItemSelection(ref)
            } else {
                showFocusMenu(ref)
            }
        }
        val handleLongPress: () -> Boolean = {
            ref.bubbleView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (!isSelectionMode) {
                enterSelectionMode(ref)
            } else {
                toggleItemSelection(ref)
            }
            true
        }
        ref.bubbleView.setOnClickListener { handleTap() }
        ref.bubbleView.setOnLongClickListener { handleLongPress() }
        ref.checkBoxView.setOnClickListener { if (isSelectionMode) toggleItemSelection(ref) }
        ref.rowView.setOnClickListener { if (isSelectionMode) toggleItemSelection(ref) }
        ref.rowView.setOnLongClickListener { handleLongPress() }
    }

    private fun enterSelectionMode(initialItem: MessageItemRef) {
        if (isFocusMenuOpen) dismissFocusOverlay(immediate = true)
        isSelectionMode = true
        selectedMessageIds.clear()
        selectedMessageIds.add(initialItem.id)

        normalTopBar.visibility = View.GONE
        selectionTopBar.visibility = View.VISIBLE
        selectionTopBar.alpha = 0f
        selectionTopBar.translationY = -dp(12).toFloat()
        selectionTopBar.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(230L)
            .setInterpolator(DecelerateInterpolator(2.0f))
            .start()

        messageItems.forEach { item ->
            val sel = item.id in selectedMessageIds
            styleCheckbox(item.checkBoxView, sel)
            item.checkBoxView.visibility = View.VISIBLE
            item.checkBoxView.scaleX = 0.5f
            item.checkBoxView.scaleY = 0.5f
            item.checkBoxView.alpha = 0f
            item.checkBoxView.animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(200L)
                .setInterpolator(OvershootInterpolator(1.6f))
                .start()
            item.rowView.setBackgroundColor(
                if (sel) Color.argb(38, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary))
                else Color.TRANSPARENT
            )
        }
        updateSelectionHeader()
    }

    private fun toggleItemSelection(item: MessageItemRef) {
        if (item.id in selectedMessageIds) {
            selectedMessageIds.remove(item.id)
        } else {
            selectedMessageIds.add(item.id)
        }
        if (selectedMessageIds.isEmpty()) {
            exitSelectionMode()
            return
        }
        val sel = item.id in selectedMessageIds
        styleCheckbox(item.checkBoxView, sel)
        item.checkBoxView.animate().cancel()
        item.checkBoxView.scaleX = 0.75f
        item.checkBoxView.scaleY = 0.75f
        item.checkBoxView.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .setInterpolator(OvershootInterpolator(2.0f))
            .start()
        item.rowView.setBackgroundColor(
            if (sel) Color.argb(38, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary))
            else Color.TRANSPARENT
        )
        updateSelectionHeader()
    }

    private fun updateSelectionHeader() {
        selectionCountTv.text = "выбрано ${selectedMessageIds.size}"
    }

    private fun exitSelectionMode() {
        isSelectionMode = false
        selectedMessageIds.clear()
        selectionTopBar.animate().cancel()
        selectionTopBar.animate()
            .alpha(0f)
            .translationY(-dp(10).toFloat())
            .setDuration(150L)
            .setInterpolator(DecelerateInterpolator(1.8f))
            .withEndAction {
                selectionTopBar.visibility = View.GONE
                selectionTopBar.alpha = 1f
                selectionTopBar.translationY = 0f
            }
            .start()
        normalTopBar.animate().cancel()
        normalTopBar.visibility = View.VISIBLE
        normalTopBar.alpha = 0f
        normalTopBar.animate()
            .alpha(1f)
            .setDuration(200L)
            .setInterpolator(DecelerateInterpolator(1.8f))
            .start()
        messageItems.forEach { item ->
            item.rowView.setBackgroundColor(Color.TRANSPARENT)
            val cb = item.checkBoxView
            if (cb.visibility == View.VISIBLE) {
                cb.animate().cancel()
                cb.animate()
                    .scaleX(0.5f)
                    .scaleY(0.5f)
                    .alpha(0f)
                    .setDuration(150L)
                    .setInterpolator(DecelerateInterpolator(1.8f))
                    .withEndAction {
                        cb.visibility = View.GONE
                        cb.scaleX = 1f
                        cb.scaleY = 1f
                        cb.alpha = 1f
                    }
                    .start()
            }
        }
    }

    private fun copySelectedMessagesText() {
        val picked = messageItems.filter { it.id in selectedMessageIds }
        val combined = if (picked.size == 1) {
            picked.first().getBody().trim().takeIf { it.isNotEmpty() && it != "•••" }.orEmpty()
        } else {
            picked.mapNotNull { item ->
                val body = item.getBody().trim()
                if (body.isEmpty() || body == "•••") null
                else if (item.isUser) "Вы: $body" else "${item.getHeader()}: $body"
            }.joinToString("\n\n")
        }
        if (combined.isBlank()) {
            Toast.makeText(this, "Нет текста для копирования", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Niobi Messages", combined))
        Toast.makeText(this, "Скопировано сообщений: ${picked.size}", Toast.LENGTH_SHORT).show()
        exitSelectionMode()
    }

    private fun exportSelectedMessagesLogs() {
        val picked = messageItems.filter { it.id in selectedMessageIds }
        val parts = mutableListOf<String>()
        var runNum = 0
        for (item in picked) {
            if (item.hasLogs) {
                val logs = item.getLogs().trim()
                if (logs.isNotEmpty()) {
                    runNum++
                    parts.add("================ ЗАПУСК #$runNum (${item.getHeader()}) ================\n$logs")
                }
            } else if (item.isUser) {
                val prompt = item.getBody().trim()
                if (prompt.isNotEmpty()) {
                    parts.add("--- ЗАПРОС ПОЛЬЗОВАТЕЛЯ ---\n$prompt")
                }
            }
        }
        if (parts.isEmpty()) {
            Toast.makeText(this, "У выбранных сообщений нет логов", Toast.LENGTH_SHORT).show()
            return
        }
        copyOrExportLogs(parts.joinToString("\n\n"))
        exitSelectionMode()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        currentFocus?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    @SuppressLint("NewApi")
    private fun showFocusMenu(item: MessageItemRef) {
        if (isFocusMenuOpen) return
        hideKeyboard()
        isFocusMenuOpen = true

        // Сбрасываем возможный масштаб от applySpringTouch до замера координат
        item.bubbleView.animate().cancel()
        item.bubbleView.scaleX = 1f
        item.bubbleView.scaleY = 1f

        // Плавный блюр всего интерфейса на Android 12+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            focusBlurAnimator?.cancel()
            val maxR = dp(18).toFloat()
            focusBlurAnimator = android.animation.ValueAnimator.ofFloat(0.5f, maxR).apply {
                duration = 210L
                interpolator = DecelerateInterpolator(1.8f)
                addUpdateListener { va ->
                    val r = va.animatedValue as Float
                    currentFocusBlurRadius = r
                    mainLayer.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP))
                }
                start()
            }
        }

        val rootLoc = IntArray(2)
        val bubbleLoc = IntArray(2)
        contentRoot.getLocationInWindow(rootLoc)
        item.bubbleView.getLocationInWindow(bubbleLoc)
        val origX = bubbleLoc[0] - rootLoc[0]
        val origY = bubbleLoc[1] - rootLoc[1]
        val origW = item.bubbleView.width.coerceAtLeast(dp(64))
        val origH = item.bubbleView.height.coerceAtLeast(dp(40))

        focusOverlay.removeAllViews()
        focusOverlay.clipChildren = false
        focusOverlay.clipToPadding = false
        focusOverlay.visibility = View.VISIBLE

        val scrim = View(this).apply {
            setBackgroundColor(Color.argb(120, 0, 0, 0))
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { dismissFocusOverlay() }
        }
        focusOverlay.addView(scrim)
        scrim.animate()
            .alpha(1f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator(1.8f))
            .start()

        // Чёткая копия сообщения поверх блюра с включённым выделением текста
        val maxPreviewH = (contentRoot.height * 0.44f).toInt().coerceAtLeast(dp(140))
        val previewBubble: View = if (item.isUser) {
            TextView(this).apply {
                text = item.getBody()
                textSize = 15f
                setTextColor(pal.onPrimary)
                setTextIsSelectable(true)
                highlightColor = Color.argb(95, Color.red(pal.onPrimary), Color.green(pal.onPrimary), Color.blue(pal.onPrimary))
                setPadding(dp(18), dp(13), dp(18), dp(13))
                background = GradientDrawable().apply {
                    setColor(pal.primary)
                    cornerRadii = floatArrayOf(
                        dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(),
                        dp(6).toFloat(), dp(6).toFloat(), dp(24).toFloat(), dp(24).toFloat()
                    )
                }
                layoutParams = FrameLayout.LayoutParams(origW, FrameLayout.LayoutParams.WRAP_CONTENT)
            }
        } else {
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(13), dp(16), dp(13))
                background = GradientDrawable().apply {
                    setColor(pal.surfaceContainer)
                    cornerRadii = floatArrayOf(
                        dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(),
                        dp(24).toFloat(), dp(24).toFloat(), dp(6).toFloat(), dp(6).toFloat()
                    )
                    setStroke(dp(1), pal.outlineVariant)
                }
                layoutParams = FrameLayout.LayoutParams(origW, FrameLayout.LayoutParams.WRAP_CONTENT)
                addView(TextView(this@MainActivity).apply {
                    text = item.getHeader()
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(pal.primary)
                    setPadding(0, 0, 0, dp(5))
                })
                val previewRaw = item.getBody()
                if (MarkdownRenderer.hasRichBlocks(previewRaw)) {
                    val mdBox = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    }
                    MarkdownRenderer.renderInto(this@MainActivity, mdBox, previewRaw, pal, isSelectable = true)
                    addView(mdBox)
                } else {
                    addView(TextView(this@MainActivity).apply {
                        text = MarkdownRenderer.formatTextOnly(previewRaw, pal)
                        textSize = 14.5f
                        setLineSpacing(dp(2).toFloat(), 1.05f)
                        setTextColor(pal.onSurface)
                        setTextIsSelectable(true)
                        highlightColor = Color.argb(110, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary))
                        MarkdownRenderer.attachLinkHandler(this, isSelectable = true)
                    })
                }
            }
        }

        previewBubble.measure(
            View.MeasureSpec.makeMeasureSpec(origW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val actualBubbleH = previewBubble.measuredHeight.coerceAtLeast(origH)
        val needsScroll = actualBubbleH > maxPreviewH
        val previewH = if (needsScroll) maxPreviewH else actualBubbleH

        val previewHolder = FrameLayout(this).apply {
            elevation = dp(10).toFloat()
            clipChildren = false
            clipToPadding = false
            if (needsScroll) {
                val previewScroll = ScrollView(this@MainActivity).apply {
                    isVerticalScrollBarEnabled = false
                    overScrollMode = View.OVER_SCROLL_NEVER
                    addView(previewBubble, FrameLayout.LayoutParams(origW, FrameLayout.LayoutParams.WRAP_CONTENT))
                }
                addView(previewScroll, FrameLayout.LayoutParams(origW, previewH))
            } else {
                addView(previewBubble, FrameLayout.LayoutParams(origW, FrameLayout.LayoutParams.WRAP_CONTENT))
            }
        }

        // Компактное меню действий (Focus-меню 2.0)
        val menuCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            elevation = dp(14).toFloat()
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }

        val maxMenuW = minOf(contentRoot.width - dp(32), dp(312))
        val effectiveMeta = if (!item.isUser) resolveEffectiveMeta(item) else MessageMeta()
        val bodyNow = item.getBody().trim()
        val clockStr = formatClock(item.timestamp)
        val textStatsStr = formatTextStats(bodyNow)
        val rawLogsNow = if (item.hasLogs) item.getLogs() else ""
        val isImportedGemini = !item.isUser && rawLogsNow.contains("[IMPORT]")

        // Информационная шапка карточки с моделью, скоростью и статистикой
        val metaLinesAdded = run {
            val metaBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = GradientDrawable().apply {
                    setColor(pal.surfaceContainer)
                    cornerRadius = dp(14).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }
            }
            var hasAny = false

            if (!item.isUser) {
                if (effectiveMeta.modelUsed.isNotBlank()) {
                    hasAny = true
                    val modelRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    modelRow.addView(TextView(this).apply {
                        text = "Модель: ${effectiveMeta.modelUsed}"
                        textSize = 12f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(pal.primary)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        maxWidth = maxMenuW - dp(if (effectiveMeta.isFallback) 108 else 40)
                    })
                    if (effectiveMeta.isFallback) {
                        modelRow.addView(TextView(this).apply {
                            text = "фоллбэк"
                            textSize = 10f
                            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            setTextColor(Color.parseColor("#4D3400"))
                            setPadding(dp(7), dp(2), dp(7), dp(2))
                            background = GradientDrawable().apply {
                                setColor(Color.parseColor("#FFE4A3"))
                                cornerRadius = dp(8).toFloat()
                            }
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { marginStart = dp(6) }
                        })
                    }
                    metaBox.addView(modelRow)
                } else if (isImportedGemini) {
                    hasAny = true
                    metaBox.addView(TextView(this).apply {
                        text = "Импортировано из Gemini"
                        textSize = 12f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(pal.primary)
                    })
                }

                val subParts = mutableListOf<String>()
                if (clockStr.isNotEmpty()) subParts.add(clockStr)
                val durStr = formatDurationShort(effectiveMeta.latencyMs)
                if (durStr.isNotEmpty()) subParts.add(durStr)
                if (effectiveMeta.stepsCount > 0) subParts.add("Шагов: ${effectiveMeta.stepsCount}")
                if (textStatsStr.isNotEmpty()) subParts.add(textStatsStr)

                if (subParts.isNotEmpty()) {
                    hasAny = true
                    metaBox.addView(TextView(this).apply {
                        text = subParts.joinToString(" • ")
                        textSize = 11.5f
                        setTextColor(pal.onSurfaceVariant)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        if (metaBox.childCount > 0) setPadding(0, dp(3), 0, 0)
                    })
                }

                if (effectiveMeta.searchQueries.isNotEmpty()) {
                    hasAny = true
                    metaBox.addView(TextView(this).apply {
                        text = "Поиск Google: ${effectiveMeta.searchQueries.joinToString(", ")}"
                        textSize = 11.5f
                        setTextColor(pal.onSecondaryContainer)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(3), 0, 0)
                    })
                }
            } else {
                val uParts = mutableListOf<String>()
                if (clockStr.isNotEmpty()) uParts.add(clockStr)
                if (textStatsStr.isNotEmpty()) uParts.add(textStatsStr)
                if (item.attachments.isNotEmpty()) uParts.add("влож.: ${item.attachments.size}")
                if (uParts.isNotEmpty()) {
                    hasAny = true
                    metaBox.addView(TextView(this).apply {
                        text = uParts.joinToString(" • ")
                        textSize = 11.5f
                        setTextColor(pal.onSurfaceVariant)
                    })
                }
            }

            if (hasAny) menuCard.addView(metaBox)
            hasAny
        }

        fun addMenuItem(
            iconRes: Int,
            label: String,
            tintColor: Int = pal.onSurface,
            immediateDismiss: Boolean = false,
            onClick: () -> Unit
        ) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(18), dp(11))
                background = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    cornerRadius = dp(14).toFloat()
                }
                applySpringTouch(this)
                addView(ImageView(this@MainActivity).apply {
                    setImageResource(iconRes)
                    setColorFilter(tintColor)
                    layoutParams = LinearLayout.LayoutParams(dp(19), dp(19)).apply { marginEnd = dp(12) }
                })
                addView(TextView(this@MainActivity).apply {
                    text = label
                    textSize = 14.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(tintColor)
                })
                setOnClickListener {
                    dismissFocusOverlay(immediate = immediateDismiss)
                    onClick()
                }
            }
            menuCard.addView(row)
        }

        val msgId = item.getMessageId()
        val canModify = msgId.isNotBlank() && !hasPlaceholderCard && !isChatStreaming && !isAgentActive

        if (item.isUser) {
            addMenuItem(R.drawable.ic_copy, "Скопировать текст") {
                val txt = item.getBody().trim()
                if (txt.isNotEmpty()) {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Niobi Prompt", txt))
                    Toast.makeText(this, "Запрос скопирован", Toast.LENGTH_SHORT).show()
                }
            }
            if (canModify) {
                addMenuItem(R.drawable.ic_edit, "Редактировать и отправить", immediateDismiss = true) {
                    showEditUserMessageDialog(item)
                }
                addMenuItem(R.drawable.ic_delete, "Удалить сообщение", tintColor = pal.onErrorContainer, immediateDismiss = true) {
                    deleteSingleMessage(item)
                }
            }
        } else {
            addMenuItem(R.drawable.ic_copy, "Скопировать ответ") {
                val txt = item.getBody().trim()
                if (txt.isEmpty() || txt == "•••") {
                    Toast.makeText(this, "Ответ ещё не готов", Toast.LENGTH_SHORT).show()
                } else {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Niobi Reply", txt))
                    Toast.makeText(this, "Ответ скопирован", Toast.LENGTH_SHORT).show()
                }
            }
            val canRegenerate = canModify && run {
                val sess = ChatHistoryStore.getSession(this, activeSessionId)
                val idx = sess?.messages?.indexOfFirst { it.id == msgId } ?: -1
                idx > 0 && sess!!.messages.subList(0, idx).any { it.role == "user" }
            }
            if (canRegenerate) {
                addMenuItem(R.drawable.ic_undo, "Перегенерировать", immediateDismiss = true) {
                    regenerateAssistantMessage(item)
                }
            }
            if (item.hasLogs) {
                addMenuItem(R.drawable.ic_logs, "Скопировать логи") {
                    copyOrExportLogs(item.getLogs())
                }
            }
            if (canModify) {
                addMenuItem(R.drawable.ic_delete, "Удалить сообщение", tintColor = pal.onErrorContainer, immediateDismiss = true) {
                    deleteSingleMessage(item)
                }
            }
        }

        menuCard.measure(
            View.MeasureSpec.makeMeasureSpec(maxMenuW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(contentRoot.height, View.MeasureSpec.AT_MOST)
        )
        val menuW = menuCard.measuredWidth.coerceAtLeast(dp(210))
        val menuH = menuCard.measuredHeight
        val gap = dp(10)
        val safeTop = dp(20)
        val safeBottom = contentRoot.height - dp(20)

        var targetBubbleY = origY.coerceAtLeast(safeTop)
        if (targetBubbleY + previewH + gap + menuH > safeBottom) {
            targetBubbleY = (safeBottom - previewH - gap - menuH).coerceAtLeast(safeTop)
        }
        val menuY = (targetBubbleY + previewH + gap).coerceAtMost(safeBottom - menuH)
        val menuX = if (item.isUser) {
            (origX + origW - menuW).coerceIn(dp(16), contentRoot.width - menuW - dp(16))
        } else {
            origX.coerceIn(dp(16), contentRoot.width - menuW - dp(16))
        }

        previewHolder.layoutParams = FrameLayout.LayoutParams(
            origW,
            if (needsScroll) previewH else ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            leftMargin = origX
            topMargin = targetBubbleY
        }
        menuCard.layoutParams = FrameLayout.LayoutParams(menuW, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = menuX
            topMargin = menuY
        }

        focusHiddenBubble = item.bubbleView
        item.bubbleView.alpha = 0f

        focusOverlay.addView(previewHolder)
        focusOverlay.addView(menuCard)

        previewHolder.translationY = (origY - targetBubbleY).toFloat()
        previewHolder.animate()
            .translationY(0f)
            .scaleX(1.015f)
            .scaleY(1.015f)
            .setDuration(240L)
            .setInterpolator(OvershootInterpolator(1.2f))
            .start()

        menuCard.alpha = 0f
        menuCard.scaleX = 0.88f
        menuCard.scaleY = 0.88f
        menuCard.translationY = -dp(10).toFloat()
        menuCard.pivotX = if (item.isUser) menuW.toFloat() else 0f
        menuCard.pivotY = 0f
        menuCard.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(250L)
            .setInterpolator(OvershootInterpolator(1.35f))
            .start()
    }

    @SuppressLint("NewApi")
    private fun dismissFocusOverlay(immediate: Boolean = false) {
        if (!isFocusMenuOpen) return
        isFocusMenuOpen = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            focusBlurAnimator?.cancel()
            if (immediate || currentFocusBlurRadius <= 0.35f) {
                currentFocusBlurRadius = 0f
                mainLayer.setRenderEffect(null)
            } else {
                val startR = currentFocusBlurRadius
                focusBlurAnimator = android.animation.ValueAnimator.ofFloat(startR, 0f).apply {
                    duration = 160L
                    interpolator = DecelerateInterpolator(1.5f)
                    addUpdateListener { va ->
                        val r = va.animatedValue as Float
                        currentFocusBlurRadius = r
                        if (r <= 0.35f) {
                            currentFocusBlurRadius = 0f
                            mainLayer.setRenderEffect(null)
                        } else {
                            mainLayer.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP))
                        }
                    }
                    start()
                }
            }
        }
        val hidden = focusHiddenBubble
        focusHiddenBubble = null
        if (immediate) {
            hidden?.alpha = 1f
            focusOverlay.removeAllViews()
            focusOverlay.visibility = View.GONE
            return
        }
        hidden?.alpha = 1f
        focusOverlay.animate().cancel()
        focusOverlay.animate()
            .alpha(0f)
            .setDuration(160L)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .withEndAction {
                focusOverlay.alpha = 1f
                focusOverlay.removeAllViews()
                focusOverlay.visibility = View.GONE
            }
            .start()
    }

    private fun resolveEffectiveMeta(item: MessageItemRef): MessageMeta {
        val m = item.getMeta()
        val hasStored = m.modelUsed.isNotBlank() || m.latencyMs > 0L || m.stepsCount > 0 || m.searchQueries.isNotEmpty()
        if (hasStored) return m
        val parsed = ChatHistoryStore.parseMetaFromLogs(item.getLogs())
        return MessageMeta(
            modelUsed = parsed.modelUsed,
            latencyMs = parsed.latencyMs,
            isFallback = parsed.isFallback,
            searchQueries = parsed.searchQueries,
            stepsCount = parsed.stepsCount
        )
    }

    private fun formatDurationShort(ms: Long): String {
        if (ms <= 0L) return ""
        return when {
            ms < 1000L -> "${ms} мс"
            ms < 60_000L -> String.format(java.util.Locale.US, "%.1f с", ms / 1000.0)
            else -> {
                val totalSec = ms / 1000L
                "${totalSec / 60}м ${totalSec % 60}с"
            }
        }
    }

    private fun formatClock(ts: Long): String {
        if (ts <= 0L) return ""
        return java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ts))
    }

    private fun formatTextStats(text: String): String {
        val clean = text.trim()
        if (clean.isEmpty() || clean == "•••") return ""
        val words = clean.split(Regex("\\s+")).count { it.isNotEmpty() }
        val chars = clean.length
        val charsStr = if (chars >= 1000) String.format(java.util.Locale.US, "%.1fk симв.", chars / 1000.0) else "$chars симв."
        return "$words сл. • $charsStr"
    }

    private fun deleteSingleMessage(item: MessageItemRef) {
        val msgId = item.getMessageId()
        if (msgId.isBlank()) return
        val updated = ChatHistoryStore.deleteMessage(this, activeSessionId, msgId) ?: return
        renderSession(updated)
        drawerController.refreshSessions(activeSessionId)
        Toast.makeText(this, "Сообщение удалено", Toast.LENGTH_SHORT).show()
    }

    private fun regenerateAssistantMessage(item: MessageItemRef) {
        val msgId = item.getMessageId()
        if (msgId.isBlank()) return
        val session = ChatHistoryStore.getSession(this, activeSessionId) ?: return
        val idx = session.messages.indexOfFirst { it.id == msgId }
        if (idx <= 0) {
            Toast.makeText(this, "Не найден исходный запрос для перегенерации", Toast.LENGTH_SHORT).show()
            return
        }
        val prevUser = session.messages.subList(0, idx).lastOrNull { it.role == "user" }
        if (prevUser == null) {
            Toast.makeText(this, "Не найден исходный запрос", Toast.LENGTH_SHORT).show()
            return
        }
        val meta = resolveEffectiveMeta(item)
        val wasAgentReport = item.getHeader() == "Отчёт о выполнении" || meta.stepsCount > 0
        val truncated = ChatHistoryStore.truncateFromMessage(this, activeSessionId, msgId, includeTarget = true) ?: return
        renderSession(truncated)
        drawerController.refreshSessions(activeSessionId)

        if (wasAgentReport && AgentAccessibilityService.instance != null) {
            isChatMode = false
            updateModeUi()
            launchAgentGoal(prevUser.body, prevUser.attachments, appendUser = false)
        } else {
            isChatMode = true
            updateModeUi()
            sendDirectChatMessage(prevUser.body, prevUser.attachments, appendUser = false)
        }
    }

    private fun showEditUserMessageDialog(item: MessageItemRef) {
        val msgId = item.getMessageId()
        if (msgId.isBlank()) return
        val session = ChatHistoryStore.getSession(this, activeSessionId)
        val storedMsg = session?.messages?.firstOrNull { it.id == msgId }
        val initialText = storedMsg?.body ?: item.getBody()
        val origAtts = storedMsg?.attachments ?: item.attachments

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
            text = "Редактировать запрос"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        card.addView(TextView(this).apply {
            text = "Сообщения ниже будут заменены новым ответом."
            textSize = 12.5f
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(4), 0, dp(12))
        })

        val input = EditText(this).apply {
            setText(initialText)
            setSelection(initialText.length)
            setTextColor(pal.onSurface)
            setHintTextColor(pal.onSurfaceVariant)
            hint = "Текст сообщения..."
            textSize = 14.5f
            minLines = 2
            maxLines = 6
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

        var dlg: AlertDialog? = null
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(createPillButton("Отмена", pal.surfaceContainerHigh, pal.onSurfaceVariant).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener { dlg?.dismiss() }
        })
        btnRow.addView(createPillButton("Отправить", pal.primary, pal.onPrimary).apply {
            setOnClickListener {
                val edited = input.text.toString().trim()
                if (edited.isEmpty() && origAtts.isEmpty()) return@setOnClickListener
                dlg?.dismiss()
                val truncated = ChatHistoryStore.truncateFromMessage(this@MainActivity, activeSessionId, msgId, includeTarget = true) ?: return@setOnClickListener
                renderSession(truncated)
                drawerController.refreshSessions(activeSessionId)
                if (isChatMode || AgentAccessibilityService.instance == null) {
                    isChatMode = true
                    updateModeUi()
                    sendDirectChatMessage(edited, origAtts)
                } else {
                    launchAgentGoal(edited, origAtts)
                }
            }
        })
        card.addView(btnRow)

        val created = AlertDialog.Builder(this).setView(card).create()
        dlg = created
        created.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        created.show()
    }

    private fun importAttachmentUris(uris: List<Uri>) {
        lifecycleScope.launch {
            var added = 0
            var skipped = 0
            for (u in uris) {
                if (pendingAttachments.size >= 6) {
                    skipped++
                    continue
                }
                val att = withContext(Dispatchers.IO) { AttachmentManager.importFromUri(this@MainActivity, u) }
                if (att != null) {
                    pendingAttachments.add(att)
                    added++
                } else {
                    skipped++
                }
            }
            refreshPendingAttachmentsUi()
            if (skipped > 0) {
                val msg = if (pendingAttachments.size >= 6) {
                    "Максимум 6 вложений за одно сообщение"
                } else {
                    "Не удалось прикрепить часть файлов (лимит 18 МБ)"
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            } else if (added > 0) {
                goalInput.requestFocus()
            }
        }
    }

    private fun refreshPendingAttachmentsUi() {
        attachmentsPreviewRow.removeAllViews()
        if (pendingAttachments.isEmpty()) {
            attachmentsPreviewScroll.visibility = View.GONE
            updateSendButtonVisibility(!goalInput.text.isNullOrBlank())
            return
        }
        attachmentsPreviewScroll.visibility = View.VISIBLE
        for (att in pendingAttachments) {
            val itemWrap = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
            }
            if (att.isImage) {
                val thumbBox = FrameLayout(this).apply {
                    background = GradientDrawable().apply {
                        setColor(pal.surfaceContainerHigh)
                        cornerRadius = dp(16).toFloat()
                        setStroke(dp(1), pal.outlineVariant)
                    }
                    clipToOutline = true
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: android.graphics.Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dp(16).toFloat())
                        }
                    }
                    layoutParams = FrameLayout.LayoutParams(dp(62), dp(62))
                    setOnClickListener { AttachmentManager.openAttachment(this@MainActivity, att, pal) }
                }
                val iv = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                loadThumbAsync(iv, att.localPath, 200)
                thumbBox.addView(iv)
                itemWrap.addView(thumbBox)
            } else {
                val chip = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(10), dp(26), dp(10))
                    background = GradientDrawable().apply {
                        setColor(pal.surfaceContainerHigh)
                        cornerRadius = dp(16).toFloat()
                        setStroke(dp(1), pal.outlineVariant)
                    }
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        dp(54)
                    )
                    setOnClickListener { AttachmentManager.openAttachment(this@MainActivity, att, pal) }
                }
                chip.addView(ImageView(this).apply {
                    setImageResource(R.drawable.ic_attach_file)
                    setColorFilter(pal.primary)
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(7) }
                })
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                col.addView(TextView(this).apply {
                    text = att.name
                    textSize = 12.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(pal.onSurface)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    maxWidth = dp(135)
                })
                col.addView(TextView(this).apply {
                    text = AttachmentManager.formatSize(att.sizeBytes)
                    textSize = 10.5f
                    setTextColor(pal.onSurfaceVariant)
                })
                chip.addView(col)
                itemWrap.addView(chip)
            }

            val rmBtn = ImageView(this).apply {
                setImageResource(R.drawable.ic_close)
                setColorFilter(pal.onSurface)
                setPadding(dp(3), dp(3), dp(3), dp(3))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(pal.bgSurface)
                    setStroke(dp(1), pal.outlineVariant)
                }
                layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(3)
                    marginEnd = dp(3)
                }
                setOnClickListener {
                    pendingAttachments.removeAll { it.id == att.id }
                    refreshPendingAttachmentsUi()
                }
            }
            itemWrap.addView(rmBtn)
            attachmentsPreviewRow.addView(itemWrap)
        }
        updateSendButtonVisibility(true)
    }

    private fun appendUserBubble(
        text: String,
        attachments: List<ChatAttachment> = emptyList(),
        animate: Boolean = true,
        messageId: String = "",
        timestamp: Long = System.currentTimeMillis()
    ) {
        val promptText = text
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(5), dp(16), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val checkBox = createSelectionCheckbox()
        val slot = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val maxBubbleW = (resources.displayMetrics.widthPixels * 0.78f).toInt()
        val bubbleBg = GradientDrawable().apply {
            setColor(pal.primary)
            cornerRadii = floatArrayOf(
                dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(),
                dp(6).toFloat(), dp(6).toFloat(), dp(24).toFloat(), dp(24).toFloat()
            )
        }

        val bubble: View = if (attachments.isEmpty()) {
            TextView(this).apply {
                this.text = promptText
                textSize = 15f
                setTextColor(pal.onPrimary)
                setTextIsSelectable(false)
                setPadding(dp(18), dp(13), dp(18), dp(13))
                background = bubbleBg
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.END
                )
                maxWidth = maxBubbleW
            }
        } else {
            MaxWidthLinearLayout(this, maxBubbleW).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = bubbleBg
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.END
                )

                val imgAtts = attachments.filter { it.isImage }
                val fileAtts = attachments.filter { !it.isImage }

                if (imgAtts.isNotEmpty()) {
                    if (imgAtts.size == 1) {
                        val att = imgAtts[0]
                        val holder = FrameLayout(this@MainActivity).apply {
                            background = GradientDrawable().apply {
                                setColor(Color.argb(26, 0, 0, 0))
                                cornerRadius = dp(16).toFloat()
                            }
                            clipToOutline = true
                            outlineProvider = object : android.view.ViewOutlineProvider() {
                                override fun getOutline(view: View, outline: android.graphics.Outline) {
                                    outline.setRoundRect(0, 0, view.width, view.height, dp(16).toFloat())
                                }
                            }
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply {
                                gravity = Gravity.CENTER_HORIZONTAL
                                if (fileAtts.isNotEmpty() || promptText.isNotBlank()) bottomMargin = dp(8)
                            }
                            setOnClickListener { AttachmentManager.openAttachment(this@MainActivity, att, pal) }
                        }
                        val iv = ImageView(this@MainActivity).apply {
                            adjustViewBounds = true
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            maxWidth = maxBubbleW - dp(24)
                            maxHeight = dp(280)
                            layoutParams = FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.WRAP_CONTENT,
                                FrameLayout.LayoutParams.WRAP_CONTENT,
                                Gravity.CENTER
                            )
                        }
                        loadThumbAsync(iv, att.localPath, 720)
                        holder.addView(iv)
                        addView(holder)
                    } else {
                        val imgScroll = HorizontalScrollView(this@MainActivity).apply {
                            isHorizontalScrollBarEnabled = false
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply {
                                if (fileAtts.isNotEmpty() || promptText.isNotBlank()) bottomMargin = dp(8)
                            }
                        }
                        val imgRow = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
                        val thumbSize = dp(116)
                        imgAtts.forEachIndexed { idx, att ->
                            val holder = FrameLayout(this@MainActivity).apply {
                                clipToOutline = true
                                outlineProvider = object : android.view.ViewOutlineProvider() {
                                    override fun getOutline(view: View, outline: android.graphics.Outline) {
                                        outline.setRoundRect(0, 0, view.width, view.height, dp(16).toFloat())
                                    }
                                }
                                layoutParams = LinearLayout.LayoutParams(thumbSize, thumbSize).apply {
                                    if (idx < imgAtts.lastIndex) marginEnd = dp(8)
                                }
                                setOnClickListener { AttachmentManager.openAttachment(this@MainActivity, att, pal) }
                            }
                            val iv = ImageView(this@MainActivity).apply {
                                scaleType = ImageView.ScaleType.CENTER_CROP
                                layoutParams = FrameLayout.LayoutParams(
                                    FrameLayout.LayoutParams.MATCH_PARENT,
                                    FrameLayout.LayoutParams.MATCH_PARENT
                                )
                            }
                            loadThumbAsync(iv, att.localPath, 320)
                            holder.addView(iv)
                            imgRow.addView(holder)
                        }
                        imgScroll.addView(imgRow)
                        addView(imgScroll)
                    }
                }

                fileAtts.forEachIndexed { idx, att ->
                    val chip = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(10), dp(7), dp(12), dp(7))
                        background = GradientDrawable().apply {
                            setColor(Color.argb(38, Color.red(pal.onPrimary), Color.green(pal.onPrimary), Color.blue(pal.onPrimary)))
                            cornerRadius = dp(12).toFloat()
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            if (idx < fileAtts.lastIndex || promptText.isNotBlank()) bottomMargin = dp(6)
                        }
                        setOnClickListener { AttachmentManager.openAttachment(this@MainActivity, att, pal) }
                    }
                    chip.addView(ImageView(this@MainActivity).apply {
                        setImageResource(R.drawable.ic_attach_file)
                        setColorFilter(pal.onPrimary)
                        layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) }
                    })
                    chip.addView(TextView(this@MainActivity).apply {
                        this.text = "${att.name} (${AttachmentManager.formatSize(att.sizeBytes)})"
                        textSize = 12.5f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(pal.onPrimary)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                        maxWidth = maxBubbleW - dp(56)
                    })
                    addView(chip)
                }

                if (promptText.isNotBlank()) {
                    addView(TextView(this@MainActivity).apply {
                        this.text = promptText
                        textSize = 15f
                        setTextColor(pal.onPrimary)
                        setTextIsSelectable(false)
                        setPadding(dp(4), dp(2), dp(4), dp(2))
                        maxWidth = maxBubbleW - dp(24)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    })
                }
            }
        }

        applySpringTouch(bubble)
        slot.addView(bubble)
        row.addView(checkBox)
        row.addView(slot)

        val fallbackLabel = attachments.joinToString(", ") { att ->
            if (att.isImage) "📷 ${att.name}" else "📎 ${att.name}"
        }
        val ref = MessageItemRef(
            id = nextMessageItemId++,
            getMessageId = { messageId },
            isUser = true,
            timestamp = timestamp,
            attachments = attachments,
            rowView = row,
            bubbleView = bubble,
            checkBoxView = checkBox,
            getHeader = { "Вы" },
            getBody = { promptText.ifBlank { fallbackLabel } },
            hasLogs = false,
            getLogs = { "" },
            getMeta = { MessageMeta() }
        )
        messageItems.add(ref)
        bindMessageInteractions(ref)

        if (animate) {
            row.alpha = 0f
            row.translationY = dp(20).toFloat()
            row.scaleX = 0.97f
            row.scaleY = 0.97f
        }
        chatContainer.addView(row)
        if (animate) {
            row.post {
                row.pivotX = (row.width - dp(18)).toFloat().coerceAtLeast(1f)
                row.pivotY = row.height.toFloat().coerceAtLeast(1f)
                row.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(280L)
                    .setInterpolator(DecelerateInterpolator(2.1f))
                    .setUpdateListener {
                        topBlurView.invalidateThrottled()
                        bottomBlurView.invalidateThrottled()
                    }
                    .start()
            }
        }
        scrollToBottom()
    }

    private fun startLiveReportCard() {
        val created = createAgentCardViews("Niobi", "", true)
        activeLiveHeaderTv = created.headerTv
        activeLiveBodyTv = created.bodyTv
        activeLiveHooks = created.hooks
        startTypewriter(created.bodyTv, showCursor = true)
    }

    private fun attachModeSwitchBar(
        card: LinearLayout,
        targetIsAgent: Boolean,
        promptToRun: String,
        attachmentsToPass: List<ChatAttachment> = emptyList(),
        cardHooks: CardHooks? = null
    ) {
        val existing = card.findViewWithTag<View>("mode_switch_bar")
        if (existing != null) card.removeView(existing)

        val bar = LinearLayout(this).apply {
            tag = "mode_switch_bar"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(dp(12), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
            }
        }

        val labelTv = TextView(this).apply {
            text = "Сменить режим?"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }

        val yesBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_check)
            setColorFilter(pal.onPrimary)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = if (targetIsAgent) "Переключить на Агента" else "Переключить на Чат"
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.primary)
            }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            applySpringTouch(this)
        }

        val noBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(pal.onSurfaceVariant)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Оставить текущий режим"
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.surfaceContainer)
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                marginStart = dp(8)
            }
            applySpringTouch(this)
        }

        yesBtn.setOnClickListener {
            yesBtn.isEnabled = false
            noBtn.isEnabled = false
            card.removeView(bar)
            isChatMode = !targetIsAgent
            updateModeUi()
            val cleanPrompt = promptToRun.trim()
            if (cleanPrompt.isNotEmpty() || attachmentsToPass.isNotEmpty()) {
                if (targetIsAgent) {
                    launchAgentGoal(cleanPrompt, attachmentsToPass, reuseCard = card, reuseHooks = cardHooks)
                } else {
                    sendDirectChatMessage(cleanPrompt, attachmentsToPass, reuseCard = card, reuseHooks = cardHooks)
                }
            }
        }

        noBtn.setOnClickListener {
            yesBtn.isEnabled = false
            noBtn.isEnabled = false
            bar.animate()
                .alpha(0f)
                .setDuration(150L)
                .withEndAction { bar.visibility = View.GONE }
                .start()
        }

        bar.addView(labelTv)
        bar.addView(yesBtn)
        bar.addView(noBtn)
        bar.alpha = 0f
        card.addView(bar)
        bar.animate().alpha(1f).setDuration(180L).start()
        scrollToBottomIfNearEnd()
    }

    private fun appendAgentCard(
        header: String,
        body: String,
        showCopyLogs: Boolean = false,
        frozenLogs: String? = null,
        animate: Boolean = true,
        attachments: List<ChatAttachment> = emptyList(),
        messageId: String = "",
        timestamp: Long = System.currentTimeMillis(),
        initialMeta: MessageMeta = MessageMeta()
    ) {
        val created = createAgentCardViews(
            header = header,
            body = body,
            showCopyLogs = showCopyLogs,
            initialFrozenLogs = frozenLogs,
            animate = animate,
            messageId = messageId,
            timestamp = timestamp,
            initialMeta = initialMeta
        )
        if (attachments.isNotEmpty()) {
            (created.bodyTv.parent as? LinearLayout)?.let { card ->
                attachGeneratedAttachmentsToCard(card, attachments)
            }
        }
    }

    private fun attachGeneratedAttachmentsToCard(card: LinearLayout, attachments: List<ChatAttachment>) {
        if (attachments.isEmpty()) return
        val existing = card.findViewWithTag<View>("gen_attachments_box")
        if (existing != null) card.removeView(existing)

        val box = LinearLayout(this).apply {
            tag = "gen_attachments_box"
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        val imgAtts = attachments.filter { it.isImage }
        val fileAtts = attachments.filter { !it.isImage }

        if (imgAtts.isNotEmpty()) {
            imgAtts.forEachIndexed { idx, att ->
                val holder = FrameLayout(this).apply {
                    clipToOutline = true
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: android.graphics.Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dp(16).toFloat())
                        }
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (idx < imgAtts.lastIndex || fileAtts.isNotEmpty()) bottomMargin = dp(8)
                    }
                    setOnClickListener { AttachmentManager.openAttachment(this@MainActivity, att, pal) }
                }
                val iv = ImageView(this).apply {
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    maxWidth = (resources.displayMetrics.widthPixels * 0.78f).toInt()
                    maxHeight = dp(280)
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT
                    )
                }
                loadThumbAsync(iv, att.localPath, 720)
                holder.addView(iv)
                box.addView(holder)
            }
        }

        fileAtts.forEachIndexed { idx, att ->
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(10), dp(10))
                background = GradientDrawable().apply {
                    setColor(pal.surfaceContainerHigh)
                    cornerRadius = dp(16).toFloat()
                    setStroke(dp(1), pal.outlineVariant)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx < fileAtts.lastIndex) bottomMargin = dp(6)
                }
                applySpringTouch(this)
                setOnClickListener { AttachmentManager.openAttachment(this@MainActivity, att, pal) }
            }
            chip.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_attach_file)
                setColorFilter(pal.primary)
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(9) }
            })
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(this).apply {
                text = att.name
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onSurface)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            col.addView(TextView(this).apply {
                text = "${AttachmentManager.formatSize(att.sizeBytes)} • Нажми для просмотра"
                textSize = 11.5f
                setTextColor(pal.onSurfaceVariant)
            })
            chip.addView(col)
            val saveBtn = TextView(this).apply {
                text = "Сохранить"
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onPrimary)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = GradientDrawable().apply {
                    setColor(pal.primary)
                    cornerRadius = dp(12).toFloat()
                }
                setOnClickListener {
                    lifecycleScope.launch {
                        val saved = withContext(Dispatchers.IO) { AttachmentManager.saveToPublicStorage(this@MainActivity, att) }
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(
                                this@MainActivity,
                                if (saved != null) "Сохранено: $saved" else "Не удалось сохранить файл",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
            chip.addView(saveBtn)
            box.addView(chip)
        }

        card.addView(box)
    }

    private fun createAgentCardViews(
        header: String,
        body: String,
        showCopyLogs: Boolean,
        initialFrozenLogs: String? = null,
        animate: Boolean = true,
        isDirectChat: Boolean = false,
        messageId: String = "",
        timestamp: Long = System.currentTimeMillis(),
        initialMeta: MessageMeta = MessageMeta()
    ): AgentCardCreated {
        var frozenLogsSnapshot: String? = initialFrozenLogs
        var currentMeta: MessageMeta = initialMeta
        var currentMsgId: String = messageId
        var rawBodyText: String = body
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(5), dp(16), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val checkBox = createSelectionCheckbox()
        val slot = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val maxCardW = (resources.displayMetrics.widthPixels * 0.84f).toInt()
        val card = MaxWidthLinearLayout(this, maxCardW).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(16), dp(13), dp(16), dp(13))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainer)
                cornerRadii = floatArrayOf(
                    dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(),
                    dp(24).toFloat(), dp(24).toFloat(), dp(6).toFloat(), dp(6).toFloat()
                )
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.START
            )
        }
        val headerTv = TextView(this).apply {
            text = header
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val bodyTv = TextView(this).apply {
            text = body
            textSize = 14.5f
            setLineSpacing(dp(2).toFloat(), 1.05f)
            setTextColor(pal.onSurface)
            setTextIsSelectable(false)
            val bx = dp(10)
            val by = dp(8)
            setPadding(bx, by, bx, by)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(-bx, -by, -bx, -by) }
            MarkdownRenderer.attachLinkHandler(this, isSelectable = false)
        }
        card.addView(headerTv)
        card.addView(bodyTv)

        fun setCardWidthMode(matchMax: Boolean) {
            val lp = card.layoutParams as? FrameLayout.LayoutParams ?: return
            val targetW = if (matchMax) FrameLayout.LayoutParams.MATCH_PARENT else FrameLayout.LayoutParams.WRAP_CONTENT
            if (lp.width != targetW) {
                lp.width = targetW
                card.layoutParams = lp
            }
        }

        fun applyMarkdownBody(rawText: String) {
            rawBodyText = rawText
            val existingMd = card.findViewWithTag<View>("md_rich_box")
            if (existingMd != null) card.removeView(existingMd)
            if (rawText.isBlank()) {
                setCardWidthMode(false)
                bodyTv.visibility = View.VISIBLE
                bodyTv.text = ""
                return
            }
            try {
                if (MarkdownRenderer.hasRichBlocks(rawText)) {
                    setCardWidthMode(true)
                    bodyTv.visibility = View.GONE
                    val mdBox = LinearLayout(this).apply {
                        tag = "md_rich_box"
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    }
                    MarkdownRenderer.renderInto(this, mdBox, rawText, pal, isSelectable = false)
                    val insertIdx = (card.indexOfChild(bodyTv) + 1).coerceIn(0, card.childCount)
                    card.addView(mdBox, insertIdx)
                } else {
                    setCardWidthMode(false)
                    bodyTv.visibility = View.VISIBLE
                    bodyTv.text = MarkdownRenderer.formatTextOnly(rawText, pal)
                }
            } catch (_: Throwable) {
                card.findViewWithTag<View>("md_rich_box")?.let { card.removeView(it) }
                setCardWidthMode(false)
                bodyTv.visibility = View.VISIBLE
                bodyTv.text = rawText
            }
        }

        if (body.isNotEmpty()) {
            applyMarkdownBody(body)
        }
        applySpringTouch(card)

        slot.addView(card)
        row.addView(checkBox)
        row.addView(slot)

        val hooks = CardHooks(
            freezeLogs = { snapshot -> frozenLogsSnapshot = snapshot },
            updateMeta = { meta -> currentMeta = meta },
            bindMessageId = { id -> currentMsgId = id },
            renderMarkdown = { rawText -> applyMarkdownBody(rawText) },
            resetBody = {
                rawBodyText = ""
                card.findViewWithTag<View>("md_rich_box")?.let { card.removeView(it) }
                setCardWidthMode(false)
                bodyTv.visibility = View.VISIBLE
                bodyTv.text = ""
            }
        )
        val ref = MessageItemRef(
            id = nextMessageItemId++,
            getMessageId = { currentMsgId },
            isUser = false,
            timestamp = timestamp,
            attachments = emptyList(),
            rowView = row,
            bubbleView = card,
            checkBoxView = checkBox,
            getHeader = { headerTv.text?.toString().orEmpty() },
            getBody = { rawBodyText.ifEmpty { bodyTv.text?.toString().orEmpty() } },
            hasLogs = showCopyLogs,
            getLogs = {
                frozenLogsSnapshot?.takeIf { it.isNotBlank() }
                    ?: if (isDirectChat) {
                        GeminiChatClient.getLiveLogSnapshot()
                            .ifBlank { "Логи чата ещё пусты (запрос выполняется)" }
                    } else {
                        AgentState.getDetailedLogSnapshot().ifBlank { rawBodyText.ifEmpty { bodyTv.text.toString() } }
                    }
            },
            getMeta = { currentMeta }
        )
        messageItems.add(ref)
        bindMessageInteractions(ref)

        if (animate) {
            row.alpha = 0f
            row.translationY = dp(20).toFloat()
            row.scaleX = 0.97f
            row.scaleY = 0.97f
        }
        chatContainer.addView(row)
        if (animate) {
            row.post {
                row.pivotX = dp(18).toFloat()
                row.pivotY = row.height.toFloat().coerceAtLeast(1f)
                row.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(290L)
                    .setInterpolator(DecelerateInterpolator(2.1f))
                    .setUpdateListener {
                        topBlurView.invalidateThrottled()
                        bottomBlurView.invalidateThrottled()
                    }
                    .start()
            }
        }
        scrollToBottom()
        return AgentCardCreated(headerTv, bodyTv, hooks)
    }

    private fun attachSmartAutoScrollListener() {
        if (scrollListenerAttached || !::scrollView.isInitialized) return
        scrollListenerAttached = true
        scrollView.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_MOVE && ev.historySize > 0) {
                val dy = ev.y - ev.getHistoricalY(0)
                if (dy > dp(4)) {
                    // Палец тянет контент вниз (пользователь читает выше)
                    autoScrollPausedByUser = true
                }
            }
            false
        }
        scrollView.viewTreeObserver.addOnScrollChangedListener {
            val child = scrollView.getChildAt(0) ?: return@addOnScrollChangedListener
            val distFromBottom = (child.bottom - (scrollView.height + scrollView.scrollY)).coerceAtLeast(0)
            if (distFromBottom <= dp(16)) {
                autoScrollPausedByUser = false
            } else if (scrollView.scrollY < lastAutoScrollY - dp(8)) {
                autoScrollPausedByUser = true
            }
        }
    }

    private fun scrollToBottom() {
        autoScrollPausedByUser = false
        scrollView.post {
            val child = scrollView.getChildAt(0) ?: return@post
            val targetY = (child.bottom - scrollView.height + scrollView.paddingBottom).coerceAtLeast(0)
            if (targetY != scrollView.scrollY) {
                lastAutoScrollY = targetY
                scrollView.scrollTo(0, targetY)
            }
            topBlurView.invalidateThrottled()
            bottomBlurView.invalidateThrottled()
        }
    }

    private fun scrollToBottomIfNearEnd() {
        if (autoScrollPausedByUser) return
        val child = scrollView.getChildAt(0) ?: return
        val distFromBottom = (child.bottom - (scrollView.height + scrollView.scrollY)).coerceAtLeast(0)
        if (distFromBottom <= dp(64)) {
            scrollView.post {
                if (autoScrollPausedByUser) return@post
                val c = scrollView.getChildAt(0) ?: return@post
                val targetY = (c.bottom - scrollView.height + scrollView.paddingBottom).coerceAtLeast(0)
                if (targetY > scrollView.scrollY) {
                    lastAutoScrollY = targetY
                    scrollView.scrollTo(0, targetY)
                }
                topBlurView.invalidateThrottled()
                bottomBlurView.invalidateThrottled()
            }
        }
    }

    private fun applySpringTouch(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate().scaleX(0.96f).scaleY(0.96f)
                        .setInterpolator(DecelerateInterpolator(1.8f)).setDuration(105).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate().scaleX(1f).scaleY(1f)
                        .setInterpolator(OvershootInterpolator(1.35f))
                        .setDuration(210).start()
                }
            }
            false
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun startOverlayIfPermitted() {
        if (Settings.canDrawOverlays(this)) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(Intent(this, OverlayService::class.java))
                } else {
                    startService(Intent(this, OverlayService::class.java))
                }
            } catch (_: Exception) {}
        }
    }

    private fun isNotificationListenerEnabled(): Boolean = try {
        (Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: "").contains(packageName)
    } catch (_: Exception) { false }

    private fun isDefaultAssistant(): Boolean = try {
        val cur = Settings.Secure.getString(contentResolver, "assistant")
            ?: Settings.Secure.getString(contentResolver, "voice_interaction_service")
            ?: ""
        cur.contains(packageName)
    } catch (_: Exception) { false }

    private fun openAssistantSettings() {
        try {
            startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "Открой Настройки → Приложения по умолчанию → Цифровой помощник", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showPermissionsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(16))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }
        container.addView(TextView(this).apply {
            text = "Права Niobi"
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        container.addView(TextView(this).apply {
            text = "Нажми на пункт, чтобы открыть нужный раздел системы"
            textSize = 12.5f
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(4), 0, dp(14))
        })

        var dialog: AlertDialog? = null

        fun addPermRow(title: String, desc: String, granted: Boolean?, action: () -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(pal.surfaceContainer)
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), pal.outlineVariant)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                applySpringTouch(this)
                setOnClickListener { dialog?.dismiss(); action() }
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                }
            }
            textCol.addView(TextView(this).apply {
                text = title
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onSurface)
            })
            textCol.addView(TextView(this).apply {
                text = desc
                textSize = 12f
                setTextColor(pal.onSurfaceVariant)
            })
            val badgeText = when (granted) { true -> "Вкл"; false -> "Нужно"; null -> "Открыть" }
            val badgeBg = when (granted) { true -> Color.parseColor("#B5F1CC"); false -> Color.parseColor("#F2B8B5"); null -> pal.secondaryContainer }
            val badgeFg = when (granted) { true -> Color.parseColor("#0F3822"); false -> Color.parseColor("#601410"); null -> pal.onSecondaryContainer }
            row.addView(textCol)
            row.addView(TextView(this).apply {
                text = badgeText
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(badgeFg)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = GradientDrawable().apply {
                    setColor(badgeBg)
                    cornerRadius = dp(14).toFloat()
                }
            })
            container.addView(row)
        }

        addPermRow("Ассистент по умолчанию", "Зажатие полоски навигации («Обвести и найти»)", isDefaultAssistant()) {
            openAssistantSettings()
        }
        addPermRow("Спец. возможности", "Чтение экрана и нажатия в приложениях", AgentAccessibilityService.instance != null) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        addPermRow("Поверх других окон", "Плавающий пульт управления Niobi", Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        addPermRow("Доступ к уведомлениям", "Отслеживание входящих ответов в фоне", isNotificationListenerEnabled()) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        addPermRow("Автозапуск и батарея", "Ограничения фона в ${RomAdapter.current.displayName}", null) {
            RomAdapter.openBackgroundSettings(this)
        }

        container.addView(createPillButton("Готово", pal.primary, pal.onPrimary).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { dialog?.dismiss() }
        })

        dialog = AlertDialog.Builder(this).setView(container).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun exportSessionLogs(sessionId: String) {
        val session = ChatHistoryStore.getSession(this, sessionId)
        if (session == null || session.messages.isEmpty()) {
            Toast.makeText(this, "Чат пуст — логи нечего сохранять", Toast.LENGTH_SHORT).show()
            return
        }
        val dateFmt = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale("ru"))
        val parts = mutableListOf<String>()
        parts.add(
            buildString {
                appendLine("=== ЭКСПОРТ ЛОГОВ ЧАТА NIOBI ===")
                appendLine("Чат: ${session.title}")
                appendLine("Создан: ${dateFmt.format(java.util.Date(session.createdAt))}")
                appendLine("Обновлён: ${dateFmt.format(java.util.Date(session.updatedAt))}")
                append("Сообщений: ${session.messages.size}")
            }
        )
        var runNum = 0
        val msgs = session.messages
        for (i in msgs.indices) {
            val msg = msgs[i]
            if (msg.role == "user") {
                val prompt = msg.body.trim()
                if (prompt.isEmpty()) continue
                val next = msgs.getOrNull(i + 1)
                val nextHasReq = next != null && next.role != "user" && (
                    next.detailedLogs.contains("[CHAT-REQ]") ||
                        next.detailedLogs.contains("Принял задачу:")
                    )
                if (!nextHasReq) {
                    parts.add("--- ЗАПРОС ПОЛЬЗОВАТЕЛЯ (${dateFmt.format(java.util.Date(msg.timestamp))}) ---\n$prompt")
                }
            } else {
                val header = msg.header.ifBlank { "Niobi" }
                val logs = msg.detailedLogs.trim()
                if (logs.isNotEmpty()) {
                    runNum++
                    val hasRespInLogs = logs.contains("[CHAT-RESP]") || logs.contains("[DONE]")
                    val block = buildString {
                        appendLine("================ ЗАПУСК #$runNum ($header) ================")
                        append(logs)
                        val body = msg.body.trim()
                        if (!hasRespInLogs && body.isNotEmpty()) {
                            appendLine()
                            appendLine("--- ОТВЕТ ($header) ---")
                            append(body)
                        }
                    }
                    parts.add(block)
                } else {
                    val body = msg.body.trim()
                    if (body.isNotEmpty()) {
                        parts.add("--- $header (${dateFmt.format(java.util.Date(msg.timestamp))}) ---\n$body")
                    }
                }
            }
        }
        if (parts.size <= 1) {
            Toast.makeText(this, "В этом чате нет логов для экспорта", Toast.LENGTH_SHORT).show()
            return
        }
        copyOrExportLogs(parts.joinToString("\n\n"), forceFile = true, filePrefix = "niobi_chat")
    }

    private fun copyOrExportLogs(
        rawLogs: String,
        forceFile: Boolean = false,
        filePrefix: String = "niobi_log"
    ) {
        val text = rawLogs.trim()
        if (text.isEmpty()) {
            Toast.makeText(this, "Логи пустые", Toast.LENGTH_SHORT).show()
            return
        }
        val threshold = 4000
        if (!forceFile && text.length <= threshold) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Niobi Logs", text))
            Toast.makeText(this, "Логи скопированы (${text.length} симв.)", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
            val fileName = "${filePrefix}_$stamp.txt"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(text.toByteArray(Charsets.UTF_8))
                    }
                    values.clear()
                    values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                    Toast.makeText(this, "Файл сохранён в Загрузки: $fileName", Toast.LENGTH_LONG).show()
                    try {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            putExtra(Intent.EXTRA_SUBJECT, fileName)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(share, "Отправить логи ($fileName)"))
                    } catch (_: Exception) {}
                    return
                }
            }
            val dir = getExternalFilesDir(android.os.Environment.DIRECTORY_DOCUMENTS) ?: cacheDir
            val file = java.io.File(dir, fileName)
            file.writeText(text, Charsets.UTF_8)
            Toast.makeText(this, "Логи сохранены: ${file.absolutePath}", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка сохранения логов: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        intent.action = null
        intent.removeExtra(Intent.EXTRA_TEXT)
        if (sharedText.isEmpty()) return
        val geminiUrl = GeminiShareImporter.extractShareUrl(sharedText)
        if (geminiUrl != null) {
            window.decorView.post { showImportGeminiLinkDialog(prefillUrl = geminiUrl) }
        } else {
            window.decorView.post {
                goalInput.setText(sharedText)
                goalInput.setSelection(sharedText.length)
                goalInput.requestFocus()
            }
        }
    }

    private fun showImportGeminiLinkDialog(prefillUrl: String? = null) {
        val autoClipUrl = prefillUrl?.trim().takeIf { !it.isNullOrEmpty() } ?: run {
            val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
            val clipTxt = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            GeminiShareImporter.extractShareUrl(clipTxt).orEmpty()
        }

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
            text = "Импорт чата из Gemini"
            textSize = 18.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        val descTv = TextView(this).apply {
            text = "Вставь публичную ссылку (Поделиться → Создать общедоступную ссылку в Gemini). Чат загрузится целиком, и ты сможешь продолжить его в Niobi."
            textSize = 12.5f
            setLineSpacing(dp(2).toFloat(), 1.08f)
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(6), 0, dp(12))
        }
        card.addView(descTv)

        val input = EditText(this).apply {
            hint = "https://share.gemini.google/..."
            setText(autoClipUrl)
            if (autoClipUrl.isNotEmpty()) setSelection(autoClipUrl.length)
            setTextColor(pal.onSurface)
            setHintTextColor(pal.onSurfaceVariant)
            textSize = 13.5f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            setPadding(dp(13), dp(10), dp(13), dp(10))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        card.addView(input)

        val statusTv = TextView(this).apply {
            textSize = 12.5f
            setTextColor(pal.primary)
            visibility = View.GONE
            setPadding(dp(2), 0, dp(2), dp(10))
        }
        card.addView(statusTv)

        val captchaHost = FrameLayout(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(16).toFloat())
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        card.addView(captchaHost)

        var dlg: AlertDialog? = null
        var importJob: kotlinx.coroutines.Job? = null

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val pasteBtn = createPillButton("Из буфера", pal.surfaceContainerHigh, pal.onSurface).apply {
            textSize = 12.5f
            setPadding(dp(11), dp(9), dp(11), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                val clipTxt = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()?.trim().orEmpty()
                val extracted = GeminiShareImporter.extractShareUrl(clipTxt) ?: clipTxt
                if (extracted.isNotBlank()) {
                    input.setText(extracted)
                    input.setSelection(extracted.length)
                } else {
                    Toast.makeText(this@MainActivity, "Буфер обмена пуст", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val cancelBtn = createPillButton("Отмена", pal.surfaceContainerHigh, pal.onSurfaceVariant).apply {
            textSize = 12.5f
            setPadding(dp(11), dp(9), dp(11), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener {
                importJob?.cancel()
                dlg?.dismiss()
            }
        }
        lateinit var importBtn: TextView
        importBtn = createPillButton("Импортировать", pal.primary, pal.onPrimary).apply {
            textSize = 12.5f
            setPadding(dp(13), dp(9), dp(13), dp(9))
            setOnClickListener {
                val raw = input.text.toString().trim()
                val url = GeminiShareImporter.extractShareUrl(raw)
                if (url == null) {
                    statusTv.setTextColor(pal.onErrorContainer)
                    statusTv.text = "Неверная ссылка. Нужна публичная ссылка вида share.gemini.google/... или g.co/gemini/share/..."
                    statusTv.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                hideKeyboard()
                input.isEnabled = false
                pasteBtn.isEnabled = false
                importBtn.isEnabled = false
                importBtn.alpha = 0.55f
                importBtn.text = "Загрузка..."
                statusTv.setTextColor(pal.primary)
                statusTv.text = "Подключаюсь к Gemini..."
                statusTv.visibility = View.VISIBLE

                importJob = lifecycleScope.launch {
                    val res = GeminiShareImporter.importFromLink(
                        activity = this@MainActivity,
                        rawInput = url,
                        webViewHost = captchaHost,
                        onCaptchaModeChanged = { showCaptcha ->
                            if (!isFinishing && !isDestroyed) {
                                captchaHost.visibility = if (showCaptcha) View.VISIBLE else View.GONE
                                descTv.visibility = if (showCaptcha) View.GONE else View.VISIBLE
                                input.visibility = if (showCaptcha) View.GONE else View.VISIBLE
                                pasteBtn.visibility = if (showCaptcha) View.GONE else View.VISIBLE
                                importBtn.visibility = if (showCaptcha) View.GONE else View.VISIBLE
                            }
                        },
                        onProgress = { msg ->
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) {
                                    statusTv.setTextColor(pal.primary)
                                    statusTv.text = msg
                                }
                            }
                        }
                    )
                    if (isFinishing || isDestroyed) return@launch
                    res.onSuccess { imported ->
                        cancelActiveChatStream()
                        val newSession = ChatHistoryStore.importExternalSession(
                            context = this@MainActivity,
                            title = imported.title,
                            messages = imported.messages
                        )
                        activeSessionId = newSession.id
                        prefs.lastSessionId = activeSessionId
                        isChatMode = true
                        updateModeUi()
                        renderSession(newSession)
                        drawerController.refreshSessions(activeSessionId)
                        dlg?.dismiss()
                        Toast.makeText(
                            this@MainActivity,
                            "Импортировано: ${imported.messages.size} сообщ. (${imported.method})",
                            Toast.LENGTH_LONG
                        ).show()
                    }.onFailure { err ->
                        captchaHost.visibility = View.GONE
                        descTv.visibility = View.VISIBLE
                        input.visibility = View.VISIBLE
                        pasteBtn.visibility = View.VISIBLE
                        importBtn.visibility = View.VISIBLE
                        input.isEnabled = true
                        pasteBtn.isEnabled = true
                        importBtn.isEnabled = true
                        importBtn.alpha = 1f
                        importBtn.text = "Импортировать"
                        statusTv.setTextColor(pal.onErrorContainer)
                        statusTv.text = err.message ?: "Не удалось импортировать чат"
                    }
                }
            }
        }
        btnRow.addView(pasteBtn)
        btnRow.addView(cancelBtn)
        btnRow.addView(importBtn)
        card.addView(btnRow)

        val scrollWrap = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(card)
        }
        val created = AlertDialog.Builder(this).setView(scrollWrap).create()
        dlg = created
        created.setOnDismissListener { importJob?.cancel() }
        created.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        created.show()
        created.window?.clearFlags(
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        )
    }
}
