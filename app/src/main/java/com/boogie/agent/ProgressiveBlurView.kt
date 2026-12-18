package com.boogie.agent

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.ScrollView
import kotlin.math.abs

enum class BlurEdge { TOP, BOTTOM }

class ObservableBlurContainer(ctx: Context) : LinearLayout(ctx) {
    var isCapturingBlurSource: Boolean = false
    var onFrameDrawn: (() -> Unit)? = null

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (!isCapturingBlurSource) {
            onFrameDrawn?.invoke()
        }
    }
}

class ElasticScrollView(ctx: Context) : ScrollView(ctx) {
    var onOverscrollChanged: (() -> Unit)? = null

    private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var downY = 0f
    private var lastY = 0f
    private var trackingTouch = false
    private var overPullPx = 0f
    private var settleAnim: ValueAnimator? = null

    init {
        super.setOverScrollMode(OVER_SCROLL_NEVER)
    }

    override fun setOverScrollMode(mode: Int) {
        super.setOverScrollMode(OVER_SCROLL_NEVER)
    }

    private fun applyOverPull(px: Float) {
        overPullPx = px
        val child = getChildAt(0) ?: return
        if (abs(px) < 0.5f) {
            child.scaleY = 1f
            child.translationY = 0f
            onOverscrollChanged?.invoke()
            return
        }
        val h = height.coerceAtLeast(1).toFloat()
        val norm = (abs(px) / h).coerceIn(0f, 1.6f)
        val stretch = 0.085f * (1f - 1f / (1f + norm * 2.2f))
        val shift = px * 0.14f / (1f + norm * 1.4f)
        child.pivotX = child.width * 0.5f
        child.pivotY = if (px > 0f) {
            scrollY.toFloat()
        } else {
            (scrollY + height).toFloat().coerceAtMost(child.height.toFloat())
        }
        child.scaleY = 1f + stretch
        child.translationY = shift
        onOverscrollChanged?.invoke()
    }

    private fun settleBack() {
        val start = overPullPx
        if (abs(start) < 0.5f) {
            applyOverPull(0f)
            return
        }
        settleAnim?.cancel()
        settleAnim = ValueAnimator.ofFloat(start, 0f).apply {
            duration = 280L
            interpolator = DecelerateInterpolator(2.3f)
            addUpdateListener { va ->
                applyOverPull(va.animatedValue as Float)
            }
            start()
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                settleAnim?.cancel()
                downY = ev.y
                lastY = ev.y
                trackingTouch = true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = ev.y - downY
                lastY = ev.y
                if (!canScrollVertically(-1) && !canScrollVertically(1) && abs(dy) > touchSlop) {
                    return true
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                trackingTouch = false
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                settleAnim?.cancel()
                lastY = ev.y
                trackingTouch = true
                return super.onTouchEvent(ev)
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                trackingTouch = false
                return super.onTouchEvent(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!trackingTouch) {
                    lastY = ev.y
                    trackingTouch = true
                }
                val dy = ev.y - lastY
                lastY = ev.y

                if (overPullPx > 0f) {
                    val next = (overPullPx + dy).coerceAtLeast(0f)
                    applyOverPull(next)
                    if (next > 0f) return true
                } else if (overPullPx < 0f) {
                    val next = (overPullPx + dy).coerceAtMost(0f)
                    applyOverPull(next)
                    if (next < 0f) return true
                } else {
                    if (dy > 0f && !canScrollVertically(-1)) {
                        applyOverPull(dy)
                        return true
                    }
                    if (dy < 0f && !canScrollVertically(1)) {
                        applyOverPull(dy)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                trackingTouch = false
                if (abs(overPullPx) >= 0.5f) {
                    settleBack()
                    super.onTouchEvent(ev)
                    return true
                }
            }
        }
        return super.onTouchEvent(ev)
    }

    override fun onDetachedFromWindow() {
        settleAnim?.cancel()
        if (overPullPx != 0f) applyOverPull(0f)
        super.onDetachedFromWindow()
    }
}

class ProgressiveBlurView(
    ctx: Context,
    private val edge: BlurEdge,
    private val sourceView: View,
    private val tintColor: Int
) : View(ctx) {
    private var lastW = 0
    private var lastH = 0
    private var bleedPx = 0
    private var capW = 0
    private var capH = 0
    private val myLoc = IntArray(2)
    private val srcLoc = IntArray(2)

    private var sourceNodeObj: Any? = null
    private var band1NodeObj: Any? = null
    private var band2NodeObj: Any? = null
    private var band3NodeObj: Any? = null

    private var mask1Paint: Paint? = null
    private var mask2Paint: Paint? = null
    private var mask3Paint: Paint? = null
    private var tintPaint: Paint? = null
    private var fallbackPaint: Paint? = null

    private var lastInvalidateMs: Long = 0L
    private var pendingInvalidate: Boolean = false
    private val deferredInvalidate = Runnable {
        pendingInvalidate = false
        lastInvalidateMs = SystemClock.uptimeMillis()
        if (isAttachedToWindow) invalidate()
    }

    fun invalidateNow() {
        if (pendingInvalidate) {
            removeCallbacks(deferredInvalidate)
            pendingInvalidate = false
        }
        lastInvalidateMs = SystemClock.uptimeMillis()
        if (isAttachedToWindow) invalidate()
    }

    fun invalidateThrottled(minIntervalMs: Long = 16L) {
        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastInvalidateMs
        if (elapsed >= minIntervalMs) {
            invalidateNow()
        } else if (!pendingInvalidate) {
            pendingInvalidate = true
            postDelayed(deferredInvalidate, (minIntervalMs - elapsed).coerceAtLeast(4L))
        }
    }

    @SuppressLint("NewApi")
    override fun onDetachedFromWindow() {
        removeCallbacks(deferredInvalidate)
        pendingInvalidate = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (sourceNodeObj as? RenderNode)?.discardDisplayList()
            (band1NodeObj as? RenderNode)?.discardDisplayList()
            (band2NodeObj as? RenderNode)?.discardDisplayList()
            (band3NodeObj as? RenderNode)?.discardDisplayList()
        }
        super.onDetachedFromWindow()
    }

    private fun withAlpha(color: Int, a: Float): Int {
        val alphaInt = (a * 255f).toInt().coerceIn(0, 255)
        return Color.argb(alphaInt, Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun makeSmoothMaskPaint(
        hf: Float,
        startPx: Float,
        endPx: Float,
        power: Double = 1.0
    ): Paint {
        val steps = 24
        val stops = FloatArray(steps + 1)
        val colors = IntArray(steps + 1)
        val span = (endPx - startPx).coerceAtLeast(1f)
        for (i in 0..steps) {
            val yNorm = i.toFloat() / steps.toFloat()
            stops[i] = yNorm
            val distPx = if (edge == BlurEdge.TOP) (1f - yNorm) * hf else yNorm * hf
            val u = ((distPx - startPx) / span).coerceIn(0f, 1f)
            val smooth = u * u * (3f - 2f * u)
            val eased = if (power == 1.0) smooth else Math.pow(smooth.toDouble(), power).toFloat()
            colors[i] = Color.argb((eased * 255f).toInt().coerceIn(0, 255), 0, 0, 0)
        }
        return Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            shader = LinearGradient(0f, 0f, 0f, hf, colors, stops, Shader.TileMode.CLAMP)
        }
    }

    private fun makeSmoothTintPaint(
        hf: Float,
        startPx: Float,
        maxAlpha: Float,
        power: Double
    ): Paint {
        val steps = 24
        val stops = FloatArray(steps + 1)
        val colors = IntArray(steps + 1)
        val span = (hf - startPx).coerceAtLeast(1f)
        for (i in 0..steps) {
            val yNorm = i.toFloat() / steps.toFloat()
            stops[i] = yNorm
            val distPx = if (edge == BlurEdge.TOP) (1f - yNorm) * hf else yNorm * hf
            val u = ((distPx - startPx) / span).coerceIn(0f, 1f)
            val smooth = u * u * (3f - 2f * u)
            val alpha = Math.pow(smooth.toDouble(), power).toFloat() * maxAlpha
            colors[i] = withAlpha(tintColor, alpha)
        }
        return Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, 0f, hf, colors, stops, Shader.TileMode.CLAMP)
        }
    }

    @SuppressLint("NewApi")
    private fun ensureResources(w: Int, h: Int) {
        if (w == lastW && h == lastH && tintPaint != null) return
        lastW = w
        lastH = h
        val hf = h.toFloat().coerceAtLeast(1f)
        val d = resources.displayMetrics.density
        bleedPx = (28f * d).toInt()
        val recH = h + bleedPx
        capW = ((w + 1) / 2).coerceAtLeast(1)
        capH = ((recH + 1) / 2).coerceAtLeast(1)

        mask1Paint = makeSmoothMaskPaint(hf, 0f, minOf(48f * d, hf), power = 1.25)
        mask2Paint = makeSmoothMaskPaint(hf, minOf(20f * d, hf * 0.38f), minOf(74f * d, hf), power = 1.05)
        mask3Paint = makeSmoothMaskPaint(hf, minOf(42f * d, hf * 0.62f), minOf(100f * d, hf), power = 1.0)
        tintPaint = makeSmoothTintPaint(hf, minOf(14f * d, hf * 0.25f), maxAlpha = 0.95f, power = 1.35)
        fallbackPaint = makeSmoothTintPaint(hf, 0f, maxAlpha = 0.97f, power = 1.2)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val tag = if (edge == BlurEdge.TOP) "top" else "bot"
            val src = (sourceNodeObj as? RenderNode) ?: RenderNode("blurSrc_$tag").also { sourceNodeObj = it }
            val b1 = (band1NodeObj as? RenderNode) ?: RenderNode("blurB1_$tag").also { band1NodeObj = it }
            val b2 = (band2NodeObj as? RenderNode) ?: RenderNode("blurB2_$tag").also { band2NodeObj = it }
            val b3 = (band3NodeObj as? RenderNode) ?: RenderNode("blurB3_$tag").also { band3NodeObj = it }

            src.setPosition(0, 0, capW, capH)
            b1.setPosition(0, 0, capW, capH)
            b2.setPosition(0, 0, capW, capH)
            b3.setPosition(0, 0, capW, capH)

            b1.setRenderEffect(RenderEffect.createBlurEffect(1.6f * d, 1.6f * d, Shader.TileMode.CLAMP))
            b2.setRenderEffect(RenderEffect.createBlurEffect(5.2f * d, 5.2f * d, Shader.TileMode.CLAMP))
            b3.setRenderEffect(RenderEffect.createBlurEffect(12.0f * d, 12.0f * d, Shader.TileMode.CLAMP))
        }
    }

    @SuppressLint("NewApi")
    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        ensureResources(w, h)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            canvas.isHardwareAccelerated &&
            sourceView.width > 0 &&
            sourceView.height > 0
        ) {
            val src = sourceNodeObj as? RenderNode
            val b1 = band1NodeObj as? RenderNode
            val b2 = band2NodeObj as? RenderNode
            val b3 = band3NodeObj as? RenderNode
            if (src != null && b1 != null && b2 != null && b3 != null) {
                val obs = sourceView as? ObservableBlurContainer
                try {
                    getLocationInWindow(myLoc)
                    sourceView.getLocationInWindow(srcLoc)
                    val dx = (srcLoc[0] - myLoc[0]).toFloat()
                    val dy = (srcLoc[1] - myLoc[1]).toFloat()
                    val yShift = if (edge == BlurEdge.BOTTOM) bleedPx.toFloat() else 0f
                    val sx = sourceView.scaleX
                    val sy = sourceView.scaleY

                    val rec = src.beginRecording(capW, capH)
                    try {
                        rec.drawColor(tintColor)
                        rec.scale(0.5f, 0.5f)
                        rec.translate(dx, dy + yShift)
                        if (sx != 1f || sy != 1f) rec.scale(sx, sy)
                        obs?.isCapturingBlurSource = true
                        sourceView.draw(rec)
                    } finally {
                        obs?.isCapturingBlurSource = false
                        src.endRecording()
                    }

                    fun drawBlurBand(node: RenderNode, maskPaint: Paint) {
                        val bRec = node.beginRecording(capW, capH)
                        try { bRec.drawRenderNode(src) } finally { node.endRecording() }
                        val save = canvas.saveLayer(0f, 0f, w.toFloat(), h.toFloat(), null)
                        canvas.save()
                        if (yShift != 0f) canvas.translate(0f, -yShift)
                        canvas.scale(2f, 2f)
                        canvas.drawRenderNode(node)
                        canvas.restore()
                        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), maskPaint)
                        canvas.restoreToCount(save)
                    }

                    drawBlurBand(b1, mask1Paint!!)
                    drawBlurBand(b2, mask2Paint!!)
                    drawBlurBand(b3, mask3Paint!!)
                    canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), tintPaint!!)
                    return
                } catch (_: Throwable) {
                    obs?.isCapturingBlurSource = false
                }
            }
        }
        fallbackPaint?.let { canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), it) }
    }
}
