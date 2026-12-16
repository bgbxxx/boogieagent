package com.boogie.agent

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import androidx.core.view.WindowInsetsAnimationCompat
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
    private lateinit var feedCard: LinearLayout
    private lateinit var feedHeaderTv: TextView
    private lateinit var feedScroll: ScrollView
    private lateinit var feedList: LinearLayout
    private lateinit var attachScroll: HorizontalScrollView
    private lateinit var attachRow: LinearLayout
    private lateinit var modeChipTv: TextView
    private lateinit var historyChipTv: TextView
    private lateinit var lassoBtn: FrameLayout
    private lateinit var lassoIcon: ImageView
    private lateinit var inputEt: EditText
    private lateinit var sendBtn: FrameLayout
    private lateinit var sendIcon: ImageView

    private val pendingAttachments = mutableListOf<ChatAttachment>()
    private var isAgentMode = false
    private var isLassoActive = false
    private var isDismissing = false
    private var hasEntered = false
    private var isImeAnimating = false
    private var topInsetPx = 0
    private var navBottomPx = 0
    private var currentImeLiftPx = 0
    private var feedMaxHeightPx = 0

    private var activeChatJob: Job? = null
    private var activeReveal: CloudRevealController? = null
    private var overlaySessionId: String? = null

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
        feedMaxHeightPx = (resources.displayMetrics.heightPixels * 0.52f).toInt()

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
        setupSmoothInsets()

        bottomColumn.visibility = View.INVISIBLE
        bottomColumn.post {
            val startY = (bottomColumn.height.takeIf { it > 0 } ?: dp(140)) + dp(56)
            bottomColumn.translationY = startY.toFloat()
            bottomColumn.visibility = View.VISIBLE
            edgeGlowView.setVisibleTarget(true)
            scrimView.animate().alpha(1f).setDuration(240L).start()
            bottomColumn.animate()
                .translationY(-currentImeLiftPx.toFloat())
                .setDuration(290L)
                .setInterpolator(DecelerateInterpolator(2.3f))
                .withEndAction { hasEntered = true }
                .start()
        }
    }

    private fun setupSmoothInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            topInsetPx = sys.top
            navBottomPx = sys.bottom
            bottomColumn.setPadding(dp(12), dp(8), dp(12), navBottomPx + dp(12))
            (lassoHintPill.layoutParams as? FrameLayout.LayoutParams)?.topMargin = topInsetPx + dp(14)
            lassoHintPill.requestLayout()
            if (!isImeAnimating && !isDismissing && hasEntered) {
                val lift = (ime.bottom - navBottomPx).coerceAtLeast(0)
                currentImeLiftPx = lift
                bottomColumn.translationY = -lift.toFloat()
                updateFeedMaxHeight()
            }
            insets
        }

        ViewCompat.setWindowInsetsAnimationCallback(
            rootFrame,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_STOP) {
                override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                    if ((animation.typeMask and WindowInsetsCompat.Type.ime()) != 0) {
                        isImeAnimating = true
                    }
                }

                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>
                ): WindowInsetsCompat {
                    if (!isDismissing) {
                        val imeB = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                        val navB = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
                        val lift = (imeB - navB).coerceAtLeast(0)
                        currentImeLiftPx = lift
                        bottomColumn.animate().cancel()
                        bottomColumn.translationY = -lift.toFloat()
                        updateFeedMaxHeight()
                    }
                    return insets
                }

                override fun onEnd(animation: WindowInsetsAnimationCompat) {
                    if ((animation.typeMask and WindowInsetsCompat.Type.ime()) != 0) {
                        isImeAnimating = false
                        if (currentImeLiftPx > 0 && feedCard.visibility == View.VISIBLE) {
                            scrollFeedToBottom()
                        }
                    }
                }
            }
        )
    }

    private fun updateFeedMaxHeight() {
        val screenH = resources.displayMetrics.heightPixels
        val avail = screenH - topInsetPx - navBottomPx - currentImeLiftPx - dp(152)
        val cap = (screenH * 0.56f).toInt()
        val next = avail.coerceIn(dp(120), cap)
        if (abs(next - feedMaxHeightPx) >= dp(4)) {
            feedMaxHeightPx = next
            feedScroll.requestLayout()
        }
    }

    private fun buildUi() {
        rootFrame = FrameLayout(this).apply { setBackgroundColor(Color.TRANSPARENT) }

        scrimView = View(this).apply {
            setBackgroundColor(Color.argb(66, 0, 0, 0))
            alpha = 0f
            setOnClickListener {
                if (isLassoActive) setLassoMode(false) else dismissSmoothly()
            }
        }
        rootFrame.addView(scrimView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        lassoView = AssistLassoView(this, pal) { rectF -> handleLassoSelection(rectF) }.apply {
            visibility = View.GONE
        }
        rootFrame.addView(lassoView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        edgeGlowView = AssistEdgeGlowView(this)
        rootFrame.addView(edgeGlowView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        lassoHintPill = TextView(this).apply {
            text = "Обведи область на экране"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.argb(236, Color.red(pal.surfaceContainerHigh), Color.green(pal.surfaceContainerHigh), Color.blue(pal.surfaceContainerHigh)))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), pal.primary)
            }
            elevation = dp(8).toFloat()
            visibility = View.GONE
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(42) }
        }
        rootFrame.addView(lassoHintPill)

        bottomColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setPadding(dp(12), dp(8), dp(12), dp(20))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
            isClickable = true
        }

        // Прокручиваемая лента сообщений (как в чате)
        feedCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.argb(242, Color.red(pal.bgSurface), Color.green(pal.bgSurface), Color.blue(pal.bgSurface)))
                cornerRadius = dp(26).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            elevation = dp(10).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val feedTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, dp(2), dp(6))
        }
        feedHeaderTv = TextView(this).apply {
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
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener { openCurrentSessionInMain() }
        }
        val closeFeedBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(pal.onSurfaceVariant)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
            setOnClickListener {
                activeChatJob?.cancel()
                activeReveal?.cancel()
                feedCard.animate().alpha(0f).translationY(dpF(18f)).setDuration(180L)
                    .withEndAction { feedCard.visibility = View.GONE }.start()
                refreshHistoryChip()
            }
        }
        feedTop.addView(feedHeaderTv)
        feedTop.addView(openInChatBtn)
        feedTop.addView(closeFeedBtn)
        feedCard.addView(feedTop)

        feedScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = MeasureSpec.makeMeasureSpec(feedMaxHeightPx.coerceAtLeast(dp(120)), MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        feedList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(4))
        }
        feedScroll.addView(feedList)
        feedCard.addView(feedScroll)
        bottomColumn.addView(feedCard)

        val topChipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        modeChipTv = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(11), dp(5), dp(11), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener {
                isAgentMode = !isAgentMode
                updateModeChip()
            }
        }
        historyChipTv = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            setPadding(dp(11), dp(5), dp(11), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.argb(232, Color.red(pal.surfaceContainerHigh), Color.green(pal.surfaceContainerHigh), Color.blue(pal.surfaceContainerHigh)))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            visibility = View.GONE
            setOnClickListener { openLastSessionHistoryInFeed() }
        }
        topChipRow.addView(modeChipTv)
        topChipRow.addView(historyChipTv)
        bottomColumn.addView(topChipRow)

        attachScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        attachRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        attachScroll.addView(attachRow)
        bottomColumn.addView(attachScroll)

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
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        lassoIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_lasso)
            setColorFilter(pal.onSurface)
            layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        }
        lassoBtn = FrameLayout(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(pal.surfaceContainerHigh) }
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(4) }
            contentDescription = "Обвести область экрана"
            addView(lassoIcon)
            setOnClickListener { toggleLassoMode() }
        }

        val clipBtn = FrameLayout(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(pal.surfaceContainerHigh) }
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
                if (actionId == EditorInfo.IME_ACTION_SEND) { submitInput(); true } else false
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
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(pal.surfaceContainerHigh) }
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
        refreshHistoryChip()
    }

    private fun refreshHistoryChip() {
        val lastSid = overlaySessionId ?: prefs.lastSessionId
        val session = lastSid.takeIf { it.isNotBlank() }?.let { ChatHistoryStore.getSession(this, it) }
        val cnt = session?.messages?.size ?: 0
        if (cnt > 0 && feedCard.visibility != View.VISIBLE) {
            historyChipTv.text = "История ($cnt) ↑"
            historyChipTv.visibility = View.VISIBLE
        } else {
            historyChipTv.visibility = View.GONE
        }
    }

    private fun openLastSessionHistoryInFeed() {
        val sid = overlaySessionId ?: prefs.lastSessionId
        val session = sid.takeIf { it.isNotBlank() }?.let { ChatHistoryStore.getSession(this, it) } ?: return
        overlaySessionId = session.id
        feedList.removeAllViews()
        feedHeaderTv.text = session.title.ifBlank { "Niobi" }
        for (msg in session.messages) {
            if (msg.role == "user") {
                appendUserBubbleToFeed(msg.body, msg.attachments, animate = false)
            } else {
                val card = appendAiCardToFeed(msg.header.ifBlank { "Niobi" }, animate = false)
                MarkdownRenderer.renderInto(this, card.second, msg.body, pal, isSelectable = true)
            }
        }
        showFeedCard()
        scrollFeedToBottom()
    }

    private fun showFeedCard() {
        historyChipTv.visibility = View.GONE
        updateFeedMaxHeight()
        if (feedCard.visibility != View.VISIBLE) {
            feedCard.visibility = View.VISIBLE
            feedCard.alpha = 0f
            feedCard.translationY = dpF(20f)
            feedCard.animate().alpha(1f).translationY(0f).setDuration(240L)
                .setInterpolator(DecelerateInterpolator(2f)).start()
        }
    }

    private fun scrollFeedToBottom() {
        feedScroll.post { feedScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun animateBubbleEntry(v: View) {
        v.alpha = 0f
        v.translationY = dpF(16f)
        v.scaleX = 0.96f
        v.scaleY = 0.96f
        v.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
            .setDuration(240L).setInterpolator(DecelerateInterpolator(2.2f)).start()
    }

    private fun appendUserBubbleToFeed(text: String, atts: List<ChatAttachment>, animate: Boolean = true) {
        val row = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val maxW = (resources.displayMetrics.widthPixels * 0.72f).toInt()
        val bubbleBg = GradientDrawable().apply {
            setColor(pal.primary)
            cornerRadii = floatArrayOf(
                dpF(20f), dpF(20f), dpF(20f), dpF(20f),
                dpF(6f), dpF(6f), dpF(20f), dpF(20f)
            )
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = bubbleBg
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.END
            )
        }
        val imgs = atts.filter { it.isImage }
        if (imgs.isNotEmpty()) {
            val imgRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (text.isNotBlank()) bottomMargin = dp(6) }
            }
            imgs.take(3).forEachIndexed { i, att ->
                val iv = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    clipToOutline = true
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dpF(12f))
                        }
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(96), dp(96)).apply {
                        if (i < imgs.lastIndex) marginEnd = dp(6)
                    }
                    setOnClickListener { AttachmentManager.openAttachment(this@AssistOverlayActivity, att, pal) }
                }
                lifecycleScope.launch {
                    val b = withContext(Dispatchers.IO) { AttachmentManager.loadThumbnail(att.localPath, 280) }
                    if (b != null && !isFinishing) iv.setImageBitmap(b)
                }
                imgRow.addView(iv)
            }
            box.addView(imgRow)
        }
        if (text.isNotBlank()) {
            box.addView(TextView(this).apply {
                this.text = text
                textSize = 14.5f
                setTextColor(pal.onPrimary)
                maxWidth = maxW
            })
        }
        row.addView(box)
        feedList.addView(row)
        if (animate) animateBubbleEntry(row)
        scrollFeedToBottom()
    }

    private fun appendAiCardToFeed(header: String, animate: Boolean = true): Triple<TextView, LinearLayout, TextView> {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(9), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainer)
                cornerRadii = floatArrayOf(
                    dpF(20f), dpF(20f), dpF(20f), dpF(20f),
                    dpF(20f), dpF(20f), dpF(6f), dpF(6f)
                )
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8); marginEnd = dp(18) }
        }
        val hTv = TextView(this).apply {
            text = header
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            setPadding(0, 0, 0, dp(4))
        }
        val contentBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val streamTv = TextView(this).apply {
            textSize = 14.5f
            setTextColor(pal.onSurface)
            setLineSpacing(dpF(2f), 1.08f)
            setTextIsSelectable(true)
        }
        contentBox.addView(streamTv)
        card.addView(hTv)
        card.addView(contentBox)
        feedList.addView(card)
        if (animate) animateBubbleEntry(card)
        scrollFeedToBottom()
        return Triple(hTv, contentBox, streamTv)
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
        if (isLassoActive) { setLassoMode(false); return }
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
                    "Нет снимка экрана — включи «Использовать скриншот» в Цифровом помощнике",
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
        if (bmp == null || bmp.isRecycled) { setLassoMode(false); return }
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
                } catch (_: Exception) { null }
            }
            delay(200L)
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
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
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
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                lifecycleScope.launch {
                    val b = withContext(Dispatchers.IO) { AttachmentManager.loadThumbnail(att.localPath, 180) }
                    if (b != null && !isFinishing) iv.setImageBitmap(b)
                }
                box.addView(iv)
                wrap.addView(box)
            } else {
                wrap.addView(TextView(this).apply {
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
                })
            }
            wrap.addView(ImageView(this).apply {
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
                setOnClickListener { pendingAttachments.remove(att); refreshAttachmentsUi() }
            })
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
        activeReveal?.cancel()
        val sid = overlaySessionId ?: ChatHistoryStore.createNewSession(this).id.also { overlaySessionId = it }
        val prior = ChatHistoryStore.getSession(this, sid)?.messages?.toList().orEmpty()
        ChatHistoryStore.appendUserMessage(this, sid, prompt, atts)

        showFeedCard()
        appendUserBubbleToFeed(prompt, atts, animate = true)
        val (hTv, contentBox, streamTv) = appendAiCardToFeed("Niobi • думаю...", animate = true)

        val reveal = CloudRevealController(
            scope = lifecycleScope,
            bodyTv = streamTv,
            baseTextColor = pal.onSurface,
            cloudTintColor = pal.primary,
            density = density,
            waitingIndicator = true,
            onContentGrew = { scrollFeedToBottom() }
        ).start()
        activeReveal = reveal

        val assistCtx = AssistContextHolder.getFresh(maxAgeMs = 90_000L)
        val promptForModel = if (assistCtx != null && assistCtx.packageName != packageName) {
            "${assistCtx.formatForPrompt()}\n\nЗапрос пользователя: $prompt"
        } else {
            prompt
        }

        activeChatJob = lifecycleScope.launch {
            var lastSnap = ""
            val res = GeminiChatClient.streamReply(
                context = this@AssistOverlayActivity,
                prefs = prefs,
                history = prior,
                userPrompt = promptForModel,
                attachments = atts
            ) { snapshot ->
                lastSnap = snapshot
                runOnUiThread { reveal.updateTarget(snapshot) }
            }
            reveal.cancel()
            if (isFinishing || isDestroyed) return@launch
            val header = if (res.modelUsed.isNotBlank()) "${res.providerName} • ${res.modelUsed}" else res.providerName
            hTv.text = header
            val finalReply = res.reply.ifBlank { lastSnap }
            MarkdownRenderer.renderInto(this@AssistOverlayActivity, contentBox, finalReply, pal, isSelectable = true)
            if (res.suggestSwitchToAgent) {
                val goalToRun = res.suggestedAgentGoal.ifBlank { prompt }
                contentBox.addView(TextView(this@AssistOverlayActivity).apply {
                    text = "Запустить задачу в Агенте →"
                    textSize = 12.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(pal.onPrimary)
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    background = GradientDrawable().apply {
                        setColor(pal.primary)
                        cornerRadius = dp(14).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                    setOnClickListener { launchAgentAndDismiss(goalToRun, atts) }
                })
            }
            scrollFeedToBottom()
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
        dismissSmoothly { svc.startGoal(goal, attachments = atts) }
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
        activeReveal?.cancel()
        if (isLassoActive) setLassoMode(false)
        edgeGlowView.setVisibleTarget(false)
        scrimView.animate().alpha(0f).setDuration(240L).start()
        val endY = (bottomColumn.height.takeIf { it > 0 } ?: dp(220)) + dp(64)
        bottomColumn.animate()
            .translationY(endY.toFloat())
            .setDuration(260L)
            .setInterpolator(DecelerateInterpolator(1.7f))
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
        if (isLassoActive) { setLassoMode(false); return }
        dismissSmoothly()
    }

    override fun onDestroy() {
        activeChatJob?.cancel()
        activeReveal?.cancel()
        super.onDestroy()
    }
}
