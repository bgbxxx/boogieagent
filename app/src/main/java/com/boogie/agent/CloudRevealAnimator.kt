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
        private const val FADE_DURATION_MS = 380L
        private const val BUCKETS = 14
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

    fun start(): CloudRevealController {
        job?.cancel()
        job = scope.launch {
            val activeChars = ArrayDeque<CharAnim>()
            var shown = 0
            var lastScrollMs = 0L
            var pulseStep = 0
            var lastStaticLen = -1

            while (isActive) {
                val target = targetText
                val now = System.currentTimeMillis()

                if (target.isEmpty() && !streamCompleted) {
                    if (waitingIndicator) {
                        val phase = ((sin(pulseStep * 0.16) + 1.0) * 0.5).toFloat()
                        val idx = (2 + phase * 6f).toInt().coerceIn(0, BUCKETS - 1)
                        val ssb = SpannableStringBuilder("\u2002•••\u2002")
                        ssb.setSpan(CloudSpan(bucketStyles[idx]), 1, 4, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        bodyTv.setText(ssb, TextView.BufferType.SPANNABLE)
                        pulseStep++
                    }
                    delay(40L)
                    continue
                }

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
                        bodyTv.setText(ssb, TextView.BufferType.SPANNABLE)
                    }
                }

                if (grew && (now - lastScrollMs) > 110L) {
                    lastScrollMs = now
                    onContentGrew()
                }

                if (shown >= target.length && streamCompleted && activeChars.isEmpty()) {
                    bodyTv.text = target
                    onContentGrew()
                    break
                }

                delay(FRAME_DELAY_MS)
            }
        }
        return this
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
