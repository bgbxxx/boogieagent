package com.boogie.agent

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Нативный MD3 Expressive слайдер на Canvas с VSync-физикой пружины (60–120 Гц, 0 аллокаций в onDraw):
 * — толстая закруглённая активная дорожка с разрывом у вертикального бегунка-капсулы;
 * — точка-ограничитель на правом конце;
 * — бегунок пружинисто сужается/вытягивается при захвате пальцем.
 */
class Md3eSliderView(
    ctx: Context,
    private val pal: ExpressivePalette,
    private val minValue: Float,
    private val maxValue: Float,
    private val step: Float = 0f,
    initialValue: Float = minValue
) : View(ctx) {

    private val d = resources.displayMetrics.density
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val inactivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stopPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()

    private var rawValue: Float = snap(initialValue)
    private var fracPos: Float = valueToFrac(rawValue)
    private var fracVel: Float = 0f
    private var dragPos: Float = 0f
    private var dragVel: Float = 0f
    private var isDragging: Boolean = false
    private var lastHapticStep: Int = Int.MIN_VALUE

    private var animRunning = false
    private var lastFrameNs = 0L
    private val frameRunnable = Runnable { stepSprings() }

    var onValueChanged: ((Float, Boolean) -> Unit)? = null

    private fun snap(v: Float): Float {
        val clamped = v.coerceIn(minValue, maxValue)
        if (step <= 0f) return clamped
        val steps = ((clamped - minValue) / step).roundToInt()
        return (minValue + steps * step).coerceIn(minValue, maxValue)
    }

    private fun valueToFrac(v: Float): Float {
        val span = (maxValue - minValue).coerceAtLeast(1e-5f)
        return ((v - minValue) / span).coerceIn(0f, 1f)
    }

    fun getValue(): Float = rawValue

    fun setValue(v: Float, animate: Boolean = false, notify: Boolean = false) {
        val next = snap(v)
        val changed = abs(next - rawValue) > 1e-5f
        rawValue = next
        val targetF = valueToFrac(next)
        if (!animate) {
            fracPos = targetF
            fracVel = 0f
            invalidate()
        } else {
            ensureAnimating()
        }
        if (notify && changed) {
            onValueChanged?.invoke(rawValue, false)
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
        val dt = ((nowNs - lastFrameNs) * 1e-9f).coerceIn(0.001f, 0.032f)
        lastFrameNs = nowNs

        val targetFrac = valueToFrac(rawValue)
        val targetDrag = if (isDragging) 1f else 0f

        val kFrac = if (isDragging) 1400f else 540f
        val cFrac = 2f * sqrt(kFrac) * 0.88f
        val kDrag = 520f
        val cDrag = 2f * sqrt(kDrag) * 0.72f

        var rem = dt
        while (rem > 0f) {
            val s = if (rem > 0.004f) 0.004f else rem
            val aF = kFrac * (targetFrac - fracPos) - cFrac * fracVel
            fracVel += aF * s
            fracPos += fracVel * s

            val aD = kDrag * (targetDrag - dragPos) - cDrag * dragVel
            dragVel += aD * s
            dragPos += dragVel * s
            rem -= s
        }

        val settled = abs(fracPos - targetFrac) < 0.0008f && abs(fracVel) < 0.004f &&
            abs(dragPos - targetDrag) < 0.001f && abs(dragVel) < 0.005f

        if (settled) {
            fracPos = targetFrac
            fracVel = 0f
            dragPos = targetDrag
            dragVel = 0f
            animRunning = false
            invalidate()
        } else {
            invalidate()
            postOnAnimation(frameRunnable)
        }
    }

    override fun onDetachedFromWindow() {
        stopAnimating()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = (38f * d).roundToInt()
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    private fun updateFromTouchX(x: Float) {
        val pad = 10f * d
        val usable = (width - pad * 2f).coerceAtLeast(1f)
        val f = ((x - pad) / usable).coerceIn(0f, 1f)
        val next = snap(minValue + f * (maxValue - minValue))
        val changed = abs(next - rawValue) > 1e-5f
        rawValue = next
        if (changed) {
            if (step > 0f) {
                val idx = ((next - minValue) / step).roundToInt()
                if (idx != lastHapticStep) {
                    lastHapticStep = idx
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            onValueChanged?.invoke(rawValue, true)
        }
        ensureAnimating()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isDragging = true
                lastHapticStep = if (step > 0f) ((rawValue - minValue) / step).roundToInt() else Int.MIN_VALUE
                updateFromTouchX(event.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging) updateFromTouchX(event.x)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    isDragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    ensureAnimating()
                    onValueChanged?.invoke(rawValue, false)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val pad = 10f * d
        val trackL = pad
        val trackR = w - pad
        val usable = (trackR - trackL).coerceAtLeast(1f)
        val cy = h * 0.5f

        val fp = fracPos.coerceIn(0f, 1f)
        val dpv = dragPos.coerceIn(0f, 1.15f)
        val thumbX = trackL + fp * usable

        val trackH = 12f * d
        val outerR = trackH * 0.5f
        val innerR = 3f * d
        val thumbW = (4.5f - 1.3f * dpv.coerceIn(0f, 1f)) * d
        val thumbH = (26f + 4.5f * dpv.coerceIn(0f, 1.1f)) * d
        val gap = (5.5f + 1.2f * dpv.coerceIn(0f, 1f)) * d

        val leftEnd = thumbX - thumbW * 0.5f - gap
        val rightStart = thumbX + thumbW * 0.5f + gap

        activePaint.color = if (isEnabled) pal.primary else pal.outlineVariant
        inactivePaint.color = pal.surfaceContainerHigh
        thumbPaint.color = if (isEnabled) pal.primary else pal.onSurfaceVariant
        stopPaint.color = pal.primary

        if (leftEnd > trackL + 2f * d) {
            rect.set(trackL, cy - trackH * 0.5f, leftEnd, cy + trackH * 0.5f)
            canvas.drawRoundRect(rect, outerR, outerR, activePaint)
            // Подрезаем внутренний угол чуть строже в стиле MD3E, если отрезок достаточно длинный
            if (rect.width() > outerR * 1.4f) {
                rect.set(leftEnd - outerR, cy - trackH * 0.5f, leftEnd, cy + trackH * 0.5f)
                canvas.drawRoundRect(rect, innerR, innerR, activePaint)
            }
        }

        if (rightStart < trackR - 2f * d) {
            rect.set(rightStart, cy - trackH * 0.5f, trackR, cy + trackH * 0.5f)
            canvas.drawRoundRect(rect, outerR, outerR, inactivePaint)
            if (rect.width() > outerR * 1.4f) {
                rect.set(rightStart, cy - trackH * 0.5f, rightStart + outerR, cy + trackH * 0.5f)
                canvas.drawRoundRect(rect, innerR, innerR, inactivePaint)
            }
            if (trackR - rightStart > 10f * d) {
                canvas.drawCircle(trackR - 6f * d, cy, 2f * d, stopPaint)
            }
        }

        rect.set(
            thumbX - thumbW * 0.5f,
            cy - thumbH * 0.5f,
            thumbX + thumbW * 0.5f,
            cy + thumbH * 0.5f
        )
        canvas.drawRoundRect(rect, thumbW * 0.5f, thumbW * 0.5f, thumbPaint)
    }
}

class Md3eSliderRow(
    ctx: Context,
    pal: ExpressivePalette,
    title: String,
    minValue: Float,
    maxValue: Float,
    step: Float,
    initialValue: Float,
    private val formatValue: (Float) -> String,
    subtitle: String? = null
) : LinearLayout(ctx) {

    private val d = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * d).roundToInt()

    private val valuePill: TextView
    val slider: Md3eSliderView

    init {
        orientation = VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(10))
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

        val topRow = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        val titleCol = LinearLayout(ctx).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) }
        }
        titleCol.addView(TextView(ctx).apply {
            text = title
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        if (!subtitle.isNullOrBlank()) {
            titleCol.addView(TextView(ctx).apply {
                text = subtitle
                textSize = 11.8f
                setTextColor(pal.onSurfaceVariant)
                setPadding(0, dp(2), 0, 0)
            })
        }
        valuePill = TextView(ctx).apply {
            text = formatValue(initialValue)
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            setPadding(dp(9), dp(3), dp(9), dp(3))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(pal.secondaryContainer)
                cornerRadius = dp(11).toFloat()
            }
        }
        topRow.addView(titleCol)
        topRow.addView(valuePill)
        addView(topRow)

        slider = Md3eSliderView(ctx, pal, minValue, maxValue, step, initialValue).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(38)).apply { topMargin = dp(4) }
        }
        addView(slider)
    }

    fun setOnSliderChanged(listener: (Float, Boolean) -> Unit) {
        slider.onValueChanged = { v, fromUser ->
            valuePill.text = formatValue(v)
            listener(v, fromUser)
        }
    }

    fun setValue(v: Float, animate: Boolean = false) {
        slider.setValue(v, animate = animate, notify = false)
        valuePill.text = formatValue(slider.getValue())
    }
}
