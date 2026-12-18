package com.boogie.agent

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

object AssistMorphAnimator {

    private data class BtnSpec(
        val sx: Float, val sy: Float, val sw: Float, val sh: Float,
        val tx: Float, val ty: Float, val tw: Float, val th: Float,
        val sRad: Float, val tRad: Float,
        val sBg: Int, val tBg: Int,
        val sIcon: Int, val sTint: Int, val sIcPx: Int,
        val tIcon: Int, val tTint: Int, val tIcPx: Int
    )

    fun morphDockToControlPanel(
        ctx: Context,
        pal: ExpressivePalette,
        rootFrame: FrameLayout,
        fadeViews: List<View>,
        dockView: View,
        lassoBtn: View,
        clipBtn: View,
        micBtn: View,
        sendBtn: View,
        onMorphed: (targetLeft: Int, dockBottom: Int) -> Unit
    ) {
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        fun dpF(v: Float) = v * d

        val rootLoc = IntArray(2).also { rootFrame.getLocationInWindow(it) }
        fun rectOf(v: View): FloatArray {
            val l = IntArray(2).also { v.getLocationInWindow(it) }
            return floatArrayOf((l[0] - rootLoc[0]).toFloat(), (l[1] - rootLoc[1]).toFloat(), v.width.toFloat(), v.height.toFloat())
        }

        val dr = rectOf(dockView)
        if (dr[2] <= 0f || dr[3] <= 0f) {
            onMorphed(dp(12), rootFrame.height - dp(24))
            return
        }
        val dockBottom = (dr[1] + dr[3]).toInt()
        val sw = rootFrame.width.takeIf { it > 0 } ?: ctx.resources.displayMetrics.widthPixels
        val targetW = minOf(dp(336), (sw - dp(24)).coerceAtLeast(dp(260))).toFloat()
        val targetH = dp(94).toFloat()
        val targetL = ((sw - targetW) * 0.5f).coerceAtLeast(dp(8).toFloat())
        val targetT = (dockBottom - targetH).coerceAtLeast(dp(32).toFloat())

        val rL = rectOf(lassoBtn); val rC = rectOf(clipBtn)
        val rM = rectOf(micBtn); val rS = rectOf(sendBtn)

        fadeViews.forEach { v -> v.animate().alpha(0f).setDuration(150L).start() }
        dockView.visibility = View.INVISIBLE

        val stage = FrameLayout(ctx).apply {
            clipChildren = false; clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        rootFrame.addView(stage)

        val capsuleBg = GradientDrawable().apply {
            setColor((pal.surfaceContainer and 0x00FFFFFF) or (0xF5 shl 24))
            cornerRadius = dpF(28f)
            setStroke(dp(1), pal.outlineVariant)
        }
        val capsule = View(ctx).apply {
            background = capsuleBg
            elevation = dpF(10f)
            layoutParams = FrameLayout.LayoutParams(dr[2].toInt(), dr[3].toInt()).apply {
                leftMargin = dr[0].toInt(); topMargin = dr[1].toInt()
            }
        }
        stage.addView(capsule)

        val headerOverlay = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            alpha = 0f
            elevation = dpF(11f)
            layoutParams = FrameLayout.LayoutParams((targetW - dp(96)).toInt().coerceAtLeast(dp(120)), dp(30)).apply {
                leftMargin = (targetL + dp(48)).toInt(); topMargin = (targetT + dp(10)).toInt()
            }
            addView(View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(8) }
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(pal.primary) }
            })
            addView(TextView(ctx).apply {
                text = "Niobi: запуск…"
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(pal.onSurface)
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
            })
            addView(TextView(ctx).apply {
                text = "Окно: ${AgentState.windowMode.shortLabel}"
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onSecondaryContainer)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = GradientDrawable().apply { setColor(pal.secondaryContainer); cornerRadius = dpF(14f) }
            })
        }
        stage.addView(headerOverlay)

        val specs = listOf(
            BtnSpec(rL[0], rL[1], rL[2], rL[3], targetL + dp(14), targetT + dp(10), dp(30).toFloat(), dp(30).toFloat(),
                dpF(19f), dpF(15f), pal.surfaceContainerHigh, Color.TRANSPARENT,
                R.drawable.ic_lasso, pal.onSurface, dp(20), R.drawable.ic_launcher_monochrome, pal.primary, dp(26)),
            BtnSpec(rC[0], rC[1], rC[2], rC[3], targetL + targetW - dp(104), targetT + dp(50), dp(42).toFloat(), dp(34).toFloat(),
                dpF(19f), dpF(18f), pal.surfaceContainerHigh, pal.secondaryContainer,
                R.drawable.ic_paperclip, pal.onSurface, dp(19), R.drawable.ic_pause, pal.onSecondaryContainer, dp(20)),
            BtnSpec(rM[0], rM[1], rM[2], rM[3], targetL + targetW - dp(40), targetT + dp(11), dp(28).toFloat(), dp(28).toFloat(),
                dpF(19f), dpF(14f), Color.TRANSPARENT, pal.surfaceContainerHigh,
                R.drawable.ic_mic, pal.onSurfaceVariant, dp(21), R.drawable.ic_close, pal.onSurfaceVariant, dp(16)),
            BtnSpec(rS[0], rS[1], rS[2], rS[3], targetL + targetW - dp(54), targetT + dp(50), dp(42).toFloat(), dp(34).toFloat(),
                dpF(19f), dpF(18f), pal.primary, pal.primary,
                R.drawable.ic_arrow_up, pal.onPrimary, dp(20), R.drawable.ic_stop, pal.onPrimary, dp(20))
        )

        val clones = specs.map { sp ->
            val bg = GradientDrawable().apply { setColor(sp.sBg); cornerRadius = sp.sRad }
            val ivFrom = ImageView(ctx).apply {
                setImageResource(sp.sIcon); setColorFilter(sp.sTint)
                layoutParams = FrameLayout.LayoutParams(sp.sIcPx, sp.sIcPx, Gravity.CENTER)
            }
            val ivTo = ImageView(ctx).apply {
                setImageResource(sp.tIcon); setColorFilter(sp.tTint); alpha = 0f; scaleX = 0.72f; scaleY = 0.72f
                layoutParams = FrameLayout.LayoutParams(sp.tIcPx, sp.tIcPx, Gravity.CENTER)
            }
            val box = FrameLayout(ctx).apply {
                background = bg; elevation = dpF(12f)
                layoutParams = FrameLayout.LayoutParams(sp.sw.toInt(), sp.sh.toInt()).apply {
                    leftMargin = sp.sx.toInt(); topMargin = sp.sy.toInt()
                }
                addView(ivFrom); addView(ivTo)
            }
            stage.addView(box)
            Triple(box, bg, Pair(ivFrom, ivTo))
        }

        val argb = ArgbEvaluator()
        var wasCanceled = false
        val morphAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 350L
            interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                (capsule.layoutParams as FrameLayout.LayoutParams).apply {
                    leftMargin = (dr[0] + (targetL - dr[0]) * f).toInt()
                    topMargin = (dr[1] + (targetT - dr[1]) * f).toInt()
                    width = (dr[2] + (targetW - dr[2]) * f).toInt()
                    height = (dr[3] + (targetH - dr[3]) * f).toInt()
                }
                capsule.requestLayout()

                val hdrT = ((f - 0.32f) / 0.68f).coerceIn(0f, 1f)
                headerOverlay.alpha = hdrT
                headerOverlay.translationY = (1f - hdrT) * dpF(8f)

                val iconT = ((f - 0.18f) / 0.64f).coerceIn(0f, 1f)
                specs.forEachIndexed { idx, sp ->
                    val (box, bg, icons) = clones[idx]
                    (box.layoutParams as FrameLayout.LayoutParams).apply {
                        leftMargin = (sp.sx + (sp.tx - sp.sx) * f).toInt()
                        topMargin = (sp.sy + (sp.ty - sp.sy) * f).toInt()
                        width = (sp.sw + (sp.tw - sp.sw) * f).toInt()
                        height = (sp.sh + (sp.th - sp.sh) * f).toInt()
                    }
                    bg.cornerRadius = sp.sRad + (sp.tRad - sp.sRad) * f
                    bg.setColor(argb.evaluate(f, sp.sBg, sp.tBg) as Int)
                    icons.first.alpha = 1f - iconT
                    icons.first.scaleX = 1f - 0.28f * iconT
                    icons.first.scaleY = 1f - 0.28f * iconT
                    icons.second.alpha = iconT
                    icons.second.scaleX = 0.72f + 0.28f * iconT
                    icons.second.scaleY = 0.72f + 0.28f * iconT
                    box.requestLayout()
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    wasCanceled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (!wasCanceled && rootFrame.isAttachedToWindow) {
                        onMorphed(targetL.toInt(), dockBottom)
                    }
                }
            })
        }
        stage.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                wasCanceled = true
                morphAnim.cancel()
            }
        })
        morphAnim.start()
    }
}
