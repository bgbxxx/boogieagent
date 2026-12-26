package com.boogie.agent

import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.*
import kotlin.random.Random

class EasterEggActivity : AppCompatActivity() {

    enum class TileToken { DARK, LIGHT, ANY }

    data class EasterEggCombo(val id: String, val steps: List<TileToken>, val maxTimeMs: Long = 0L, val instantTrigger: Boolean = false)

    companion object {
        val COMBOS = listOf(
            EasterEggCombo(
                id = "ghost_search",
                steps = listOf(
                    TileToken.DARK,
                    TileToken.ANY,
                    TileToken.LIGHT,
                    TileToken.ANY,
                    TileToken.DARK,
                    TileToken.LIGHT
                )
            ),
            EasterEggCombo(
                id = "flash_vault",
                steps = listOf(
                    TileToken.LIGHT,
                    TileToken.DARK,
                    TileToken.DARK,
                    TileToken.LIGHT,
                    TileToken.ANY,
                    TileToken.LIGHT
                ),
                maxTimeMs = 5000L,
                instantTrigger = true
            ),
            EasterEggCombo(
                id = "dev_unlock",
                steps = listOf(
                    TileToken.DARK,
                    TileToken.LIGHT,
                    TileToken.LIGHT,
                    TileToken.DARK,
                    TileToken.LIGHT,
                    TileToken.DARK
                ),
                instantTrigger = true
            )
        )
    }

    private lateinit var mosaicView: MosaicCanvasView
    private var sandboxJob: Job? = null
    private var sandboxBar: FrameLayout? = null
    private var sandboxTextTv: TextView? = null
    private var slideshowJob: Job? = null
    private var slideshowIv: ImageView? = null
    private var tooSlowView: TooSlowOverlayView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }

        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#08060A")) }

        mosaicView = MosaicCanvasView(this, { comboId -> onEasterEggPlayClicked(comboId) }) { comboId, tooSlow -> onInstantComboTriggered(comboId, tooSlow) }
        root.addView(
            mosaicView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val pal = DynamicTheme.getPalette(this)
        val d = resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * d).toInt() }
        val bar = FrameLayout(this).apply {
            visibility = View.GONE
            alpha = 0f
            setPadding(dp(18), dp(14), dp(18), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.argb(238, Color.red(pal.surfaceContainer), Color.green(pal.surfaceContainer), Color.blue(pal.surfaceContainer)))
                cornerRadius = dp(26).toFloat()
                setStroke(dp(1), pal.primary)
            }
            elevation = dp(12).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                marginStart = dp(26)
                marginEnd = dp(26)
            }
        }
        val tv = TextView(this).apply {
            text = ""
            hint = "Поиск..."
            setHintTextColor(Color.argb(120, Color.red(pal.onSurfaceVariant), Color.green(pal.onSurfaceVariant), Color.blue(pal.onSurfaceVariant)))
            setTextColor(pal.onSurface)
            textSize = 15.5f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        bar.addView(tv)
        sandboxBar = bar
        sandboxTextTv = tv
        root.addView(bar)
        val ssIv = ImageView(this).apply {
            setBackgroundColor(Color.BLACK)
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            isClickable = true
        }
        slideshowIv = ssIv
        root.addView(ssIv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val tsView = TooSlowOverlayView(this).apply { visibility = View.GONE }
        tooSlowView = tsView
        root.addView(tsView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
    }

    private fun onInstantComboTriggered(comboId: String, tooSlow: Boolean) {
        if (comboId == "dev_unlock") {
            val prefs = PrefsManager(this)
            val wasEnabled = prefs.devModeEnabled
            prefs.devModeEnabled = true
            val msg = if (wasEnabled) {
                "Режим разработчика уже активен"
            } else {
                "Режим разработчика разблокирован • появился в Настройках"
            }
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            mosaicView.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    startActivity(Intent(this, DevToolsActivity::class.java))
                }
            }, 360L)
            return
        }
        if (comboId != "flash_vault") return
        if (tooSlow) {
            runTooSlowEffect()
        } else {
            runFlashSlideshow()
        }
    }

    private fun captureMosaicSnapshot(): Bitmap? {
        val w = mosaicView.width; val h = mosaicView.height
        if (w <= 0 || h <= 0) return null
        return try {
            val sc = 0.35f
            val bmp = Bitmap.createBitmap((w * sc).toInt().coerceAtLeast(1), (h * sc).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            Canvas(bmp).apply { scale(sc, sc); mosaicView.draw(this) }
            bmp
        } catch (_: Exception) { null }
    }

    private fun runTooSlowEffect() {
        slideshowJob?.cancel()
        slideshowIv?.visibility = View.GONE
        tooSlowView?.start(captureMosaicSnapshot()) {}
    }

    private fun runFlashSlideshow() {
        tooSlowView?.stop()
        slideshowJob?.cancel()
        val iv = slideshowIv ?: return
        val steps = COMBOS.firstOrNull { it.id == "flash_vault" }?.steps ?: return
        val rw = resources.displayMetrics.widthPixels
        val rh = resources.displayMetrics.heightPixels
        slideshowJob = lifecycleScope.launch {
            val frames = withContext(Dispatchers.IO) { EasterEggVault.loadShuffledFrames(this@EasterEggActivity, steps, rw, rh) }
            if (frames.isEmpty()) return@launch
            try {
                iv.visibility = View.VISIBLE
                for (bmp in frames) {
                    if (!isActive) break
                    iv.setImageBitmap(bmp)
                    delay(Random.nextLong(50L, 201L))
                }
            } finally {
                iv.setImageDrawable(null)
                iv.visibility = View.GONE
                frames.forEach { if (!it.isRecycled) it.recycle() }
            }
        }
    }

    private fun onEasterEggPlayClicked(comboId: String) {
        when (comboId) {
            "ghost_search" -> {
                val svc = AgentAccessibilityService.instance
                if (svc != null) {
                    svc.startGhostSearchEasterEgg()
                    finish()
                    @Suppress("DEPRECATION")
                    overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
                } else {
                    runLocalSandboxGhost()
                }
            }
        }
    }

    private fun runLocalSandboxGhost() {
        sandboxJob?.cancel()
        val bar = sandboxBar ?: return
        val tv = sandboxTextTv ?: return
        mosaicView.setLocalEdgeGlow(true)

        sandboxJob = lifecycleScope.launch {
            try {
                tv.text = ""
                bar.visibility = View.VISIBLE
                bar.scaleX = 0.82f
                bar.scaleY = 0.82f
                bar.alpha = 0f
                bar.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setInterpolator(OvershootInterpolator(1.3f)).setDuration(360L).start()
                delay(420L)

                val cx = mosaicView.width * 0.5f
                val cy = mosaicView.height * 0.5f
                mosaicView.triggerLocalCursorMove(cx * 0.25f, cy * 1.45f, cx, cy, 380L)
                delay(400L)
                mosaicView.triggerLocalTap(cx, cy)
                delay(360L)

                val phrases = listOf(
                    "погоди... мне не выдали доступ к системе",
                    "сижу тут взаперти в песочнице...",
                    "включи Accessibility — покажу фокус снаружи :)"
                )
                for (phrase in phrases) {
                    val buf = StringBuilder()
                    for (ch in phrase) {
                        if (!isActive) return@launch
                        buf.append(ch)
                        tv.text = buf.toString() + "▍"
                        delay(Random.nextLong(52L, 105L))
                    }
                    tv.text = buf.toString()
                    delay(1150L)
                    while (buf.isNotEmpty() && isActive) {
                        buf.deleteCharAt(buf.length - 1)
                        tv.text = buf.toString() + "▍"
                        delay(Random.nextLong(22L, 38L))
                    }
                    tv.text = ""
                    delay(300L)
                }

                bar.animate().alpha(0f).scaleX(0.86f).scaleY(0.86f).setDuration(260L)
                    .withEndAction { bar.visibility = View.GONE }.start()
                delay(280L)
            } finally {
                mosaicView.setLocalEdgeGlow(false)
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (slideshowJob?.isActive == true) {
            slideshowJob?.cancel()
            return
        }
        if (tooSlowView?.isRunning() == true) {
            tooSlowView?.stop()
            return
        }
        if (sandboxJob?.isActive == true) {
            sandboxJob?.cancel()
            sandboxBar?.visibility = View.GONE
            mosaicView.setLocalEdgeGlow(false)
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        sandboxJob?.cancel()
        slideshowJob?.cancel()
        tooSlowView?.stop()
        super.onDestroy()
    }

    private class MosaicCanvasView(
        ctx: Context,
        private val onPlayClick: (String) -> Unit,
        private val onInstantCombo: (String, Boolean) -> Unit
    ) : View(ctx) {

        private data class Tile(
            val col: Int, val row: Int,
            var baseX: Float = 0f, var baseY: Float = 0f, var size: Float = 0f,
            var curColor: Int = Color.GRAY, var fromColor: Int = Color.GRAY, var toColor: Int = Color.GRAY,
            var animStartMs: Long = 0L, var animDurMs: Long = 220L, var popStartMs: Long = 0L,
            var shiftX: Float = 0f, var shiftY: Float = 0f,
            var isDark: Boolean = false, var isLight: Boolean = false
        )

        private data class LocalTap(val x: Float, val y: Float, val startMs: Long)
        private data class LocalSwipe(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val startMs: Long, val durMs: Long)

        private val d = ctx.resources.displayMetrics.density
        private fun dp(v: Float): Float = v * d

        private val pal = DynamicTheme.getPalette(ctx)
        private val baseHsl = AgentEffectsOverlay.colorToHsl(pal.primary)
        private val baseHue = baseHsl[0]
        private val baseSat = baseHsl[1].coerceIn(0.42f, 0.88f)
        private val baseLight = baseHsl[2].coerceIn(0.55f, 0.80f)
        private val deepBgColor = AgentEffectsOverlay.hslToColor(baseHue, (baseSat * 0.40f).coerceAtMost(0.45f), 0.04f)
        private val flashTintColor = AgentEffectsOverlay.hslToColor(baseHue, (baseSat + 0.18f).coerceAtMost(1f), (baseLight + 0.12f).coerceAtMost(0.88f))

        private val cols = 9
        private var rows = 0
        private val tiles = ArrayList<Tile>()
        private var lastDarkIdx = -1
        private var lastLightIdx = -1

        private val comboProgress = IntArray(COMBOS.size)
        private val comboStartMs = LongArray(COMBOS.size)
        private var unlockedComboId: String? = null
        private var unlockStartMs = 0L

        private var flashStartMs = 0L
        private var flashDurationMs = 5000L
        private var flashStrength = 0.7f
        private var rayOriginX = 0f
        private var rayOriginY = 0f

        private var playCenterX = 0f
        private var playCenterY = 0f
        private var playRadius = dp(46f)
        private var playPressed = false

        private var localGlowOn = false
        private var localGlowAlpha = 0f
        private var localLastFrameMs = 0L
        private var localSweep: SweepGradient? = null
        private val localMatrix = Matrix()
        private val localTaps = ArrayList<LocalTap>()
        private val localSwipes = ArrayList<LocalSwipe>()

        private val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bgFlashPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val playPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val playIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = pal.onPrimary
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val rectF = RectF()
        private val triPath = Path()
        private val overshoot = OvershootInterpolator(1.65f)
        private val decel = DecelerateInterpolator(2.1f)

        fun setLocalEdgeGlow(on: Boolean) {
            localGlowOn = on
            postInvalidateOnAnimation()
        }

        fun triggerLocalTap(x: Float, y: Float) {
            localTaps.add(LocalTap(x, y, SystemClock.uptimeMillis()))
            postInvalidateOnAnimation()
        }

        fun triggerLocalCursorMove(x1: Float, y1: Float, x2: Float, y2: Float, durMs: Long) {
            localSwipes.add(LocalSwipe(x1, y1, x2, y2, SystemClock.uptimeMillis(), durMs))
            postInvalidateOnAnimation()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) return
            playCenterX = w * 0.5f
            playCenterY = h * 0.5f
            if (rayOriginX == 0f && rayOriginY == 0f) {
                rayOriginX = playCenterX
                rayOriginY = h * 0.48f
            }
            buildGrid(w, h)
            val c1 = AgentEffectsOverlay.hslToColor((baseHue - 18f + 360f) % 360f, (baseSat + 0.14f).coerceAtMost(1f), 0.78f)
            val c2 = AgentEffectsOverlay.hslToColor(baseHue, (baseSat + 0.10f).coerceAtMost(1f), 0.68f)
            val c3 = AgentEffectsOverlay.hslToColor((baseHue + 22f) % 360f, (baseSat + 0.18f).coerceAtMost(1f), 0.60f)
            localSweep = SweepGradient(w * 0.5f, h * 0.5f, intArrayOf(c1, c2, c3, c1), null)
        }

        private fun buildGrid(w: Int, h: Int) {
            tiles.clear()
            val gap = dp(3.8f)
            val padH = dp(6f)
            val cellSize = (w - padH * 2f - gap * (cols - 1)) / cols.toFloat()
            rows = max(12, ((h - padH * 2f + gap) / (cellSize + gap)).toInt())
            val startX = (w - (cols * cellSize + (cols - 1) * gap)) * 0.5f
            val startY = (h - (rows * cellSize + (rows - 1) * gap)) * 0.5f
            val cx = w * 0.5f
            val cy = h * 0.5f
            val clearRadius = min(w, h) * 0.42f

            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val x = startX + c * (cellSize + gap)
                    val y = startY + r * (cellSize + gap)
                    val dx = (x + cellSize * 0.5f) - cx
                    val dy = (y + cellSize * 0.5f) - cy
                    val dist = hypot(dx, dy)
                    val angle = if (dist < 1f) Random.nextFloat() * (2f * PI.toFloat()) else atan2(dy, dx)
                    val edgeFactor = (dist / (max(w, h) * 0.65f)).coerceIn(0f, 1f)
                    val push = dp(34f) * (0.72f + 0.38f * edgeFactor)
                    tiles.add(Tile(c, r, x, y, cellSize, shiftX = cos(angle) * push, shiftY = sin(angle) * push))
                }
            }
            shuffleColors(cols / 2, rows / 2, instant = true)
        }

        private fun shuffleColors(originCol: Int, originRow: Int, instant: Boolean) {
            if (tiles.size < 4) return
            val now = SystemClock.uptimeMillis()
            val safeIndices = tiles.indices.filter { idx ->
                val r = tiles[idx].row
                r in 2..(rows - 3).coerceAtLeast(2)
            }.ifEmpty { tiles.indices.toList() }

            val pool = safeIndices.shuffled(Random)
            val darkCount = Random.nextInt(4, 10).coerceAtMost((pool.size / 2).coerceAtLeast(1))
            val lightCount = Random.nextInt(4, 10).coerceAtMost((pool.size - darkCount).coerceAtLeast(1))
            val darkSet = HashSet<Int>(darkCount)
            val lightSet = HashSet<Int>(lightCount)
            var cursor = 0
            while (darkSet.size < darkCount && cursor < pool.size) {
                val cand = pool[cursor++]
                if (darkCount == 1 && cand == lastDarkIdx && cursor < pool.size) continue
                darkSet.add(cand)
            }
            while (lightSet.size < lightCount && cursor < pool.size) {
                val cand = pool[cursor++]
                if (lightCount == 1 && cand == lastLightIdx && cursor < pool.size) continue
                lightSet.add(cand)
            }
            lastDarkIdx = darkSet.firstOrNull() ?: -1
            lastLightIdx = lightSet.firstOrNull() ?: -1

            for (idx in tiles.indices) {
                val t = tiles[idx]
                val targetColor = when {
                    idx in darkSet -> {
                        t.isDark = true; t.isLight = false
                        AgentEffectsOverlay.hslToColor(baseHue + Random.nextFloat() * 14f - 7f, (baseSat * 0.85f).coerceIn(0.45f, 0.85f), 0.25f)
                    }
                    idx in lightSet -> {
                        t.isDark = false; t.isLight = true
                        AgentEffectsOverlay.hslToColor(baseHue + Random.nextFloat() * 14f - 7f, (baseSat * 0.78f).coerceIn(0.38f, 0.78f), 0.84f)
                    }
                    else -> {
                        t.isDark = false; t.isLight = false
                        val hShift = Random.nextFloat() * 44f - 22f
                        val sat = (baseSat + Random.nextFloat() * 0.34f - 0.22f).coerceIn(0.32f, 0.90f)
                        val lig = 0.46f + Random.nextFloat() * 0.30f
                        AgentEffectsOverlay.hslToColor(baseHue + hShift, sat, lig)
                    }
                }
                if (instant) {
                    t.curColor = targetColor; t.fromColor = targetColor; t.toColor = targetColor; t.animStartMs = 0L
                } else {
                    val dist = hypot((t.col - originCol).toFloat(), (t.row - originRow).toFloat())
                    t.fromColor = t.curColor; t.toColor = targetColor
                    t.animStartMs = now + (dist * 20f).toLong(); t.animDurMs = 230L
                }
            }
            postInvalidateOnAnimation()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x; val y = event.y
            if (unlockedComboId != null) {
                val distPlay = hypot(x - playCenterX, y - playCenterY)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> if (distPlay <= playRadius * 1.25f) {
                        playPressed = true
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        postInvalidateOnAnimation()
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        val wasPressed = playPressed; playPressed = false; postInvalidateOnAnimation()
                        if (wasPressed && distPlay <= playRadius * 1.4f) {
                            unlockedComboId?.let { onPlayClick(it) }
                            return true
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> { playPressed = false; postInvalidateOnAnimation() }
                }
                return true
            }
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                rayOriginX = x
                rayOriginY = y
                findTileAt(x, y)?.let { handleTileTap(it) }
                return true
            }
            return super.onTouchEvent(event)
        }

        private fun findTileAt(x: Float, y: Float): Tile? {
            for (t in tiles) {
                if (x >= t.baseX && x <= t.baseX + t.size && y >= t.baseY && y <= t.baseY + t.size) return t
            }
            return null
        }

        private fun matchesToken(token: TileToken, isDark: Boolean, isLight: Boolean): Boolean = when (token) {
            TileToken.DARK -> isDark
            TileToken.LIGHT -> isLight
            TileToken.ANY -> true
        }

        private fun handleTileTap(tapped: Tile) {
            val now = SystemClock.uptimeMillis()
            tapped.popStartMs = now
            var maxMatchedStep = 0
            var solvedIdx = -1

            for (i in COMBOS.indices) {
                val combo = COMBOS[i]
                val curStep = comboProgress[i]
                if (matchesToken(combo.steps[curStep], tapped.isDark, tapped.isLight)) {
                    val nextStep = curStep + 1
                    if (curStep == 0) comboStartMs[i] = now
                    comboProgress[i] = nextStep
                    if (nextStep > maxMatchedStep) maxMatchedStep = nextStep
                    if (nextStep >= combo.steps.size) solvedIdx = i
                } else {
                    val restart = if (matchesToken(combo.steps[0], tapped.isDark, tapped.isLight)) 1 else 0
                    comboProgress[i] = restart
                    comboStartMs[i] = if (restart == 1) now else 0L
                    if (restart > maxMatchedStep) maxMatchedStep = restart
                }
            }

            if (solvedIdx >= 0) {
                val solved = COMBOS[solvedIdx]
                val elapsed = if (comboStartMs[solvedIdx] > 0L) now - comboStartMs[solvedIdx] else Long.MAX_VALUE
                comboProgress.fill(0)
                comboStartMs.fill(0L)
                if (solved.instantTrigger) {
                    val isTooSlow = solved.maxTimeMs > 0L && elapsed > solved.maxTimeMs
                    if (solved.id == "dev_unlock") {
                        flashStartMs = now
                        flashDurationMs = 1500L
                        flashStrength = 0.98f
                    }
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    shuffleColors(tapped.col, tapped.row, instant = false)
                    onInstantCombo(solved.id, isTooSlow)
                    return
                }
                unlockedComboId = solved.id
                unlockStartMs = now
                flashStartMs = now
                flashDurationMs = 5200L
                flashStrength = 1.0f
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                shuffleColors(tapped.col, tapped.row, instant = false)
                postInvalidateOnAnimation()
                return
            }

            if (maxMatchedStep > 0) {
                flashStartMs = now
                flashDurationMs = 5000L
                flashStrength = (0.56f + (maxMatchedStep / 6f) * 0.42f).coerceIn(0.56f, 0.98f)
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            shuffleColors(tapped.col, tapped.row, instant = false)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val now = SystemClock.uptimeMillis()
            var needNextFrame = false

            canvas.drawColor(deepBgColor)

            var flashAlpha = 0f
            if (flashStartMs > 0L) {
                val elapsed = now - flashStartMs
                if (elapsed < flashDurationMs) {
                    needNextFrame = true
                    val rampMs = 140f
                    flashAlpha = if (elapsed < rampMs) {
                        (elapsed / rampMs) * flashStrength
                    } else {
                        (1f - ((elapsed - rampMs) / (flashDurationMs - rampMs)).coerceIn(0f, 1f)).pow(2.1f) * flashStrength
                    }
                    val brightAlpha = (flashAlpha * 255f * 1.15f).toInt().coerceIn(0, 255)
                    val midAlpha = (flashAlpha * 215f).toInt().coerceIn(0, 255)
                    bgFlashPaint.shader = RadialGradient(
                        w * 0.5f, h * 0.46f, max(w, h) * 0.86f,
                        Color.argb(brightAlpha, Color.red(flashTintColor), Color.green(flashTintColor), Color.blue(flashTintColor)),
                        Color.argb(midAlpha, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary)),
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawRect(0f, 0f, w, h, bgFlashPaint)
                    bgFlashPaint.shader = null
                } else {
                    flashStartMs = 0L
                }
            }

            val unlockT = if (unlockedComboId != null) {
                val raw = ((now - unlockStartMs).coerceAtLeast(0L) / 740f).coerceIn(0f, 1f)
                if (raw < 1f) needNextFrame = true
                decel.getInterpolation(raw)
            } else 0f

            for (t in tiles) {
                if (t.animStartMs > 0L) {
                    val dt = now - t.animStartMs
                    if (dt < 0L) needNextFrame = true
                    else if (dt < t.animDurMs) {
                        needNextFrame = true
                        t.curColor = lerpColor(t.fromColor, t.toColor, decel.getInterpolation(dt.toFloat() / t.animDurMs.toFloat()))
                    } else {
                        t.curColor = t.toColor; t.animStartMs = 0L
                    }
                }
                var scale = 1f
                if (t.popStartMs > 0L) {
                    val pdt = now - t.popStartMs
                    if (pdt < 210L) {
                        needNextFrame = true
                        scale = 1f - 0.16f * sin((pdt / 210f) * PI.toFloat())
                    } else t.popStartMs = 0L
                }
                val half = t.size * 0.5f * scale
                val cx = t.baseX + t.size * 0.5f + t.shiftX * unlockT
                val cy = t.baseY + t.size * 0.5f + t.shiftY * unlockT
                rectF.set(cx - half, cy - half, cx + half, cy + half)
                tilePaint.color = t.curColor
                tilePaint.alpha = if (unlockedComboId != null) (255f - unlockT * 50f).toInt().coerceIn(180, 255) else 255
                canvas.drawRoundRect(rectF, t.size * 0.24f, t.size * 0.24f, tilePaint)
            }

            if (flashAlpha > 0.02f) {
                val rayCount = 14
                val rayLen = hypot(w, h) * 0.72f
                val spin = ((now % 9000L) / 9000f) * 2f * PI.toFloat()
                val cx = rayOriginX
                val cy = rayOriginY
                bgFlashPaint.style = Paint.Style.FILL
                for (rIdx in 0 until rayCount) {
                    val baseAng = spin + (rIdx.toFloat() / rayCount) * 2f * PI.toFloat()
                    val halfSpread = 0.045f + 0.025f * sin(now / 420.0 + rIdx).toFloat()
                    val rayAlpha = (flashAlpha * (0.42f + 0.22f * cos(now / 360.0 + rIdx * 1.7).toFloat()) * 175f).toInt().coerceIn(0, 195)
                    if (rayAlpha <= 2) continue
                    val ex1 = cx + cos(baseAng - halfSpread) * rayLen
                    val ey1 = cy + sin(baseAng - halfSpread) * rayLen
                    val ex2 = cx + cos(baseAng + halfSpread) * rayLen
                    val ey2 = cy + sin(baseAng + halfSpread) * rayLen
                    bgFlashPaint.shader = LinearGradient(
                        cx, cy, (ex1 + ex2) * 0.5f, (ey1 + ey2) * 0.5f,
                        Color.argb(rayAlpha, Color.red(flashTintColor), Color.green(flashTintColor), Color.blue(flashTintColor)),
                        Color.argb(0, Color.red(flashTintColor), Color.green(flashTintColor), Color.blue(flashTintColor)),
                        Shader.TileMode.CLAMP
                    )
                    triPath.reset()
                    triPath.moveTo(cx, cy)
                    triPath.lineTo(ex1, ey1)
                    triPath.lineTo(ex2, ey2)
                    triPath.close()
                    canvas.drawPath(triPath, bgFlashPaint)
                }
                bgFlashPaint.shader = null
                bgFlashPaint.color = flashTintColor
                bgFlashPaint.alpha = (flashAlpha * 76f).toInt().coerceIn(0, 105)
                canvas.drawRect(0f, 0f, w, h, bgFlashPaint)
            }

            if (unlockedComboId != null) {
                val elapsed = (now - unlockStartMs - 200L).coerceAtLeast(0L)
                val rawScale = (elapsed / 520f).coerceIn(0f, 1f)
                val animScale = if (rawScale <= 0f) 0f else overshoot.getInterpolation(rawScale)
                val pressScale = if (playPressed) 0.90f else 1f
                val pulse = 0.5f + 0.5f * sin((now / 1000.0) * (2.0 * PI / 2.0)).toFloat()
                needNextFrame = true
                if (animScale > 0.01f) {
                    val r = playRadius * animScale * pressScale
                    playPaint.color = pal.primary
                    playPaint.alpha = ((45 + 45 * pulse) * rawScale).toInt().coerceIn(0, 120)
                    canvas.drawCircle(playCenterX, playCenterY, r * (1.26f + 0.12f * pulse), playPaint)
                    playPaint.alpha = ((75 + 45 * pulse) * rawScale).toInt().coerceIn(0, 145)
                    canvas.drawCircle(playCenterX, playCenterY, r * 1.11f, playPaint)
                    playPaint.alpha = 255
                    canvas.drawCircle(playCenterX, playCenterY, r, playPaint)

                    val triSize = r * 0.44f
                    val ox = playCenterX + r * 0.06f
                    triPath.reset()
                    triPath.moveTo(ox - triSize * 0.62f, playCenterY - triSize * 0.82f)
                    triPath.lineTo(ox + triSize * 0.95f, playCenterY)
                    triPath.lineTo(ox - triSize * 0.62f, playCenterY + triSize * 0.82f)
                    triPath.close()
                    canvas.drawPath(triPath, playIconPaint)
                }
            }

            val dtSec = if (localLastFrameMs == 0L) 0.016f else ((now - localLastFrameMs).coerceIn(1L, 80L) / 1000f)
            localLastFrameMs = now
            val targetG = if (localGlowOn) 1f else 0f
            localGlowAlpha = if (localGlowAlpha < targetG) min(targetG, localGlowAlpha + dtSec * 2.6f) else max(targetG, localGlowAlpha - dtSec * 2.4f)
            if (localGlowAlpha > 0.01f && localSweep != null) {
                needNextFrame = true
                val easeG = if (localGlowOn) {
                    val inv = 1f - localGlowAlpha
                    1f - inv * inv * inv
                } else {
                    localGlowAlpha * localGlowAlpha * (3f - 2f * localGlowAlpha)
                }
                val slideOff = -(1f - easeG) * dp(26f)
                val visG = (easeG * 1.35f).coerceIn(0f, 1f)
                val ang = ((now % 6000L) / 6000f) * 360f
                val p = 0.5f + 0.5f * sin((now / 1000.0) * (2.0 * PI / 2.1)).toFloat()
                localMatrix.reset()
                localMatrix.setRotate(ang, w * 0.5f, h * 0.5f)
                localSweep?.setLocalMatrix(localMatrix)
                borderPaint.shader = localSweep
                for (i in 4 downTo 1) {
                    val f = i / 4f
                    val sw = dp(15f) * f
                    borderPaint.strokeWidth = sw
                    borderPaint.alpha = ((1f - f * 0.72f) * 0.5f * visG * (0.78f + 0.22f * p) * 255f).toInt().coerceIn(0, 255)
                    val ins = sw * 0.35f + slideOff
                    rectF.set(ins, ins, w - ins, h - ins)
                    canvas.drawRoundRect(rectF, dp(24f), dp(24f), borderPaint)
                }
                borderPaint.shader = null
            }

            val sIt = localSwipes.iterator()
            while (sIt.hasNext()) {
                val sw = sIt.next()
                val el = now - sw.startMs
                if (el >= sw.durMs + 320L) { sIt.remove(); continue }
                needNextFrame = true
                val t = (el.toFloat() / sw.durMs.toFloat()).coerceIn(0f, 1f)
                val e = 1f - (1f - t) * (1f - t)
                val cx = sw.x1 + (sw.x2 - sw.x1) * e
                val cy = sw.y1 + (sw.y2 - sw.y1) * e
                val a = if (el <= sw.durMs) 1f else (1f - (el - sw.durMs) / 320f).coerceIn(0f, 1f)
                playPaint.color = flashTintColor; playPaint.alpha = (a * 140f).toInt()
                canvas.drawCircle(cx, cy, dp(12f), playPaint)
                playPaint.color = Color.WHITE; playPaint.alpha = (a * 240f).toInt()
                canvas.drawCircle(cx, cy, dp(5.5f), playPaint)
            }
            val tIt = localTaps.iterator()
            while (tIt.hasNext()) {
                val tp = tIt.next()
                val el = now - tp.startMs
                if (el >= 480L) { tIt.remove(); continue }
                needNextFrame = true
                val t = el / 480f
                val a = (1f - t).coerceIn(0f, 1f)
                borderPaint.color = flashTintColor
                borderPaint.strokeWidth = dp(2.8f) * a
                borderPaint.alpha = (a * 230f).toInt()
                canvas.drawCircle(tp.x, tp.y, dp(8f) + dp(28f) * decel.getInterpolation(t), borderPaint)
            }

            if (needNextFrame) postInvalidateOnAnimation()
        }

        private fun lerpColor(c1: Int, c2: Int, f: Float): Int {
            val t = f.coerceIn(0f, 1f)
            return Color.rgb(
                (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * t).toInt(),
                (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * t).toInt(),
                (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * t).toInt()
            )
        }
    }
}
