package com.boogie.agent

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

object Md3eStyle {

    fun blendColors(c1: Int, c2: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val inv = 1f - t
        val a = (Color.alpha(c1) * inv + Color.alpha(c2) * t).toInt().coerceIn(0, 255)
        val r = (Color.red(c1) * inv + Color.red(c2) * t).toInt().coerceIn(0, 255)
        val g = (Color.green(c1) * inv + Color.green(c2) * t).toInt().coerceIn(0, 255)
        val b = (Color.blue(c1) * inv + Color.blue(c2) * t).toInt().coerceIn(0, 255)
        return Color.argb(a, r, g, b)
    }

    fun segmentedDrawable(
        bgColor: Int,
        index: Int,
        count: Int,
        density: Float,
        outerDp: Float = 22f,
        innerDp: Float = 6f,
        strokeColor: Int? = null,
        strokeDp: Float = 1f
    ): GradientDrawable {
        val o = outerDp * density
        val i = innerDp * density
        val radii = when {
            count <= 1 -> floatArrayOf(o, o, o, o, o, o, o, o)
            index == 0 -> floatArrayOf(o, o, o, o, i, i, i, i)
            index == count - 1 -> floatArrayOf(i, i, i, i, o, o, o, o)
            else -> floatArrayOf(i, i, i, i, i, i, i, i)
        }
        return GradientDrawable().apply {
            setColor(bgColor)
            cornerRadii = radii
            if (strokeColor != null) {
                setStroke((strokeDp * density).roundToInt().coerceAtLeast(1), strokeColor)
            }
        }
    }

    fun connectedHorizontalDrawable(
        bgColor: Int,
        index: Int,
        count: Int,
        density: Float,
        outerDp: Float = 22f,
        innerDp: Float = 6f
    ): GradientDrawable {
        val o = outerDp * density
        val i = innerDp * density
        val leftR = if (index == 0) o else i
        val rightR = if (index == count - 1) o else i
        return GradientDrawable().apply {
            setColor(bgColor)
            cornerRadii = floatArrayOf(leftR, leftR, rightR, rightR, rightR, rightR, leftR, leftR)
        }
    }

    fun applySegmentedGroup(
        container: LinearLayout,
        bgColor: Int,
        density: Float,
        gapDp: Int = 3,
        outerDp: Float = 22f,
        innerDp: Float = 6f,
        strokeColor: Int? = null
    ) {
        val visible = mutableListOf<View>()
        for (idx in 0 until container.childCount) {
            val child = container.getChildAt(idx)
            if (child.visibility != View.GONE) visible.add(child)
        }
        val cnt = visible.size
        val gapPx = (gapDp * density).roundToInt()
        visible.forEachIndexed { idx, v ->
            v.background = segmentedDrawable(bgColor, idx, cnt, density, outerDp, innerDp, strokeColor)
            val lp = (v.layoutParams as? LinearLayout.LayoutParams)
                ?: LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            lp.bottomMargin = if (idx < cnt - 1) gapPx else 0
            v.layoutParams = lp
        }
    }

    fun makeSectionHeader(
        ctx: Context,
        title: String,
        pal: ExpressivePalette,
        topMarginDp: Int = 14,
        bottomPadDp: Int = 8
    ): TextView {
        val d = ctx.resources.displayMetrics.density
        return TextView(ctx).apply {
            text = title
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
            setPadding((4 * d).toInt(), 0, (4 * d).toInt(), (bottomPadDp * d).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (topMarginDp * d).toInt()
            }
        }
    }

    fun applySpringPress(view: View, scaleDown: Float = 0.97f) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(scaleDown).scaleY(scaleDown)
                        .setInterpolator(DecelerateInterpolator(1.8f))
                        .setDuration(95L)
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f)
                        .setInterpolator(OvershootInterpolator(1.45f))
                        .setDuration(210L)
                        .start()
                }
            }
            false
        }
    }
}

/**
 * Плоский Material 3 Expressive тумблер на VSync-физике (60–120 FPS, 0 аллокаций в onDraw):
 * — OFF: приглушённый трек с контуром и малым кружком (16dp)
 * — ON: акцентный трек (primary) и крупный контрастный кружок (24dp, onPrimary)
 * — Раздельные пружины: упругая пространственная для бегунка и плавная без перелёта для цвета
 */
class Md3eToggleView(
    ctx: Context,
    private val pal: ExpressivePalette,
    initialChecked: Boolean
) : View(ctx) {

    private var checkedState: Boolean = initialChecked
    private var spatialPos: Float = if (initialChecked) 1f else 0f
    private var spatialVel: Float = 0f
    private var colorPos: Float = if (initialChecked) 1f else 0f
    private var colorVel: Float = 0f
    private var pressPos: Float = 0f
    private var pressVel: Float = 0f
    private var pressTarget: Float = 0f

    private var animRunning: Boolean = false
    private var lastFrameNs: Long = 0L
    private val d = resources.displayMetrics.density

    private val trackFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val trackStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * d
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val trackRect = RectF()
    private val strokeRect = RectF()
    private val thumbRect = RectF()

    private val frameRunnable = Runnable { stepPhysics() }

    fun isCheckedNow(): Boolean = checkedState

    fun setPressedVisual(pressed: Boolean) {
        val next = if (pressed) 1f else 0f
        if (pressTarget == next) return
        pressTarget = next
        ensureAnimating()
    }

    fun setCheckedState(checked: Boolean, animate: Boolean) {
        checkedState = checked
        val target = if (checked) 1f else 0f
        if (!animate) {
            stopAnimating()
            spatialPos = target
            spatialVel = 0f
            colorPos = target
            colorVel = 0f
            pressPos = 0f
            pressVel = 0f
            pressTarget = 0f
            invalidate()
            return
        }
        ensureAnimating()
    }

    private fun ensureAnimating() {
        if (animRunning) return
        animRunning = true
        lastFrameNs = SystemClock.elapsedRealtimeNanos()
        postOnAnimation(frameRunnable)
    }

    private fun stopAnimating() {
        if (!animRunning) return
        animRunning = false
        removeCallbacks(frameRunnable)
    }

    private fun stepPhysics() {
        if (!animRunning) return
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val rawDt = (nowNs - lastFrameNs) * 1e-9f
        lastFrameNs = nowNs
        val dt = rawDt.coerceIn(0.001f, 0.032f)

        val target = if (checkedState) 1f else 0f
        val kSpatial = 500f
        val cSpatial = 2f * sqrt(kSpatial) * 0.64f
        val kColor = 620f
        val cColor = 2f * sqrt(kColor) * 1.0f
        val kPress = 720f
        val cPress = 2f * sqrt(kPress) * 0.72f

        var rem = dt
        while (rem > 0f) {
            val step = if (rem > 0.004f) 0.004f else rem
            val aS = kSpatial * (target - spatialPos) - cSpatial * spatialVel
            spatialVel += aS * step
            spatialPos += spatialVel * step

            val aC = kColor * (target - colorPos) - cColor * colorVel
            colorVel += aC * step
            colorPos += colorVel * step

            val aP = kPress * (pressTarget - pressPos) - cPress * pressVel
            pressVel += aP * step
            pressPos += pressVel * step

            rem -= step
        }

        val settled = abs(spatialPos - target) < 0.001f && abs(spatialVel) < 0.004f &&
            abs(colorPos - target) < 0.001f && abs(colorVel) < 0.004f &&
            abs(pressPos - pressTarget) < 0.001f && abs(pressVel) < 0.004f

        if (settled) {
            spatialPos = target
            spatialVel = 0f
            colorPos = target
            colorVel = 0f
            pressPos = pressTarget
            pressVel = 0f
            animRunning = false
            invalidate()
        } else {
            invalidate()
            postOnAnimation(frameRunnable)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((52f * d).roundToInt(), (32f * d).roundToInt())
    }

    override fun onDetachedFromWindow() {
        stopAnimating()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cp = colorPos.coerceIn(0f, 1f)
        val sp = spatialPos
        val trackColor = Md3eStyle.blendColors(pal.surfaceContainerHigh, pal.primary, cp)

        trackRect.set(0f, 0f, w, h)
        val trackR = h / 2f
        trackFillPaint.color = trackColor
        canvas.drawRoundRect(trackRect, trackR, trackR, trackFillPaint)

        val strokeAlpha = ((1f - cp) * 215f).roundToInt().coerceIn(0, 255)
        if (strokeAlpha > 2) {
            val inset = trackStrokePaint.strokeWidth / 2f
            strokeRect.set(inset, inset, w - inset, h - inset)
            trackStrokePaint.color = Color.argb(
                strokeAlpha,
                Color.red(pal.outlineVariant),
                Color.green(pal.outlineVariant),
                Color.blue(pal.outlineVariant)
            )
            canvas.drawRoundRect(strokeRect, strokeRect.height() / 2f, strokeRect.height() / 2f, trackStrokePaint)
        }

        val spClamped = sp.coerceIn(-0.08f, 1.08f)
        val baseR = (8.0f + 4.0f * spClamped.coerceIn(0f, 1f)) * d
        val pStretch = pressPos.coerceIn(0f, 1.25f)
        val rx = (baseR + pStretch * 2.2f * d).coerceAtMost(h * 0.44f)
        val ry = (baseR + pStretch * 0.8f * d).coerceAtMost(h * 0.42f)

        val minCx = h / 2f
        val maxCx = w - h / 2f
        val cx = (minCx + (maxCx - minCx) * sp).coerceIn(rx + 2f * d, w - rx - 2f * d)
        val cy = h / 2f

        val thumbOffColor = Md3eStyle.blendColors(pal.onSurfaceVariant, pal.outlineVariant, 0.25f)
        thumbPaint.color = Md3eStyle.blendColors(thumbOffColor, pal.onPrimary, cp)

        thumbRect.set(cx - rx, cy - ry, cx + rx, cy + ry)
        canvas.drawRoundRect(thumbRect, ry, ry, thumbPaint)
    }
}

/**
 * Сегментированная строка настройки с MD3E-тумблером (опционально с подзаголовком).
 */
class Md3eSwitchRow(
    ctx: Context,
    pal: ExpressivePalette,
    label: String,
    initialChecked: Boolean,
    subtitle: String? = null
) : LinearLayout(ctx) {

    private val d = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * d).roundToInt()

    private val toggle = Md3eToggleView(ctx, pal, initialChecked)
    private var subtitleView: TextView? = null
    private var onChanged: ((View, Boolean) -> Unit)? = null

    fun setSubtitle(text: String) {
        subtitleView?.text = text
        subtitleView?.visibility = if (text.isNotBlank()) View.VISIBLE else View.GONE
    }

    var isChecked: Boolean
        get() = toggle.isCheckedNow()
        set(value) {
            toggle.setCheckedState(value, animate = false)
        }

    fun setOnCheckedChangeListener(listener: (View, Boolean) -> Unit) {
        onChanged = listener
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        minimumHeight = dp(56)
        setPadding(dp(16), dp(13), dp(16), dp(13))
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

        val textCol = LinearLayout(ctx).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(14)
            }
        }
        textCol.addView(TextView(ctx).apply {
            text = label
            setTextColor(pal.onSurface)
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        if (!subtitle.isNullOrBlank()) {
            subtitleView = TextView(ctx).apply {
                text = subtitle
                setTextColor(pal.onSurfaceVariant)
                textSize = 12f
                setPadding(0, dp(2), 0, 0)
            }.also { textCol.addView(it) }
        }
        addView(textCol)
        addView(toggle)

        setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> toggle.setPressedVisual(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> toggle.setPressedVisual(false)
            }
            false
        }

        setOnClickListener {
            val next = !toggle.isCheckedNow()
            toggle.setCheckedState(next, animate = true)
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onChanged?.invoke(this, next)
        }
    }
}

/**
 * Material 3 Expressive Connected Button Group — чистый Canvas-рендер (0 requestLayout во время анимации!):
 * — Субпиксельная геометрия без дрожания на 1px и без пересчёта всего дерева View
 * — Настоящая 2nd-order VSync-пружина (одинаково плавная на 60/90/120 Гц с сохранением импульса)
 * — Активный и нажатый сегмент упруго расширяется, сжимая соседей, при этом общая ширина постоянна
 * — Внешние углы группы 22dp, внутренние стыки 6dp, у выбранного все 4 угла плавно превращаются в пилюлю
 */
class Md3eConnectedGroup(
    ctx: Context,
    private val pal: ExpressivePalette,
    private val fillWidth: Boolean = true,
    buttonHeightDp: Int = 44,
    textSizeSp: Float = 13.5f
) : View(ctx) {

    data class SegmentItem(
        val id: String,
        val label: String,
        val mutedText: Boolean = false
    )

    private val d = resources.displayMetrics.density
    private val sd = resources.displayMetrics.scaledDensity
    private fun dpF(v: Float): Float = v * d
    private fun dp(v: Int): Int = (v * d).roundToInt()

    private val gapPx = dpF(3f)
    private val btnHeightPx = dp(buttonHeightDp)
    private val innerCornerPx = dpF(6f)
    private val pillCornerPx = btnHeightPx / 2f
    private val basePadHPx = dpF(15f)
    private val textClipPadPx = dpF(8f)
    private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = textSizeSp * sd
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val segPath = Path()
    private val segRect = RectF()
    private val cornerRadii = FloatArray(8)

    private val items = mutableListOf<SegmentItem>()
    private var naturalWidths = FloatArray(0)
    private var textWidths = FloatArray(0)
    private var segLefts = FloatArray(0)
    private var segRights = FloatArray(0)

    // Физика пружин для каждого сегмента
    private var selPos = FloatArray(0)
    private var selVel = FloatArray(0)
    private var colPos = FloatArray(0)
    private var colVel = FloatArray(0)
    private var pressPos = FloatArray(0)
    private var pressVel = FloatArray(0)

    private var selectedIdx: Int = -1
    private var pressedIdx: Int = -1
    private var downIdx: Int = -1
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var dragCanceled: Boolean = false
    private var usingFillMode: Boolean = fillWidth

    private var animRunning: Boolean = false
    private var lastFrameNs: Long = 0L
    private val frameRunnable = Runnable { stepSprings() }

    var onItemSelected: ((id: String, index: Int) -> Unit)? = null

    init {
        isClickable = true
        isFocusable = true
    }

    fun currentIds(): List<String> = items.map { it.id }

    fun getSelectedId(): String? = items.getOrNull(selectedIdx)?.id

    fun setItems(newItems: List<SegmentItem>, initialSelectedId: String? = null) {
        stopAnimating()
        items.clear()
        items.addAll(newItems)
        val n = items.size
        selectedIdx = if (initialSelectedId != null) {
            items.indexOfFirst { it.id.equals(initialSelectedId, ignoreCase = true) }
        } else {
            if (n > 0) 0 else -1
        }
        pressedIdx = -1
        downIdx = -1

        naturalWidths = FloatArray(n)
        textWidths = FloatArray(n)
        segLefts = FloatArray(n)
        segRights = FloatArray(n)
        selPos = FloatArray(n) { if (it == selectedIdx) 1f else 0f }
        selVel = FloatArray(n)
        colPos = FloatArray(n) { if (it == selectedIdx) 1f else 0f }
        colVel = FloatArray(n)
        pressPos = FloatArray(n)
        pressVel = FloatArray(n)

        measureTextCaches()
        requestLayout()
        invalidate()
    }

    fun updateItemLabel(id: String, newLabel: String, mutedText: Boolean? = null) {
        val idx = items.indexOfFirst { it.id.equals(id, ignoreCase = true) }
        if (idx < 0) return
        val cur = items[idx]
        val nextMuted = mutedText ?: cur.mutedText
        if (cur.label == newLabel && cur.mutedText == nextMuted) return
        val labelChanged = cur.label != newLabel
        items[idx] = cur.copy(label = newLabel, mutedText = nextMuted)
        if (labelChanged) {
            val tw = textPaint.measureText(newLabel)
            textWidths[idx] = tw
            naturalWidths[idx] = (tw + basePadHPx * 2f).coerceAtLeast(dpF(56f))
            if (!usingFillMode) {
                requestLayout()
            }
        }
        invalidate()
    }

    fun selectById(id: String, animate: Boolean = true, notify: Boolean = false) {
        val idx = items.indexOfFirst { it.id.equals(id, ignoreCase = true) }
        if (idx >= 0) selectByIndex(idx, animate = animate, notify = notify)
    }

    fun selectByIndex(newIndex: Int, animate: Boolean = true, notify: Boolean = false) {
        if (newIndex !in items.indices) return
        val prevIndex = selectedIdx
        selectedIdx = newIndex
        if (prevIndex == newIndex) {
            if (notify) onItemSelected?.invoke(items[newIndex].id, newIndex)
            return
        }
        if (!animate) {
            stopAnimating()
            for (i in items.indices) {
                val t = if (i == newIndex) 1f else 0f
                selPos[i] = t
                selVel[i] = 0f
                colPos[i] = t
                colVel[i] = 0f
            }
            invalidate()
        } else {
            ensureAnimating()
        }
        scrollSelectedIntoView(newIndex)
        if (notify) onItemSelected?.invoke(items[newIndex].id, newIndex)
    }

    private fun measureTextCaches() {
        for (i in items.indices) {
            val tw = textPaint.measureText(items[i].label)
            textWidths[i] = tw
            naturalWidths[i] = (tw + basePadHPx * 2f).coerceAtLeast(dpF(56f))
        }
    }

    private fun ensureAnimating() {
        if (animRunning) return
        animRunning = true
        lastFrameNs = SystemClock.elapsedRealtimeNanos()
        postOnAnimation(frameRunnable)
    }

    private fun stopAnimating() {
        if (!animRunning) return
        animRunning = false
        removeCallbacks(frameRunnable)
    }

    private fun stepSprings() {
        if (!animRunning) return
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val rawDt = (nowNs - lastFrameNs) * 1e-9f
        lastFrameNs = nowNs
        val dt = rawDt.coerceIn(0.001f, 0.032f)

        val n = items.size
        // Выразительная пространственная пружина (~7.5% упругий отскок)
        val kSel = 440f
        val cSel = 2f * sqrt(kSel) * 0.62f
        // Критически демпфированная цветовая пружина (без перелёта цвета)
        val kCol = 580f
        val cCol = 2f * sqrt(kCol) * 1.0f
        // Тактильная пружина нажатия
        val kPress = 680f
        val cPress = 2f * sqrt(kPress) * 0.72f

        var rem = dt
        while (rem > 0f) {
            val step = if (rem > 0.004f) 0.004f else rem
            for (i in 0 until n) {
                val selT = if (i == selectedIdx) 1f else 0f
                val aS = kSel * (selT - selPos[i]) - cSel * selVel[i]
                selVel[i] += aS * step
                selPos[i] += selVel[i] * step

                val aC = kCol * (selT - colPos[i]) - cCol * colVel[i]
                colVel[i] += aC * step
                colPos[i] += colVel[i] * step

                val pT = if (i == pressedIdx) 1f else 0f
                val aP = kPress * (pT - pressPos[i]) - cPress * pressVel[i]
                pressVel[i] += aP * step
                pressPos[i] += pressVel[i] * step
            }
            rem -= step
        }

        var allSettled = true
        for (i in 0 until n) {
            val selT = if (i == selectedIdx) 1f else 0f
            val pT = if (i == pressedIdx) 1f else 0f
            if (abs(selPos[i] - selT) > 0.0008f || abs(selVel[i]) > 0.003f ||
                abs(colPos[i] - selT) > 0.0008f || abs(colVel[i]) > 0.003f ||
                abs(pressPos[i] - pT) > 0.0008f || abs(pressVel[i]) > 0.003f
            ) {
                allSettled = false
                break
            }
        }

        if (allSettled) {
            for (i in 0 until n) {
                val selT = if (i == selectedIdx) 1f else 0f
                val pT = if (i == pressedIdx) 1f else 0f
                selPos[i] = selT
                selVel[i] = 0f
                colPos[i] = selT
                colVel[i] = 0f
                pressPos[i] = pT
                pressVel[i] = 0f
            }
            animRunning = false
            invalidate()
        } else {
            invalidate()
            postOnAnimation(frameRunnable)
        }
    }

    private fun computeSegmentBounds(availW: Float) {
        val n = items.size
        if (n == 0) return
        val totalGaps = gapPx * (n - 1)
        val contentW = (availW - totalGaps).coerceAtLeast(1f)

        if (usingFillMode) {
            var maxNat = 1f
            var minNat = Float.MAX_VALUE
            for (i in 0 until n) {
                val nw = naturalWidths[i]
                if (nw > maxNat) maxNat = nw
                if (nw < minNat) minNat = nw
            }
            val uneven = maxNat / minNat.coerceAtLeast(1f) > 1.45f
            val selBoost = if (n == 2) 0.22f else 0.28f
            val pressBoost = 0.14f

            var weightSum = 0f
            for (i in 0 until n) {
                val baseW = if (uneven) (0.55f + 0.45f * (naturalWidths[i] / maxNat)) else 1f
                val boost = (selPos[i] * selBoost + pressPos[i] * pressBoost).coerceAtLeast(-0.15f)
                val w = (baseW * (1f + boost)).coerceAtLeast(0.42f)
                segRights[i] = w // временное хранилище веса без аллокаций
                weightSum += w
            }
            var x = paddingLeft.toFloat()
            val invSum = contentW / weightSum.coerceAtLeast(0.001f)
            for (i in 0 until n) {
                val w = segRights[i] * invSum
                segLefts[i] = x
                segRights[i] = x + w
                x += w + gapPx
            }
        } else {
            // Прокручиваемый режим с сохранением суммы ширин (0 requestLayout, 0 рывков HorizontalScrollView):
            // активный/нажатый сегмент забирает ширину у ближайших соседей
            var natSum = 0f
            for (i in 0 until n) natSum += naturalWidths[i]
            val scale = if (natSum > 0f) contentW / natSum else 1f

            // Базовые ширины
            for (i in 0 until n) {
                segRights[i] = naturalWidths[i] * scale
            }
            val expandPx = dpF(14f)
            val pressPx = dpF(8f)
            val minSegW = dpF(44f)

            for (i in 0 until n) {
                val delta = selPos[i] * expandPx + pressPos[i] * pressPx
                if (abs(delta) < 0.05f) continue
                val hasLeft = i > 0
                val hasRight = i + 1 < n
                if (hasLeft && hasRight) {
                    val half = delta * 0.5f
                    val takeL = half.coerceAtMost((segRights[i - 1] - minSegW).coerceAtLeast(0f))
                    val takeR = half.coerceAtMost((segRights[i + 1] - minSegW).coerceAtLeast(0f))
                    segRights[i - 1] -= takeL
                    segRights[i + 1] -= takeR
                    segRights[i] += (takeL + takeR)
                } else if (hasLeft) {
                    val takeL = (delta * 0.85f).coerceAtMost((segRights[i - 1] - minSegW).coerceAtLeast(0f))
                    segRights[i - 1] -= takeL
                    segRights[i] += takeL
                } else if (hasRight) {
                    val takeR = (delta * 0.85f).coerceAtMost((segRights[i + 1] - minSegW).coerceAtLeast(0f))
                    segRights[i + 1] -= takeR
                    segRights[i] += takeR
                }
            }

            var x = paddingLeft.toFloat()
            for (i in 0 until n) {
                val w = segRights[i].coerceAtLeast(minSegW)
                segLefts[i] = x
                segRights[i] = x + w
                x += w + gapPx
            }
        }
    }

    private fun hitIndex(x: Float): Int {
        for (i in items.indices) {
            if (x >= segLefts[i] - gapPx && x <= segRights[i] + gapPx) {
                return i
            }
        }
        return -1
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || items.isEmpty()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val idx = hitIndex(event.x)
                if (idx < 0) return false
                downIdx = idx
                downX = event.x
                downY = event.y
                dragCanceled = false
                if (pressedIdx != idx) {
                    pressedIdx = idx
                    ensureAnimating()
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (downIdx < 0) return false
                val dist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()).toFloat()
                if (dist > touchSlop || event.y < -dpF(18f) || event.y > height + dpF(18f)) {
                    dragCanceled = true
                    if (pressedIdx != -1) {
                        pressedIdx = -1
                        ensureAnimating()
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val wasIdx = downIdx
                val wasCanceled = dragCanceled
                downIdx = -1
                dragCanceled = false
                if (pressedIdx != -1) {
                    pressedIdx = -1
                    ensureAnimating()
                }
                if (!wasCanceled && wasIdx in items.indices && hitIndex(event.x) == wasIdx) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    playSoundEffect(SoundEffectConstants.CLICK)
                    selectByIndex(wasIdx, animate = true, notify = true)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                downIdx = -1
                dragCanceled = false
                if (pressedIdx != -1) {
                    pressedIdx = -1
                    ensureAnimating()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun scrollSelectedIntoView(idx: Int) {
        val hScroll = parent as? HorizontalScrollView ?: return
        if (idx !in items.indices) return
        post {
            if (idx !in segLefts.indices || hScroll.width <= 0) return@post
            val center = (segLefts[idx] + segRights[idx]) * 0.5f
            val targetX = (center - hScroll.width * 0.5f).roundToInt().coerceAtLeast(0)
            hScroll.smoothScrollTo(targetX, 0)
        }
    }

    override fun onDetachedFromWindow() {
        stopAnimating()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val n = items.size
        val h = btnHeightPx + paddingTop + paddingBottom
        if (n == 0) {
            setMeasuredDimension(resolveSize(paddingLeft + paddingRight, widthMeasureSpec), h)
            return
        }
        val availW = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val totalGaps = gapPx * (n - 1)
        var naturalSum = 0f
        for (i in 0 until n) naturalSum += naturalWidths[i]

        usingFillMode = (fillWidth && availW > 0) ||
            (widthMode == MeasureSpec.EXACTLY && availW >= (naturalSum + totalGaps).roundToInt())

        val measuredW = if (usingFillMode && availW > 0) {
            availW + paddingLeft + paddingRight
        } else {
            (naturalSum + totalGaps).roundToInt() + paddingLeft + paddingRight
        }
        setMeasuredDimension(measuredW, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val avail = (w - paddingLeft - paddingRight).toFloat()
        if (avail > 0f && items.isNotEmpty()) {
            computeSegmentBounds(avail)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val n = items.size
        if (n == 0) return
        val availW = (width - paddingLeft - paddingRight).toFloat()
        if (availW <= 0f) return

        computeSegmentBounds(availW)

        val top = paddingTop.toFloat()
        val bottom = top + btnHeightPx.toFloat()
        val inactiveBg = pal.surfaceContainerHigh
        val activeBg = pal.primary
        val activeFg = pal.onPrimary
        val fm = textPaint.fontMetrics
        val textBaselineY = top + btnHeightPx * 0.5f - (fm.ascent + fm.descent) * 0.5f

        for (i in 0 until n) {
            val l = segLefts[i]
            val r = segRights[i]
            val w = r - l
            if (w <= 1f) continue

            val cCol = colPos[i].coerceIn(0f, 1f)
            val cShape = selPos[i].coerceIn(0f, 1.06f)

            val leftBase = if (i == 0) pillCornerPx else innerCornerPx
            val rightBase = if (i == n - 1) pillCornerPx else innerCornerPx
            val maxCorner = minOf(pillCornerPx, w * 0.5f)
            val rL = (leftBase + (pillCornerPx - leftBase) * cShape).coerceIn(0f, maxCorner)
            val rR = (rightBase + (pillCornerPx - rightBase) * cShape).coerceIn(0f, maxCorner)

            cornerRadii[0] = rL
            cornerRadii[1] = rL
            cornerRadii[2] = rR
            cornerRadii[3] = rR
            cornerRadii[4] = rR
            cornerRadii[5] = rR
            cornerRadii[6] = rL
            cornerRadii[7] = rL

            segRect.set(l, top, r, bottom)
            segPath.rewind()
            segPath.addRoundRect(segRect, cornerRadii, Path.Direction.CW)

            bgPaint.color = Md3eStyle.blendColors(inactiveBg, activeBg, cCol)
            canvas.drawPath(segPath, bgPaint)

            val inactiveFg = if (items[i].mutedText) pal.onSurfaceVariant else pal.onSurface
            textPaint.color = Md3eStyle.blendColors(inactiveFg, activeFg, cCol)

            val label = items[i].label
            val maxTextW = (w - textClipPadPx * 2f).coerceAtLeast(4f)
            val drawText = if (textWidths[i] > maxTextW) {
                TextUtils.ellipsize(label, textPaint, maxTextW, TextUtils.TruncateAt.END)
            } else {
                label
            }
            canvas.drawText(drawText, 0, drawText.length, (l + r) * 0.5f, textBaselineY, textPaint)
        }
    }
}

/**
 * Material 3 Expressive LinearWavyProgressIndicator — чистый Canvas + VSync (60–120 Гц, 0 аллокаций в onDraw):
 * — Волнистая активная полоса (4dp толщина, 3dp амплитуда, 38dp длина волны, плавное течение)
 * — Ровный неактивный трек с зазором 4dp от активного сегмента и точкой-стоппером на правом краю
 * — Поддерживает determinate (сглаженный пружиной прогресс, затухание волны у 0% и 100%)
 *   и indeterminate (двухсегментная бегущая M3-волна при подключении)
 */
class Md3eWavyProgressView(
    ctx: Context,
    private val pal: ExpressivePalette
) : View(ctx) {

    private val d = resources.displayMetrics.density
    private fun dpF(v: Float): Float = v * d
    private fun dp(v: Int): Int = (v * d).roundToInt()

    private val strokeW = dpF(4f)
    private val halfStroke = strokeW * 0.5f
    private val maxAmplitude = dpF(3f)
    private val wavelength = dpF(38f)
    private val visualGap = dpF(4f)
    private val centerGap = strokeW + visualGap // расстояние между центрами скруглённых концов
    private val sampleStep = dpF(1.5f).coerceAtLeast(2f)
    private val twoPi = (Math.PI * 2.0).toFloat()

    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeW
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = pal.primary
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeW
        strokeCap = Paint.Cap.ROUND
        color = pal.surfaceContainerHigh
    }
    private val stopDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = pal.primary
    }
    private val wavePath = Path()

    private var _isIndeterminate: Boolean = true
    var isIndeterminate: Boolean
        get() = _isIndeterminate
        set(value) {
            if (_isIndeterminate == value) return
            _isIndeterminate = value
            if (value) {
                indetCycleSec = 0f
                ensureAnimating()
            } else {
                ensureAnimating()
            }
            invalidate()
        }

    var max: Int = 100
        set(value) {
            field = value.coerceAtLeast(1)
        }

    private var _progressInt: Int = 0
    var progress: Int
        get() = _progressInt
        set(value) {
            val clamped = value.coerceIn(0, max)
            _progressInt = clamped
            setProgressFraction(clamped.toFloat() / max.toFloat(), animate = true)
        }

    private var targetFrac: Float = 0f
    private var displayFrac: Float = 0f
    private var displayVel: Float = 0f
    private var ampFrac: Float = 1f
    private var phaseRad: Float = 0f
    private var indetCycleSec: Float = 0f

    private var animRunning: Boolean = false
    private var lastFrameNs: Long = 0L
    private val frameRunnable = Runnable { stepAnimation() }

    fun setProgressFraction(fraction: Float, animate: Boolean = true) {
        val f = fraction.coerceIn(0f, 1f)
        targetFrac = f
        if (!animate) {
            displayFrac = f
            displayVel = 0f
            ampFrac = targetAmplitudeFor(f)
            invalidate()
        } else {
            ensureAnimating()
        }
    }

    private fun targetAmplitudeFor(frac: Float): Float {
        if (_isIndeterminate) return 1f
        if (frac <= 0.015f || frac >= 0.995f) return 0f
        val rampIn = ((frac - 0.015f) / 0.085f).coerceIn(0f, 1f)
        val rampOut = ((0.995f - frac) / 0.065f).coerceIn(0f, 1f)
        return minOf(rampIn, rampOut)
    }

    private fun ensureAnimating() {
        if (animRunning || !isAttachedToWindow || visibility != VISIBLE) return
        animRunning = true
        lastFrameNs = SystemClock.elapsedRealtimeNanos()
        postOnAnimation(frameRunnable)
    }

    private fun stopAnimating() {
        if (!animRunning) return
        animRunning = false
        removeCallbacks(frameRunnable)
    }

    private fun stepAnimation() {
        if (!animRunning) return
        if (!isAttachedToWindow || visibility != VISIBLE) {
            animRunning = false
            return
        }
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val rawDt = (nowNs - lastFrameNs) * 1e-9f
        lastFrameNs = nowNs
        val dt = rawDt.coerceIn(0.001f, 0.032f)

        // Течение волны: ~1.15 длины волны в секунду
        phaseRad = (phaseRad + dt * twoPi * 1.15f) % twoPi

        if (_isIndeterminate) {
            indetCycleSec = (indetCycleSec + dt) % 1.8f
            ampFrac += (1f - ampFrac) * (dt * 12f).coerceAtMost(1f)
            invalidate()
            postOnAnimation(frameRunnable)
            return
        }

        // Критически демпфированная пружина для плавного скольжения прогресса между чанками сети
        val k = 190f
        val c = 2f * sqrt(k) * 1.0f
        var rem = dt
        while (rem > 0f) {
            val step = if (rem > 0.004f) 0.004f else rem
            val acc = k * (targetFrac - displayFrac) - c * displayVel
            displayVel += acc * step
            displayFrac += displayVel * step
            rem -= step
        }
        displayFrac = displayFrac.coerceIn(0f, 1f)

        val targetAmp = targetAmplitudeFor(displayFrac)
        ampFrac += (targetAmp - ampFrac) * (dt * 10f).coerceAtMost(1f)

        val progressSettled = abs(displayFrac - targetFrac) < 0.0006f && abs(displayVel) < 0.003f
        val shouldKeepRunning = !progressSettled || ampFrac > 0.008f || targetAmp > 0.008f

        if (!shouldKeepRunning) {
            displayFrac = targetFrac
            displayVel = 0f
            ampFrac = 0f
            animRunning = false
            invalidate()
        } else {
            invalidate()
            postOnAnimation(frameRunnable)
        }
    }

    private fun smoothStep(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    private fun easeOutCubic(t: Float): Float {
        val x = 1f - t.coerceIn(0f, 1f)
        return 1f - x * x * x
    }

    private fun easeInOutCubic(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return if (x < 0.5f) 4f * x * x * x else 1f - ((-2f * x + 2f) * (-2f * x + 2f) * (-2f * x + 2f)) * 0.5f
    }

    private fun drawWaveSegment(canvas: Canvas, startX: Float, endX: Float, cy: Float, ampPx: Float) {
        val len = endX - startX
        if (len <= 0.5f) return
        if (ampPx <= 0.15f || len < strokeW * 1.4f) {
            canvas.drawLine(startX, cy, endX, cy, activePaint)
            return
        }
        // Мягкое сглаживание амплитуды на совсем коротком отрезке
        val lenScale = (len / (wavelength * 0.45f)).coerceIn(0f, 1f)
        val effAmp = ampPx * lenScale
        wavePath.rewind()
        var x = startX
        val y0 = cy + effAmp * kotlin.math.sin((x / wavelength) * twoPi - phaseRad)
        wavePath.moveTo(x, y0)
        x += sampleStep
        while (x < endX) {
            val y = cy + effAmp * kotlin.math.sin((x / wavelength) * twoPi - phaseRad)
            wavePath.lineTo(x, y)
            x += sampleStep
        }
        val yEnd = cy + effAmp * kotlin.math.sin((endX / wavelength) * twoPi - phaseRad)
        wavePath.lineTo(endX, yEnd)
        canvas.drawPath(wavePath, activePaint)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == VISIBLE && (_isIndeterminate || abs(displayFrac - targetFrac) > 0.001f || targetAmplitudeFor(displayFrac) > 0.01f)) {
            ensureAnimating()
        }
    }

    override fun onDetachedFromWindow() {
        stopAnimating()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) {
            if (_isIndeterminate || abs(displayFrac - targetFrac) > 0.001f || targetAmplitudeFor(displayFrac) > 0.01f) {
                ensureAnimating()
            }
        } else {
            stopAnimating()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = dp(16) + paddingTop + paddingBottom
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val leftX = paddingLeft + halfStroke
        val rightX = width - paddingRight - halfStroke
        val span = rightX - leftX
        if (span <= 2f) return
        val cy = paddingTop + (height - paddingTop - paddingBottom) * 0.5f

        if (_isIndeterminate) {
            val u = indetCycleSec / 1.8f // 0..1

            // Два классических M3-сегмента, бегущих слева направо с волной
            val head1 = easeOutCubic((u / 0.42f).coerceIn(0f, 1f))
            val tail1 = easeInOutCubic(((u - 0.18f) / 0.44f).coerceIn(0f, 1f))
            val head2 = easeOutCubic(((u - 0.50f) / 0.34f).coerceIn(0f, 1f))
            val tail2 = smoothStep(((u - 0.68f) / 0.32f).coerceIn(0f, 1f))

            val seg1Visible = head1 > tail1 + 0.01f
            val seg2Visible = head2 > tail2 + 0.01f
            val s1L = leftX + span * tail1
            val s1R = leftX + span * head1
            val s2L = leftX + span * tail2
            val s2R = leftX + span * head2

            // Сначала рисуем прямые участки трека с зазором 4dp до активных волн
            var trackCursor = leftX
            if (seg2Visible && s2L < s1L) {
                if (s2L - centerGap > trackCursor) {
                    canvas.drawLine(trackCursor, cy, s2L - centerGap, cy, trackPaint)
                }
                trackCursor = (s2R + centerGap).coerceAtLeast(trackCursor)
                if (seg1Visible) {
                    if (s1L - centerGap > trackCursor) {
                        canvas.drawLine(trackCursor, cy, s1L - centerGap, cy, trackPaint)
                    }
                    trackCursor = (s1R + centerGap).coerceAtLeast(trackCursor)
                }
            } else {
                if (seg1Visible) {
                    if (s1L - centerGap > trackCursor) {
                        canvas.drawLine(trackCursor, cy, s1L - centerGap, cy, trackPaint)
                    }
                    trackCursor = (s1R + centerGap).coerceAtLeast(trackCursor)
                }
                if (seg2Visible) {
                    if (s2L - centerGap > trackCursor) {
                        canvas.drawLine(trackCursor, cy, s2L - centerGap, cy, trackPaint)
                    }
                    trackCursor = (s2R + centerGap).coerceAtLeast(trackCursor)
                }
            }
            if (rightX > trackCursor) {
                canvas.drawLine(trackCursor, cy, rightX, cy, trackPaint)
            }

            // Теперь рисуем активные волнистые сегменты
            val amp = maxAmplitude * ampFrac.coerceIn(0f, 1f)
            if (seg1Visible) drawWaveSegment(canvas, s1L, s1R, cy, amp)
            if (seg2Visible) drawWaveSegment(canvas, s2L, s2R, cy, amp)
            return
        }

        // Determinate-режим: активная волна слева + зазор 4dp + прямой трек + точка-стоппер справа
        val frac = displayFrac.coerceIn(0f, 1f)
        val activeEnd = leftX + span * frac

        val trackStart = if (frac <= 0.002f) leftX else activeEnd + centerGap
        if (rightX > trackStart) {
            canvas.drawLine(trackStart, cy, rightX, cy, trackPaint)
        }

        if (frac > 0.002f) {
            drawWaveSegment(canvas, leftX, activeEnd, cy, maxAmplitude * ampFrac.coerceIn(0f, 1f))
        }

        // Фирменная MD3E точка-стоппер на правом конце трека (плавно исчезает у 100%)
        val dotAlpha = ((1f - ((frac - 0.94f) / 0.06f).coerceIn(0f, 1f)) * 255f).roundToInt().coerceIn(0, 255)
        if (dotAlpha > 4 && rightX >= trackStart - halfStroke) {
            stopDotPaint.alpha = dotAlpha
            canvas.drawCircle(rightX, cy, halfStroke, stopDotPaint)
        }
    }
}

enum class Md3eIcon {
    REFRESH,
    DELETE,
    EDIT,
    ARROW_UP_RIGHT,
    CHEVRON_RIGHT
}

object Md3eBadges {
    val OK_BG = Color.parseColor("#7BD88F")
    val OK_FG = Color.parseColor("#0B381A")
    val BUSY_BG = Color.parseColor("#FFD55A")
    val BUSY_FG = Color.parseColor("#422E00")
    val BAD_BG = Color.parseColor("#F28B82")
    val BAD_FG = Color.parseColor("#56120E")
    val UNTESTED_BG = Color.parseColor("#8E8A94")

    fun buildPlumpHeartPath(path: Path, cx: Float, cy: Float, radius: Float) {
        path.rewind()
        // Пухлое округлое MD3E сердечко (Material Symbols Rounded favorite)
        fun px(nx: Float) = cx + nx * radius
        fun py(ny: Float) = cy + ny * radius
        path.moveTo(px(0f), py(0.84f))
        path.cubicTo(px(0.28f), py(0.68f), px(0.95f), py(0.30f), px(0.95f), py(-0.18f))
        path.cubicTo(px(0.95f), py(-0.58f), px(0.76f), py(-0.80f), px(0.47f), py(-0.80f))
        path.cubicTo(px(0.22f), py(-0.80f), px(0.06f), py(-0.60f), px(0f), py(-0.40f))
        path.cubicTo(px(-0.06f), py(-0.60f), px(-0.22f), py(-0.80f), px(-0.47f), py(-0.80f))
        path.cubicTo(px(-0.76f), py(-0.80f), px(-0.95f), py(-0.58f), px(-0.95f), py(-0.18f))
        path.cubicTo(px(-0.95f), py(0.30f), px(-0.28f), py(0.68f), px(0f), py(0.84f))
        path.close()
    }

    fun makeCountCircle(
        ctx: Context,
        count: Int,
        bgColor: Int,
        fgColor: Int,
        sizeDp: Int = 20
    ): TextView {
        val d = ctx.resources.displayMetrics.density
        val sz = (sizeDp * d).roundToInt()
        val padH = if (count >= 10) (5.5f * d).roundToInt() else 0
        return TextView(ctx).apply {
            text = count.toString()
            textSize = 10.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(fgColor)
            gravity = Gravity.CENTER
            includeFontPadding = false
            minWidth = sz
            minimumWidth = sz
            minHeight = sz
            minimumHeight = sz
            setPadding(padH, 0, padH, 0)
            alpha = if (count == 0) 0.42f else 1f
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = sz * 0.5f
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                sz
            ).apply {
                marginEnd = (4f * d).roundToInt()
            }
        }
    }
}

/**
 * Компактная плоская иконка пухлого MD3E сердечка (для индикаторов и меню).
 */
class Md3eHeartIconView(
    ctx: Context,
    private val pal: ExpressivePalette,
    private var filled: Boolean = true,
    private val sizeDp: Int = 18,
    private var tintColor: Int = pal.primary
) : View(ctx) {

    private val d = resources.displayMetrics.density
    private val heartPath = Path()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.75f * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    fun setHeartState(isFilled: Boolean, color: Int = tintColor) {
        filled = isFilled
        tintColor = color
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val sz = (sizeDp * d).roundToInt()
        setMeasuredDimension(resolveSize(sz, widthMeasureSpec), resolveSize(sz, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = minOf(w, h) * 0.46f
        Md3eBadges.buildPlumpHeartPath(heartPath, w * 0.5f, h * 0.5f, r)
        if (filled) {
            fillPaint.color = tintColor
            canvas.drawPath(heartPath, fillPaint)
        } else {
            strokePaint.color = tintColor
            canvas.drawPath(heartPath, strokePaint)
        }
    }
}

/**
 * Круглая MD3E кнопка-сердечко на VSync-пружинах (60–120 Гц, 0 аллокаций в onDraw):
 * — При касании пружинисто увеличивается из-под пальца (~1.18x) с мягкой тональной подсветкой
 * — Неактивное: пухлый контур сердечка; активное: плоская заливка в цвете акцента темы (pal.primary)
 */
class Md3eHeartButton(
    ctx: Context,
    private val pal: ExpressivePalette,
    initialChecked: Boolean,
    private val sizeDp: Int = 34,
    private val onSelectedSurface: Boolean = false
) : View(ctx) {

    private val d = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val heartFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val heartStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.75f * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val heartPath = Path()

    private var checkedState: Boolean = initialChecked
    private var fillPos: Float = if (initialChecked) 1f else 0f
    private var fillVel: Float = 0f
    private var scalePos: Float = 1f
    private var scaleVel: Float = 0f
    private var pressPos: Float = 0f
    private var pressVel: Float = 0f
    private var isPressedNow: Boolean = false

    private var downX = 0f
    private var downY = 0f
    private var dragCanceled = false

    private var animRunning = false
    private var lastFrameNs = 0L
    private val frameRunnable = Runnable { stepSprings() }

    var onToggled: ((Boolean) -> Unit)? = null

    init {
        isClickable = true
        isFocusable = true
    }

    fun isCheckedNow(): Boolean = checkedState

    fun setChecked(checked: Boolean, animate: Boolean) {
        if (checkedState == checked && !animate) return
        checkedState = checked
        if (!animate) {
            stopAnimating()
            fillPos = if (checked) 1f else 0f
            fillVel = 0f
            scalePos = 1f
            scaleVel = 0f
            scaleX = 1f
            scaleY = 1f
            invalidate()
            return
        }
        if (checked) scaleVel += 2.6f else scaleVel += 1.2f
        ensureAnimating()
    }

    private fun ensureAnimating() {
        if (animRunning) return
        animRunning = true
        lastFrameNs = SystemClock.elapsedRealtimeNanos()
        postOnAnimation(frameRunnable)
    }

    private fun stopAnimating() {
        if (!animRunning) return
        animRunning = false
        removeCallbacks(frameRunnable)
    }

    private fun stepSprings() {
        if (!animRunning) return
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val dt = ((nowNs - lastFrameNs) * 1e-9f).coerceIn(0.001f, 0.032f)
        lastFrameNs = nowNs

        val targetScale = if (isPressedNow) 1.18f else 1f
        val targetPress = if (isPressedNow) 1f else 0f
        val targetFill = if (checkedState) 1f else 0f

        val kScale = 520f
        val cScale = 2f * sqrt(kScale) * 0.56f
        val kFill = 560f
        val cFill = 2f * sqrt(kFill) * 0.88f
        val kPress = 600f
        val cPress = 2f * sqrt(kPress) * 0.85f

        var rem = dt
        while (rem > 0f) {
            val s = if (rem > 0.004f) 0.004f else rem
            val aS = kScale * (targetScale - scalePos) - cScale * scaleVel
            scaleVel += aS * s
            scalePos += scaleVel * s

            val aF = kFill * (targetFill - fillPos) - cFill * fillVel
            fillVel += aF * s
            fillPos += fillVel * s

            val aP = kPress * (targetPress - pressPos) - cPress * pressVel
            pressVel += aP * s
            pressPos += pressVel * s
            rem -= s
        }

        val clampedScale = scalePos.coerceIn(0.86f, 1.32f)
        scaleX = clampedScale
        scaleY = clampedScale

        val settled = abs(scalePos - targetScale) < 0.001f && abs(scaleVel) < 0.005f &&
            abs(fillPos - targetFill) < 0.001f && abs(fillVel) < 0.005f &&
            abs(pressPos - targetPress) < 0.001f && abs(pressVel) < 0.005f

        if (settled) {
            scalePos = targetScale
            scaleVel = 0f
            fillPos = targetFill
            fillVel = 0f
            pressPos = targetPress
            pressVel = 0f
            scaleX = targetScale
            scaleY = targetScale
            animRunning = false
            invalidate()
        } else {
            invalidate()
            postOnAnimation(frameRunnable)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        (parent as? android.view.ViewGroup)?.let { p ->
            p.clipChildren = false
            p.clipToPadding = false
        }
    }

    override fun onDetachedFromWindow() {
        stopAnimating()
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                downY = event.y
                dragCanceled = false
                isPressedNow = true
                ensureAnimating()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()).toFloat()
                if (dist > touchSlop * 1.4f) {
                    dragCanceled = true
                    if (isPressedNow) {
                        isPressedNow = false
                        ensureAnimating()
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val fire = !dragCanceled && isPressedNow
                isPressedNow = false
                dragCanceled = false
                if (fire) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    playSoundEffect(SoundEffectConstants.CLICK)
                    checkedState = !checkedState
                    scaleVel += if (checkedState) 2.5f else 1.1f
                    ensureAnimating()
                    onToggled?.invoke(checkedState)
                } else {
                    ensureAnimating()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isPressedNow = false
                dragCanceled = false
                ensureAnimating()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val sz = (sizeDp * d).roundToInt()
        setMeasuredDimension(resolveSize(sz, widthMeasureSpec), resolveSize(sz, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w * 0.5f
        val cy = h * 0.5f
        val circleR = minOf(w, h) * 0.5f

        val baseBg = if (onSelectedSurface) {
            Color.argb(145, Color.red(pal.bgSurface), Color.green(pal.bgSurface), Color.blue(pal.bgSurface))
        } else {
            pal.surfaceContainerHigh
        }
        val activeTintBg = Md3eStyle.blendColors(baseBg, pal.primary, 0.14f)
        val fp = fillPos.coerceIn(0f, 1f)
        val pp = pressPos.coerceIn(0f, 1f)

        bgPaint.color = Md3eStyle.blendColors(baseBg, activeTintBg, fp)
        canvas.drawCircle(cx, cy, circleR, bgPaint)

        if (pp > 0.01f) {
            haloPaint.color = Color.argb(
                (pp * 42f).roundToInt().coerceIn(0, 255),
                Color.red(pal.primary),
                Color.green(pal.primary),
                Color.blue(pal.primary)
            )
            canvas.drawCircle(cx, cy, circleR, haloPaint)
        }

        // Пухлое плоское MD3E сердечко: при активации просто ровно закрашивается цветом акцента
        val heartR = circleR * (0.50f + 0.05f * fp)
        Md3eBadges.buildPlumpHeartPath(heartPath, cx, cy + 0.5f * d, heartR)

        if (fp > 0.01f) {
            heartFillPaint.color = Color.argb(
                (fp * 255f).roundToInt().coerceIn(0, 255),
                Color.red(pal.primary),
                Color.green(pal.primary),
                Color.blue(pal.primary)
            )
            canvas.drawPath(heartPath, heartFillPaint)
        }
        val outlineAlpha = ((1f - fp) * 255f).roundToInt().coerceIn(0, 255)
        if (outlineAlpha > 4) {
            val outCol = if (onSelectedSurface) pal.onSecondaryContainer else pal.onSurfaceVariant
            heartStrokePaint.color = Color.argb(
                outlineAlpha,
                Color.red(outCol),
                Color.green(outCol),
                Color.blue(outCol)
            )
            canvas.drawPath(heartPath, heartStrokePaint)
        }
    }
}

/**
 * Круглая MD3E кнопка-иконка на VSync-пружинах (пружинисто увеличивается из-под касания).
 * Рисует чёткие векторные скруглённые глифы напрямую на Canvas (без мелких текстовых символов ↻ / ↗).
 */
class Md3eCircleIconButton(
    ctx: Context,
    private val pal: ExpressivePalette,
    private val icon: Md3eIcon,
    private val sizeDp: Int = 34,
    private val bgColor: Int = pal.surfaceContainerHigh,
    private val iconColor: Int = pal.onSurfaceVariant
) : View(ctx) {

    private val d = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.85f * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val arcRect = RectF()
    private val iconPath = Path()

    private var scalePos = 1f
    private var scaleVel = 0f
    private var pressPos = 0f
    private var pressVel = 0f
    private var isPressedNow = false
    private var spinDeg = 0f

    var isSpinning: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) ensureAnimating() else invalidate()
        }

    private var downX = 0f
    private var downY = 0f
    private var dragCanceled = false
    private var animRunning = false
    private var lastFrameNs = 0L
    private val frameRunnable = Runnable { stepSprings() }

    var onButtonClick: (() -> Unit)? = null

    init {
        isClickable = true
        isFocusable = true
    }

    private fun ensureAnimating() {
        if (animRunning) return
        animRunning = true
        lastFrameNs = SystemClock.elapsedRealtimeNanos()
        postOnAnimation(frameRunnable)
    }

    private fun stopAnimating() {
        if (!animRunning) return
        animRunning = false
        removeCallbacks(frameRunnable)
    }

    private fun stepSprings() {
        if (!animRunning) return
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val dt = ((nowNs - lastFrameNs) * 1e-9f).coerceIn(0.001f, 0.032f)
        lastFrameNs = nowNs

        if (isSpinning) {
            spinDeg = (spinDeg + dt * 380f) % 360f
        } else if (spinDeg != 0f) {
            spinDeg = 0f
        }

        val targetScale = if (isPressedNow) 1.16f else 1f
        val targetPress = if (isPressedNow) 1f else 0f
        val kScale = 540f
        val cScale = 2f * sqrt(kScale) * 0.58f
        val kPress = 600f
        val cPress = 2f * sqrt(kPress) * 0.85f

        var rem = dt
        while (rem > 0f) {
            val s = if (rem > 0.004f) 0.004f else rem
            val aS = kScale * (targetScale - scalePos) - cScale * scaleVel
            scaleVel += aS * s
            scalePos += scaleVel * s

            val aP = kPress * (targetPress - pressPos) - cPress * pressVel
            pressVel += aP * s
            pressPos += pressVel * s
            rem -= s
        }

        val clamped = scalePos.coerceIn(0.88f, 1.28f)
        scaleX = clamped
        scaleY = clamped

        val settled = !isSpinning &&
            abs(scalePos - targetScale) < 0.001f && abs(scaleVel) < 0.005f &&
            abs(pressPos - targetPress) < 0.001f && abs(pressVel) < 0.005f

        if (settled) {
            scalePos = targetScale
            scaleVel = 0f
            pressPos = targetPress
            pressVel = 0f
            scaleX = targetScale
            scaleY = targetScale
            animRunning = false
            invalidate()
        } else {
            invalidate()
            postOnAnimation(frameRunnable)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        (parent as? android.view.ViewGroup)?.let { p ->
            p.clipChildren = false
            p.clipToPadding = false
        }
        if (isSpinning) ensureAnimating()
    }

    override fun onDetachedFromWindow() {
        stopAnimating()
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                downY = event.y
                dragCanceled = false
                isPressedNow = true
                ensureAnimating()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()).toFloat()
                if (dist > touchSlop * 1.4f) {
                    dragCanceled = true
                    if (isPressedNow) {
                        isPressedNow = false
                        ensureAnimating()
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val fire = !dragCanceled && isPressedNow
                isPressedNow = false
                dragCanceled = false
                if (fire) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    playSoundEffect(SoundEffectConstants.CLICK)
                    scaleVel += 1.4f
                    ensureAnimating()
                    if (onButtonClick != null) onButtonClick?.invoke() else performClick()
                } else {
                    ensureAnimating()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isPressedNow = false
                dragCanceled = false
                ensureAnimating()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val sz = (sizeDp * d).roundToInt()
        setMeasuredDimension(resolveSize(sz, widthMeasureSpec), resolveSize(sz, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w * 0.5f
        val cy = h * 0.5f
        val circleR = minOf(w, h) * 0.5f

        bgPaint.color = bgColor
        canvas.drawCircle(cx, cy, circleR, bgPaint)

        val pp = pressPos.coerceIn(0f, 1f)
        if (pp > 0.01f) {
            haloPaint.color = Color.argb(
                (pp * 42f).roundToInt().coerceIn(0, 255),
                Color.red(pal.primary),
                Color.green(pal.primary),
                Color.blue(pal.primary)
            )
            canvas.drawCircle(cx, cy, circleR, haloPaint)
        }

        val fg = if (isEnabled) iconColor else Color.argb(100, Color.red(iconColor), Color.green(iconColor), Color.blue(iconColor))
        iconPaint.color = fg
        iconFillPaint.color = fg

        val r = circleR * 0.44f
        canvas.save()
        if (icon == Md3eIcon.REFRESH && spinDeg != 0f) {
            canvas.rotate(spinDeg, cx, cy)
        }
        when (icon) {
            Md3eIcon.REFRESH -> {
                // Классическая иконка Material Rounded refresh: дуга по часовой от 38° до 320° (-40°) и стрелка по ходу вращения
                arcRect.set(cx - r, cy - r, cx + r, cy + r)
                canvas.drawArc(arcRect, 38f, 282f, false, iconPaint)
                val tipX = cx + r * 0.766f
                val tipY = cy - r * 0.643f
                iconPath.rewind()
                iconPath.moveTo(tipX + r * 0.02f, tipY - r * 0.46f)
                iconPath.lineTo(tipX, tipY)
                iconPath.lineTo(tipX - r * 0.45f, tipY - r * 0.06f)
                canvas.drawPath(iconPath, iconPaint)
            }
            Md3eIcon.DELETE -> {
                // Скруглённая корзина MD3E
                val bw = r * 1.45f
                val bh = r * 1.40f
                val topY = cy - bh * 0.44f
                val botY = cy + bh * 0.62f
                // Крышка и ручка
                canvas.drawLine(cx - bw * 0.62f, topY, cx + bw * 0.62f, topY, iconPaint)
                canvas.drawLine(cx - bw * 0.24f, topY - r * 0.30f, cx + bw * 0.24f, topY - r * 0.30f, iconPaint)
                // Корпус
                iconPath.rewind()
                iconPath.moveTo(cx - bw * 0.46f, topY)
                iconPath.lineTo(cx - bw * 0.38f, botY)
                iconPath.lineTo(cx + bw * 0.38f, botY)
                iconPath.lineTo(cx + bw * 0.46f, topY)
                canvas.drawPath(iconPath, iconPaint)
                // Внутренние линии
                canvas.drawLine(cx - bw * 0.14f, topY + bh * 0.26f, cx - bw * 0.14f, botY - bh * 0.22f, iconPaint)
                canvas.drawLine(cx + bw * 0.14f, topY + bh * 0.26f, cx + bw * 0.14f, botY - bh * 0.22f, iconPaint)
            }
            Md3eIcon.EDIT -> {
                // Скруглённый карандаш
                val s = r * 0.88f
                iconPath.rewind()
                iconPath.moveTo(cx - s, cy + s)
                iconPath.lineTo(cx - s * 0.38f, cy + s * 0.92f)
                iconPath.lineTo(cx + s * 0.92f, cy - s * 0.38f)
                iconPath.lineTo(cx + s * 0.38f, cy - s * 0.92f)
                iconPath.lineTo(cx - s * 0.92f, cy + s * 0.38f)
                iconPath.close()
                canvas.drawPath(iconPath, iconPaint)
            }
            Md3eIcon.ARROW_UP_RIGHT -> {
                val s = r * 0.78f
                canvas.drawLine(cx - s, cy + s, cx + s, cy - s, iconPaint)
                iconPath.rewind()
                iconPath.moveTo(cx - s * 0.15f, cy - s)
                iconPath.lineTo(cx + s, cy - s)
                iconPath.lineTo(cx + s, cy + s * 0.15f)
                canvas.drawPath(iconPath, iconPaint)
            }
            Md3eIcon.CHEVRON_RIGHT -> {
                val sx = r * 0.38f
                val sy = r * 0.72f
                iconPath.rewind()
                iconPath.moveTo(cx - sx * 0.6f, cy - sy)
                iconPath.lineTo(cx + sx, cy)
                iconPath.lineTo(cx - sx * 0.6f, cy + sy)
                canvas.drawPath(iconPath, iconPaint)
            }
        }
        canvas.restore()
    }
}
