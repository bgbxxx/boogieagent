package com.boogie.agent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.Base64
import java.io.ByteArrayOutputStream
import kotlin.math.abs

data class VisualSampleGrid(
    val cols: Int,
    val rows: Int,
    val samples: IntArray,
    val srcL: Int,
    val srcT: Int,
    val srcW: Int,
    val srcH: Int,
    val minYFrac: Float,
    val maxYFrac: Float
)

data class VisualDiffReport(
    val globalChanged: Int,
    val maxTileChanged: Int,
    val roiChanged: Int,
    val totalSamples: Int
)

data class RenderedScreenshot(
    val base64: String,
    val samples: VisualSampleGrid,
    val cropLogInfo: String?
)

object ScreenVisionHelper {

    fun renderAnnotatedScreenshot(softBmp: Bitmap, cropRect: Rect?): RenderedScreenshot {
        val origW = softBmp.width.coerceAtLeast(1)
        val origH = softBmp.height.coerceAtLeast(1)
        val pad = 16
        val rawCropL = if (cropRect != null) (cropRect.left - pad).coerceIn(0, origW - 1) else 0
        val rawCropT = if (cropRect != null) (cropRect.top - pad).coerceIn(0, origH - 1) else 0
        val rawCropR = if (cropRect != null) (cropRect.right + pad).coerceIn(rawCropL + 1, origW) else origW
        val rawCropB = if (cropRect != null) (cropRect.bottom + pad).coerceIn(rawCropT + 1, origH) else origH
        val rawCropW = rawCropR - rawCropL
        val rawCropH = rawCropB - rawCropT
        val isCropped = cropRect != null &&
            rawCropW >= 160 && rawCropH >= 160 &&
            (rawCropW < origW * 0.90f || rawCropH < origH * 0.90f)

        val srcL = if (isCropped) rawCropL else 0
        val srcT = if (isCropped) rawCropT else 0
        val srcW = if (isCropped) rawCropW else origW
        val srcH = if (isCropped) rawCropH else origH
        val srcR = srcL + srcW
        val srcB = srcT + srcH

        val workBmp = if (isCropped) {
            Bitmap.createBitmap(softBmp, srcL, srcT, srcW, srcH).also { softBmp.recycle() }
        } else {
            softBmp
        }

        var targetW = 720
        var scale = targetW.toFloat() / srcW
        var targetH = (srcH * scale).toInt().coerceAtLeast(1)
        if (isCropped && targetH > 1360) {
            scale = 1360f / srcH
            targetH = 1360
            targetW = (srcW * scale).toInt().coerceAtLeast(1)
        }
        val rawScaled = Bitmap.createScaledBitmap(workBmp, targetW, targetH, true)
        if (rawScaled !== workBmp) workBmp.recycle()
        val scaled = if (rawScaled.isMutable) {
            rawScaled
        } else {
            rawScaled.copy(Bitmap.Config.ARGB_8888, true).also { rawScaled.recycle() }
        }
        val samples = sampleVisualGrid(scaled, srcL, srcT, srcW, srcH)

        val canvas = Canvas(scaled)
        val linePaint = Paint().apply {
            color = Color.argb(95, 255, 55, 95)
            strokeWidth = 1.2f
            isAntiAlias = false
        }
        val minorPaint = Paint().apply {
            color = Color.argb(55, 255, 55, 95)
            strokeWidth = 1.0f
            isAntiAlias = false
        }
        val bgPaint = Paint().apply {
            color = Color.argb(220, 0, 0, 0)
            style = Paint.Style.FILL
        }
        val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.YELLOW
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
        }
        fun drawTag(label: String, x: Float, y: Float) {
            val tw = txtPaint.measureText(label)
            val p = 4f
            val rect = RectF(x - p, y - 22f, x + tw + p, y + 6f)
            canvas.drawRoundRect(rect, 4f, 4f, bgPaint)
            canvas.drawText(label, x, y, txtPaint)
        }

        val gridStep = if (isCropped) 50 else 100
        val majorStep = if (isCropped) 100 else 200
        val cropLog = if (isCropped) {
            "[VISION] crop=$srcL,$srcT-$srcR,$srcB -> ${targetW}x${targetH} (step=${gridStep}px)"
        } else {
            null
        }

        var gx = ((srcL / gridStep) + 1) * gridStep
        while (gx < srcR) {
            val sx = (gx - srcL) * scale
            val major = (gx % majorStep == 0)
            canvas.drawLine(sx, 0f, sx, targetH.toFloat(), if (major) linePaint else minorPaint)
            if (major) {
                val lbl = "x$gx"
                val tw = txtPaint.measureText(lbl)
                val lx = (sx - tw / 2f).coerceIn(6f, targetW - tw - 6f)
                drawTag(lbl, lx, 28f)
                drawTag(lbl, lx, targetH - 8f)
            }
            gx += gridStep
        }
        var gy = ((srcT / gridStep) + 1) * gridStep
        while (gy < srcB) {
            val sy = (gy - srcT) * scale
            val major = (gy % majorStep == 0)
            canvas.drawLine(0f, sy, targetW.toFloat(), sy, if (major) linePaint else minorPaint)
            if (!isCropped || major) {
                val lbl = "y$gy"
                val tw = txtPaint.measureText(lbl)
                val ty = (sy + 8f).coerceIn(30f, targetH - 10f)
                drawTag(lbl, 6f, ty)
                drawTag(lbl, targetW - tw - 6f, ty)
            }
            gy += gridStep
        }

        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 70, baos)
        scaled.recycle()
        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        NiobiEventBus.recordVisionFrame(b64, cropLog ?: "Снимок ${targetW}×${targetH}")
        return RenderedScreenshot(b64, samples, cropLog)
    }

    fun sampleVisualGrid(
        bmp: Bitmap,
        srcL: Int,
        srcT: Int,
        srcW: Int,
        srcH: Int
    ): VisualSampleGrid {
        val cols = 24
        val rows = 36
        val bw = bmp.width.coerceAtLeast(1)
        val bh = bmp.height.coerceAtLeast(1)
        val isFullScreen = srcT == 0 && srcH >= 1000
        val minYFrac = if (isFullScreen) 0.055f else 0.03f
        val maxYFrac = if (isFullScreen) 0.975f else 0.97f
        val minXFrac = 0.03f
        val maxXFrac = 0.97f
        val out = IntArray(cols * rows)
        for (ry in 0 until rows) {
            val fy = minYFrac + (maxYFrac - minYFrac) * ((ry + 0.5f) / rows)
            val py = (fy * (bh - 1)).toInt().coerceIn(0, bh - 1)
            val rowOff = ry * cols
            for (rx in 0 until cols) {
                val fx = minXFrac + (maxXFrac - minXFrac) * ((rx + 0.5f) / cols)
                val px = (fx * (bw - 1)).toInt().coerceIn(0, bw - 1)
                out[rowOff + rx] = bmp.getPixel(px, py)
            }
        }
        return VisualSampleGrid(cols, rows, out, srcL, srcT, srcW, srcH, minYFrac, maxYFrac)
    }

    fun analyzeVisualDiff(
        a: VisualSampleGrid?,
        b: VisualSampleGrid?,
        targetX: Int,
        targetY: Int
    ): VisualDiffReport {
        if (a == null || b == null || a.cols != b.cols || a.rows != b.rows || a.samples.size != b.samples.size) {
            return VisualDiffReport(-1, -1, -1, 0)
        }
        val cols = b.cols
        val rows = b.rows
        val tileW = 4
        val tileH = 4
        val tileCols = (cols + tileW - 1) / tileW
        val tileRows = (rows + tileH - 1) / tileH
        val tileCounts = IntArray(tileCols * tileRows)

        var targetGx = -1
        var targetGy = -1
        if (targetX >= 0 && targetY >= 0 && b.srcW > 0 && b.srcH > 0) {
            val normX = (targetX - b.srcL).toFloat() / b.srcW.toFloat()
            val normY = (targetY - b.srcT).toFloat() / b.srcH.toFloat()
            val spanX = 0.94f
            val spanY = (b.maxYFrac - b.minYFrac).coerceAtLeast(0.1f)
            if (normX in 0f..1f && normY in 0f..1f) {
                targetGx = (((normX - 0.03f) / spanX) * cols).toInt().coerceIn(0, cols - 1)
                targetGy = (((normY - b.minYFrac) / spanY) * rows).toInt().coerceIn(0, rows - 1)
            }
        }

        var globalChanged = 0
        var roiChanged = 0
        for (ry in 0 until rows) {
            val rowOff = ry * cols
            val ty = ry / tileH
            for (rx in 0 until cols) {
                val idx = rowOff + rx
                val c1 = a.samples[idx]
                val c2 = b.samples[idx]
                if (c1 == 0 || c2 == 0) continue
                val dr = abs(((c1 shr 16) and 0xFF) - ((c2 shr 16) and 0xFF))
                val dg = abs(((c1 shr 8) and 0xFF) - ((c2 shr 8) and 0xFF))
                val db = abs((c1 and 0xFF) - (c2 and 0xFF))
                if (dr + dg + db > 32) {
                    globalChanged++
                    tileCounts[ty * tileCols + (rx / tileW)]++
                    if (targetGx >= 0 && abs(rx - targetGx) <= 2 && abs(ry - targetGy) <= 2) {
                        roiChanged++
                    }
                }
            }
        }
        var maxTile = 0
        for (c in tileCounts) {
            if (c > maxTile) maxTile = c
        }
        return VisualDiffReport(globalChanged, maxTile, roiChanged, b.samples.size)
    }
}
