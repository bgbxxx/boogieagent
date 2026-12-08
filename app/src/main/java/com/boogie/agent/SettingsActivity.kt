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
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : AppCompatActivity() {
    private var apiKeysSummaryTv: TextView? = null
    private var isCapturingBlurSource: Boolean = false

    private enum class BlurEdge { TOP, BOTTOM }

    private inner class ObservableSettingsContainer(ctx: Context) : LinearLayout(ctx) {
        var onFrameDrawn: (() -> Unit)? = null
        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            if (!isCapturingBlurSource) {
                onFrameDrawn?.invoke()
            }
        }
    }

    private inner class SettingsProgressiveBlurView(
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
                val src = (sourceNodeObj as? RenderNode) ?: RenderNode("setBlurSrc").also { sourceNodeObj = it }
                val b1 = (band1NodeObj as? RenderNode) ?: RenderNode("setBlurB1").also { band1NodeObj = it }
                val b2 = (band2NodeObj as? RenderNode) ?: RenderNode("setBlurB2").also { band2NodeObj = it }
                val b3 = (band3NodeObj as? RenderNode) ?: RenderNode("setBlurB3").also { band3NodeObj = it }
                val b4 = (band4NodeObj as? RenderNode) ?: RenderNode("setBlurB4").also { band4NodeObj = it }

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
                        isCapturingBlurSource = true
                        try {
                            sourceView.draw(rec)
                        } finally {
                            isCapturingBlurSource = false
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
                        isCapturingBlurSource = false
                    }
                }
            }
            fallbackPaint?.let { canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), it) }
        }
    }

    private fun blendColors(c1: Int, c2: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val inv = 1f - t
        val a = (Color.alpha(c1) * inv + Color.alpha(c2) * t).toInt().coerceIn(0, 255)
        val r = (Color.red(c1) * inv + Color.red(c2) * t).toInt().coerceIn(0, 255)
        val g = (Color.green(c1) * inv + Color.green(c2) * t).toInt().coerceIn(0, 255)
        val b = (Color.blue(c1) * inv + Color.blue(c2) * t).toInt().coerceIn(0, 255)
        return Color.argb(a, r, g, b)
    }

    private inner class Md3eToggleView(
        ctx: Context,
        initialChecked: Boolean
    ) : View(ctx) {
        private var checkedState: Boolean = initialChecked
        private var progress: Float = if (initialChecked) 1f else 0f
        private var animator: ValueAnimator? = null
        private val d = resources.displayMetrics.density

        private val trackFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val trackDepthPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val trackRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * d
        }
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val thumbOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val thumbInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val thumbHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.9f * d
        }
        private val trackRect = RectF()
        private val rimRect = RectF()

        fun isCheckedNow(): Boolean = checkedState

        fun setCheckedState(checked: Boolean, animate: Boolean) {
            if (checkedState == checked && animator == null) return
            checkedState = checked
            val target = if (checked) 1f else 0f
            animator?.cancel()
            if (!animate) {
                progress = target
                invalidate()
                return
            }
            animator = ValueAnimator.ofFloat(progress, target).apply {
                duration = 230L
                interpolator = OvershootInterpolator(0.85f)
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension((56f * d).toInt(), (32f * d).toInt())
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val cp = progress.coerceIn(0f, 1f)
            val offTrack = blendColors(surfaceContainerHigh, outlineVariant, 0.42f)
            val onTrack = primaryColor
            val trackColor = blendColors(offTrack, onTrack, cp)
            val rimColor = blendColors(trackColor, Color.BLACK, 0.24f)

            val pad = 1.0f * d
            trackRect.set(pad, pad, w - pad, h - pad)
            val radius = trackRect.height() / 2f

            // Основной скруглённый трек
            trackFillPaint.color = trackColor
            canvas.drawRoundRect(trackRect, radius, radius, trackFillPaint)

            // Лёгкая внутренняя тень трека сверху вниз для мягкой глубины
            trackDepthPaint.shader = LinearGradient(
                0f, trackRect.top, 0f, trackRect.bottom,
                intArrayOf(
                    Color.argb(42, 0, 0, 0),
                    Color.argb(0, 0, 0, 0),
                    Color.argb(18, 255, 255, 255)
                ),
                floatArrayOf(0f, 0.42f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(trackRect, radius, radius, trackDepthPaint)

            // Чёткий тёмный контур по краю трека (как на референсе)
            val rimInset = pad + trackRimPaint.strokeWidth / 2f
            rimRect.set(rimInset, rimInset, w - rimInset, h - rimInset)
            trackRimPaint.color = rimColor
            canvas.drawRoundRect(rimRect, rimRect.height() / 2f, rimRect.height() / 2f, trackRimPaint)

            // Геометрия объёмного круглого бегунка
            val thumbR = (h / 2f) - 3.3f * d
            val minCx = h / 2f
            val maxCx = w - h / 2f
            val cx = (minCx + (maxCx - minCx) * progress).coerceIn(minCx - 1.5f * d, maxCx + 1.5f * d)
            val cy = h / 2f

            // Мягкая аппаратная тень под бегунком
            val shY = cy + 1.6f * d
            val shR = thumbR + 3.2f * d
            shadowPaint.shader = RadialGradient(
                cx, shY, shR,
                intArrayOf(
                    Color.argb(105, 0, 0, 0),
                    Color.argb(58, 0, 0, 0),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.66f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, shY, shR, shadowPaint)

            // Внешнее кольцо бегунка в тонах MD3E
            val thumbOff = blendColors(onSurface, onSurfaceVariant, 0.25f)
            val thumbOn = blendColors(Color.WHITE, onSecondaryContainer, 0.16f)
            val thumbBase = blendColors(thumbOff, thumbOn, cp)
            thumbOuterPaint.color = thumbBase
            canvas.drawCircle(cx, cy, thumbR, thumbOuterPaint)

            // Внутренний мягкий рельеф диска бегунка (эффект как на примере)
            val innerR = thumbR * 0.80f
            thumbInnerPaint.shader = LinearGradient(
                cx, cy - innerR, cx, cy + innerR,
                blendColors(thumbBase, Color.BLACK, 0.08f),
                blendColors(thumbBase, Color.WHITE, 0.35f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, innerR, thumbInnerPaint)

            // Тонкий световой блик по внешнему ободку
            thumbHighlightPaint.color = Color.argb(130, 255, 255, 255)
            canvas.drawCircle(cx, cy, thumbR - 0.45f * d, thumbHighlightPaint)
        }
    }

    private inner class Md3eSwitchRow(
        ctx: Context,
        label: String,
        initialChecked: Boolean,
        bottomPadDp: Int = 6
    ) : LinearLayout(ctx) {
        private val toggle = Md3eToggleView(ctx, initialChecked)
        private var onChanged: ((View, Boolean) -> Unit)? = null

        var isChecked: Boolean
            get() = toggle.isCheckedNow()
            set(value) {
                toggle.setCheckedState(value, animate = false)
            }

        fun setOnCheckedChangeListener(listener: (View, Boolean) -> Unit) {
            onChanged = listener
        }

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(0, dp(4), 0, dp(bottomPadDp))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

            addView(TextView(ctx).apply {
                text = label
                setTextColor(onSurface)
                textSize = 14.5f
                layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(12)
                }
            })
            addView(toggle)

            setOnClickListener {
                val next = !toggle.isCheckedNow()
                toggle.setCheckedState(next, animate = true)
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onChanged?.invoke(this, next)
            }
        }
    }


    private lateinit var prefs: PrefsManager
    private var pendingExportJson: String = ""
    private var onBackupImported: (() -> Unit)? = null

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null || pendingExportJson.isBlank()) return@registerForActivityResult
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(pendingExportJson.toByteArray(Charsets.UTF_8)) }
            Toast.makeText(this, "Бэкап сохранён", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка экспорта: ${e.message}", Toast.LENGTH_LONG).show()
        } finally {
            pendingExportJson = ""
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val preview = BackupManager.parsePreview(raw).getOrElse { err ->
                Toast.makeText(this, "Некорректный файл: ${err.message}", Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            showImportConfirmDialog(preview)
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка чтения файла: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private var bgSurface = 0
    private var surfaceContainer = 0
    private var surfaceContainerHigh = 0
    private var primaryColor = 0
    private var onPrimaryColor = 0
    private var secondaryContainer = 0
    private var onSecondaryContainer = 0
    private var onSurface = 0
    private var onSurfaceVariant = 0
    private var outlineVariant = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()

        val pal = DynamicTheme.getPalette(this)
        bgSurface = pal.bgSurface
        surfaceContainer = pal.surfaceContainer
        surfaceContainerHigh = pal.surfaceContainerHigh
        primaryColor = pal.primary
        onPrimaryColor = pal.onPrimary
        secondaryContainer = pal.secondaryContainer
        onSecondaryContainer = pal.onSecondaryContainer
        onSurface = pal.onSurface
        onSurfaceVariant = pal.onSurfaceVariant
        outlineVariant = pal.outlineVariant

        window.statusBarColor = bgSurface
        window.navigationBarColor = bgSurface
        prefs = PrefsManager(this)

        val root = FrameLayout(this).apply {
            setBackgroundColor(bgSurface)
            fitsSystemWindows = true
        }

        // Верхняя панель экрана настроек (лежит поверх прогрессивного блюра)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        val backBtn = TextView(this).apply {
            text = "←"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(surfaceContainerHigh)
                setStroke(dp(1), outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                marginEnd = dp(12)
            }
            applySpringTouch(this)
            setOnClickListener { finish() }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "Настройки"
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
            letterSpacing = -0.02f
        })
        titleCol.addView(TextView(this).apply {
            text = "Niobi • модель, окна, память и бэкап"
            textSize = 12f
            setTextColor(primaryColor)
        })

        var onSaveClick: (() -> Unit)? = null

        val topSaveBtn = createPillButton("Сохранить", primaryColor, onPrimaryColor).apply {
            setOnClickListener { onSaveClick?.invoke() }
        }

        topBar.addView(backBtn)
        topBar.addView(titleCol)
        topBar.addView(topSaveBtn)

        // Прокручиваемое тело настроек (уходит под верхнее и нижнее размытие)
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_ALWAYS
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val content = ObservableSettingsContainer(this).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            setPadding(dp(16), dp(86), dp(16), dp(68))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val topBlurView = SettingsProgressiveBlurView(this, BlurEdge.TOP, content, bgSurface).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(96),
                Gravity.TOP
            )
        }
        val bottomBlurView = SettingsProgressiveBlurView(this, BlurEdge.BOTTOM, content, bgSurface).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(66),
                Gravity.BOTTOM
            )
        }
        content.onFrameDrawn = {
            topBlurView.invalidate()
            bottomBlurView.invalidate()
        }

        fun makeSection(title: String, subtitle: String? = null): LinearLayout {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = GradientDrawable().apply {
                    setColor(surfaceContainer)
                    cornerRadius = dp(24).toFloat()
                    setStroke(dp(1), outlineVariant)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(12)
                }
            }
            card.addView(TextView(this).apply {
                text = title
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(primaryColor)
                setPadding(0, 0, 0, if (subtitle != null) dp(2) else dp(10))
            })
            if (subtitle != null) {
                card.addView(TextView(this).apply {
                    text = subtitle
                    textSize = 12f
                    setTextColor(onSurfaceVariant)
                    setPadding(0, 0, 0, dp(10))
                })
            }
            return card
        }

        fun makeStyledEdit(hintText: String, initial: String, minL: Int = 1, maxL: Int = 1): EditText {
            return EditText(this).apply {
                hint = hintText
                setText(initial)
                setTextColor(onSurface)
                setHintTextColor(onSurfaceVariant)
                textSize = 14.5f
                minLines = minL
                maxLines = maxL
                gravity = if (minL > 1) Gravity.TOP or Gravity.START else Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable().apply {
                    setColor(surfaceContainerHigh)
                    cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), outlineVariant)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                if (maxL > 1) {
                    isVerticalScrollBarEnabled = true
                    overScrollMode = View.OVER_SCROLL_ALWAYS
                    scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
                    setOnTouchListener { v, event ->
                        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                        } else if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        false
                    }
                }
            }
        }

        // 1. Поведение
        val behaviorSec = makeSection("Поведение")
        val autoSendSwitch = Md3eSwitchRow(
            this,
            "Отправлять сообщения без подтверждения",
            prefs.autoSendMessages,
            bottomPadDp = 10
        )
        val hideWaitsSwitch = Md3eSwitchRow(
            this,
            "Скрывать ожидания в отчёте",
            prefs.hideWaitsInReport,
            bottomPadDp = 2
        )
        behaviorSec.addView(autoSendSwitch)
        behaviorSec.addView(hideWaitsSwitch)
        content.addView(behaviorSec)

        // 2. Режим открытия приложений
        val winSec = makeSection("Режим открытия приложений", "Как Niobi сворачивает целевое приложение во время работы")
        var selectedWinMode = WindowMode.fromId(prefs.windowModeId)
        val allWinModes = WindowMode.values()
        val winItemViews = mutableListOf<Pair<WindowMode, TextView>>()

        fun refreshWinPills() {
            winItemViews.forEach { (mode, tv) ->
                val active = mode == selectedWinMode
                tv.text = (if (active) "●  " else "○  ") + mode.label
                tv.setTextColor(if (active) onPrimaryColor else onSurface)
                (tv.background as? GradientDrawable)?.setColor(if (active) primaryColor else surfaceContainerHigh)
            }
        }

        allWinModes.forEach { mode ->
            val pill = TextView(this).apply {
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(6)
                }
                applySpringTouch(this)
                setOnClickListener {
                    selectedWinMode = mode
                    refreshWinPills()
                }
            }
            winItemViews.add(Pair(mode, pill))
            winSec.addView(pill)
        }
        refreshWinPills()
        content.addView(winSec)

        // 3. Модель Gemini с пресетами
        val modelSec = makeSection("Модель Gemini", "Выбери пресет или впиши название модели вручную")
        val modelPresets = listOf(
            "Быстрая" to "gemini-3.5-flash-lite",
            "Умная" to "gemini-3.8-flash",
            "Flash Latest" to "gemini-flash-latest",
            "Auto Lite" to "gemini-flash-lite-latest"
        )
        val presetScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 0, 0, dp(10))
        }
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val modelInput = makeStyledEdit("gemini-3.5-flash-lite", prefs.modelName, 1, 1)
        val presetChips = mutableListOf<Pair<String, TextView>>()

        fun refreshModelChips(currentModel: String) {
            val cur = currentModel.trim()
            val matchedAny = modelPresets.any { it.second.equals(cur, ignoreCase = true) }
            presetChips.forEach { (target, chip) ->
                val active = if (target == "custom") !matchedAny else target.equals(cur, ignoreCase = true)
                chip.setTextColor(if (active) onPrimaryColor else onSecondaryContainer)
                (chip.background as? GradientDrawable)?.setColor(if (active) primaryColor else secondaryContainer)
            }
        }

        modelPresets.forEach { (label, modelId) ->
            val chip = TextView(this).apply {
                text = label
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(8)
                }
                applySpringTouch(this)
                setOnClickListener {
                    modelInput.setText(modelId)
                    modelInput.setSelection(modelId.length)
                }
            }
            presetChips.add(Pair(modelId, chip))
            presetRow.addView(chip)
        }
        val customChip = TextView(this).apply {
            text = "Своя"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
            }
            applySpringTouch(this)
            setOnClickListener {
                modelInput.requestFocus()
                modelInput.setSelection(modelInput.text.length)
            }
        }
        presetChips.add(Pair("custom", customChip))
        presetRow.addView(customChip)
        presetScroll.addView(presetRow)

        modelInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                refreshModelChips(s?.toString() ?: "")
            }
        })
        refreshModelChips(prefs.modelName)

        var selectedModelMode = prefs.modelSelectionMode.takeIf { it in listOf("auto", "manual") } ?: "auto"
        val modelModeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val modelModeDescTv = TextView(this).apply {
            textSize = 12f
            setTextColor(onSurfaceVariant)
            setPadding(dp(2), 0, dp(2), dp(10))
        }
        val modelModePills = mutableListOf<Pair<String, TextView>>()

        fun refreshModelModeUi() {
            modelModePills.forEach { (id, tv) ->
                val active = id == selectedModelMode
                tv.setTextColor(if (active) onPrimaryColor else onSurface)
                (tv.background as? GradientDrawable)?.setColor(if (active) primaryColor else surfaceContainerHigh)
            }
            val isManual = selectedModelMode == "manual"
            presetScroll.visibility = if (isManual) View.VISIBLE else View.GONE
            modelInput.visibility = if (isManual) View.VISIBLE else View.GONE
            modelModeDescTv.text = if (isManual) {
                "Вручную: основной всегда используется выбранная ниже модель (при 503/429 сработает резерв)."
            } else {
                "Авто: Niobi сам выбирает лучшую доступную модель из ключа с учётом лимитов и перегрузок."
            }
        }

        listOf("auto" to "Авто-выбор", "manual" to "Вручную").forEachIndexed { idx, (mId, mLabel) ->
            val pill = TextView(this).apply {
                text = mLabel
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = GradientDrawable().apply { cornerRadius = dp(18).toFloat() }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx == 0) marginEnd = dp(8)
                }
                applySpringTouch(this)
                setOnClickListener {
                    selectedModelMode = mId
                    refreshModelModeUi()
                }
            }
            modelModePills.add(mId to pill)
            modelModeRow.addView(pill)
        }

        val scanRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        lateinit var pickScannedBtn: TextView
        fun refreshScannedCountBtn() {
            val cnt = prefs.getScannedModelsList().size
            pickScannedBtn.text = if (cnt > 0) "Доступные ($cnt)" else "Список пуст"
            pickScannedBtn.alpha = if (cnt > 0) 1f else 0.55f
        }
        val scanModelsBtn = createPillButton("Сканировать модели", secondaryContainer, onSecondaryContainer).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                text = "Сканирую..."
                isEnabled = false
                ModelScanner.scanAsync(prefs) { models, err ->
                    runOnUiThread {
                        text = "Сканировать модели"
                        isEnabled = true
                        refreshScannedCountBtn()
                        if (err != null) {
                            Toast.makeText(this@SettingsActivity, "Ошибка сканера: $err", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this@SettingsActivity, "Найдено моделей: ${models.size}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        pickScannedBtn = createPillButton("Доступные", surfaceContainerHigh, onSurface).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val list = prefs.getScannedModelsList()
                if (list.isEmpty()) {
                    Toast.makeText(this@SettingsActivity, "Сначала нажми «Сканировать модели»", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val pal = DynamicTheme.getPalette(this@SettingsActivity)
                val currentChosen = modelInput.text.toString().trim()
                val card = LinearLayout(this@SettingsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(18), dp(18), dp(18), dp(14))
                    background = GradientDrawable().apply {
                        setColor(pal.bgSurface)
                        cornerRadius = dp(28).toFloat()
                        setStroke(dp(1), pal.outlineVariant)
                    }
                }
                card.addView(TextView(this@SettingsActivity).apply {
                    text = "Доступные модели"
                    textSize = 18f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(pal.onSurface)
                })
                card.addView(TextView(this@SettingsActivity).apply {
                    text = "Найдено по ключу: ${list.size} • выбери основную модель"
                    textSize = 12.5f
                    setTextColor(pal.onSurfaceVariant)
                    setPadding(0, dp(3), 0, dp(12))
                })

                val listScroll = ScrollView(this@SettingsActivity).apply {
                    isVerticalScrollBarEnabled = false
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (resources.displayMetrics.heightPixels * 0.52f).toInt()
                    )
                }
                val listCol = LinearLayout(this@SettingsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                var dlg: AlertDialog? = null

                list.forEach { mName ->
                    val isSelected = mName.equals(currentChosen, ignoreCase = true)
                    val low = mName.lowercase()
                    val badge = when {
                        low.contains("image") -> "Image"
                        low.contains("pro") -> "Pro"
                        low.contains("lite") -> "Lite"
                        low.contains("flash") -> "Flash"
                        else -> ""
                    }
                    val row = LinearLayout(this@SettingsActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(14), dp(12), dp(14), dp(12))
                        background = GradientDrawable().apply {
                            setColor(if (isSelected) pal.secondaryContainer else pal.surfaceContainer)
                            cornerRadius = dp(18).toFloat()
                            if (isSelected) setStroke(dp(1), pal.primary)
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(7) }
                        applySpringTouch(this)
                        setOnClickListener {
                            selectedModelMode = "manual"
                            modelInput.setText(mName)
                            modelInput.setSelection(mName.length)
                            refreshModelModeUi()
                            dlg?.dismiss()
                            Toast.makeText(this@SettingsActivity, "Выбрана модель: $mName", Toast.LENGTH_SHORT).show()
                        }
                    }
                    row.addView(TextView(this@SettingsActivity).apply {
                        text = mName
                        textSize = 14f
                        typeface = Typeface.create("sans-serif-medium", if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                        setTextColor(if (isSelected) pal.onSecondaryContainer else pal.onSurface)
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(8)
                        }
                    })
                    if (badge.isNotEmpty()) {
                        row.addView(TextView(this@SettingsActivity).apply {
                            text = badge
                            textSize = 11f
                            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            setTextColor(if (isSelected) pal.onPrimary else pal.onSurfaceVariant)
                            setPadding(dp(8), dp(3), dp(8), dp(3))
                            background = GradientDrawable().apply {
                                setColor(if (isSelected) pal.primary else pal.surfaceContainerHigh)
                                cornerRadius = dp(10).toFloat()
                            }
                        })
                    }
                    if (isSelected) {
                        row.addView(ImageView(this@SettingsActivity).apply {
                            setImageResource(R.drawable.ic_check)
                            setColorFilter(pal.primary)
                            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(8) }
                        })
                    }
                    listCol.addView(row)
                }
                listScroll.addView(listCol)
                card.addView(listScroll)

                val footer = LinearLayout(this@SettingsActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    setPadding(0, dp(12), 0, 0)
                }
                footer.addView(createPillButton("Закрыть", pal.surfaceContainerHigh, pal.onSurface).apply {
                    setOnClickListener { dlg?.dismiss() }
                })
                card.addView(footer)

                dlg = AlertDialog.Builder(this@SettingsActivity).setView(card).create()
                dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                dlg.show()
            }
        }
        refreshScannedCountBtn()
        scanRow.addView(scanModelsBtn)
        scanRow.addView(pickScannedBtn)

        modelSec.addView(modelModeRow)
        modelSec.addView(modelModeDescTv)
        modelSec.addView(presetScroll)
        modelSec.addView(modelInput)
        modelSec.addView(scanRow)
        refreshModelModeUi()
        content.addView(modelSec)

        // 3.5. Режим размышлений (thinkingBudget)
        val thinkSec = makeSection("Режим размышлений", "Внутренний анализ перед действиями на моделях с поддержкой Thinking")
        var selectedThinkingMode = prefs.thinkingMode.takeIf { it in listOf("auto", "always", "off") } ?: "auto"
        val thinkingModes = listOf(
            "auto" to "Авто",
            "always" to "Всегда",
            "off" to "Выкл"
        )
        val thinkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val thinkingDescTv = TextView(this).apply {
            textSize = 12f
            setTextColor(onSurfaceVariant)
            setPadding(dp(2), dp(8), dp(2), 0)
        }
        val thinkingPills = mutableListOf<Pair<String, TextView>>()

        fun refreshThinkingPills() {
            thinkingPills.forEach { (id, tv) ->
                val active = id == selectedThinkingMode
                tv.setTextColor(if (active) onPrimaryColor else onSurface)
                (tv.background as? GradientDrawable)?.setColor(if (active) primaryColor else surfaceContainerHigh)
            }
            thinkingDescTv.text = when (selectedThinkingMode) {
                "always" -> "Думает на каждом шаге (1024–2048 ток.) — умнее, но ответы немного медленнее."
                "off" -> "Без размышлений (thinkingBudget = 0) — максимальная скорость отклика."
                else -> "Авто: думает (1024–2048 ток.) на Vision-экранах, в играх и при промахах; в простых меню — 0."
            }
        }

        thinkingModes.forEachIndexed { idx, (modeId, label) ->
            val pill = TextView(this).apply {
                text = label
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < thinkingModes.lastIndex) marginEnd = dp(8)
                }
                applySpringTouch(this)
                setOnClickListener {
                    selectedThinkingMode = modeId
                    refreshThinkingPills()
                }
            }
            thinkingPills.add(Pair(modeId, pill))
            thinkRow.addView(pill)
        }
        refreshThinkingPills()
        thinkSec.addView(thinkRow)
        thinkSec.addView(thinkingDescTv)
        content.addView(thinkSec)

        // 4. API-ключи
        val keysSec = makeSection(
            "API-ключи Gemini (${prefs.getApiKeysList().size} шт.)",
            "По одному ключу на строку — ротация при ошибке 429"
        )
        val keysInput = makeStyledEdit("AIza...", prefs.apiKeysRaw, 3, 6)
        keysSec.addView(keysInput)
        keysSec.visibility = android.view.View.GONE
        content.addView(keysSec)
        val kPal = DynamicTheme.getPalette(this)
        val apiKeysEntrySec = makeSection("Gemini API Keys", "Проверка, удаление, ручное и автополучение")
        val openKeysBtn = createPillButton("Gemini API Keys Settings", kPal.primary, kPal.onPrimary).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                startActivity(android.content.Intent(this@SettingsActivity, ApiKeysActivity::class.java))
            }
        }
        apiKeysSummaryTv = TextView(this).apply {
            textSize = 12f
            setTextColor(kPal.onSurfaceVariant)
            setPadding(dp(2), dp(8), dp(2), 0)
        }
        apiKeysEntrySec.addView(openKeysBtn)
        apiKeysEntrySec.addView(apiKeysSummaryTv)
        content.addView(apiKeysEntrySec)
        updateApiKeysSummary()

        // 5. Память агента
        val memSec = makeSection("Память агента о тебе", "Контекст, контакты, приоритетные приложения и привычки")
        val memInput = makeStyledEdit("Опиши себя, контакты и предпочтения...", prefs.userMemory, 6, 12)
        memSec.addView(memInput)
        content.addView(memSec)

        // 6. Резервное копирование
        val backupSec = makeSection(
            "Резервное копирование",
            "Экспорт и перенос настроек, памяти и истории чатов в один JSON-файл"
        )
        val includeKeysSwitch = Md3eSwitchRow(
            this,
            "Включать API-ключи в бэкап",
            prefs.backupIncludeApiKeys,
            bottomPadDp = 12
        ).apply {
            setOnCheckedChangeListener { _, checked -> prefs.backupIncludeApiKeys = checked }
        }
        val backupBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val exportBtn = createPillButton("Экспорт JSON", primaryColor, onPrimaryColor).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                val chosenModel = modelInput.text.toString().trim().ifEmpty { "gemini-3.5-flash-lite" }
                pendingExportJson = BackupManager.buildBackupJson(
                    context = this@SettingsActivity,
                    modelName = chosenModel,
                    windowModeId = selectedWinMode.id,
                    autoSendMessages = autoSendSwitch.isChecked,
                    hideWaitsInReport = hideWaitsSwitch.isChecked,
                    thinkingMode = selectedThinkingMode,
                    userMemory = memInput.text.toString(),
                    apiKeysRaw = keysInput.text.toString(),
                    includeApiKeys = includeKeysSwitch.isChecked
                )
                val ts = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                exportLauncher.launch("niobi_backup_$ts.json")
            }
        }
        val importBtn = createPillButton("Импорт JSON", secondaryContainer, onSecondaryContainer).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            }
        }
        backupBtnRow.addView(exportBtn)
        backupBtnRow.addView(importBtn)
        backupSec.addView(includeKeysSwitch)
        backupSec.addView(backupBtnRow)
        content.addView(backupSec)

        // 7. Система
        val sysSec = makeSection("Система и оболочка", "Оболочка: ${RomAdapter.current.fullDescription} • рекомендуемый режим: ${RomAdapter.current.recommendedWindowMode.shortLabel}")
        val rescanStatusTv = TextView(this).apply {
            textSize = 12.5f
            setTextColor(onSurfaceVariant)
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        val rescanBtn = createPillButton("Пересканировать систему", secondaryContainer, onSecondaryContainer).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                val info = SystemScanner.scanAndSave(this@SettingsActivity, prefs)
                rescanStatusTv.text = info
                rescanStatusTv.visibility = View.VISIBLE
                Toast.makeText(this@SettingsActivity, "Индекс системы обновлён", Toast.LENGTH_SHORT).show()
            }
        }
        val onboardingBtn = createPillButton("Открыть обучение", surfaceContainerHigh, onSurface).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                startActivity(android.content.Intent(this@SettingsActivity, OnboardingActivity::class.java))
            }
        }
        val oemBatteryBtn = createPillButton("Автозапуск и батарея (${RomAdapter.current.displayName})", surfaceContainerHigh, onSurface).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { RomAdapter.openBackgroundSettings(this@SettingsActivity) }
        }
        val updateBtn = createPillButton("Проверить обновления (v${BuildConfig.VERSION_NAME})", surfaceContainerHigh, onSurface).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                text = "Проверяю GitHub Releases..."
                isEnabled = false
                UpdateChecker.checkAndShow(this@SettingsActivity) {
                    text = "Проверить обновления (v${BuildConfig.VERSION_NAME})"
                    isEnabled = true
                }
            }
        }
        sysSec.addView(rescanBtn)
        sysSec.addView(oemBatteryBtn)
        sysSec.addView(onboardingBtn)
        sysSec.addView(updateBtn)
        sysSec.addView(rescanStatusTv)
        content.addView(sysSec)

        onBackupImported = {
            autoSendSwitch.isChecked = prefs.autoSendMessages
            hideWaitsSwitch.isChecked = prefs.hideWaitsInReport
            selectedWinMode = WindowMode.fromId(prefs.windowModeId)
            refreshWinPills()
            modelInput.setText(prefs.modelName)
            refreshModelChips(prefs.modelName)
            selectedThinkingMode = prefs.thinkingMode.takeIf { it in listOf("auto", "always", "off") } ?: "auto"
            refreshThinkingPills()
            keysInput.setText(prefs.apiKeysRaw)
            (keysSec.getChildAt(0) as? TextView)?.text = "API-ключи Gemini (${prefs.getApiKeysList().size} шт.)"
            memInput.setText(prefs.userMemory)
        }

        val saveAction = {
            val chosenModel = modelInput.text.toString().trim().ifEmpty { "gemini-3.5-flash-lite" }
            prefs.modelName = chosenModel
            prefs.modelSelectionMode = selectedModelMode
            prefs.thinkingMode = selectedThinkingMode
            // ключи управляются через ApiKeysActivity: prefs.apiKeysRaw = keysInput.text.toString()
            prefs.userMemory = memInput.text.toString()
            prefs.autoSendMessages = autoSendSwitch.isChecked
            prefs.hideWaitsInReport = hideWaitsSwitch.isChecked
            prefs.backupIncludeApiKeys = includeKeysSwitch.isChecked
            prefs.windowModeId = selectedWinMode.id
            AgentState.windowMode = selectedWinMode
            AgentAccessibilityService.instance?.onWindowModeChanged(selectedWinMode)
            OverlayService.instance?.refreshWindowModeButton()
            Toast.makeText(this, "Настройки сохранены", Toast.LENGTH_SHORT).show()
            finish()
        }
        onSaveClick = saveAction

        val bottomSaveBtn = createPillButton("Сохранить настройки", primaryColor, onPrimaryColor).apply {
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(13), dp(18), dp(13))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
            }
            setOnClickListener { saveAction() }
        }
        content.addView(bottomSaveBtn)

        topBar.background = null
        topBar.clipChildren = false
        topBar.clipToPadding = false

        var topSaveHidden = false
        fun updateTopSaveVisibility(animate: Boolean) {
            if (bottomSaveBtn.height == 0 || scroll.height == 0) return
            val scrollBottom = scroll.scrollY + scroll.height
            val shouldHide = scrollBottom >= bottomSaveBtn.top + dp(56)
            if (shouldHide == topSaveHidden) return
            topSaveHidden = shouldHide
            val offX = (topSaveBtn.width.coerceAtLeast(dp(110)) + dp(36)).toFloat()
            topSaveBtn.animate().cancel()
            if (!animate) {
                topSaveBtn.translationX = if (shouldHide) offX else 0f
                topSaveBtn.alpha = if (shouldHide) 0f else 1f
                topSaveBtn.scaleX = if (shouldHide) 0.85f else 1f
                topSaveBtn.scaleY = if (shouldHide) 0.85f else 1f
                topSaveBtn.isClickable = !shouldHide
                topSaveBtn.isEnabled = !shouldHide
                return
            }
            if (shouldHide) {
                topSaveBtn.isClickable = false
                topSaveBtn.isEnabled = false
                topSaveBtn.animate()
                    .translationX(offX)
                    .alpha(0f)
                    .scaleX(0.85f)
                    .scaleY(0.85f)
                    .setInterpolator(android.view.animation.AnticipateInterpolator(1.8f))
                    .setDuration(260L)
                    .start()
            } else {
                topSaveBtn.isClickable = true
                topSaveBtn.isEnabled = true
                topSaveBtn.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setInterpolator(OvershootInterpolator(1.6f))
                    .setDuration(320L)
                    .start()
            }
        }


        // Карточка «О приложении»: версия и ссылка на автора
        val aboutPal = DynamicTheme.getPalette(this)
        val aboutDp: (Int) -> Int = { v -> (v * resources.displayMetrics.density).toInt() }
        val currentVersionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Exception) {
            "?"
        }
        val aboutCard = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(aboutDp(16), aboutDp(14), aboutDp(16), aboutDp(14))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(aboutPal.surfaceContainer)
                cornerRadius = aboutDp(24).toFloat()
                setStroke(aboutDp(1), aboutPal.outlineVariant)
            }
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = aboutDp(6)
                bottomMargin = aboutDp(12)
            }
        }
        val versionField = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(aboutDp(14), aboutDp(10), aboutDp(14), aboutDp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(aboutPal.surfaceContainerHigh)
                cornerRadius = aboutDp(16).toFloat()
                setStroke(aboutDp(1), aboutPal.outlineVariant)
            }
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = aboutDp(10) }
        }
        versionField.addView(android.widget.TextView(this).apply {
            text = "Текущая версия"
            textSize = 13f
            setTextColor(aboutPal.onSurfaceVariant)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                0,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        })
        versionField.addView(android.widget.TextView(this).apply {
            text = "v$currentVersionName"
            textSize = 13f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(aboutPal.onSurface)
        })
        aboutCard.addView(versionField)
        val authorBtn = android.widget.TextView(this).apply {
            text = "Автор — boogiebeexxx ↗"
            textSize = 13.5f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setTextColor(aboutPal.onSecondaryContainer)
            gravity = android.view.Gravity.CENTER
            setPadding(aboutDp(16), aboutDp(11), aboutDp(16), aboutDp(11))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(aboutPal.secondaryContainer)
                cornerRadius = aboutDp(22).toFloat()
            }
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                try {
                    startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse("https://t.me/wybio")
                        ).apply {
                            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                } catch (_: Exception) {
                    android.widget.Toast.makeText(
                        this@SettingsActivity,
                        "Не удалось открыть ссылку",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        applySpringTouch(authorBtn)
        aboutCard.addView(authorBtn)
        content.addView(aboutCard)

        fun syncSettingsPadding() {
            val topBarH = topBar.height
            if (topBarH > 0) {
                val targetTopBlurH = topBarH + dp(38)
                val lp = topBlurView.layoutParams
                if (lp.height != targetTopBlurH) {
                    lp.height = targetTopBlurH
                    topBlurView.layoutParams = lp
                }
            }
            val topPad = (topBarH + dp(12)).coerceAtLeast(dp(74))
            val botPad = dp(68)
            if (content.paddingTop != topPad || content.paddingBottom != botPad) {
                content.setPadding(dp(16), topPad, dp(16), botPad)
            }
            topBlurView.invalidate()
            bottomBlurView.invalidate()
        }

        scroll.addView(content)
        root.addView(scroll)
        root.addView(topBlurView)
        root.addView(bottomBlurView)
        root.addView(topBar)
        setContentView(root)

        topBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncSettingsPadding() }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            topBlurView.invalidate()
            bottomBlurView.invalidate()
        }
        scroll.setOnScrollChangeListener { _, _, _, _, _ ->
            updateTopSaveVisibility(true)
            topBlurView.invalidate()
            bottomBlurView.invalidate()
        }
        scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateTopSaveVisibility(true)
            topBlurView.invalidate()
            bottomBlurView.invalidate()
        }
        scroll.post {
            syncSettingsPadding()
            updateTopSaveVisibility(false)
        }
    }

    private fun showImportConfirmDialog(preview: BackupPreview) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(16))
            background = GradientDrawable().apply {
                setColor(bgSurface)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), outlineVariant)
            }
        }
        card.addView(TextView(this).apply {
            text = "Импорт бэкапа"
            textSize = 19f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(onSurface)
        })
        val summary = buildString {
            appendLine("В файле найдено:")
            if (preview.hasSettings) appendLine("• Настройки (модель, режим окна, тумблеры)")
            if (preview.hasMemory) appendLine("• Память агента")
            if (preview.apiKeysCount > 0) {
                appendLine("• API-ключи: ${preview.apiKeysCount} шт.")
            } else {
                appendLine("• API-ключи не включены (текущие сохранятся)")
            }
            append("• История чатов: ${preview.sessionsCount} шт.")
        }
        card.addView(TextView(this).apply {
            text = summary
            textSize = 14f
            setTextColor(onSurfaceVariant)
            setLineSpacing(dp(2).toFloat(), 1.1f)
            setPadding(0, dp(10), 0, dp(16))
        })
        var dialog: AlertDialog? = null
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(createPillButton("Отмена", surfaceContainerHigh, onSurface).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener { dialog?.dismiss() }
        })
        row.addView(createPillButton("Импортировать", primaryColor, onPrimaryColor).apply {
            setOnClickListener {
                BackupManager.applyBackup(this@SettingsActivity, prefs, preview.rawJson).onSuccess { msg ->
                    onBackupImported?.invoke()
                    Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(this@SettingsActivity, "Ошибка импорта: ${err.message}", Toast.LENGTH_LONG).show()
                }
                dialog?.dismiss()
            }
        })
        card.addView(row)
        dialog = AlertDialog.Builder(this).setView(card).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun createPillButton(label: String, bgColor: Int, fgColor: Int): TextView {
        return TextView(this).apply {
            text = label
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(fgColor)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(24).toFloat()
            }
            applySpringTouch(this)
        }
    }

    private fun applySpringTouch(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f)
                        .setInterpolator(OvershootInterpolator(2.2f))
                        .setDuration(220).start()
                }
            }
            false
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        updateApiKeysSummary()
    }

    private fun updateApiKeysSummary() {
        val cnt = PrefsManager(this).getApiKeysList().size
        apiKeysSummaryTv?.text = if (cnt == 0) {
            "Ключи не добавлены — нажми для автополучения или ввода"
        } else {
            "Добавлено ключей: $cnt • нажми для проверки и управления"
        }
    }
}
