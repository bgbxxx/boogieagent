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
        private const val FADE_DURATION_MS = 380L
        private const val BUCKETS = 14
        private const val BREATH_BUCKETS = 28
        private const val BREATH_PERIOD_MS = 1850.0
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

    private val bucketStyles: Array<BucketStyle> = Array(BUCKETS) { b ->
        val t = (b + 0.5f) / BUCKETS
        val ease = 1f - (1f - t).pow(3)
        val cloudStrength = (1f - t).pow(1.45f)

        val blurR = (5.4f * density * (1f - ease))
        val filter = if (blurR >= 0.4f) BlurMaskFilter(blurR, BlurMaskFilter.Blur.NORMAL) else null

        val colorMix = t.pow(0.7f)
        val r = (Color.red(cloudTintColor) + (Color.red(baseTextColor) - Color.red(cloudTintColor)) * colorMix).toInt().coerceIn(0, 255)
        val g = (Color.green(cloudTintColor) + (Color.green(baseTextColor) - Color.green(cloudTintColor)) * colorMix).toInt().coerceIn(0, 255)
        val bl = (Color.blue(cloudTintColor) + (Color.blue(baseTextColor) - Color.blue(cloudTintColor)) * colorMix).toInt().coerceIn(0, 255)
        val baseA = Color.alpha(baseTextColor)
        val textAlpha = (baseA * ease).toInt().coerceIn(10, baseA)

        val shadowR = (6.5f * density * cloudStrength)
        val cloudPulse = 0.40f + 0.60f * sin(t * Math.PI).toFloat()
        val shadowA = (185f * cloudStrength * cloudPulse).toInt().coerceIn(0, 200)

        BucketStyle(
            blurFilter = filter,
            textColor = Color.argb(textAlpha, r, g, bl),
            shadowRadius = if (shadowR >= 0.4f && shadowA > 3) shadowR else 0f,
            shadowColor = Color.argb(shadowA, r, g, bl)
        )
    }

    // 0 = максимальный мягкий блюр, BREATH_BUCKETS - 1 = полностью резкий текст
    private val breathStyles: Array<BucketStyle> = Array(BREATH_BUCKETS) { b ->
        val u = b.toFloat() / (BREATH_BUCKETS - 1).toFloat()
        val fog = 1f - u

        val blurR = (5.2f * density * fog.pow(1.25f))
        val filter = if (blurR >= 0.35f) BlurMaskFilter(blurR, BlurMaskFilter.Blur.NORMAL) else null

        val colorMix = u.pow(0.75f)
        val r = (Color.red(cloudTintColor) + (Color.red(baseTextColor) - Color.red(cloudTintColor)) * colorMix).toInt().coerceIn(0, 255)
        val g = (Color.green(cloudTintColor) + (Color.green(baseTextColor) - Color.green(cloudTintColor)) * colorMix).toInt().coerceIn(0, 255)
        val bl = (Color.blue(cloudTintColor) + (Color.blue(baseTextColor) - Color.blue(cloudTintColor)) * colorMix).toInt().coerceIn(0, 255)
        val baseA = Color.alpha(baseTextColor)
        val textAlpha = (baseA * (0.42f + 0.58f * u)).toInt().coerceIn(20, baseA)

        val shadowR = (5.5f * density * fog)
        val shadowA = (155f * fog).toInt().coerceIn(0, 165)

        BucketStyle(
            blurFilter = filter,
            textColor = Color.argb(textAlpha, r, g, bl),
            shadowRadius = if (shadowR >= 0.35f && shadowA > 3) shadowR else 0f,
            shadowColor = Color.argb(shadowA, r, g, bl)
        )
    }

    private fun breathStyleAt(nowMs: Long, originMs: Long): BucketStyle {
        val phase = ((cos(((nowMs - originMs) / BREATH_PERIOD_MS) * 2.0 * Math.PI) + 1.0) * 0.5).toFloat()
        val idx = (phase * (BREATH_BUCKETS - 1)).toInt().coerceIn(0, BREATH_BUCKETS - 1)
        return breathStyles[idx]
    }

    fun start(): CloudRevealController {
        job?.cancel()
        job = scope.launch {
            val activeChars = ArrayDeque<CharAnim>()
            var shown = 0
            var lastScrollMs = 0L
            var lastStaticLen = -1
            val breathOriginMs = System.currentTimeMillis()
            var lastStatusShown = ""

            while (isActive) {
                val rawTarget = targetText
                val now = System.currentTimeMillis()
                val completed = streamCompleted

                // 1. Начальное ожидание ответа (до первого чанка)
                if (rawTarget.isEmpty() && !completed) {
                    if (waitingIndicator) {
                        val ssb = SpannableStringBuilder("\u2002Думаю…\u2002")
                        ssb.setSpan(CloudSpan(breathStyleAt(now, breathOriginMs)), 1, ssb.length - 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        bodyTv.setText(ssb, TextView.BufferType.SPANNABLE)
                        lastStaticLen = -1
                    }
                    delay(FRAME_DELAY_MS)
                    continue
                }

                // 2. Дышащий статус загрузки (чистый или после уже напечатанного текста)
                val markIdx = if (!completed) rawTarget.indexOf(BREATHE_MARK) else -1
                if (markIdx >= 0) {
                    val prefix = rawTarget.substring(0, markIdx)
                    val statusText = rawTarget.substring(markIdx + 1).replace(BREATHE_MARK_STR, "")
                    val breathStyle = breathStyleAt(now, breathOriginMs)

                    if (prefix.isEmpty()) {
                        // Сбрасываем счётчик, чтобы последующий реальный ответ проявился с нуля
                        shown = 0
                        activeChars.clear()
                        lastStaticLen = -1
                        val ssb = SpannableStringBuilder("\u2002$statusText\u2002")
                        ssb.setSpan(CloudSpan(breathStyle), 1, ssb.length - 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        bodyTv.setText(ssb, TextView.BufferType.SPANNABLE)
                    } else {
                        if (shown > prefix.length) {
                            shown = prefix.length
                            activeChars.clear()
                        }
                        if (shown < prefix.length) {
                            val remaining = prefix.length - shown
                            val step = when {
                                remaining > 320 -> 7
                                remaining > 160 -> 4
                                remaining > 70 -> 2
                                else -> 1
                            }
                            var nextShown = (shown + step).coerceAtMost(prefix.length)
                            if (nextShown < prefix.length && Character.isHighSurrogate(prefix[nextShown - 1])) {
                                nextShown++
                            }
                            for (i in 0 until (nextShown - shown)) {
                                val stagger = (i * 5L).coerceAtMost(24L)
                                activeChars.addLast(CharAnim(shown + i, now + stagger))
                            }
                            shown = nextShown
                        }
                        while (activeChars.isNotEmpty() && (now - activeChars.peekFirst()!!.startMs) >= FADE_DURATION_MS) {
                            activeChars.pollFirst()
                        }

                        lastStaticLen = -1
                        val visiblePrefix = prefix.substring(0, shown)
                        val ssb = SpannableStringBuilder(visiblePrefix)
                        applyActiveSpans(ssb, activeChars, now, shown)
                        val statusStart = ssb.length
                        ssb.append(statusText)
                        val statusEnd = ssb.length
                        ssb.append('\u2002')
                        if (statusEnd > statusStart) {
                            ssb.setSpan(CloudSpan(breathStyle), statusStart, statusEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                        bodyTv.setText(ssb, TextView.BufferType.SPANNABLE)
                    }

                    if (statusText != lastStatusShown) {
                        lastStatusShown = statusText
                        onContentGrew()
                    }
                    delay(FRAME_DELAY_MS)
                    continue
                }

                lastStatusShown = ""
                val target = if (rawTarget.contains(BREATHE_MARK)) rawTarget.replace(BREATHE_MARK_STR, "") else rawTarget

                if (shown > target.length) {
                    shown = target.length
                    activeChars.clear()
                }

                var grew = false
                if (shown < target.length) {
                    val remaining = target.length - shown
                    val step = when {
                        remaining > 320 -> 7
                        remaining > 160 -> 4
                        remaining > 70 -> 2
                        else -> 1
                    }
                    var nextShown = (shown + step).coerceAtMost(target.length)
                    if (nextShown < target.length && Character.isHighSurrogate(target[nextShown - 1])) {
                        nextShown++
                    }
                    val addedCount = nextShown - shown
                    for (i in 0 until addedCount) {
                        val stagger = (i * 5L).coerceAtMost(24L)
                        activeChars.addLast(CharAnim(shown + i, now + stagger))
                    }
                    shown = nextShown
                    grew = true
                }

                while (activeChars.isNotEmpty() && (now - activeChars.peekFirst()!!.startMs) >= FADE_DURATION_MS) {
                    activeChars.pollFirst()
                }

                if (shown > 0) {
                    if (activeChars.isEmpty()) {
                        if (lastStaticLen != shown) {
                            bodyTv.text = target.substring(0, shown)
                            lastStaticLen = shown
                        }
                    } else {
                        lastStaticLen = -1
                        val ssb = SpannableStringBuilder(target.substring(0, shown))
                        applyActiveSpans(ssb, activeChars, now, shown)
                        bodyTv.setText(ssb, TextView.BufferType.SPANNABLE)
                    }
                }

                if (grew && (now - lastScrollMs) > 110L) {
                    lastScrollMs = now
                    onContentGrew()
                }

                if (shown >= target.length && completed && activeChars.isEmpty()) {
                    bodyTv.text = target
                    onContentGrew()
                    break
                }

                delay(FRAME_DELAY_MS)
            }
        }
        return this
    }

    private fun applyActiveSpans(
        ssb: SpannableStringBuilder,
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
