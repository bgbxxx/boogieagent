package com.boogie.agent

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
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView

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

class ProgressiveBlurView(
    ctx: Context,
    private val edge: BlurEdge,
    private val sourceView: View,
    private val tintColor: Int
) : View(ctx) {
    var scrollHost: ScrollView? = null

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

    override fun onDetachedFromWindow() {
        removeCallbacks(deferredInvalidate)
        pendingInvalidate = false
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
    private fun getOverscrollPull(): Pair<Float, Float> {
        val sv = scrollHost ?: return 0f to 0f
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return 0f to 0f
        val topDist = try { sv.topEdgeEffectDistance } catch (_: Throwable) { 0f }
        val botDist = try { sv.bottomEdgeEffectDistance } catch (_: Throwable) { 0f }
        return topDist to botDist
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

                    val (topPull, botPull) = getOverscrollPull()
                    val sv = scrollHost
                    val svH = (sv?.height ?: h).toFloat().coerceAtLeast(1f)
                    val isPulling = topPull > 0.0005f || botPull > 0.0005f

                    val rec = src.beginRecording(capW, capH)
                    rec.drawColor(tintColor)
                    rec.scale(0.5f, 0.5f)
                    rec.translate(dx, dy + yShift)

                    // Повторяем системный stretch EdgeEffect при оверскролле за край
                    if (isPulling && sv != null) {
                        val svLoc = IntArray(2)
                        sv.getLocationInWindow(svLoc)
                        val svTopInSrc = (svLoc[1] - srcLoc[1]).toFloat()
                        if (topPull > 0.0005f) {
                            val sy = 1f + topPull
                            rec.scale(1f, sy, 0f, svTopInSrc)
                        } else if (botPull > 0.0005f) {
                            val sy = 1f + botPull
                            rec.scale(1f, sy, 0f, svTopInSrc + svH)
                        }
                    }

                    obs?.isCapturingBlurSource = true
                    try {
                        sourceView.draw(rec)
                    } finally {
                        obs?.isCapturingBlurSource = false
                    }
                    src.endRecording()

                    fun drawBlurBand(node: RenderNode, maskPaint: Paint) {
                        val bRec = node.beginRecording(capW, capH)
                        bRec.drawRenderNode(src)
                        node.endRecording()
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

                    // Пока пользователь тянет или отпускает оверскролл — перерисовываем каждый кадр
                    if (isPulling) {
                        postInvalidateOnAnimation()
                    }
                    return
                } catch (_: Throwable) {
                    obs?.isCapturingBlurSource = false
                }
            }
        }
        fallbackPaint?.let { canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), it) }
    }
}
