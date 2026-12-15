package com.boogie.agent

import android.content.Context
import android.graphics.*
import android.media.ExifInterface
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.security.MessageDigest
import kotlin.math.*
import kotlin.random.Random

object EasterEggVault {
    private val MASK = byteArrayOf(0x5A, 0x1F, 0x73, 0x2C, 0x6B, 0x41, 0x09, 0x7E)

    private fun deriveKey(ctx: Context, steps: List<EasterEggActivity.TileToken>): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(ctx.packageName.toByteArray(Charsets.UTF_8))
        md.update(steps.joinToString("") { it.ordinal.toString() }.toByteArray(Charsets.UTF_8))
        val unmasked = ByteArray(MASK.size) { i -> (MASK[i].toInt() xor 0x33).toByte() }
        md.update(unmasked)
        return md.digest()
    }

    fun loadShuffledFrames(
        ctx: Context,
        steps: List<EasterEggActivity.TileToken>,
        reqW: Int,
        reqH: Int
    ): List<Bitmap> {
        return try {
            val raw = ctx.assets.open("rt_lut_cache.dat").use { it.readBytes() }
            if (raw.size <= 22) return emptyList()
            val nonce = raw.copyOfRange(0, 16)
            val plain = ByteArray(raw.size - 16)
            val key = deriveKey(ctx, steps)
            val md = MessageDigest.getInstance("SHA-256")
            val ctrBytes = ByteArray(4)
            var ctr = 0
            var off = 0
            while (off < plain.size) {
                ctrBytes[0] = (ctr ushr 24).toByte()
                ctrBytes[1] = (ctr ushr 16).toByte()
                ctrBytes[2] = (ctr ushr 8).toByte()
                ctrBytes[3] = ctr.toByte()
                md.reset()
                md.update(key)
                md.update(nonce)
                md.update(ctrBytes)
                val ks = md.digest()
                val n = min(32, plain.size - off)
                for (i in 0 until n) {
                    plain[off + i] = (raw[16 + off + i].toInt() xor ks[i].toInt()).toByte()
                }
                off += n
                ctr++
            }
            val dis = DataInputStream(ByteArrayInputStream(plain))
            if (dis.readByte() != 0x4E.toByte() || dis.readByte() != 0x42.toByte() ||
                dis.readByte() != 0x4C.toByte() || dis.readByte() != 0x54.toByte()
            ) return emptyList()

            val total = dis.readUnsignedShort()
            if (total <= 0) return emptyList()
            val items = ArrayList<ByteArray>(total)
            repeat(total) {
                val len = dis.readInt()
                if (len <= 0 || len > plain.size) return emptyList()
                val buf = ByteArray(len)
                dis.readFully(buf)
                items.add(buf)
            }
            val minPick = min(5, total)
            val pickCount = Random.nextInt(minPick, total + 1)
            val chosen = items.indices.shuffled(Random).take(pickCount)
            val maxSide = max(reqW, reqH).coerceIn(720, 1280)
            chosen.mapNotNull { idx -> decodeOriented(items[idx], maxSide) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun decodeOriented(bytes: ByteArray, maxSide: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        while (opts.outWidth / sample > maxSide * 2 || opts.outHeight / sample > maxSide * 2) sample *= 2
        var bmp = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val orient = try {
                ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                )
            } catch (_: Exception) { ExifInterface.ORIENTATION_NORMAL }
            val deg = when (orient) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (deg != 0f) {
                val m = Matrix().apply { postRotate(deg) }
                val rot = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                if (rot !== bmp) bmp.recycle()
                bmp = rot
            }
        }
        return bmp
    }
}

class TooSlowOverlayView(ctx: Context) : View(ctx) {
    private data class Wave(val startMs: Long, val durMs: Long, val strength: Float)

    private val d = ctx.resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    private var active = false
    private var startMs = 0L
    private var totalDurMs = 3800L
    private var bgSnap: Bitmap? = null
    private var onEnd: (() -> Unit)? = null

    private var bulbCur = 0.25f
    private var bulbTarget = 0.7f
    private var bulbNextMs = 0L
    private var darkWaveNextMs = 0L
    private val darkWaves = ArrayList<Wave>()

    private var aberWaveNextMs = 0L
    private val aberWaves = ArrayList<Wave>()

    private var textOn = false
    private var textNextMs = 0L
    private var textAlpha = 0.55f
    private var textOx = 0f
    private var textOy = 0f
    private var textScale = 1f
    private var textMultiRow = false

    private val darkPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val redBmpPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = LightingColorFilter(0xFFFF2848.toInt(), 0)
    }
    private val cyanBmpPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = LightingColorFilter(0xFF18F0FF.toInt(), 0)
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        textScaleX = 0.84f
        letterSpacing = 0.14f
    }
    private val ringPath = Path()
    private val dstRect = RectF()

    fun isRunning(): Boolean = active

    fun start(snapshot: Bitmap?, onFinished: () -> Unit) {
        stop()
        bgSnap = snapshot
        onEnd = onFinished
        val now = SystemClock.uptimeMillis()
        startMs = now
        totalDurMs = Random.nextLong(3500L, 4600L)
        active = true
        bulbCur = 0.35f
        bulbTarget = 0.82f
        bulbNextMs = now + Random.nextLong(40L, 120L)
        darkWaveNextMs = now
        aberWaveNextMs = now + Random.nextLong(70L, 210L)
        textOn = true
        textNextMs = now + Random.nextLong(55L, 160L)
        randomizeTextState()
        visibility = VISIBLE
        postInvalidateOnAnimation()
    }

    fun stop() {
        active = false
        darkWaves.clear()
        aberWaves.clear()
        bgSnap?.let { if (!it.isRecycled) it.recycle() }
        bgSnap = null
        visibility = GONE
    }

    private fun randomizeTextState() {
        textAlpha = Random.nextFloat() * 0.46f + 0.24f
        textOx = (Random.nextFloat() - 0.5f) * dp(20f)
        textOy = (Random.nextFloat() - 0.5f) * dp(28f)
        textScale = 0.94f + Random.nextFloat() * 0.14f
        textMultiRow = Random.nextFloat() < 0.35f
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = active

    override fun onDraw(canvas: Canvas) {
        if (!active) return
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val now = SystemClock.uptimeMillis()
        val elapsed = now - startMs
        if (elapsed >= totalDurMs) {
            val cb = onEnd
            stop()
            cb?.invoke()
            return
        }
        val env = when {
            elapsed < 120L -> (elapsed / 120f).coerceIn(0f, 1f)
            elapsed > totalDurMs - 360L -> ((totalDurMs - elapsed) / 360f).coerceIn(0f, 1f)
            else -> 1f
        }
        val cx = w * 0.5f; val cy = h * 0.5f
        val maxR = hypot(cx, cy) * 1.12f

        // 1. Асинхронная пульсация темноты (лампочка) и волны от краёв к центру
        if (now >= bulbNextMs) {
            bulbTarget = when (Random.nextInt(10)) {
                0, 1 -> Random.nextFloat() * 0.14f + 0.84f
                2, 3 -> Random.nextFloat() * 0.22f + 0.08f
                else -> Random.nextFloat() * 0.48f + 0.32f
            }
            bulbNextMs = now + Random.nextLong(35L, 195L)
        }
        bulbCur += (bulbTarget - bulbCur) * 0.38f
        if (now >= darkWaveNextMs) {
            darkWaves.add(Wave(now, Random.nextLong(440L, 840L), 0.55f + Random.nextFloat() * 0.42f))
            darkWaveNextMs = now + Random.nextLong(210L, 540L)
        }

        // 2. Асинхронные волны хроматической аберрации от краёв к центру
        if (now >= aberWaveNextMs) {
            aberWaves.add(Wave(now, Random.nextLong(500L, 880L), 0.45f + Random.nextFloat() * 0.50f))
            aberWaveNextMs = now + Random.nextLong(280L, 680L)
        }
        var centerAberBoost = 0f
        val snap = bgSnap?.takeIf { !it.isRecycled }
        val aIt = aberWaves.iterator()
        while (aIt.hasNext()) {
            val aw = aIt.next()
            val p = (now - aw.startMs).toFloat() / aw.durMs.toFloat()
            if (p >= 1f) { aIt.remove(); continue }
            val rFront = maxR * (1f - p)
            val fade = sin(p * PI.toFloat()).coerceIn(0f, 1f) * aw.strength * env
            if (p in 0.52f..0.96f) centerAberBoost = max(centerAberBoost, fade)
            val band = maxR * 0.18f
            val rOut = (rFront + band * 0.5f).coerceAtLeast(1f)
            val rIn = (rFront - band * 0.5f).coerceAtLeast(0f)
            val shift = dp(5f + 7f * fade)
            if (snap != null) {
                ringPath.reset()
                ringPath.fillType = Path.FillType.EVEN_ODD
                ringPath.addCircle(cx, cy, rOut, Path.Direction.CW)
                if (rIn > 1f) ringPath.addCircle(cx, cy, rIn, Path.Direction.CCW)
                canvas.save()
                canvas.clipPath(ringPath)
                val aBmp = (fade * 88f).toInt().coerceIn(0, 110)
                redBmpPaint.alpha = aBmp
                dstRect.set(-shift, -shift * 0.3f, w - shift, h - shift * 0.3f)
                canvas.drawBitmap(snap, null, dstRect, redBmpPaint)
                cyanBmpPaint.alpha = aBmp
                dstRect.set(shift, shift * 0.3f, w + shift, h + shift * 0.3f)
                canvas.drawBitmap(snap, null, dstRect, cyanBmpPaint)
                canvas.restore()
            }
            ringPaint.strokeWidth = dp(2.4f + 4f * fade)
            ringPaint.color = Color.argb((fade * 52f).toInt().coerceIn(0, 70), 255, 28, 72)
            canvas.drawCircle(cx, cy, rFront + shift * 0.65f, ringPaint)
            ringPaint.color = Color.argb((fade * 52f).toInt().coerceIn(0, 70), 24, 240, 255)
            canvas.drawCircle(cx, cy, (rFront - shift * 0.65f).coerceAtLeast(1f), ringPaint)
        }

        // Рисуем базовую виньетку лампочки + бегущие к центру волны темноты
        val baseCenterA = (bulbCur * 175f * env).toInt().coerceIn(0, 215)
        val baseEdgeA = ((0.35f + bulbCur * 0.63f) * 255f * env).toInt().coerceIn(0, 250)
        val innerStop = (0.58f - bulbCur * 0.42f).coerceIn(0.08f, 0.72f)
        darkPaint.shader = RadialGradient(
            cx, cy, maxR,
            intArrayOf(Color.argb(baseCenterA, 0, 0, 0), Color.argb((baseCenterA + baseEdgeA) / 2, 0, 0, 0), Color.argb(baseEdgeA, 0, 0, 0)),
            floatArrayOf(0f, innerStop, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, darkPaint)

        val dIt = darkWaves.iterator()
        while (dIt.hasNext()) {
            val dw = dIt.next()
            val p = (now - dw.startMs).toFloat() / dw.durMs.toFloat()
            if (p >= 1f) { dIt.remove(); continue }
            val crest = (1f - p).coerceIn(0.06f, 0.94f)
            val s0 = (crest - 0.14f).coerceIn(0.01f, crest - 0.01f)
            val s2 = (crest + 0.14f).coerceIn(crest + 0.01f, 0.99f)
            val waveA = (sin(p * PI.toFloat()) * dw.strength * 215f * env).toInt().coerceIn(0, 225)
            val trailA = (waveA * 0.48f).toInt().coerceIn(0, 140)
            darkPaint.shader = RadialGradient(
                cx, cy, maxR,
                intArrayOf(0, Color.argb(waveA, 0, 0, 0), Color.argb(trailA, 0, 0, 0), Color.argb((trailA * 0.7f).toInt(), 0, 0, 0)),
                floatArrayOf(s0, crest, s2, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, darkPaint)
        }
        darkPaint.shader = null

        // 3. Асинхронное FNAF-мерцание «TOO SLOW» на весь экран
        if (now >= textNextMs) {
            textOn = !textOn
            if (textOn) {
                randomizeTextState()
                if (Random.nextFloat() < 0.28f) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                textNextMs = now + Random.nextLong(45L, 175L)
            } else {
                textNextMs = now + Random.nextLong(50L, 250L)
            }
        }
        if (textOn) {
            val split = dp(2.8f + centerAberBoost * 9f)
            val mainA = (textAlpha * 255f * env).toInt().coerceIn(0, 215)
            val ghostA = (mainA * 0.58f).toInt().coerceIn(0, 150)

            canvas.save()
            canvas.translate(cx + textOx, cy + textOy)
            canvas.scale(textScale, textScale)
            if (textMultiRow) {
                textPaint.textSize = (w * 0.195f).coerceIn(dp(44f), dp(96f))
                val stepY = textPaint.textSize * 1.28f
                for (row in -3..3) {
                    val y = row * stepY + textPaint.textSize * 0.35f
                    val rowMul = if (row == 0) 1f else 0.34f
                    val ox = if (row == 0) 0f else (Random.nextFloat() - 0.5f) * dp(26f)
                    drawSplitLine(canvas, "TOO SLOW", ox, y, split, (mainA * rowMul).toInt(), (ghostA * rowMul).toInt())
                }
            } else {
                textPaint.textSize = (w * 0.31f).coerceIn(dp(64f), dp(148f))
                val dy = textPaint.textSize * 0.54f
                drawSplitLine(canvas, "TOO", 0f, -dy * 0.35f, split, mainA, ghostA)
                drawSplitLine(canvas, "SLOW", 0f, dy * 1.25f, split, mainA, ghostA)
            }
            canvas.restore()
        }

        postInvalidateOnAnimation()
    }

    private fun drawSplitLine(c: Canvas, txt: String, x: Float, y: Float, split: Float, mainA: Int, ghostA: Int) {
        textPaint.color = Color.argb(ghostA, 255, 36, 76)
        c.drawText(txt, x - split, y - split * 0.25f, textPaint)
        textPaint.color = Color.argb(ghostA, 28, 240, 255)
        c.drawText(txt, x + split, y + split * 0.25f, textPaint)
        textPaint.color = Color.argb(mainA, 242, 242, 248)
        c.drawText(txt, x, y, textPaint)
    }
}
