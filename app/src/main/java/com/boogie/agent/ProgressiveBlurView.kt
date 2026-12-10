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
    private var lastW = 0
    private var lastH = 0
    private var bleedPx = 0
    private val myLoc = IntArray(2)
    private val srcLoc = IntArray(2)

    private var sourceNodeObj: Any? = null
    private var band1NodeObj: Any? = null
    private var band2NodeObj: Any? = null
    private var band3NodeObj: Any? = null
    private var band4NodeObj: Any? = null

    private var mask1Paint: Paint? = null
    private var mask2Paint: Paint? = null
    private var mask3Paint: Paint? = null
    private var mask4Paint: Paint? = null
    private var tintPaint: Paint? = null
    private var fallbackPaint: Paint? = null

    private var lastInvalidateMs: Long = 0L
    private var pendingInvalidate: Boolean = false
    private val deferredInvalidate = Runnable {
        pendingInvalidate = false
        lastInvalidateMs = SystemClock.uptimeMillis()
        if (isAttachedToWindow) invalidate()
    }

    fun invalidateThrottled(minIntervalMs: Long = 34L) {
        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastInvalidateMs
        if (elapsed >= minIntervalMs) {
            if (pendingInvalidate) {
                removeCallbacks(deferredInvalidate)
                pendingInvalidate = false
            }
            lastInvalidateMs = now
            invalidate()
        } else if (!pendingInvalidate) {
            pendingInvalidate = true
            postDelayed(deferredInvalidate, (minIntervalMs - elapsed).coerceAtLeast(8L))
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
        bleedPx = (32f * d).toInt()
        val recH = h + bleedPx

        mask1Paint = makeSmoothMaskPaint(hf, 0f, minOf(44f * d, hf), power = 1.35)
        mask2Paint = makeSmoothMaskPaint(hf, minOf(16f * d, hf * 0.35f), minOf(62f * d, hf), power = 1.1)
        mask3Paint = makeSmoothMaskPaint(hf, minOf(32f * d, hf * 0.55f), minOf(82f * d, hf), power = 1.0)
        mask4Paint = makeSmoothMaskPaint(hf, minOf(48f * d, hf * 0.72f), minOf(102f * d, hf), power = 1.0)
        tintPaint = makeSmoothTintPaint(hf, minOf(14f * d, hf * 0.25f), maxAlpha = 0.95f, power = 1.35)
        fallbackPaint = makeSmoothTintPaint(hf, 0f, maxAlpha = 0.97f, power = 1.2)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val tag = if (edge == BlurEdge.TOP) "top" else "bot"
            val src = (sourceNodeObj as? RenderNode) ?: RenderNode("blurSrc_$tag").also { sourceNodeObj = it }
            val b1 = (band1NodeObj as? RenderNode) ?: RenderNode("blurB1_$tag").also { band1NodeObj = it }
            val b2 = (band2NodeObj as? RenderNode) ?: RenderNode("blurB2_$tag").also { band2NodeObj = it }
            val b3 = (band3NodeObj as? RenderNode) ?: RenderNode("blurB3_$tag").also { band3NodeObj = it }
            val b4 = (band4NodeObj as? RenderNode) ?: RenderNode("blurB4_$tag").also { band4NodeObj = it }

            src.setPosition(0, 0, w, recH)
            b1.setPosition(0, 0, w, recH)
            b2.setPosition(0, 0, w, recH)
            b3.setPosition(0, 0, w, recH)
            b4.setPosition(0, 0, w, recH)

            b1.setRenderEffect(RenderEffect.createBlurEffect(2.2f * d, 2.2f * d, Shader.TileMode.CLAMP))
            b2.setRenderEffect(RenderEffect.createBlurEffect(6.0f * d, 6.0f * d, Shader.TileMode.CLAMP))
            b3.setRenderEffect(RenderEffect.createBlurEffect(13.0f * d, 13.0f * d, Shader.TileMode.CLAMP))
            b4.setRenderEffect(RenderEffect.createBlurEffect(24.0f * d, 24.0f * d, Shader.TileMode.CLAMP))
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
            val b4 = band4NodeObj as? RenderNode
            if (src != null && b1 != null && b2 != null && b3 != null && b4 != null) {
                val obs = sourceView as? ObservableBlurContainer
                try {
                    getLocationInWindow(myLoc)
                    sourceView.getLocationInWindow(srcLoc)
                    val dx = (srcLoc[0] - myLoc[0]).toFloat()
                    val dy = (srcLoc[1] - myLoc[1]).toFloat()
                    val recH = h + bleedPx
                    val yShift = if (edge == BlurEdge.BOTTOM) bleedPx.toFloat() else 0f

                    val rec = src.beginRecording(w, recH)
                    rec.drawColor(tintColor)
                    rec.translate(dx, dy + yShift)
                    obs?.isCapturingBlurSource = true
                    try {
                        sourceView.draw(rec)
                    } finally {
                        obs?.isCapturingBlurSource = false
                    }
                    src.endRecording()

                    fun drawBlurBand(node: RenderNode, maskPaint: Paint) {
                        val bRec = node.beginRecording(w, recH)
                        bRec.drawRenderNode(src)
                        node.endRecording()
                        val save = canvas.saveLayer(0f, 0f, w.toFloat(), h.toFloat(), null)
                        if (yShift != 0f) {
                            canvas.save()
                            canvas.translate(0f, -yShift)
                            canvas.drawRenderNode(node)
                            canvas.restore()
                        } else {
                            canvas.drawRenderNode(node)
                        }
                        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), maskPaint)
                        canvas.restoreToCount(save)
                    }

                    drawBlurBand(b1, mask1Paint!!)
                    drawBlurBand(b2, mask2Paint!!)
                    drawBlurBand(b3, mask3Paint!!)
                    drawBlurBand(b4, mask4Paint!!)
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
