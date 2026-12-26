package com.boogie.agent

import kotlinx.coroutines.flow.first

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
    private lateinit var feedScroll: ScrollView
    private lateinit var feedList: LinearLayout
    private lateinit var attachScroll: HorizontalScrollView
    private lateinit var attachRow: LinearLayout
    private lateinit var modeSwitchGroup: Md3eConnectedGroup
    private lateinit var newChatChipTv: TextView
    private lateinit var openInChatChipTv: TextView
    private lateinit var topChipRow: LinearLayout
    private lateinit var dockView: LinearLayout
    private lateinit var lassoBtn: FrameLayout
    private lateinit var lassoIcon: ImageView
    private lateinit var clipBtn: FrameLayout
    private lateinit var micBtn: FrameLayout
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
    private var feedAutoScrollPaused = false
    private var lastFeedAutoScrollY = 0
    private var currentImeLiftPx = 0
    private var feedMaxHeightPx = 0

    private var activeChatJob: Job? = null
    private var activeReveal: CloudRevealController? = null
    private var overlaySessionId: String? = null
    private var handedOffToMain: Boolean = false
    private var minimizedToBackground: Boolean = false
    private var isOverlayStreaming: Boolean = false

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
        feedMaxHeightPx = (resources.displayMetrics.heightPixels * 0.56f).toInt()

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
        val pendingSid = AssistBackgroundManager.getPendingSessionId()
        if (!pendingSid.isNullOrBlank()) {
            restorePendingOverlaySession(pendingSid)
        }
        playEnterAnimation()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val pendingSid = AssistBackgroundManager.getPendingSessionId()
        if (!pendingSid.isNullOrBlank()) {
            if (overlaySessionId != pendingSid || feedList.childCount == 0) {
                restorePendingOverlaySession(pendingSid)
            } else {
                AssistBackgroundManager.onOverlayOpened(pendingSid)
            }
            isDismissing = false
            minimizedToBackground = false
            playEnterAnimation()
        } else {
            resetForNewChat(cancelStream = false)
        }
    }

    private fun resetForNewChat(cancelStream: Boolean = false) {
        activeChatJob?.cancel()
        activeChatJob = null
        activeReveal?.cancel()
        activeReveal = null
        val prevSid = overlaySessionId
        if (!prevSid.isNullOrBlank()) {
            AssistBackgroundManager.markSessionViewed(prevSid)
            if (cancelStream && !handedOffToMain) {
                ChatStreamHub.cancel(prevSid, savePartial = true)
            }
        }
        isOverlayStreaming = false
        handedOffToMain = false
        minimizedToBackground = false
        overlaySessionId = null
        ChatNotificationManager.clearActiveAssistSession()
        isDismissing = false
        hasEntered = false
        if (isLassoActive) setLassoMode(false)
        pendingAttachments.clear()
        refreshAttachmentsUi()
        inputEt.setText("")
        feedList.removeAllViews()
        feedScroll.visibility = View.GONE
        newChatChipTv.visibility = View.GONE
        openInChatChipTv.visibility = View.GONE
        updateSendState()
        playEnterAnimation()
    }

    private fun restorePendingOverlaySession(sessionId: String) {
        val sess = ChatHistoryStore.getSession(this, sessionId)
        if (sess == null) {
            AssistBackgroundManager.markSessionViewed(sessionId)
            return
        }
        AssistBackgroundManager.onOverlayOpened(sessionId)
        activeChatJob?.cancel()
        activeChatJob = null
        activeReveal?.cancel()
        activeReveal = null
        isOverlayStreaming = false
        handedOffToMain = false
        minimizedToBackground = false
        overlaySessionId = sessionId
        prefs.lastSessionId = sessionId
        ChatNotificationManager.setActiveAssistSession(this, sessionId)
        feedList.removeAllViews()
        showFeed()

        val msgs = sess.messages.toList()
        for (m in msgs) {
            if (m.role == "user") {
                appendUserBubbleToFeed(m.body, m.attachments, animate = false)
            } else {
                val (hTv, contentBox, _) = appendAiCardToFeed(m.header.ifBlank { "Niobi" }, animate = false)
                contentBox.tag = m.body
                (hTv.parent as? android.view.ViewGroup)?.findViewWithTag<View>("ai_copy_btn")?.visibility =
                    if (m.body.isNotBlank()) View.VISIBLE else View.GONE
                if (m.body.isNotBlank()) {
                    MarkdownRenderer.renderInto(this, contentBox, m.body, pal, isSelectable = true)
                }
            }
        }

        val liveFlow = ChatStreamHub.getStreamFlow(sessionId)
        if (liveFlow != null && liveFlow.value.status == HubStreamStatus.RUNNING) {
            val curState = liveFlow.value
            val (hTv, contentBox, streamTv) = appendAiCardToFeed(
                curState.header.ifBlank { "Niobi • думаю..." },
                animate = false
            )
            feedAutoScrollPaused = false
            val reveal = CloudRevealController(
                scope = lifecycleScope,
                bodyTv = streamTv,
                baseTextColor = pal.onSurface,
                cloudTintColor = pal.primary,
                density = density,
                waitingIndicator = true,
                onContentGrew = { scrollFeedToBottomIfNearEnd() }
            ).start()
            if (curState.snapshot.isNotEmpty()) {
                reveal.updateTarget(curState.snapshot)
            }
            activeReveal = reveal
            attachOverlayStreamCollector(
                sid = sessionId,
                streamFlow = liveFlow,
                hTv = hTv,
                contentBox = contentBox,
                reveal = reveal,
                fallbackPrompt = curState.userDisplayPrompt,
                fallbackAtts = curState.attachments
            )
        } else {
            AssistBackgroundManager.markSessionViewed(sessionId)
            updateSendState()
        }
        scrollFeedToBottom()
    }

    private fun playEnterAnimation() {
        bottomColumn.animate().cancel()
        scrimView.animate().cancel()
        bottomColumn.visibility = View.INVISIBLE
        scrimView.alpha = 0f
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
                        if (currentImeLiftPx > 0 && feedScroll.visibility == View.VISIBLE) {
                            scrollFeedToBottom()
                        }
                    }
                }
            }
        )
    }

    private fun updateFeedMaxHeight() {
        val screenH = resources.displayMetrics.heightPixels
        val avail = screenH - topInsetPx - navBottomPx - currentImeLiftPx - dp(140)
        val cap = (screenH * 0.60f).toInt()
        val next = avail.coerceIn(dp(120), cap)
        if (abs(next - feedMaxHeightPx) >= dp(4)) {
            feedMaxHeightPx = next
            feedScroll.requestLayout()
        }
    }

    private fun buildUi() {
        rootFrame = FrameLayout(this).apply { setBackgroundColor(Color.TRANSPARENT) }

        scrimView = View(this).apply {
            setBackgroundColor(Color.argb(42, 0, 0, 0))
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
            clipChildren = false
            clipToPadding = false
            setPadding(dp(12), dp(8), dp(12), dp(20))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
            isClickable = false
        }

        feedScroll = object : ScrollView(this) {
            private val fadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            }
            private val fadeTopPx = dpF(38f)
            private val fadeBotPx = dpF(32f)

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = MeasureSpec.makeMeasureSpec(feedMaxHeightPx.coerceAtLeast(dp(120)), MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }

            override fun dispatchDraw(canvas: Canvas) {
                val child = getChildAt(0)
                val w = width.toFloat()
                val h = height.toFloat()
                if (child == null || w <= 0f || h <= 0f) {
                    super.dispatchDraw(canvas)
                    return
                }
                val maxScroll = (child.height + paddingTop + paddingBottom - height).coerceAtLeast(0)
                val topFrac = (scrollY / dpF(28f)).coerceIn(0f, 1f)
                val botFrac = ((maxScroll - scrollY) / dpF(28f)).coerceIn(0f, 1f)
                if (topFrac <= 0.01f && botFrac <= 0.01f) {
                    super.dispatchDraw(canvas)
                    return
                }
                val sy = scrollY.toFloat()
                val layer = canvas.saveLayer(0f, sy, w, sy + h, null)
                super.dispatchDraw(canvas)
                val p1 = (fadeTopPx / h).coerceIn(0.01f, 0.45f)
                val p2 = ((h - fadeBotPx) / h).coerceIn(0.55f, 0.99f)
                val cTop = Color.argb(((1f - topFrac) * 255f).toInt().coerceIn(0, 255), 255, 255, 255)
                val cBot = Color.argb(((1f - botFrac) * 255f).toInt().coerceIn(0, 255), 255, 255, 255)
                fadePaint.shader = LinearGradient(
                    0f, sy, 0f, sy + h,
                    intArrayOf(cTop, Color.WHITE, Color.WHITE, cBot),
                    floatArrayOf(0f, p1, p2, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRect(0f, sy, w, sy + h, fadePaint)
                fadePaint.shader = null
                canvas.restoreToCount(layer)
            }
        }.apply {
            visibility = View.GONE
            background = null
            isVerticalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = false
            clipToPadding = true
            clipChildren = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        feedList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(2), dp(14), dp(2), dp(18))
        }
        feedScroll.addView(feedList)
        feedScroll.setOnTouchListener { _, ev ->
            if (ev.actionMasked == android.view.MotionEvent.ACTION_MOVE && ev.historySize > 0) {
                val dy = ev.y - ev.getHistoricalY(0)
                if (dy > dp(4)) {
                    feedAutoScrollPaused = true
                }
            }
            false
        }
        feedScroll.viewTreeObserver.addOnScrollChangedListener {
            val child = feedScroll.getChildAt(0) ?: return@addOnScrollChangedListener
            val dist = (child.bottom + feedScroll.paddingBottom - (feedScroll.height + feedScroll.scrollY)).coerceAtLeast(0)
            if (dist <= dp(16)) {
                feedAutoScrollPaused = false
            } else if (feedScroll.scrollY < lastFeedAutoScrollY - dp(8)) {
                feedAutoScrollPaused = true
            }
        }
        bottomColumn.addView(feedScroll)

        topChipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        modeSwitchGroup = Md3eConnectedGroup(this, pal, fillWidth = false, buttonHeightDp = 32, textSizeSp = 11.5f).apply {
            elevation = dp(4).toFloat()
            setItems(
                listOf(
                    Md3eConnectedGroup.SegmentItem("chat", "Чат"),
                    Md3eConnectedGroup.SegmentItem("agent", "Агент")
                ),
                initialSelectedId = if (isAgentMode) "agent" else "chat"
            )
            onItemSelected = { id, _ ->
                isAgentMode = (id == "agent")
                updateModeChip()
            }
        }
        val chipSpacer = View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
        newChatChipTv = TextView(this).apply {
            text = "+ Новый"
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            setPadding(dp(11), dp(5), dp(11), dp(5))
            elevation = dp(4).toFloat()
            background = GradientDrawable().apply {
                setColor(Color.argb(242, Color.red(pal.surfaceContainerHigh), Color.green(pal.surfaceContainerHigh), Color.blue(pal.surfaceContainerHigh)))
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            visibility = View.GONE
            Md3eStyle.applySpringPress(this, 0.95f)
            setOnClickListener {
                resetForNewChat(cancelStream = false)
            }
        }
        openInChatChipTv = TextView(this).apply {
            text = "В чат ↗"
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            setPadding(dp(11), dp(5), dp(11), dp(5))
            elevation = dp(4).toFloat()
            background = GradientDrawable().apply {
                setColor(Color.argb(244, Color.red(pal.secondaryContainer), Color.green(pal.secondaryContainer), Color.blue(pal.secondaryContainer)))
                cornerRadius = dp(16).toFloat()
            }
            visibility = View.GONE
            Md3eStyle.applySpringPress(this, 0.95f)
            setOnClickListener { openCurrentSessionInMain() }
        }
        topChipRow.addView(modeSwitchGroup)
        topChipRow.addView(chipSpacer)
        topChipRow.addView(newChatChipTv)
        topChipRow.addView(openInChatChipTv)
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

        dockView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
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

        clipBtn = FrameLayout(this).apply {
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

        micBtn = FrameLayout(this).apply {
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
            setOnClickListener {
                if (isOverlayStreaming) stopOverlayStreamExplicitly() else submitInput()
            }
        }

        dockView.addView(lassoBtn)
        dockView.addView(clipBtn)
        dockView.addView(inputEt)
        dockView.addView(micBtn)
        dockView.addView(sendBtn)
        bottomColumn.addView(dockView)
        rootFrame.addView(bottomColumn)

        updateModeChip()
        updateSendState()
    }

    private fun showFeed() {
        updateFeedMaxHeight()
        if (feedScroll.visibility != View.VISIBLE) feedScroll.visibility = View.VISIBLE
        if (overlaySessionId != null && newChatChipTv.visibility != View.VISIBLE) {
            newChatChipTv.visibility = View.VISIBLE
            newChatChipTv.alpha = 0f
            newChatChipTv.animate().alpha(1f).setDuration(200L).start()
        }
        if (overlaySessionId != null && openInChatChipTv.visibility != View.VISIBLE) {
            openInChatChipTv.visibility = View.VISIBLE
            openInChatChipTv.alpha = 0f
            openInChatChipTv.animate().alpha(1f).setDuration(200L).start()
        }
    }

    private fun scrollFeedToBottom() {
        feedAutoScrollPaused = false
        feedScroll.post {
            val child = feedScroll.getChildAt(0) ?: return@post
            val maxY = (child.bottom + feedScroll.paddingBottom - feedScroll.height).coerceAtLeast(0)
            lastFeedAutoScrollY = maxY
            feedScroll.scrollTo(0, maxY)
        }
    }

    private fun scrollFeedToBottomIfNearEnd() {
        if (feedAutoScrollPaused) return
        val child = feedScroll.getChildAt(0) ?: return
        val dist = (child.bottom + feedScroll.paddingBottom - (feedScroll.height + feedScroll.scrollY)).coerceAtLeast(0)
        if (dist <= dp(64)) {
            feedScroll.post {
                if (feedAutoScrollPaused) return@post
                val c = feedScroll.getChildAt(0) ?: return@post
                val maxY = (c.bottom + feedScroll.paddingBottom - feedScroll.height).coerceAtLeast(0)
                if (maxY > feedScroll.scrollY) {
                    lastFeedAutoScrollY = maxY
                    feedScroll.scrollTo(0, maxY)
                }
            }
        }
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
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val maxW = (resources.displayMetrics.widthPixels * 0.74f).toInt()
        val bubbleBg = GradientDrawable().apply {
            setColor(pal.primary)
            cornerRadii = floatArrayOf(
                dpF(20f), dpF(20f), dpF(20f), dpF(20f),
                dpF(6f), dpF(6f), dpF(20f), dpF(20f)
            )
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(13), dp(9), dp(13), dp(9))
            background = bubbleBg
            elevation = dp(7).toFloat()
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
                maxWidth = (maxW - dp(26)).coerceAtLeast(dp(120))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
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
            setPadding(dp(13), dp(9), dp(13), dp(10))
            elevation = dp(7).toFloat()
            background = GradientDrawable().apply {
                setColor(Color.argb(242, Color.red(pal.surfaceContainer), Color.green(pal.surfaceContainer), Color.blue(pal.surfaceContainer)))
                cornerRadii = floatArrayOf(
                    dpF(20f), dpF(20f), dpF(20f), dpF(20f),
                    dpF(20f), dpF(20f), dpF(6f), dpF(6f)
                )
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8); marginEnd = dp(26) }
        }
        val maxHeaderW = (resources.displayMetrics.widthPixels - dp(120)).coerceAtLeast(dp(120))
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val hTv = TextView(this).apply {
            text = header
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = maxHeaderW
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val contentBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val copyBtn = ImageView(this).apply {
            tag = "ai_copy_btn"
            setImageResource(R.drawable.ic_copy)
            setColorFilter(pal.onSurfaceVariant)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Скопировать ответ"
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.surfaceContainerHigh)
            }
            visibility = if (header.contains("думаю", ignoreCase = true)) View.GONE else View.VISIBLE
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginStart = dp(8) }
            setOnClickListener {
                val txt = (contentBox.tag as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: extractCardText(contentBox).trim()
                if (txt.isEmpty() || txt == "•••") return@setOnClickListener
                val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Niobi Reply", txt))
                setImageResource(R.drawable.ic_check)
                setColorFilter(pal.primary)
                Toast.makeText(this@AssistOverlayActivity, "Ответ скопирован", Toast.LENGTH_SHORT).show()
                postDelayed({
                    if (!isFinishing && !isDestroyed) {
                        setImageResource(R.drawable.ic_copy)
                        setColorFilter(pal.onSurfaceVariant)
                    }
                }, 1300L)
            }
        }
        val streamTv = TextView(this).apply {
            textSize = 14.5f
            setTextColor(pal.onSurface)
            setLineSpacing(dpF(2f), 1.08f)
            setTextIsSelectable(true)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        headerRow.addView(hTv)
        headerRow.addView(copyBtn)
        contentBox.addView(streamTv)
        card.addView(headerRow)
        card.addView(contentBox)
        feedList.addView(card)
        if (animate) animateBubbleEntry(card)
        scrollFeedToBottom()
        return Triple(hTv, contentBox, streamTv)
    }

    private fun extractCardText(view: View): String {
        if (view.tag == "agent_switch_btn") return ""
        if (view is TextView) return view.text?.toString().orEmpty()
        if (view is android.view.ViewGroup) {
            val parts = mutableListOf<String>()
            for (i in 0 until view.childCount) {
                val t = extractCardText(view.getChildAt(i)).trim()
                if (t.isNotEmpty()) parts.add(t)
            }
            return parts.joinToString("\n")
        }
        return ""
    }

    private fun updateModeChip() {
        modeSwitchGroup.selectById(if (isAgentMode) "agent" else "chat", animate = true, notify = false)
        inputEt.hint = if (isAgentMode) "Задача для агента..." else "Спроси Niobi..."
    }

    private fun updateSendState() {
        if (isOverlayStreaming) {
            sendIcon.setImageResource(R.drawable.ic_pause)
            (sendBtn.background as? GradientDrawable)?.setColor(pal.errorContainer)
            sendIcon.setColorFilter(pal.onErrorContainer)
            sendBtn.contentDescription = "Остановить ответ"
            return
        }
        sendIcon.setImageResource(R.drawable.ic_arrow_up)
        val ready = !inputEt.text.isNullOrBlank() || pendingAttachments.isNotEmpty()
        (sendBtn.background as? GradientDrawable)?.setColor(if (ready) pal.primary else pal.surfaceContainerHigh)
        sendIcon.setColorFilter(if (ready) pal.onPrimary else pal.onSurfaceVariant)
        sendBtn.contentDescription = "Отправить"
    }

    private fun stopOverlayStreamExplicitly() {
        val sid = overlaySessionId
        isOverlayStreaming = false
        minimizedToBackground = false
        activeChatJob?.cancel()
        activeChatJob = null
        activeReveal?.cancel()
        activeReveal = null
        if (!sid.isNullOrBlank()) {
            ChatStreamHub.cancel(sid, savePartial = true)
            AssistBackgroundManager.markSessionViewed(sid)
        }
        updateSendState()
        Toast.makeText(this, "Генерация остановлена", Toast.LENGTH_SHORT).show()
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
                    try {
                        delay(55L)
                        bmp = svc.captureRawScreenshot()
                    } finally {
                        rootFrame.alpha = 1f
                    }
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
        lassoView.animate().cancel()
        lassoHintPill.animate().cancel()
        if (active) {
            lassoView.resetPath()
            lassoView.alpha = 0f
            lassoView.visibility = View.VISIBLE
            lassoView.animate().alpha(1f).setDuration(180L).start()
            lassoHintPill.visibility = View.VISIBLE
            lassoHintPill.translationY = -dpF(24f)
            lassoHintPill.alpha = 0f
            lassoHintPill.animate().alpha(1f).translationY(0f).setDuration(220L).start()
        } else {
            lassoView.animate().alpha(0f).setDuration(180L)
                .withEndAction { lassoView.visibility = View.GONE; lassoView.alpha = 1f }.start()
            lassoHintPill.animate().alpha(0f).translationY(-dpF(18f)).setDuration(180L)
                .withEndAction { lassoHintPill.visibility = View.GONE }.start()
        }
    }

    private fun handleLassoSelection(selRect: RectF) {
        val bmp = AssistScreenshotHolder.getFresh(maxAgeMs = 120_000L)
        val vw = lassoView.width.toFloat().coerceAtLeast(1f)
        val vh = lassoView.height.toFloat().coerceAtLeast(1f)
        if (bmp == null || bmp.isRecycled || bmp.width < 2 || bmp.height < 2) { setLassoMode(false); return }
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
            delay(280L)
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
        handedOffToMain = false
        val sid = overlaySessionId ?: ChatHistoryStore.createNewSession(this).id.also { overlaySessionId = it; prefs.lastSessionId = it }
        ChatNotificationManager.setActiveAssistSession(this, sid)
        val prior = ChatHistoryStore.getSession(this, sid)?.messages?.toList().orEmpty()
        ChatHistoryStore.appendUserMessage(this, sid, prompt, atts)

        showFeed()
        appendUserBubbleToFeed(prompt, atts, animate = true)
        val (hTv, contentBox, streamTv) = appendAiCardToFeed("Niobi • думаю...", animate = true)

        feedAutoScrollPaused = false
        val reveal = CloudRevealController(
            scope = lifecycleScope,
            bodyTv = streamTv,
            baseTextColor = pal.onSurface,
            cloudTintColor = pal.primary,
            density = density,
            waitingIndicator = true,
            onContentGrew = { scrollFeedToBottomIfNearEnd() }
        ).start()
        activeReveal = reveal

        val assistCtx = if (prior.isEmpty()) AssistContextHolder.getFresh(maxAgeMs = 90_000L) else null
        val wantHome = Regex("""(рабоч\w*\s+стол|домашн\w*\s+экран|виджет|иконк|ярлык|\bэкран\w*|какие\s+прилож\w*\s+(?:тут|здесь|на\s+экране|установлен))""", RegexOption.IGNORE_CASE).containsMatchIn(prompt)
        val promptForModel = if (assistCtx != null && assistCtx.packageName != packageName && (!assistCtx.isHomeScreen || wantHome)) {
            "${assistCtx.formatForPrompt()}\n\nЗапрос пользователя: $prompt"
        } else {
            prompt
        }

        val streamFlow = ChatStreamHub.startStream(
            appContext = applicationContext,
            sessionId = sid,
            priorHistory = prior,
            promptForModel = promptForModel,
            userDisplayPrompt = prompt,
            attachments = atts,
            initialHeader = "Niobi • думаю..."
        )
        attachOverlayStreamCollector(
            sid = sid,
            streamFlow = streamFlow,
            hTv = hTv,
            contentBox = contentBox,
            reveal = reveal,
            fallbackPrompt = prompt,
            fallbackAtts = atts
        )
    }

    private fun attachOverlayStreamCollector(
        sid: String,
        streamFlow: kotlinx.coroutines.flow.StateFlow<HubStreamState>,
        hTv: TextView,
        contentBox: LinearLayout,
        reveal: CloudRevealController,
        fallbackPrompt: String,
        fallbackAtts: List<ChatAttachment>
    ) {
        isOverlayStreaming = true
        updateSendState()
        activeChatJob = lifecycleScope.launch {
            val finalState = streamFlow.first { state ->
                if (state.status == HubStreamStatus.RUNNING) {
                    if (state.snapshot.isNotEmpty()) {
                        reveal.updateTarget(state.snapshot)
                    }
                    false
                } else {
                    true
                }
            }
            reveal.cancel()
            isOverlayStreaming = false
            updateSendState()
            if (isFinishing || isDestroyed || handedOffToMain || minimizedToBackground) return@launch

            AssistBackgroundManager.markSessionViewed(sid)
            val finalReply = finalState.snapshot
            hTv.text = finalState.header.ifBlank { "Niobi" }
            contentBox.tag = finalReply
            (hTv.parent as? android.view.ViewGroup)?.findViewWithTag<View>("ai_copy_btn")?.visibility =
                if (finalReply.isNotBlank()) View.VISIBLE else View.GONE
            if (finalReply.isNotBlank()) {
                MarkdownRenderer.renderInto(this@AssistOverlayActivity, contentBox, finalReply, pal, isSelectable = true)
            }
            val res = finalState.result
            if (res != null && res.suggestSwitchToAgent && !res.isError) {
                val goalToRun = res.suggestedAgentGoal.ifBlank { fallbackPrompt }
                contentBox.addView(TextView(this@AssistOverlayActivity).apply {
                    tag = "agent_switch_btn"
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
                    setOnClickListener { launchAgentAndDismiss(goalToRun, fallbackAtts) }
                })
            }
            scrollFeedToBottomIfNearEnd()
        }
    }

    private fun launchAgentAndDismiss(goal: String, atts: List<ChatAttachment>) {
        val svc = AgentAccessibilityService.instance
        if (svc == null) {
            Toast.makeText(this, "Сначала включи Спец. возможности для Агента", Toast.LENGTH_LONG).show()
            return
        }
        if (isDismissing) return
        isDismissing = true
        hideKeyboard()
        handedOffToMain = false
        activeChatJob?.cancel()
        activeReveal?.cancel()
        overlaySessionId?.let { ChatStreamHub.cancel(it, savePartial = false) }
        if (isLassoActive) setLassoMode(false)

        val prevMsgs = overlaySessionId?.let { ChatHistoryStore.getSession(this, it)?.messages }?.takeLast(4).orEmpty()
        if (prevMsgs.isNotEmpty()) {
            val chatBlock = buildString {
                appendLine("[КОНТЕКСТ ТЕКУЩЕГО МИНИ-ЧАТА NIOBI]")
                for (m in prevMsgs) {
                    val who = if (m.role == "user") "Пользователь" else "Niobi"
                    appendLine("$who: ${m.body.take(420)}")
                }
            }.trim()
            AssistContextHolder.setOverlayChatContext(chatBlock)
        }
        val sid = overlaySessionId ?: ChatHistoryStore.createNewSession(this).id.also { overlaySessionId = it }
        prefs.lastSessionId = sid
        ChatHistoryStore.appendUserMessage(this, sid, goal, atts)
        AssistContextHolder.setPendingTaskSessionId(sid)

        val fadeList = listOf(scrimView, feedScroll, topChipRow, attachScroll)
        AssistMorphAnimator.morphDockToControlPanel(
            ctx = this, pal = pal, rootFrame = rootFrame, fadeViews = fadeList,
            dockView = dockView, lassoBtn = lassoBtn, clipBtn = clipBtn, micBtn = micBtn, sendBtn = sendBtn
        ) { targetLeft, dockBottom ->
            if (Settings.canDrawOverlays(this)) {
                OverlayService.pendingStartAnchorX = targetLeft
                OverlayService.pendingStartBottomY = dockBottom
                val ovIntent = Intent(this, OverlayService::class.java)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(ovIntent)
                    else startService(ovIntent)
                } catch (_: Exception) {}
            }
            rootFrame.postDelayed({
                svc.startGoal(goal, attachments = atts)
                finish()
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }, 90L)
        }
    }

    private fun openCurrentSessionInMain() {
        val sid = overlaySessionId
        if (!sid.isNullOrBlank()) {
            prefs.lastSessionId = sid
            AssistBackgroundManager.markSessionViewed(sid)
        }
        dismissSmoothly(keepStreamAlive = true) {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                if (!sid.isNullOrBlank()) putExtra(MainActivity.EXTRA_OPEN_SESSION_ID, sid)
            }
            startActivity(intent)
        }
    }

    private fun dismissSmoothly(keepStreamAlive: Boolean = false, afterDismiss: (() -> Unit)? = null) {
        if (isDismissing) return
        isDismissing = true
        val sid = overlaySessionId
        val streamRunningNow = !sid.isNullOrBlank() && ChatStreamHub.isRunning(sid)
        handedOffToMain = keepStreamAlive
        minimizedToBackground = !keepStreamAlive && streamRunningNow
        hideKeyboard()
        activeChatJob?.cancel()
        activeChatJob = null
        activeReveal?.cancel()
        activeReveal = null
        isOverlayStreaming = false
        ChatNotificationManager.clearActiveAssistSession(sid)
        if (minimizedToBackground && !sid.isNullOrBlank()) {
            AssistBackgroundManager.enterBackgroundWaiting(applicationContext, sid)
        }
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

    override fun onStop() {
        super.onStop()
        val sid = overlaySessionId
        if (!isChangingConfigurations &&
            !isFinishing &&
            !isDismissing &&
            !handedOffToMain &&
            !minimizedToBackground &&
            !sid.isNullOrBlank() &&
            ChatStreamHub.isRunning(sid)
        ) {
            minimizedToBackground = true
            isOverlayStreaming = false
            activeChatJob?.cancel()
            activeChatJob = null
            activeReveal?.cancel()
            activeReveal = null
            ChatNotificationManager.clearActiveAssistSession(sid)
            AssistBackgroundManager.enterBackgroundWaiting(applicationContext, sid)
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onDestroy() {
        activeChatJob?.cancel()
        activeReveal?.cancel()
        val sid = overlaySessionId
        ChatNotificationManager.clearActiveAssistSession(sid)
        if (!handedOffToMain && !minimizedToBackground && !sid.isNullOrBlank() && ChatStreamHub.isRunning(sid)) {
            minimizedToBackground = true
            AssistBackgroundManager.enterBackgroundWaiting(applicationContext, sid)
        }
        super.onDestroy()
    }
}
