package com.boogie.agent

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.*

class AssistOverlayActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FROM_SESSION = "from_assist_session"
    }

    private lateinit var prefs: PrefsManager
    private lateinit var pal: ExpressivePalette

    private lateinit var rootFrame: FrameLayout
    private lateinit var scrimView: View
    private lateinit var edgeGlowView: AssistEdgeGlowView
    private lateinit var lassoView: AssistLassoView
    private lateinit var lassoHintPill: TextView
    private lateinit var bottomColumn: LinearLayout
    private lateinit var answerCard: LinearLayout
    private lateinit var answerHeaderTv: TextView
    private lateinit var answerScroll: ScrollView
    private lateinit var answerContentBox: LinearLayout
    private lateinit var answerStreamTv: TextView
    private lateinit var switchAgentBtn: TextView
    private lateinit var attachScroll: HorizontalScrollView
    private lateinit var attachRow: LinearLayout
    private lateinit var modeChipTv: TextView
    private lateinit var lassoBtn: FrameLayout
    private lateinit var lassoIcon: ImageView
    private lateinit var inputEt: EditText
    private lateinit var sendBtn: FrameLayout
    private lateinit var sendIcon: ImageView

    private val pendingAttachments = mutableListOf<ChatAttachment>()
    private var isAgentMode = false
    private var isLassoActive = false
    private var isDismissing = false
    private var activeChatJob: Job? = null
    private var overlaySessionId: String? = null
    private var suggestedGoalText: String = ""
    private var baseBottomInsetPx = 0

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()
    private fun dpF(v: Float): Float = v * density

    private val pickMediaLauncher = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) importPickedUris(uris)
    }

    private val voiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val spoken = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                val cur = inputEt.text?.toString().orEmpty()
                val next = if (cur.isBlank()) spoken else "$cur $spoken"
                inputEt.setText(next)
                inputEt.setSelection(next.length)
                updateSendState()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)

        prefs = PrefsManager(this)
        pal = DynamicTheme.getPalette(this)

        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }

        buildUi()
        setContentView(rootFrame)

        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            baseBottomInsetPx = max(sys.bottom, ime.bottom)
            bottomColumn.setPadding(dp(12), dp(8), dp(12), baseBottomInsetPx + dp(12))
            (lassoHintPill.layoutParams as? FrameLayout.LayoutParams)?.topMargin = sys.top + dp(14)
            lassoHintPill.requestLayout()
            insets
        }

        // Плавный выезд обводки из-за краёв и пульта снизу
        bottomColumn.visibility = View.INVISIBLE
        bottomColumn.post {
            val startY = (bottomColumn.height.takeIf { it > 0 } ?: dp(140)) + dp(56)
            bottomColumn.translationY = startY.toFloat()
            bottomColumn.visibility = View.VISIBLE
            edgeGlowView.setVisibleTarget(true)
            scrimView.animate().alpha(1f).setDuration(240L).start()
            bottomColumn.animate()
                .translationY(0f)
                .setDuration(290L)
                .setInterpolator(DecelerateInterpolator(2.3f))
                .start()
        }
    }

    private fun buildUi() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }

        scrimView = View(this).apply {
            setBackgroundColor(Color.argb(64, 0, 0, 0))
            alpha = 0f
            setOnClickListener {
                if (isLassoActive) {
                    setLassoMode(false)
                } else {
                    dismissSmoothly()
                }
            }
        }
        rootFrame.addView(scrimView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        lassoView = AssistLassoView(this, pal) { rectF ->
            handleLassoSelection(rectF)
        }.apply {
            visibility = View.GONE
        }
        rootFrame.addView(lassoView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        edgeGlowView = AssistEdgeGlowView(this)
        rootFrame.addView(edgeGlowView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        lassoHintPill = TextView(this).apply {
            text = "Обведи область на экране"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.argb(232, Color.red(pal.surfaceContainerHigh), Color.green(pal.surfaceContainerHigh), Color.blue(pal.surfaceContainerHigh)))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), pal.primary)
            }
            elevation = dp(8).toFloat()
            visibility = View.GONE
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(42) }
        }
        rootFrame.addView(lassoHintPill)

        bottomColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setPadding(dp(12), dp(8), dp(12), dp(20))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
            isClickable = true
        }

        // Карточка ответа чата (выезжает над полем ввода при запросе)
        answerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.argb(246, Color.red(pal.bgSurface), Color.green(pal.bgSurface), Color.blue(pal.bgSurface)))
                cornerRadius = dp(26).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            elevation = dp(10).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val ansTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        answerHeaderTv = TextView(this).apply {
            text = "Niobi"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val openInChatBtn = TextView(this).apply {
            text = "В чат ↗"
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = GradientDrawable().apply {
                setColor(pal.secondaryContainer)
                cornerRadius = dp(14).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener { openCurrentSessionInMain() }
        }
        val closeAnsBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(pal.onSurfaceVariant)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
            setOnClickListener {
                activeChatJob?.cancel()
                answerCard.visibility = View.GONE
            }
        }
        ansTop.addView(answerHeaderTv)
        ansTop.addView(openInChatBtn)
        ansTop.addView(closeAnsBtn)
        answerCard.addView(ansTop)

        val maxCardH = (resources.displayMetrics.heightPixels * 0.44f).toInt()
        answerScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = MeasureSpec.makeMeasureSpec(maxCardH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
        }
        answerContentBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        answerStreamTv = TextView(this).apply {
            textSize = 14.5f
            setTextColor(pal.onSurface)
            setLineSpacing(dpF(2f), 1.08f)
            setTextIsSelectable(true)
        }
        answerContentBox.addView(answerStreamTv)
        answerScroll.addView(answerContentBox)
        answerCard.addView(answerScroll)

        switchAgentBtn = TextView(this).apply {
            text = "Запустить задачу в Агенте →"
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onPrimary)
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = GradientDrawable().apply {
                setColor(pal.primary)
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                val goal = suggestedGoalText.ifBlank { inputEt.text?.toString()?.trim().orEmpty() }
                if (goal.isNotEmpty()) launchAgentAndDismiss(goal, pendingAttachments.toList())
            }
        }
        answerCard.addView(switchAgentBtn)
        bottomColumn.addView(answerCard)

        // Верхняя компактная строка над полем ввода: режим Чат/Агент + лента вложений
        val topChipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        modeChipTv = TextView(this).apply {
            text = "Чат • сменить"
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            setPadding(dp(11), dp(5), dp(11), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.argb(236, Color.red(pal.secondaryContainer), Color.green(pal.secondaryContainer), Color.blue(pal.secondaryContainer)))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            setOnClickListener {
                isAgentMode = !isAgentMode
                updateModeChip()
            }
        }
        topChipRow.addView(modeChipTv)
        bottomColumn.addView(topChipRow)

        attachScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        attachRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        attachScroll.addView(attachRow)
        bottomColumn.addView(attachScroll)

        // Главная капсула ввода: [Лассо] [Скрепка] [Поле ввода] [Микрофон] [Отправка]
        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(248, Color.red(pal.surfaceContainer), Color.green(pal.surfaceContainer), Color.blue(pal.surfaceContainer)))
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            elevation = dp(12).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        lassoIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_lasso)
            setColorFilter(pal.onSurface)
            layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        }
        lassoBtn = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.surfaceContainerHigh)
            }
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(4) }
            contentDescription = "Обвести область экрана"
            addView(lassoIcon)
            setOnClickListener { toggleLassoMode() }
        }

        val clipBtn = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.surfaceContainerHigh)
            }
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(6) }
            contentDescription = "Прикрепить медиа или файл"
            addView(ImageView(this@AssistOverlayActivity).apply {
                setImageResource(R.drawable.ic_paperclip)
                setColorFilter(pal.onSurface)
                layoutParams = FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER)
            })
            setOnClickListener {
                setLassoMode(false)
                try { pickMediaLauncher.launch("*/*") } catch (_: Exception) {
                    Toast.makeText(this@AssistOverlayActivity, "Не удалось открыть выбор файлов", Toast.LENGTH_SHORT).show()
                }
            }
        }

        inputEt = EditText(this).apply {
            hint = "Спроси Niobi..."
            setHintTextColor(Color.argb(135, Color.red(pal.onSurfaceVariant), Color.green(pal.onSurfaceVariant), Color.blue(pal.onSurfaceVariant)))
            setTextColor(pal.onSurface)
            textSize = 15f
            background = null
            maxLines = 4
            setPadding(dp(4), dp(8), dp(4), dp(8))
            imeOptions = EditorInfo.IME_ACTION_SEND
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { updateSendState() }
                override fun afterTextChanged(s: Editable?) {}
            })
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitInput()
                    true
                } else false
            }
        }

        val micBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginStart = dp(2) }
            contentDescription = "Голосовой ввод"
            addView(ImageView(this@AssistOverlayActivity).apply {
                setImageResource(R.drawable.ic_mic)
                setColorFilter(pal.onSurfaceVariant)
                layoutParams = FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER)
            })
            setOnClickListener { launchVoiceInput() }
        }

        sendIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_arrow_up)
            setColorFilter(pal.onSurfaceVariant)
            layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        }
        sendBtn = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.surfaceContainerHigh)
            }
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginStart = dp(4) }
            contentDescription = "Отправить"
            addView(sendIcon)
            setOnClickListener { submitInput() }
        }

        dock.addView(lassoBtn)
        dock.addView(clipBtn)
        dock.addView(inputEt)
        dock.addView(micBtn)
        dock.addView(sendBtn)
        bottomColumn.addView(dock)
        rootFrame.addView(bottomColumn)

        updateModeChip()
        updateSendState()
    }

    private fun updateModeChip() {
        if (isAgentMode) {
            modeChipTv.text = "Агент • на экране"
            inputEt.hint = "Задача для агента..."
            (modeChipTv.background as? GradientDrawable)?.setColor(pal.primary)
            modeChipTv.setTextColor(pal.onPrimary)
        } else {
            modeChipTv.text = "Чат • поверх экрана"
            inputEt.hint = "Спроси Niobi..."
            (modeChipTv.background as? GradientDrawable)?.setColor(
                Color.argb(236, Color.red(pal.secondaryContainer), Color.green(pal.secondaryContainer), Color.blue(pal.secondaryContainer))
            )
            modeChipTv.setTextColor(pal.onSecondaryContainer)
        }
    }

    private fun updateSendState() {
        val ready = !inputEt.text.isNullOrBlank() || pendingAttachments.isNotEmpty()
        (sendBtn.background as? GradientDrawable)?.setColor(if (ready) pal.primary else pal.surfaceContainerHigh)
        sendIcon.setColorFilter(if (ready) pal.onPrimary else pal.onSurfaceVariant)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(inputEt.windowToken, 0)
    }

    private fun toggleLassoMode() {
        if (isLassoActive) {
            setLassoMode(false)
            return
        }
        hideKeyboard()
        lifecycleScope.launch {
            var bmp = AssistScreenshotHolder.getFresh()
            if (bmp == null && intent.getBooleanExtra(EXTRA_FROM_SESSION, false)) {
                delay(220L)
                bmp = AssistScreenshotHolder.getFresh()
            }
            if (bmp == null) {
                val svc = AgentAccessibilityService.instance
                if (svc != null) {
                    rootFrame.alpha = 0f
                    delay(55L)
                    bmp = svc.captureRawScreenshot()
                    rootFrame.alpha = 1f
                    if (bmp != null) AssistScreenshotHolder.put(bmp)
                }
            }
            if (bmp == null) {
                Toast.makeText(
                    this@AssistOverlayActivity,
                    "Нет снимка экрана — включи Спец. возможности или выбери Niobi ассистентом",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            setLassoMode(true)
        }
    }

    private fun setLassoMode(active: Boolean) {
        isLassoActive = active
        (lassoBtn.background as? GradientDrawable)?.setColor(if (active) pal.primary else pal.surfaceContainerHigh)
        lassoIcon.setColorFilter(if (active) pal.onPrimary else pal.onSurface)
        if (active) {
            lassoView.resetPath()
            lassoView.visibility = View.VISIBLE
            lassoHintPill.visibility = View.VISIBLE
            lassoHintPill.translationY = -dpF(24f)
            lassoHintPill.alpha = 0f
            lassoHintPill.animate().alpha(1f).translationY(0f).setDuration(220L).start()
        } else {
            lassoView.visibility = View.GONE
            lassoHintPill.animate().alpha(0f).translationY(-dpF(18f)).setDuration(180L)
                .withEndAction { lassoHintPill.visibility = View.GONE }.start()
        }
    }

    private fun handleLassoSelection(selRect: RectF) {
        val bmp = AssistScreenshotHolder.getFresh(maxAgeMs = 120_000L)
        val vw = lassoView.width.toFloat().coerceAtLeast(1f)
        val vh = lassoView.height.toFloat().coerceAtLeast(1f)
        if (bmp == null || bmp.isRecycled) {
            setLassoMode(false)
            return
        }
        lifecycleScope.launch {
            val att = withContext(Dispatchers.IO) {
                try {
                    val sx = bmp.width.toFloat() / vw
                    val sy = bmp.height.toFloat() / vh
                    val pad = dpF(12f)
                    val l = ((selRect.left - pad) * sx).toInt().coerceIn(0, bmp.width - 2)
                    val t = ((selRect.top - pad) * sy).toInt().coerceIn(0, bmp.height - 2)
                    val r = ((selRect.right + pad) * sx).toInt().coerceIn(l + 1, bmp.width)
                    val b = ((selRect.bottom + pad) * sy).toInt().coerceIn(t + 1, bmp.height)
                    val crop = Bitmap.createBitmap(bmp, l, t, r - l, b - t)
                    val tmp = File(cacheDir, "assist_crop_${System.currentTimeMillis()}.jpg")
                    tmp.outputStream().use { out -> crop.compress(Bitmap.CompressFormat.JPEG, 90, out) }
                    crop.recycle()
                    AttachmentManager.importCameraFile(this@AssistOverlayActivity, tmp)
                } catch (_: Exception) {
                    null
                }
            }
            delay(220L)
            setLassoMode(false)
            if (att != null) {
                if (pendingAttachments.size >= 6) pendingAttachments.removeAt(0)
                pendingAttachments.add(att)
                refreshAttachmentsUi()
                inputEt.requestFocus()
            } else {
                Toast.makeText(this@AssistOverlayActivity, "Не удалось вырезать область", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun importPickedUris(uris: List<Uri>) {
        lifecycleScope.launch {
            for (u in uris) {
                if (pendingAttachments.size >= 6) break
                val att = withContext(Dispatchers.IO) { AttachmentManager.importFromUri(this@AssistOverlayActivity, u) }
                if (att != null) pendingAttachments.add(att)
            }
            refreshAttachmentsUi()
        }
    }

    private fun refreshAttachmentsUi() {
        attachRow.removeAllViews()
        if (pendingAttachments.isEmpty()) {
            attachScroll.visibility = View.GONE
            updateSendState()
            return
        }
        attachScroll.visibility = View.VISIBLE
        for (att in pendingAttachments) {
            val wrap = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
            }
            if (att.isImage) {
                val box = FrameLayout(this).apply {
                    background = GradientDrawable().apply {
                        setColor(pal.surfaceContainerHigh)
                        cornerRadius = dp(14).toFloat()
                        setStroke(dp(1), pal.primary)
                    }
                    clipToOutline = true
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
                        }
                    }
                    layoutParams = FrameLayout.LayoutParams(dp(58), dp(58))
                    setOnClickListener { AttachmentManager.openAttachment(this@AssistOverlayActivity, att, pal) }
                }
                val iv = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                lifecycleScope.launch {
                    val b = withContext(Dispatchers.IO) { AttachmentManager.loadThumbnail(att.localPath, 180) }
                    if (b != null && !isFinishing) iv.setImageBitmap(b)
                }
                box.addView(iv)
                wrap.addView(box)
            } else {
                val chip = TextView(this).apply {
                    text = att.name
                    textSize = 12f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    maxWidth = dp(150)
                    setTextColor(pal.onSurface)
                    setPadding(dp(10), dp(10), dp(24), dp(10))
                    background = GradientDrawable().apply {
                        setColor(pal.surfaceContainerHigh)
                        cornerRadius = dp(14).toFloat()
                        setStroke(dp(1), pal.outlineVariant)
                    }
                }
                wrap.addView(chip)
            }
            val rm = ImageView(this).apply {
                setImageResource(R.drawable.ic_close)
                setColorFilter(pal.onPrimary)
                setPadding(dp(3), dp(3), dp(3), dp(3))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(210, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary)))
                }
                layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(2); marginEnd = dp(2)
                }
                setOnClickListener {
                    pendingAttachments.remove(att)
                    refreshAttachmentsUi()
                }
            }
            wrap.addView(rm)
            attachRow.addView(wrap)
        }
        updateSendState()
    }

    private fun launchVoiceInput() {
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Говори, Niobi слушает...")
            }
            voiceLauncher.launch(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Голосовой ввод недоступен на устройстве", Toast.LENGTH_SHORT).show()
        }
    }

    private fun submitInput() {
        val rawText = inputEt.text?.toString()?.trim().orEmpty()
        val atts = pendingAttachments.toList()
        if (rawText.isEmpty() && atts.isEmpty()) return

        hideKeyboard()
        if (isLassoActive) setLassoMode(false)

        if (isAgentMode) {
            val goal = rawText.ifEmpty { "Проанализируй выделенную область экрана и выполни задачу" }
            launchAgentAndDismiss(goal, atts)
            return
        }

        val prompt = rawText.ifEmpty { "Что изображено на этом фрагменте? Объясни кратко и по сути." }
        inputEt.setText("")
        pendingAttachments.clear()
        refreshAttachmentsUi()
        runOverlayChat(prompt, atts)
    }

    private fun runOverlayChat(prompt: String, atts: List<ChatAttachment>) {
        activeChatJob?.cancel()
        val sid = overlaySessionId ?: ChatHistoryStore.createNewSession(this).id.also { overlaySessionId = it }
        val prior = ChatHistoryStore.getSession(this, sid)?.messages?.toList().orEmpty()
        ChatHistoryStore.appendUserMessage(this, sid, prompt, atts)

        switchAgentBtn.visibility = View.GONE
        answerHeaderTv.text = "Niobi • думаю..."
        answerContentBox.removeAllViews()
        answerStreamTv.text = "..."
        answerContentBox.addView(answerStreamTv)
        if (answerCard.visibility != View.VISIBLE) {
            answerCard.visibility = View.VISIBLE
            answerCard.alpha = 0f
            answerCard.translationY = dpF(24f)
            answerCard.animate().alpha(1f).translationY(0f).setDuration(230L).start()
        }

        activeChatJob = lifecycleScope.launch {
            val sb = StringBuilder()
            val res = GeminiChatClient.streamReply(
                context = this@AssistOverlayActivity,
                prefs = prefs,
                history = prior,
                userPrompt = prompt,
                attachments = atts
            ) { delta ->
                sb.append(delta)
                runOnUiThread {
                    answerStreamTv.text = sb.toString()
                    answerScroll.post { answerScroll.fullScroll(View.FOCUS_DOWN) }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            val header = if (res.modelUsed.isNotBlank()) "${res.providerName} • ${res.modelUsed}" else res.providerName
            answerHeaderTv.text = header
            val finalReply = res.reply.ifBlank { sb.toString() }
            MarkdownRenderer.renderInto(this@AssistOverlayActivity, answerContentBox, finalReply, pal, isSelectable = true)
            if (res.suggestSwitchToAgent) {
                suggestedGoalText = res.suggestedAgentGoal.ifBlank { prompt }
                switchAgentBtn.visibility = View.VISIBLE
            }
            ChatHistoryStore.appendAgentReport(
                context = this@AssistOverlayActivity,
                sessionId = sid,
                header = header,
                body = finalReply,
                detailedLogs = res.detailedLogs,
                attachments = res.generatedAttachments,
                modelUsed = res.modelUsed,
                latencyMs = res.latencyMs,
                isFallback = res.isFallback,
                searchQueries = res.searchQueries
            )
        }
    }

    private fun launchAgentAndDismiss(goal: String, atts: List<ChatAttachment>) {
        val svc = AgentAccessibilityService.instance
        if (svc == null) {
            Toast.makeText(this, "Сначала включи Спец. возможности для Агента", Toast.LENGTH_LONG).show()
            return
        }
        dismissSmoothly {
            svc.startGoal(goal, attachments = atts)
        }
    }

    private fun openCurrentSessionInMain() {
        val sid = overlaySessionId
        if (!sid.isNullOrBlank()) prefs.lastSessionId = sid
        dismissSmoothly {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                if (!sid.isNullOrBlank()) putExtra(MainActivity.EXTRA_OPEN_SESSION_ID, sid)
            }
            startActivity(intent)
        }
    }

    private fun dismissSmoothly(afterDismiss: (() -> Unit)? = null) {
        if (isDismissing) return
        isDismissing = true
        hideKeyboard()
        activeChatJob?.cancel()
        if (isLassoActive) setLassoMode(false)
        edgeGlowView.setVisibleTarget(false)
        scrimView.animate().alpha(0f).setDuration(240L).start()
        val endY = (bottomColumn.height.takeIf { it > 0 } ?: dp(180)) + dp(64)
        bottomColumn.animate()
            .translationY(endY.toFloat())
            .setDuration(250L)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .withEndAction {
                afterDismiss?.invoke()
                finish()
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
            .start()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (isLassoActive) {
            setLassoMode(false)
            return
        }
        dismissSmoothly()
    }

    override fun onDestroy() {
        activeChatJob?.cancel()
        super.onDestroy()
    }

    private class AssistEdgeGlowView(ctx: Context) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private fun dp(v: Float) = v * d

        private var sweepShader: SweepGradient? = null
        private var sweepColors = IntArray(6)
        private val shaderMatrix = Matrix()
        private var lastW = 0
        private var lastH = 0
        private var cornerRadiusPx = dp(28f)

        private var targetOn = false
        private var progress = 0f
        private var lastFrameMs = 0L

        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val rectF = RectF()

        init {
            val pal = DynamicTheme.getPalette(ctx)
            val hsl = AgentEffectsOverlay.colorToHsl(pal.primary)
            val h = hsl[0]
            val s = hsl[1].coerceIn(0.35f, 0.92f)
            val l = hsl[2].coerceIn(0.50f, 0.85f)
            val c1 = AgentEffectsOverlay.hslToColor((h - 18f + 360f) % 360f, (s + 0.14f).coerceAtMost(1f), (l + 0.12f).coerceAtMost(0.94f))
            val c2 = AgentEffectsOverlay.hslToColor(h, (s + 0.08f).coerceAtMost(1f), l)
            val c3 = AgentEffectsOverlay.hslToColor((h + 20f) % 360f, (s + 0.18f).coerceAtMost(1f), (l - 0.10f).coerceAtLeast(0.38f))
            val c4 = AgentEffectsOverlay.hslToColor((h + 6f) % 360f, (s * 0.78f).coerceAtLeast(0.28f), (l + 0.16f).coerceAtMost(0.96f))
            val c5 = AgentEffectsOverlay.hslToColor((h - 10f + 360f) % 360f, (s + 0.12f).coerceAtMost(1f), (l - 0.06f).coerceAtLeast(0.42f))
            sweepColors = intArrayOf(c1, c2, c3, c4, c5, c1)
            isClickable = false
            isFocusable = false
        }

        fun setVisibleTarget(on: Boolean) {
            targetOn = on
            postInvalidateOnAnimation()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val rc = rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
                    if (rc != null && rc.radius > 0) cornerRadiusPx = rc.radius.toFloat()
                } catch (_: Exception) {}
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width
            val h = height
            if (w <= 0 || h <= 0) return
            if (w != lastW || h != lastH || sweepShader == null) {
                lastW = w
                lastH = h
                sweepShader = SweepGradient(w * 0.5f, h * 0.5f, sweepColors, null)
            }
            val now = SystemClock.uptimeMillis()
            val dtSec = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs).coerceIn(1L, 80L) / 1000f)
            lastFrameMs = now

            val target = if (targetOn) 1f else 0f
            progress = if (progress < target) min(target, progress + dtSec * 3.2f) else max(target, progress - dtSec * 3.4f)

            if (progress > 0.005f) {
                val ease = if (targetOn) {
                    val inv = 1f - progress
                    1f - inv * inv * inv
                } else {
                    progress * progress * (3f - 2f * progress)
                }
                val angle = ((now % 6400L) / 6400f) * 360f
                val pulse = 0.5f + 0.5f * sin((now / 1000.0) * (2.0 * PI / 2.2)).toFloat()
                val breathe = 0.78f + 0.22f * pulse
                shaderMatrix.reset()
                shaderMatrix.setRotate(angle, w * 0.5f, h * 0.5f)
                sweepShader?.setLocalMatrix(shaderMatrix)
                borderPaint.shader = sweepShader

                val maxSpread = dp(17f) * (0.88f + 0.16f * pulse)
                val slideOutDist = maxSpread * 1.18f + dp(10f)
                val slideOffset = -(1f - ease) * slideOutDist
                val vis = (ease * 1.35f).coerceIn(0f, 1f)

                for (i in 5 downTo 1) {
                    val frac = i / 5f
                    val strokeW = maxSpread * frac
                    borderPaint.strokeWidth = strokeW
                    borderPaint.alpha = ((1f - frac * 0.78f) * 0.44f * vis * breathe * 255f).toInt().coerceIn(0, 255)
                    val inset = strokeW * 0.36f + slideOffset
                    rectF.set(inset, inset, w - inset, h - inset)
                    val r = (cornerRadiusPx - inset * 0.5f).coerceAtLeast(dp(12f))
                    canvas.drawRoundRect(rectF, r, r, borderPaint)
                }
                borderPaint.strokeWidth = dp(2.4f) * (0.9f + 0.22f * pulse)
                borderPaint.alpha = (vis * (195 + 50 * pulse)).toInt().coerceIn(0, 255)
                val edgeInset = dp(1.2f) + slideOffset
                rectF.set(edgeInset, edgeInset, w - edgeInset, h - edgeInset)
                val edgeR = (cornerRadiusPx - slideOffset * 0.5f).coerceAtLeast(dp(12f))
                canvas.drawRoundRect(rectF, edgeR, edgeR, borderPaint)
            }
            if (targetOn || progress > 0.005f) {
                postInvalidateOnAnimation()
            } else {
                lastFrameMs = 0L
            }
        }
    }

    private class AssistLassoView(
        ctx: Context,
        pal: ExpressivePalette,
        private val onSelected: (RectF) -> Unit
    ) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private fun dp(v: Float) = v * d

        private val drawPath = Path()
        private var minX = Float.MAX_VALUE
        private var minY = Float.MAX_VALUE
        private var maxX = 0f
        private var maxY = 0f
        private var hasPoints = false
        private var flashRect: RectF? = null
        private var flashStartMs = 0L

        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = pal.primary
            strokeWidth = dp(11f)
            alpha = 115
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
            strokeWidth = dp(3.4f)
            alpha = 240
        }
        private val boxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = pal.primary
        }

        fun resetPath() {
            drawPath.reset()
            hasPoints = false
            flashRect = null
            invalidate()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x
            val y = event.y
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    drawPath.reset()
                    drawPath.moveTo(x, y)
                    minX = x; maxX = x; minY = y; maxY = y
                    hasPoints = true
                    flashRect = null
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!hasPoints) return false
                    drawPath.lineTo(x, y)
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!hasPoints) return false
                    hasPoints = false
                    var l = minX; var t = minY; var r = maxX; var b = maxY
                    if (r - l < dp(36f) && b - t < dp(36f)) {
                        val half = dp(78f)
                        l = (x - half).coerceAtLeast(0f)
                        r = (x + half).coerceAtMost(width.toFloat())
                        t = (y - half).coerceAtLeast(0f)
                        b = (y + half).coerceAtMost(height.toFloat())
                    }
                    val rect = RectF(l, t, r, b)
                    flashRect = rect
                    flashStartMs = SystemClock.uptimeMillis()
                    drawPath.reset()
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    postInvalidateOnAnimation()
                    onSelected(rect)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.argb(68, 0, 0, 0))
            if (hasPoints) {
                canvas.drawPath(drawPath, glowPaint)
                canvas.drawPath(drawPath, corePaint)
            }
            val fr = flashRect
            if (fr != null) {
                val el = SystemClock.uptimeMillis() - flashStartMs
                if (el < 280L) {
                    val a = (1f - el / 280f).coerceIn(0f, 1f)
                    boxFillPaint.alpha = (a * 55f).toInt()
                    canvas.drawRoundRect(fr, dp(16f), dp(16f), boxFillPaint)
                    glowPaint.alpha = (a * 160f).toInt()
                    canvas.drawRoundRect(fr, dp(16f), dp(16f), glowPaint)
                    corePaint.alpha = (a * 245f).toInt()
                    canvas.drawRoundRect(fr, dp(16f), dp(16f), corePaint)
                    glowPaint.alpha = 115
                    corePaint.alpha = 240
                    postInvalidateOnAnimation()
                } else {
                    flashRect = null
                }
            }
        }
    }
}

    private fun updateModeChip() {
        if (isAgentMode) {
            modeChipTv.text = "Агент • на экране"
            inputEt.hint = "Задача для агента..."
            (modeChipTv.background as? GradientDrawable)?.setColor(pal.primary)
            modeChipTv.setTextColor(pal.onPrimary)
        } else {
            modeChipTv.text = "Чат • поверх экрана"
            inputEt.hint = "Спроси Niobi..."
            (modeChipTv.background as? GradientDrawable)?.setColor(
                Color.argb(236, Color.red(pal.secondaryContainer), Color.green(pal.secondaryContainer), Color.blue(pal.secondaryContainer))
            )
            modeChipTv.setTextColor(pal.onSecondaryContainer)
        }
    }

    private fun updateSendState() {
        val ready = !inputEt.text.isNullOrBlank() || pendingAttachments.isNotEmpty()
        (sendBtn.background as? GradientDrawable)?.setColor(if (ready) pal.primary else pal.surfaceContainerHigh)
        sendIcon.setColorFilter(if (ready) pal.onPrimary else pal.onSurfaceVariant)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(inputEt.windowToken, 0)
    }

    private fun toggleLassoMode() {
        if (isLassoActive) {
            setLassoMode(false)
            return
        }
        hideKeyboard()
        lifecycleScope.launch {
            var bmp = AssistScreenshotHolder.getFresh()
            if (bmp == null && intent.getBooleanExtra(EXTRA_FROM_SESSION, false)) {
                delay(220L)
                bmp = AssistScreenshotHolder.getFresh()
            }
            if (bmp == null) {
                val svc = AgentAccessibilityService.instance
                if (svc != null) {
                    rootFrame.alpha = 0f
                    delay(55L)
                    bmp = svc.captureRawScreenshot()
                    rootFrame.alpha = 1f
                    if (bmp != null) AssistScreenshotHolder.put(bmp)
                }
            }
            if (bmp == null) {
                Toast.makeText(
                    this@AssistOverlayActivity,
                    "Нет снимка экрана — включи Спец. возможности или выбери Niobi ассистентом",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            setLassoMode(true)
        }
    }

    private fun setLassoMode(active: Boolean) {
        isLassoActive = active
        (lassoBtn.background as? GradientDrawable)?.setColor(if (active) pal.primary else pal.surfaceContainerHigh)
        lassoIcon.setColorFilter(if (active) pal.onPrimary else pal.onSurface)
        if (active) {
            lassoView.resetPath()
            lassoView.visibility = View.VISIBLE
            lassoHintPill.visibility = View.VISIBLE
            lassoHintPill.translationY = -dpF(24f)
            lassoHintPill.alpha = 0f
            lassoHintPill.animate().alpha(1f).translationY(0f).setDuration(220L).start()
        } else {
            lassoView.visibility = View.GONE
            lassoHintPill.animate().alpha(0f).translationY(-dpF(18f)).setDuration(180L)
                .withEndAction { lassoHintPill.visibility = View.GONE }.start()
        }
    }

    private fun handleLassoSelection(selRect: RectF) {
        val bmp = AssistScreenshotHolder.getFresh(maxAgeMs = 120_000L)
        val vw = lassoView.width.toFloat().coerceAtLeast(1f)
        val vh = lassoView.height.toFloat().coerceAtLeast(1f)
        if (bmp == null || bmp.isRecycled) {
            setLassoMode(false)
            return
        }
        lifecycleScope.launch {
            val att = withContext(Dispatchers.IO) {
                try {
                    val sx = bmp.width.toFloat() / vw
                    val sy = bmp.height.toFloat() / vh
                    val pad = dpF(12f)
                    val l = ((selRect.left - pad) * sx).toInt().coerceIn(0, bmp.width - 2)
                    val t = ((selRect.top - pad) * sy).toInt().coerceIn(0, bmp.height - 2)
                    val r = ((selRect.right + pad) * sx).toInt().coerceIn(l + 1, bmp.width)
                    val b = ((selRect.bottom + pad) * sy).toInt().coerceIn(t + 1, bmp.height)
                    val crop = Bitmap.createBitmap(bmp, l, t, r - l, b - t)
                    val tmp = File(cacheDir, "assist_crop_${System.currentTimeMillis()}.jpg")
                    tmp.outputStream().use { out -> crop.compress(Bitmap.CompressFormat.JPEG, 90, out) }
                    crop.recycle()
                    AttachmentManager.importCameraFile(this@AssistOverlayActivity, tmp)
                } catch (_: Exception) {
                    null
                }
            }
            delay(220L)
            setLassoMode(false)
            if (att != null) {
                if (pendingAttachments.size >= 6) pendingAttachments.removeAt(0)
                pendingAttachments.add(att)
                refreshAttachmentsUi()
                inputEt.requestFocus()
            } else {
                Toast.makeText(this@AssistOverlayActivity, "Не удалось вырезать область", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun importPickedUris(uris: List<Uri>) {
        lifecycleScope.launch {
            for (u in uris) {
                if (pendingAttachments.size >= 6) break
                val att = withContext(Dispatchers.IO) { AttachmentManager.importFromUri(this@AssistOverlayActivity, u) }
                if (att != null) pendingAttachments.add(att)
            }
            refreshAttachmentsUi()
        }
    }

    private fun refreshAttachmentsUi() {
        attachRow.removeAllViews()
        if (pendingAttachments.isEmpty()) {
            attachScroll.visibility = View.GONE
            updateSendState()
            return
        }
        attachScroll.visibility = View.VISIBLE
        for (att in pendingAttachments) {
            val wrap = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
            }
            if (att.isImage) {
                val box = FrameLayout(this).apply {
                    background = GradientDrawable().apply {
                        setColor(pal.surfaceContainerHigh)
                        cornerRadius = dp(14).toFloat()
                        setStroke(dp(1), pal.primary)
                    }
                    clipToOutline = true
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
                        }
                    }
                    layoutParams = FrameLayout.LayoutParams(dp(58), dp(58))
                    setOnClickListener { AttachmentManager.openAttachment(this@AssistOverlayActivity, att, pal) }
                }
                val iv = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                lifecycleScope.launch {
                    val b = withContext(Dispatchers.IO) { AttachmentManager.loadThumbnail(att.localPath, 180) }
                    if (b != null && !isFinishing) iv.setImageBitmap(b)
                }
                box.addView(iv)
                wrap.addView(box)
            } else {
                val chip = TextView(this).apply {
                    text = att.name
                    textSize = 12f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    maxWidth = dp(150)
                    setTextColor(pal.onSurface)
                    setPadding(dp(10), dp(10), dp(24), dp(10))
                    background = GradientDrawable().apply {
                        setColor(pal.surfaceContainerHigh)
                        cornerRadius = dp(14).toFloat()
                        setStroke(dp(1), pal.outlineVariant)
                    }
                }
                wrap.addView(chip)
            }
            val rm = ImageView(this).apply {
                setImageResource(R.drawable.ic_close)
                setColorFilter(pal.onPrimary)
                setPadding(dp(3), dp(3), dp(3), dp(3))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(210, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary)))
                }
                layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(2); marginEnd = dp(2)
                }
                setOnClickListener {
                    pendingAttachments.remove(att)
                    refreshAttachmentsUi()
                }
            }
            wrap.addView(rm)
            attachRow.addView(wrap)
        }
        updateSendState()
    }

    private fun launchVoiceInput() {
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Говори, Niobi слушает...")
            }
            voiceLauncher.launch(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Голосовой ввод недоступен на устройстве", Toast.LENGTH_SHORT).show()
        }
    }

    private fun submitInput() {
        val rawText = inputEt.text?.toString()?.trim().orEmpty()
        val atts = pendingAttachments.toList()
        if (rawText.isEmpty() && atts.isEmpty()) return

        hideKeyboard()
        if (isLassoActive) setLassoMode(false)

        if (isAgentMode) {
            val goal = rawText.ifEmpty { "Проанализируй выделенную область экрана и выполни задачу" }
            launchAgentAndDismiss(goal, atts)
            return
        }

        val prompt = rawText.ifEmpty { "Что изображено на этом фрагменте? Объясни кратко и по сути." }
        inputEt.setText("")
        pendingAttachments.clear()
        refreshAttachmentsUi()
        runOverlayChat(prompt, atts)
    }

    private fun runOverlayChat(prompt: String, atts: List<ChatAttachment>) {
        activeChatJob?.cancel()
        val sid = overlaySessionId ?: ChatHistoryStore.createNewSession(this).id.also { overlaySessionId = it }
        val prior = ChatHistoryStore.getSession(this, sid)?.messages?.toList().orEmpty()
        ChatHistoryStore.appendUserMessage(this, sid, prompt, atts)

        switchAgentBtn.visibility = View.GONE
        answerHeaderTv.text = "Niobi • думаю..."
        answerContentBox.removeAllViews()
        answerStreamTv.text = "..."
        answerContentBox.addView(answerStreamTv)
        if (answerCard.visibility != View.VISIBLE) {
            answerCard.visibility = View.VISIBLE
            answerCard.alpha = 0f
            answerCard.translationY = dpF(24f)
            answerCard.animate().alpha(1f).translationY(0f).setDuration(230L).start()
        }

        activeChatJob = lifecycleScope.launch {
            val sb = StringBuilder()
            val res = GeminiChatClient.streamReply(
                context = this@AssistOverlayActivity,
                prefs = prefs,
                history = prior,
                userPrompt = prompt,
                attachments = atts
            ) { delta ->
                sb.append(delta)
                runOnUiThread {
                    answerStreamTv.text = sb.toString()
                    answerScroll.post { answerScroll.fullScroll(View.FOCUS_DOWN) }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            val header = if (res.modelUsed.isNotBlank()) "${res.providerName} • ${res.modelUsed}" else res.providerName
            answerHeaderTv.text = header
            val finalReply = res.reply.ifBlank { sb.toString() }
            MarkdownRenderer.renderInto(this@AssistOverlayActivity, answerContentBox, finalReply, pal, isSelectable = true)
            if (res.suggestSwitchToAgent) {
                suggestedGoalText = res.suggestedAgentGoal.ifBlank { prompt }
                switchAgentBtn.visibility = View.VISIBLE
            }
            ChatHistoryStore.appendAgentReport(
                context = this@AssistOverlayActivity,
                sessionId = sid,
                header = header,
                body = finalReply,
                detailedLogs = res.detailedLogs,
                attachments = res.generatedAttachments,
                modelUsed = res.modelUsed,
                latencyMs = res.latencyMs,
                isFallback = res.isFallback,
                searchQueries = res.searchQueries
            )
        }
    }

    private fun launchAgentAndDismiss(goal: String, atts: List<ChatAttachment>) {
        val svc = AgentAccessibilityService.instance
        if (svc == null) {
            Toast.makeText(this, "Сначала включи Спец. возможности для Агента", Toast.LENGTH_LONG).show()
            return
        }
        dismissSmoothly {
            svc.startGoal(goal, attachments = atts)
        }
    }

    private fun openCurrentSessionInMain() {
        val sid = overlaySessionId
        if (!sid.isNullOrBlank()) prefs.lastSessionId = sid
        dismissSmoothly {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                if (!sid.isNullOrBlank()) putExtra(MainActivity.EXTRA_OPEN_SESSION_ID, sid)
            }
            startActivity(intent)
        }
    }

    private fun dismissSmoothly(afterDismiss: (() -> Unit)? = null) {
        if (isDismissing) return
        isDismissing = true
        hideKeyboard()
        activeChatJob?.cancel()
        if (isLassoActive) setLassoMode(false)
        edgeGlowView.setVisibleTarget(false)
        scrimView.animate().alpha(0f).setDuration(240L).start()
        val endY = (bottomColumn.height.takeIf { it > 0 } ?: dp(180)) + dp(64)
        bottomColumn.animate()
            .translationY(endY.toFloat())
            .setDuration(250L)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .withEndAction {
                afterDismiss?.invoke()
                finish()
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
            .start()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (isLassoActive) {
            setLassoMode(false)
            return
        }
        dismissSmoothly()
    }

    override fun onDestroy() {
        activeChatJob?.cancel()
        super.onDestroy()
    }

    private class AssistEdgeGlowView(ctx: Context) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private fun dp(v: Float) = v * d

        private var sweepShader: SweepGradient? = null
        private var sweepColors = IntArray(6)
        private val shaderMatrix = Matrix()
        private var lastW = 0
        private var lastH = 0
        private var cornerRadiusPx = dp(28f)

        private var targetOn = false
        private var progress = 0f
        private var lastFrameMs = 0L

        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val rectF = RectF()

        init {
            val pal = DynamicTheme.getPalette(ctx)
            val hsl = AgentEffectsOverlay.colorToHsl(pal.primary)
            val h = hsl[0]
            val s = hsl[1].coerceIn(0.35f, 0.92f)
            val l = hsl[2].coerceIn(0.50f, 0.85f)
            val c1 = AgentEffectsOverlay.hslToColor((h - 18f + 360f) % 360f, (s + 0.14f).coerceAtMost(1f), (l + 0.12f).coerceAtMost(0.94f))
            val c2 = AgentEffectsOverlay.hslToColor(h, (s + 0.08f).coerceAtMost(1f), l)
            val c3 = AgentEffectsOverlay.hslToColor((h + 20f) % 360f, (s + 0.18f).coerceAtMost(1f), (l - 0.10f).coerceAtLeast(0.38f))
            val c4 = AgentEffectsOverlay.hslToColor((h + 6f) % 360f, (s * 0.78f).coerceAtLeast(0.28f), (l + 0.16f).coerceAtMost(0.96f))
            val c5 = AgentEffectsOverlay.hslToColor((h - 10f + 360f) % 360f, (s + 0.12f).coerceAtMost(1f), (l - 0.06f).coerceAtLeast(0.42f))
            sweepColors = intArrayOf(c1, c2, c3, c4, c5, c1)
            isClickable = false
            isFocusable = false
        }

        fun setVisibleTarget(on: Boolean) {
            targetOn = on
            postInvalidateOnAnimation()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val rc = rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
                    if (rc != null && rc.radius > 0) cornerRadiusPx = rc.radius.toFloat()
                } catch (_: Exception) {}
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width
            val h = height
            if (w <= 0 || h <= 0) return
            if (w != lastW || h != lastH || sweepShader == null) {
                lastW = w
                lastH = h
                sweepShader = SweepGradient(w * 0.5f, h * 0.5f, sweepColors, null)
            }
            val now = SystemClock.uptimeMillis()
            val dtSec = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs).coerceIn(1L, 80L) / 1000f)
            lastFrameMs = now

            val target = if (targetOn) 1f else 0f
            progress = if (progress < target) min(target, progress + dtSec * 3.2f) else max(target, progress - dtSec * 3.4f)

            if (progress > 0.005f) {
                val ease = if (targetOn) {
                    val inv = 1f - progress
                    1f - inv * inv * inv
                } else {
                    progress * progress * (3f - 2f * progress)
                }
                val angle = ((now % 6400L) / 6400f) * 360f
                val pulse = 0.5f + 0.5f * sin((now / 1000.0) * (2.0 * PI / 2.2)).toFloat()
                val breathe = 0.78f + 0.22f * pulse
                shaderMatrix.reset()
                shaderMatrix.setRotate(angle, w * 0.5f, h * 0.5f)
                sweepShader?.setLocalMatrix(shaderMatrix)
                borderPaint.shader = sweepShader

                val maxSpread = dp(17f) * (0.88f + 0.16f * pulse)
                val slideOutDist = maxSpread * 1.18f + dp(10f)
                val slideOffset = -(1f - ease) * slideOutDist
                val vis = (ease * 1.35f).coerceIn(0f, 1f)

                for (i in 5 downTo 1) {
                    val frac = i / 5f
                    val strokeW = maxSpread * frac
                    borderPaint.strokeWidth = strokeW
                    borderPaint.alpha = ((1f - frac * 0.78f) * 0.44f * vis * breathe * 255f).toInt().coerceIn(0, 255)
                    val inset = strokeW * 0.36f + slideOffset
                    rectF.set(inset, inset, w - inset, h - inset)
                    val r = (cornerRadiusPx - inset * 0.5f).coerceAtLeast(dp(12f))
                    canvas.drawRoundRect(rectF, r, r, borderPaint)
                }
                borderPaint.strokeWidth = dp(2.4f) * (0.9f + 0.22f * pulse)
                borderPaint.alpha = (vis * (195 + 50 * pulse)).toInt().coerceIn(0, 255)
                val edgeInset = dp(1.2f) + slideOffset
                rectF.set(edgeInset, edgeInset, w - edgeInset, h - edgeInset)
                val edgeR = (cornerRadiusPx - slideOffset * 0.5f).coerceAtLeast(dp(12f))
                canvas.drawRoundRect(rectF, edgeR, edgeR, borderPaint)
            }
            if (targetOn || progress > 0.005f) {
                postInvalidateOnAnimation()
            } else {
                lastFrameMs = 0L
            }
        }
    }

    private class AssistLassoView(
        ctx: Context,
        pal: ExpressivePalette,
        private val onSelected: (RectF) -> Unit
    ) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private fun dp(v: Float) = v * d

        private val drawPath = Path()
        private var minX = Float.MAX_VALUE
        private var minY = Float.MAX_VALUE
        private var maxX = 0f
        private var maxY = 0f
        private var hasPoints = false
        private var flashRect: RectF? = null
        private var flashStartMs = 0L

        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = pal.primary
            strokeWidth = dp(11f)
            alpha = 115
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
            strokeWidth = dp(3.4f)
            alpha = 240
        }
        private val boxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = pal.primary
        }

        fun resetPath() {
            drawPath.reset()
            hasPoints = false
            flashRect = null
            invalidate()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x
            val y = event.y
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    drawPath.reset()
                    drawPath.moveTo(x, y)
                    minX = x; maxX = x; minY = y; maxY = y
                    hasPoints = true
                    flashRect = null
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!hasPoints) return false
                    drawPath.lineTo(x, y)
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!hasPoints) return false
                    hasPoints = false
                    var l = minX; var t = minY; var r = maxX; var b = maxY
                    if (r - l < dp(36f) && b - t < dp(36f)) {
                        val half = dp(78f)
                        l = (x - half).coerceAtLeast(0f)
                        r = (x + half).coerceAtMost(width.toFloat())
                        t = (y - half).coerceAtLeast(0f)
                        b = (y + half).coerceAtMost(height.toFloat())
                    }
                    val rect = RectF(l, t, r, b)
                    flashRect = rect
                    flashStartMs = SystemClock.uptimeMillis()
                    drawPath.reset()
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    postInvalidateOnAnimation()
                    onSelected(rect)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.argb(68, 0, 0, 0))
            if (hasPoints) {
                canvas.drawPath(drawPath, glowPaint)
                canvas.drawPath(drawPath, corePaint)
            }
            val fr = flashRect
            if (fr != null) {
                val el = SystemClock.uptimeMillis() - flashStartMs
                if (el < 280L) {
                    val a = (1f - el / 280f).coerceIn(0f, 1f)
                    boxFillPaint.alpha = (a * 55f).toInt()
                    canvas.drawRoundRect(fr, dp(16f), dp(16f), boxFillPaint)
                    glowPaint.alpha = (a * 160f).toInt()
                    canvas.drawRoundRect(fr, dp(16f), dp(16f), glowPaint)
                    corePaint.alpha = (a * 245f).toInt()
                    canvas.drawRoundRect(fr, dp(16f), dp(16f), corePaint)
                    glowPaint.alpha = 115
                    corePaint.alpha = 240
                    postInvalidateOnAnimation()
                } else {
                    flashRect = null
                }
            }
        }
    }
}
