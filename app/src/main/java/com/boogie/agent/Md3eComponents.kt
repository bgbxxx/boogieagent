package com.boogie.agent

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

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
 * Плоский Material 3 Expressive тумблер:
 * — OFF: приглушённый трек с контуром и меньшим кружком (16dp)
 * — ON: пастельно-акцентный трек (primary) и крупный контрастный кружок (24dp, onPrimary)
 * — Пружинистая анимация позиции, размера и цвета
 */
class Md3eToggleView(
    ctx: Context,
    private val pal: ExpressivePalette,
    initialChecked: Boolean
) : View(ctx) {

    private var checkedState: Boolean = initialChecked
    private var progress: Float = if (initialChecked) 1f else 0f
    private var pressFactor: Float = 0f
    private var toggleAnimator: ValueAnimator? = null
    private var pressAnimator: ValueAnimator? = null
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

    fun isCheckedNow(): Boolean = checkedState

    fun setPressedVisual(pressed: Boolean) {
        val target = if (pressed) 1f else 0f
        if (abs(pressFactor - target) < 0.01f && pressAnimator == null) return
        pressAnimator?.cancel()
        pressAnimator = ValueAnimator.ofFloat(pressFactor, target).apply {
            duration = if (pressed) 100L else 220L
            interpolator = if (pressed) DecelerateInterpolator(1.5f) else OvershootInterpolator(1.2f)
            addUpdateListener {
                pressFactor = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun setCheckedState(checked: Boolean, animate: Boolean) {
        if (checkedState == checked && toggleAnimator == null) return
        checkedState = checked
        val target = if (checked) 1f else 0f
        toggleAnimator?.cancel()
        if (!animate) {
            progress = target
            invalidate()
            return
        }
        toggleAnimator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 280L
            interpolator = OvershootInterpolator(1.05f)
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((52f * d).roundToInt(), (32f * d).roundToInt())
    }

    override fun onDetachedFromWindow() {
        toggleAnimator?.cancel()
        toggleAnimator = null
        pressAnimator?.cancel()
        pressAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cp = progress.coerceIn(0f, 1f)
        val offTrack = pal.surfaceContainerHigh
        val onTrack = pal.primary
        val trackColor = Md3eStyle.blendColors(offTrack, onTrack, cp)

        trackRect.set(0f, 0f, w, h)
        val trackR = h / 2f
        trackFillPaint.color = trackColor
        canvas.drawRoundRect(trackRect, trackR, trackR, trackFillPaint)

        // Контур трека виден в OFF и мягко исчезает в ON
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

        // Бегунок: 16dp в OFF -> 24dp в ON (+ лёгкое вытягивание при нажатии)
        val baseR = (8.0f + 4.0f * cp) * d
        val pressStretchX = (pressFactor.coerceIn(0f, 1.2f) * 2.2f) * d
        val pressGrowY = (pressFactor.coerceIn(0f, 1.2f) * 0.9f) * d
        val rx = (baseR + pressStretchX).coerceAtMost(h * 0.44f)
        val ry = (baseR + pressGrowY).coerceAtMost(h * 0.42f)

        val minCx = h / 2f
        val maxCx = w - h / 2f
        val cx = (minCx + (maxCx - minCx) * progress).coerceIn(rx + 2f * d, w - rx - 2f * d)
        val cy = h / 2f

        val thumbOffColor = Md3eStyle.blendColors(pal.onSurfaceVariant, pal.outlineVariant, 0.25f)
        val thumbOnColor = pal.onPrimary
        thumbPaint.color = Md3eStyle.blendColors(thumbOffColor, thumbOnColor, cp)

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
    private var onChanged: ((View, Boolean) -> Unit)? = null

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
            textCol.addView(TextView(ctx).apply {
                text = subtitle
                setTextColor(pal.onSurfaceVariant)
                textSize = 12f
                setPadding(0, dp(2), 0, 0)
            })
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
 * Material 3 Expressive Connected Button Group:
 * — Элементы стоят плотно с зазором 3dp
 * — У неактивных внешние углы группы скруглены полностью (22dp), внутренние — 6dp
 * — У выбранного все 4 угла пружинисто превращаются в полную пилюлю (22dp)
 * — При нажатии и выборе активный сегмент пружинисто расширяется, сжимая соседние
 */
class Md3eConnectedGroup(
    ctx: Context,
    private val pal: ExpressivePalette,
    private val fillWidth: Boolean = true,
    buttonHeightDp: Int = 44,
    private val textSizeSp: Float = 13.5f
) : ViewGroup(ctx) {

    data class SegmentItem(
        val id: String,
        val label: String,
        val mutedText: Boolean = false
    )

    private val d = resources.displayMetrics.density
    private fun dpF(v: Float): Float = v * d
    private fun dp(v: Int): Int = (v * d).roundToInt()

    private val gapPx = dp(3)
    private val btnHeightPx = dp(buttonHeightDp)
    private val innerCornerPx = dpF(6f)
    private val pillCornerPx = btnHeightPx / 2f
    private val basePadHPx = dp(14)

    private val items = mutableListOf<SegmentItem>()
    private val buttons = mutableListOf<TextView>()
    private val drawables = mutableListOf<GradientDrawable>()
    private val selFracs = mutableListOf<Float>()
    private val pressFracs = mutableListOf<Float>()
    private val baseWidths = mutableListOf<Int>()

    private var selectedIdx: Int = -1
    private var pressedIdx: Int = -1
    private var selAnimator: ValueAnimator? = null
    private var pressAnimator: ValueAnimator? = null

    var onItemSelected: ((id: String, index: Int) -> Unit)? = null

    init {
        clipToPadding = false
        clipChildren = false
    }

    fun currentIds(): List<String> = items.map { it.id }

    fun getSelectedId(): String? = items.getOrNull(selectedIdx)?.id

    fun setItems(newItems: List<SegmentItem>, initialSelectedId: String? = null) {
        selAnimator?.cancel()
        pressAnimator?.cancel()
        selAnimator = null
        pressAnimator = null
        removeAllViews()
        items.clear()
        buttons.clear()
        drawables.clear()
        selFracs.clear()
        pressFracs.clear()
        baseWidths.clear()
        pressedIdx = -1

        items.addAll(newItems)
        selectedIdx = if (initialSelectedId != null) {
            items.indexOfFirst { it.id.equals(initialSelectedId, ignoreCase = true) }
        } else {
            if (items.isNotEmpty()) 0 else -1
        }

        items.forEachIndexed { idx, item ->
            val isSel = idx == selectedIdx
            val bg = GradientDrawable()
            val tv = TextView(context).apply {
                text = item.label
                textSize = textSizeSp
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                isSingleLine = true
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), 0, dp(8), 0)
                background = bg
                isClickable = true
                isFocusable = true
            }
            tv.setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> animatePress(idx)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animatePress(-1)
                }
                false
            }
            tv.setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                selectByIndex(idx, animate = true, notify = true)
            }
            buttons.add(tv)
            drawables.add(bg)
            selFracs.add(if (isSel) 1f else 0f)
            pressFracs.add(0f)
            baseWidths.add(0)
            addView(tv)
        }
        applyVisuals()
        requestLayout()
    }

    fun updateItemLabel(id: String, newLabel: String, mutedText: Boolean? = null) {
        val idx = items.indexOfFirst { it.id.equals(id, ignoreCase = true) }
        if (idx < 0) return
        val cur = items[idx]
        val nextMuted = mutedText ?: cur.mutedText
        if (cur.label == newLabel && cur.mutedText == nextMuted) return
        items[idx] = cur.copy(label = newLabel, mutedText = nextMuted)
        buttons[idx].text = newLabel
        applyVisuals()
        requestLayout()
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
        selAnimator?.cancel()
        if (!animate) {
            for (i in selFracs.indices) selFracs[i] = if (i == newIndex) 1f else 0f
            applyVisuals()
            requestLayout()
        } else {
            val starts = selFracs.toFloatArray()
            val targets = FloatArray(selFracs.size) { if (it == newIndex) 1f else 0f }
            selAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 380L
                interpolator = OvershootInterpolator(1.35f)
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    for (i in selFracs.indices) {
                        selFracs[i] = starts[i] + (targets[i] - starts[i]) * f
                    }
                    applyVisuals()
                    requestLayout()
                }
                start()
            }
        }
        scrollSelectedIntoView(newIndex)
        if (notify) onItemSelected?.invoke(items[newIndex].id, newIndex)
    }

    private fun animatePress(targetIdx: Int) {
        if (pressedIdx == targetIdx) return
        pressedIdx = targetIdx
        pressAnimator?.cancel()
        val starts = pressFracs.toFloatArray()
        val targets = FloatArray(pressFracs.size) { if (it == targetIdx) 1f else 0f }
        pressAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (targetIdx >= 0) 130L else 260L
            interpolator = if (targetIdx >= 0) DecelerateInterpolator(1.6f) else OvershootInterpolator(1.3f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                for (i in pressFracs.indices) {
                    pressFracs[i] = starts[i] + (targets[i] - starts[i]) * f
                }
                requestLayout()
            }
            start()
        }
    }

    private fun scrollSelectedIntoView(idx: Int) {
        val hScroll = parent as? HorizontalScrollView ?: return
        val btn = buttons.getOrNull(idx) ?: return
        post {
            val targetX = (btn.left + btn.width / 2) - (hScroll.width / 2)
            hScroll.smoothScrollTo(targetX.coerceAtLeast(0), 0)
        }
    }

    private fun applyVisuals() {
        val n = buttons.size
        val inactiveBg = pal.surfaceContainerHigh
        val activeBg = pal.primary
        val activeFg = pal.onPrimary

        for (i in 0 until n) {
            val c = selFracs[i].coerceIn(0f, 1f)
            val inactiveFg = if (items[i].mutedText) pal.onSurfaceVariant else pal.onSurface
            val bgCol = Md3eStyle.blendColors(inactiveBg, activeBg, c)
            val fgCol = Md3eStyle.blendColors(inactiveFg, activeFg, c)

            val leftBase = if (i == 0) pillCornerPx else innerCornerPx
            val rightBase = if (i == n - 1) pillCornerPx else innerCornerPx
            val rL = leftBase + (pillCornerPx - leftBase) * c
            val rR = rightBase + (pillCornerPx - rightBase) * c

            drawables[i].apply {
                setColor(bgCol)
                cornerRadii = floatArrayOf(rL, rL, rR, rR, rR, rR, rL, rL)
            }
            buttons[i].setTextColor(fgCol)
        }
    }

    override fun onDetachedFromWindow() {
        selAnimator?.cancel()
        selAnimator = null
        pressAnimator?.cancel()
        pressAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val n = buttons.size
        val h = btnHeightPx + paddingTop + paddingBottom
        if (n == 0) {
            setMeasuredDimension(resolveSize(paddingLeft + paddingRight, widthMeasureSpec), h)
            return
        }

        val availW = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val totalGaps = gapPx * (n - 1)

        var naturalSum = 0
        for (i in 0 until n) {
            val tv = buttons[i]
            val textW = tv.paint.measureText(tv.text?.toString().orEmpty()).roundToInt()
            val nat = (textW + basePadHPx * 2).coerceAtLeast(dp(56))
            baseWidths[i] = nat
            naturalSum += nat
        }

        val useFill = (fillWidth && availW > 0) || (widthMode == MeasureSpec.EXACTLY && availW >= naturalSum + totalGaps)
        val childWidths = IntArray(n)

        if (useFill && availW > totalGaps) {
            val contentW = availW - totalGaps
            // При равных коротких метках даём одинаковый базовый вес, при сильно разных — чуть учитываем длину текста
            val maxNat = baseWidths.maxOrNull()?.coerceAtLeast(1) ?: 1
            val minNat = baseWidths.minOrNull()?.coerceAtLeast(1) ?: 1
            val uneven = maxNat.toFloat() / minNat.toFloat() > 1.45f
            val selBoost = if (n == 2) 0.24f else 0.30f
            val pressBoost = 0.16f

            val weights = FloatArray(n)
            var weightSum = 0f
            for (i in 0 until n) {
                val baseW = if (uneven) (0.55f + 0.45f * (baseWidths[i].toFloat() / maxNat)) else 1f
                val boost = (selFracs[i] * selBoost + pressFracs[i] * pressBoost).coerceAtLeast(-0.12f)
                val w = (baseW * (1f + boost)).coerceAtLeast(0.45f)
                weights[i] = w
                weightSum += w
            }
            var used = 0
            for (i in 0 until n) {
                val cw = if (i == n - 1) {
                    (contentW - used).coerceAtLeast(dp(36))
                } else {
                    ((contentW * (weights[i] / weightSum)).roundToInt()).coerceAtLeast(dp(36))
                }
                childWidths[i] = cw
                used += cw
            }
            val measuredW = availW + paddingLeft + paddingRight
            for (i in 0 until n) {
                buttons[i].measure(
                    MeasureSpec.makeMeasureSpec(childWidths[i], MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(btnHeightPx, MeasureSpec.EXACTLY)
                )
            }
            setMeasuredDimension(measuredW, h)
        } else {
            // Прокручиваемый режим: активный пружинисто расширяется, ближайшие соседи слегка сжимаются
            val expandPx = dpF(14f)
            val pressPx = dpF(8f)
            val neighborSqueezePx = dpF(5f)
            var totalW = totalGaps
            for (i in 0 until n) {
                val ownExpand = selFracs[i] * expandPx + pressFracs[i] * pressPx
                var squeeze = 0f
                if (i > 0) squeeze += (selFracs[i - 1].coerceAtLeast(0f) + pressFracs[i - 1].coerceAtLeast(0f)) * neighborSqueezePx
                if (i + 1 < n) squeeze += (selFracs[i + 1].coerceAtLeast(0f) + pressFracs[i + 1].coerceAtLeast(0f)) * neighborSqueezePx
                val cw = (baseWidths[i] + ownExpand - squeeze).roundToInt().coerceAtLeast(dp(48))
                childWidths[i] = cw
                totalW += cw
            }
            for (i in 0 until n) {
                buttons[i].measure(
                    MeasureSpec.makeMeasureSpec(childWidths[i], MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(btnHeightPx, MeasureSpec.EXACTLY)
                )
            }
            setMeasuredDimension(totalW + paddingLeft + paddingRight, h)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        var x = paddingLeft
        val top = paddingTop
        for (i in buttons.indices) {
            val child = buttons[i]
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            child.layout(x, top, x + cw, top + ch)
            x += cw + gapPx
        }
    }
}
