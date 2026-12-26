package com.boogie.agent

import android.graphics.BlurMaskFilter
import android.graphics.Color
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.UpdateAppearance
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

class CloudRevealController(
    private val scope: CoroutineScope,
    private val bodyTv: TextView,
    baseTextColor: Int,
    cloudTintColor: Int,
    density: Float,
    private val waitingIndicator: Boolean,
    private val onContentGrew: () -> Unit
) {
    companion object {
        const val BREATHE_MARK = '\u2063'
        const val BREATHE_MARK_STR = "\u2063"
        const val DOTS_MARK = '\u2064'
        const val DOTS_MARK_STR = "\u2064"
        private const val FADE_DURATION_MS = 230L
        private const val BUCKETS = 14
        private const val BREATH_BUCKETS = 28
        private const val BREATH_PERIOD_MS = 1750.0
        private const val FRAME_DELAY_MS = 16L
    }

    private data class CharAnim(val index: Int, val startMs: Long)

    private class BucketStyle(
        val blurFilter: BlurMaskFilter?,
        val textColor: Int,
        val shadowRadius: Float,
        val shadowColor: Int
    )

    private class CloudSpan(private val style: BucketStyle) : CharacterStyle(), UpdateAppearance {
        override fun updateDrawState(tp: TextPaint) {
            tp.color = style.textColor
            tp.maskFilter = style.blurFilter
            if (style.shadowRadius > 0.3f && Color.alpha(style.shadowColor) > 3) {
                tp.setShadowLayer(style.shadowRadius, 0f, 0f, style.shadowColor)
            } else {
                tp.clearShadowLayer()
            }
        }
    }

    @Volatile var targetText: String = ""
    @Volatile var streamCompleted: Boolean = false
    @Volatile var wasCanceled: Boolean = false
    private var job: Job? = null
    private val clipExpandPx: Float = 10f * density

    private val bucketStyles: Array<BucketStyle> = Array(BUCKETS) { b ->
        val t = (b + 0.5f) / BUCKETS
        val ease = 1f - (1f - t).pow(3)
        val cloudStrength = (1f - t).pow(1.45f)

        val blurR = (4.2f * density * (1f - ease))
        val filter = if (blurR >= 0.4f) BlurMaskFilter(blurR, BlurMaskFilter.Blur.NORMAL) else null

        val colorMix = t.pow(0.7f)
        val r = (Color.red(cloudTintColor) + (Color.red(baseTextColor) - Color.red(cloudTintColor)) * colorMix).toInt().coerceIn(0, 255)
        val g = (Color.green(cloudTintColor) + (Color.green(baseTextColor) - Color.green(cloudTintColor)) * colorMix).toInt().coerceIn(0, 255)
        val bl = (Color.blue(cloudTintColor) + (Color.blue(baseTextColor) - Color.blue(cloudTintColor)) * colorMix).toInt().coerceIn(0, 255)
        val baseA = Color.alpha(baseTextColor)
        val textAlpha = (baseA * ease).toInt().coerceIn(10, baseA)

        val shadowR = (4.6f * density * cloudStrength)
        val cloudPulse = 0.40f + 0.60f * sin(t * Math.PI).toFloat()
        val shadowA = (165f * cloudStrength * cloudPulse).toInt().coerceIn(0, 185)

        BucketStyle(
            blurFilter = filter,
            textColor = Color.argb(textAlpha, r, g, bl),
            shadowRadius = if (shadowR >= 0.4f && shadowA > 3) shadowR else 0f,
            shadowColor = Color.argb(shadowA, r, g, bl)
        )
    }

    // Мягкое дыхание для статуса веб-поиска: читаемо и не обрезается границами TextView
    private val breathStyles: Array<BucketStyle> = Array(BREATH_BUCKETS) { b ->
        val u = b.toFloat() / (BREATH_BUCKETS - 1).toFloat()
        val fog = 1f - u

        val blurR = (2.8f * density * fog.pow(1.2f))
        val filter = if (blurR >= 0.35f) BlurMaskFilter(blurR, BlurMaskFilter.Blur.NORMAL) else null

        val colorMix = u.pow(0.75f)
        val r = (Color.red(cloudTintColor) + (Color.red(baseTextColor) - Color.red(cloudTintColor)) * colorMix).toInt().coerceIn(0, 255)
        val g = (Color.green(cloudTintColor) + (Color.green(baseTextColor) - Color.green(cloudTintColor)) * colorMix).toInt().coerceIn(0, 255)
        val bl = (Color.blue(cloudTintColor) + (Color.blue(baseTextColor) - Color.blue(cloudTintColor)) * colorMix).toInt().coerceIn(0, 255)
        val baseA = Color.alpha(baseTextColor)
        val textAlpha = (baseA * (0.48f + 0.52f * u)).toInt().coerceIn(24, baseA)

        val shadowR = (3.2f * density * fog)
        val shadowA = (135f * fog).toInt().coerceIn(0, 150)

        BucketStyle(
            blurFilter = filter,
            textColor = Color.argb(textAlpha, r, g, bl),
            shadowRadius = if (shadowR >= 0.35f && shadowA > 3) shadowR else 0f,
            shadowColor = Color.argb(shadowA, r, g, bl)
        )
    }

    private fun breathStyleIdxAt(nowMs: Long, originMs: Long): Int {
        val phase = ((cos(((nowMs - originMs) / BREATH_PERIOD_MS) * 2.0 * Math.PI) + 1.0) * 0.5).toFloat()
        return (phase * (BREATH_BUCKETS - 1)).toInt().coerceIn(0, BREATH_BUCKETS - 1)
    }

    private fun dotsStyleIdxAt(nowMs: Long, originMs: Long): Int {
        val phase = ((sin((nowMs - originMs) / 260.0) + 1.0) * 0.5).toFloat()
        return (2 + phase * 6f).toInt().coerceIn(0, BUCKETS - 1)
    }

    private fun clearCloudSpans(sp: Spannable): Boolean {
        val old = sp.getSpans(0, sp.length, CloudSpan::class.java)
        if (old.isEmpty()) return false
        for (o in old) sp.removeSpan(o)
        return true
    }

    private fun updateSingleSpanInPlace(style: BucketStyle, start: Int, end: Int): Boolean {
        val sp = bodyTv.text as? Spannable ?: return false
        if (start < 0 || end > sp.length || start >= end) return false
        clearCloudSpans(sp)
        sp.setSpan(CloudSpan(style), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        bodyTv.invalidate()
        return true
    }

    fun start(): CloudRevealController {
        job?.cancel()
        bodyTv.setShadowLayer(clipExpandPx, 0f, 0f, Color.TRANSPARENT)
        job = scope.launch {
            val activeChars = ArrayDeque<CharAnim>()
            var shown = 0
            var lastScrollMs = 0L
            var lastStaticLen = -1
            var lastKnownLineCount = 0
            var renderedContent = ""
            val originMs = android.os.SystemClock.uptimeMillis()
            var lastStatusShown = ""
            var lastWaitBucket = -1

            while (isActive) {
                val rawTarget = targetText
                val now = android.os.SystemClock.uptimeMillis()
                val completed = streamCompleted

                // 1. Обычное ожидание ответа API — классические пульсирующие точки (без лишних setText)
                if (rawTarget.isEmpty() && !completed) {
                    if (waitingIndicator) {
                        val bIdx = dotsStyleIdxAt(now, originMs)
                        if (bIdx != lastWaitBucket || lastStaticLen != -2) {
                            val sameText = lastStaticLen == -2 && renderedContent == "\u2002•••\u2002"
                            lastWaitBucket = bIdx
                            lastStaticLen = -2
                            if (!sameText || !updateSingleSpanInPlace(bucketStyles[bIdx], 1, 4)) {
                                renderedContent = "\u2002•••\u2002"
                                val ssb = SpannableStringBuilder(renderedContent)
                                ssb.setSpan(CloudSpan(bucketStyles[bIdx]), 1, 4, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                                bodyTv.setText(ssb, TextView.BufferType.SPANNABLE)
                            }
                        }
                    }
                    delay(FRAME_DELAY_MS)
                    continue
                }

                // 2. Прочие загрузки (картинка / файл) — те же пульсирующие точки
                val dotsIdx = if (!completed) rawTarget.indexOf(DOTS_MARK) else -1
                if (dotsIdx >= 0) {
                    val prefix = rawTarget.substring(0, dotsIdx)
                    val dotBucket = dotsStyleIdxAt(now, originMs)
                    val dotStyle = bucketStyles[dotBucket]
                    if (prefix.isEmpty()) {
                        shown = 0
                        activeChars.clear()
                        val sameText = lastStaticLen == -4 && renderedContent == "\u2002•••\u2002"
                        if (dotBucket != lastWaitBucket || !sameText) {
                            lastWaitBucket = dotBucket
                            lastStaticLen = -4
                            if (!sameText || !updateSingleSpanInPlace(dotStyle, 1, 4)) {
                                renderedContent = "\u2002•••\u2002"
                                val ssb = SpannableStringBuilder(renderedContent)
                                ssb.setSpan(CloudSpan(dotStyle), 1, 4, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                                bodyTv.setText(ssb, TextView.BufferType.SPANNABLE)
                            }
                        }
                    } else {
                        lastWaitBucket = -1
                        shown = advancePrefix(prefix, shown, activeChars, now, completed = false)
                        lastStaticLen = -1
                        val nextStr = prefix.substring(0, shown) + "•••\u2002"
                        val existingSp = if (nextStr == renderedContent) bodyTv.text as? Spannable else null
                        if (existingSp != null && existingSp.length == nextStr.length) {
                            clearCloudSpans(existingSp)
                            applyActiveSpans(existingSp, activeChars, now, shown)
                            existingSp.setSpan(CloudSpan(dotStyle), shown, shown + 3, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                            bodyTv.invalidate()
                        } else {
                            renderedContent = nextStr
                            val ssb = SpannableStringBuilder(nextStr)
                            applyActiveSpans(ssb, activeChars, now, shown)
                            ssb.setSpan(CloudSpan(dotStyle), shown, shown + 3, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                            bodyTv.setText(ssb, TextView.BufferType.SPANNABLE)
                        }
                    }
                    if (lastStatusShown != "DOTS") {
                        lastStatusShown = "DOTS"
                        onContentGrew()
                    }
                    delay(FRAME_DELAY_MS)
                    continue
                }

                // 3. Поиск в интернете — мерцающий текст "Ищу в интернете…"
                val markIdx = if (!completed) rawTarget.indexOf(BREATHE_MARK) else -1
                if (markIdx >= 0) {
                    val prefix = rawTarget.substring(0, markIdx)
                    val statusText = rawTarget.substring(markIdx + 1)
                        .replace(BREATHE_MARK_STR, "")
                        .replace(DOTS_MARK_STR, "")
                    val breathIdx = breathStyleIdxAt(now, originMs)
                    val breathStyle = breathStyles[breathIdx]

                    if (prefix.isEmpty()) {
                        shown = 0
                        activeChars.clear()
                        val fullStatus = "\u2002$statusText\u2002"
                        val sameText = lastStaticLen == -3 && renderedContent == fullStatus
                        if (breathIdx != lastWaitBucket || statusText != lastStatusShown || !sameText) {
                            lastWaitBucket = breathIdx
                            lastStaticLen = -3
                            if (!sameText || !updateSingleSpanInPlace(breathStyle, 1, fullStatus.length - 1)) {
                                renderedContent = fullStatus
                                val ssb = SpannableStringBuilder(fullStatus)
                                ssb.setSpan(CloudSpan(breathStyle), 1, ssb.length - 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                                bodyTv.setText(ssb, TextView.BufferType.SPANNABLE)
                            }
                        }
                    } else {
                        lastWaitBucket = -1
                        shown = advancePrefix(prefix, shown, activeChars, now, completed = false)
                        lastStaticLen = -1
                        val nextStr = prefix.substring(0, shown) + statusText + '\u2002'
                        val statusStart = shown
                        val statusEnd = shown + statusText.length
                        val existingSp = if (nextStr == renderedContent) bodyTv.text as? Spannable else null
                        if (existingSp != null && existingSp.length == nextStr.length) {
                            clearCloudSpans(existingSp)
                            applyActiveSpans(existingSp, activeChars, now, shown)
                            if (statusEnd > statusStart) {
                                existingSp.setSpan(CloudSpan(breathStyle), statusStart, statusEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                            bodyTv.invalidate()
                        } else {
                            renderedContent = nextStr
                            val ssb = SpannableStringBuilder(nextStr)
                            applyActiveSpans(ssb, activeChars, now, shown)
                            if (statusEnd > statusStart) {
                                ssb.setSpan(CloudSpan(breathStyle), statusStart, statusEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                            bodyTv.setText(ssb, TextView.BufferType.SPANNABLE)
                        }
                    }

                    if (statusText != lastStatusShown) {
                        lastStatusShown = statusText
                        onContentGrew()
                    }
                    delay(FRAME_DELAY_MS)
                    continue
                }

                lastStatusShown = ""
                lastWaitBucket = -1
                val target = rawTarget.replace(BREATHE_MARK_STR, "").replace(DOTS_MARK_STR, "")

                if (shown > target.length) {
                    shown = target.length
                    activeChars.clear()
                }

                val prevShown = shown
                shown = advancePrefix(target, shown, activeChars, now, completed = completed)
                val grew = shown > prevShown

                if (shown > 0) {
                    val visibleStr = target.substring(0, shown)
                    val sameText = visibleStr == renderedContent
                    if (activeChars.isEmpty()) {
                        if (!sameText) {
                            renderedContent = visibleStr
                            bodyTv.text = visibleStr
                            lastStaticLen = shown
                        } else if (lastStaticLen != shown) {
                            val sp = bodyTv.text as? Spannable
                            if (sp != null && sp.length == shown) {
                                if (clearCloudSpans(sp)) bodyTv.invalidate()
                            } else {
                                bodyTv.text = visibleStr
                            }
                            lastStaticLen = shown
                        }
                    } else {
                        lastStaticLen = -1
                        val existingSp = if (sameText) bodyTv.text as? Spannable else null
                        if (existingSp != null && existingSp.length == shown) {
                            // Мутируем спаны на месте — без setText() и re-layout
                            clearCloudSpans(existingSp)
                            applyActiveSpans(existingSp, activeChars, now, shown)
                            bodyTv.invalidate()
                        } else {
                            renderedContent = visibleStr
                            val ssb = SpannableStringBuilder(visibleStr)
                            applyActiveSpans(ssb, activeChars, now, shown)
                            bodyTv.setText(ssb, TextView.BufferType.SPANNABLE)
                        }
                    }
                }

                val curLines = bodyTv.layout?.lineCount ?: 0
                val lineGrew = curLines > lastKnownLineCount
                if (lineGrew) lastKnownLineCount = curLines
                if (lineGrew || (grew && (now - lastScrollMs) > 220L)) {
                    lastScrollMs = now
                    onContentGrew()
                }

                if (shown >= target.length && completed && activeChars.isEmpty()) {
                    if (renderedContent != target || lastStaticLen != target.length) {
                        val sp = if (renderedContent == target) bodyTv.text as? Spannable else null
                        if (sp != null && sp.length == target.length) {
                            if (clearCloudSpans(sp)) bodyTv.invalidate()
                        } else {
                            renderedContent = target
                            bodyTv.text = target
                        }
                        lastStaticLen = target.length
                    }
                    onContentGrew()
                    break
                }

                delay(FRAME_DELAY_MS)
            }
        }
        val currentJob = job
        currentJob?.invokeOnCompletion {
            bodyTv.post {
                if (job === currentJob || job == null) {
                    bodyTv.setShadowLayer(0f, 0f, 0f, 0)
                }
            }
        }
        return this
    }

    private fun advancePrefix(
        text: String,
        currentShown: Int,
        activeChars: ArrayDeque<CharAnim>,
        now: Long,
        completed: Boolean = false
    ): Int {
        var shown = currentShown
        if (shown > text.length) {
            shown = text.length
            activeChars.clear()
        }
        if (shown < text.length) {
            val remaining = text.length - shown
            val step = if (completed) {
                when {
                    remaining > 220 -> 42
                    remaining > 100 -> 26
                    remaining > 35 -> 16
                    else -> remaining
                }
            } else {
                when {
                    remaining > 280 -> 18
                    remaining > 140 -> 10
                    remaining > 60 -> 5
                    remaining > 20 -> 3
                    else -> 2
                }
            }
            var nextShown = (shown + step).coerceAtMost(text.length)
            if (nextShown < text.length && Character.isHighSurrogate(text[nextShown - 1])) {
                nextShown++
            }
            val added = nextShown - shown
            for (i in 0 until added) {
                val stagger = if (completed) 0L else (i * 3L).coerceAtMost(15L)
                activeChars.addLast(CharAnim(shown + i, now + stagger))
            }
            shown = nextShown
        }
        val fadeWindow = if (completed) 130L else FADE_DURATION_MS
        while (activeChars.isNotEmpty() && (now - activeChars.peekFirst()!!.startMs) >= fadeWindow) {
            activeChars.pollFirst()
        }
        return shown
    }

    private fun applyActiveSpans(
        ssb: Spannable,
        activeChars: ArrayDeque<CharAnim>,
        now: Long,
        shown: Int
    ) {
        var runStart = -1
        var runEnd = -1
        var runBucket = -1

        for (entry in activeChars) {
            val age = (now - entry.startMs).coerceAtLeast(0L)
            val bucket = ((age * BUCKETS) / FADE_DURATION_MS).toInt()
            if (bucket >= BUCKETS) continue
            if (bucket == runBucket && entry.index == runEnd) {
                runEnd = entry.index + 1
            } else {
                if (runStart >= 0 && runEnd > runStart) {
                    val clampedEnd = runEnd.coerceAtMost(shown)
                    if (clampedEnd > runStart) {
                        ssb.setSpan(CloudSpan(bucketStyles[runBucket]), runStart, clampedEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                runStart = entry.index
                runEnd = entry.index + 1
                runBucket = bucket
            }
        }
        if (runStart >= 0 && runEnd > runStart) {
            val clampedEnd = runEnd.coerceAtMost(shown)
            if (clampedEnd > runStart) {
                ssb.setSpan(CloudSpan(bucketStyles[runBucket]), runStart, clampedEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    fun updateTarget(text: String) {
        targetText = text
    }

    suspend fun finishAndAwait() {
        streamCompleted = true
        job?.join()
    }

    fun cancel() {
        wasCanceled = true
        job?.cancel()
        job = null
    }
}
