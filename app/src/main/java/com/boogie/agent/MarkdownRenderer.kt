package com.boogie.agent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

object MarkdownRenderer {

    private val TABLE_SEP_REGEX = Regex("""^\s*\|?\s*:?-{2,}:?\s*(?:\|\s*:?-{2,}:?\s*)+\|?\s*$""")
    private val HR_REGEX = Regex("""^\s*(?:-{3,}|\*{3,}|_{3,})\s*$""")
    private val HEADING_REGEX = Regex("""^(#{1,6})\s+(.+)$""")
    private val BULLET_REGEX = Regex("""^(\s*)[-*+]\s+(.+)$""")
    private val FENCE_START_REGEX = Regex("""^\s*```([A-Za-z0-9_+#.\-]*)\s*$""")

    private sealed class MdBlock {
        data class TextBlock(val text: String) : MdBlock()
        data class CodeBlock(val lang: String, val code: String) : MdBlock()
        data class TableBlock(
            val headers: List<String>,
            val rows: List<List<String>>,
            val alignments: List<Int> = emptyList()
        ) : MdBlock()
        data class QuoteBlock(val text: String) : MdBlock()
        object DividerBlock : MdBlock()
    }

    fun hasRichBlocks(raw: String): Boolean {
        if (raw.isBlank()) return false
        if (raw.contains("```")) return true
        val lines = raw.lines()
        for (i in lines.indices) {
            val l = lines[i].trim()
            if (l.startsWith(">")) return true
            if (HR_REGEX.matches(l)) return true
            if (i + 1 < lines.size && l.contains("|") && TABLE_SEP_REGEX.matches(lines[i + 1].trim())) {
                return true
            }
        }
        return false
    }

    fun formatTextOnly(raw: String, pal: ExpressivePalette): CharSequence {
        return formatTextBlock(raw.replace("\r\n", "\n"), pal)
    }

    fun attachLinkHandler(tv: TextView, isSelectable: Boolean = false) {
        val touchSlop = ViewConfiguration.get(tv.context).scaledTouchSlop
        val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        var downX = 0f
        var downY = 0f
        var downTime = 0L
        var activeSpan: ClickableSpan? = null
        var longTriggered = false
        var longPressRunnable: Runnable? = null

        fun cancelLongPress() {
            longPressRunnable?.let { tv.removeCallbacks(it) }
            longPressRunnable = null
        }

        fun findSpan(e: MotionEvent): ClickableSpan? {
            val spanned = tv.text as? Spanned ?: return null
            val layout = tv.layout ?: return null
            val x = e.x - tv.totalPaddingLeft + tv.scrollX
            val y = e.y - tv.totalPaddingTop + tv.scrollY
            if (y < 0f || y >= layout.height) return null
            val line = layout.getLineForVertical(y.toInt())
            if (x < layout.getLineLeft(line) || x > layout.getLineRight(line)) return null
            val off = layout.getOffsetForHorizontal(line, x)
            val direct = spanned.getSpans(off, off, ClickableSpan::class.java).firstOrNull()
            if (direct != null) return direct
            if (off > 0) {
                val prev = spanned.getSpans(off - 1, off, ClickableSpan::class.java).firstOrNull()
                if (prev != null && spanned.getSpanEnd(prev) == off) {
                    val charRight = layout.getPrimaryHorizontal(off)
                    if (x <= charRight + 4f) return prev
                }
            }
            return null
        }

        tv.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelLongPress()
                    longTriggered = false
                    downX = event.x
                    downY = event.y
                    downTime = System.currentTimeMillis()
                    activeSpan = findSpan(event)
                    if (isSelectable) {
                        false
                    } else if (activeSpan != null) {
                        val r = Runnable {
                            longTriggered = true
                            activeSpan = null
                            var p: View? = tv.parent as? View
                            while (p != null) {
                                if (p.isLongClickable) {
                                    p.performLongClick()
                                    break
                                }
                                p = p.parent as? View
                            }
                        }
                        longPressRunnable = r
                        tv.postDelayed(r, longPressTimeout)
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (dx * dx + dy * dy > touchSlop * touchSlop) {
                        cancelLongPress()
                        activeSpan = null
                    }
                    false
                }
                MotionEvent.ACTION_UP -> {
                    cancelLongPress()
                    val span = activeSpan
                    activeSpan = null
                    if (span != null && !longTriggered) {
                        val elapsed = System.currentTimeMillis() - downTime
                        val dx = event.x - downX
                        val dy = event.y - downY
                        val isShortTap = elapsed < longPressTimeout && dx * dx + dy * dy <= touchSlop * touchSlop
                        val canClick = isShortTap && (!isSelectable || !tv.hasSelection())
                        if (canClick && findSpan(event) === span) {
                            span.onClick(tv)
                            return@setOnTouchListener !isSelectable
                        }
                    }
                    !isSelectable && longTriggered
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelLongPress()
                    activeSpan = null
                    longTriggered = false
                    false
                }
                else -> false
            }
        }
    }

    private fun openUrl(ctx: Context, rawUrl: String) {
        try {
            val cleaned = rawUrl.trim()
                .removePrefix("<")
                .split(Regex("\\s+"))
                .firstOrNull()
                .orEmpty()
                .removeSuffix(">")
            if (cleaned.isEmpty()) return
            val normalized = if (cleaned.contains("://")) cleaned else "https://$cleaned"
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(normalized)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(ctx, "Не удалось открыть ссылку", Toast.LENGTH_SHORT).show()
        }
    }

    private fun makeUrlSpan(rawUrl: String, pal: ExpressivePalette): ClickableSpan {
        return object : ClickableSpan() {
            override fun onClick(widget: View) {
                openUrl(widget.context, rawUrl)
            }

            override fun updateDrawState(ds: TextPaint) {
                ds.color = pal.primary
                ds.isUnderlineText = true
            }
        }
    }

    fun renderInto(
        ctx: Context,
        container: LinearLayout,
        rawMarkdown: String,
        pal: ExpressivePalette,
        isSelectable: Boolean = false
    ) {
        container.removeAllViews()
        val d = ctx.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * d).toInt() }
        val blocks = parseBlocks(rawMarkdown)

        blocks.forEachIndexed { idx, block ->
            val isLast = idx == blocks.lastIndex
            when (block) {
                is MdBlock.TextBlock -> {
                    val tv = TextView(ctx).apply {
                        text = formatTextBlock(block.text, pal)
                        textSize = 14.5f
                        setLineSpacing(dp(2).toFloat(), 1.07f)
                        setTextColor(pal.onSurface)
                        setTextIsSelectable(isSelectable)
                        if (isSelectable) {
                            highlightColor = Color.argb(110, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary))
                        }
                        attachLinkHandler(this, isSelectable)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            if (!isLast) bottomMargin = dp(8)
                        }
                    }
                    container.addView(tv)
                }
                is MdBlock.CodeBlock -> {
                    container.addView(buildCodeCard(ctx, block.lang, block.code, pal, dp, isSelectable, !isLast))
                }
                is MdBlock.TableBlock -> {
                    container.addView(buildTableCard(ctx, block.headers, block.rows, block.alignments, pal, dp, isSelectable, !isLast))
                }
                is MdBlock.QuoteBlock -> {
                    container.addView(buildQuoteView(ctx, block.text, pal, dp, isSelectable, !isLast))
                }
                is MdBlock.DividerBlock -> {
                    container.addView(View(ctx).apply {
                        setBackgroundColor(pal.outlineVariant)
                        alpha = 0.6f
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            dp(1)
                        ).apply {
                            topMargin = dp(4)
                            bottomMargin = dp(8)
                        }
                    })
                }
            }
        }
    }

    private fun parseBlocks(raw: String): List<MdBlock> {
        val lines = raw.replace("\r\n", "\n").split("\n")
        val blocks = mutableListOf<MdBlock>()
        val textBuf = mutableListOf<String>()

        fun flushText() {
            val joined = textBuf.joinToString("\n").trim()
            if (joined.isNotEmpty()) blocks.add(MdBlock.TextBlock(joined))
            textBuf.clear()
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()

            // 1. Fenced code block ```lang (с поддержкой вложенных ``` внутри)
            val fenceMatch = FENCE_START_REGEX.matchEntire(trimmed)
            if (fenceMatch != null) {
                flushText()
                val lang = fenceMatch.groupValues[1].trim()
                val codeLines = mutableListOf<String>()
                var nestedDepth = 0
                i++
                while (i < lines.size) {
                    val curTrim = lines[i].trim()
                    val innerMatch = FENCE_START_REGEX.matchEntire(curTrim)
                    if (innerMatch != null) {
                        val innerLang = innerMatch.groupValues[1].trim()
                        if (innerLang.isNotEmpty() && lang.isNotEmpty()) {
                            nestedDepth++
                            codeLines.add(lines[i])
                            i++
                            continue
                        }
                        if (innerLang.isEmpty() && nestedDepth > 0) {
                            nestedDepth--
                            codeLines.add(lines[i])
                            i++
                            continue
                        }
                        if (innerLang.isEmpty() && nestedDepth == 0) {
                            i++
                            break
                        }
                        break
                    }
                    codeLines.add(lines[i])
                    i++
                }
                blocks.add(MdBlock.CodeBlock(lang, codeLines.joinToString("\n").trimEnd()))
                continue
            }

            // 2. Markdown table (header + separator + rows)
            if (i + 1 < lines.size && trimmed.contains("|") && TABLE_SEP_REGEX.matches(lines[i + 1].trim())) {
                flushText()
                val headers = splitTableRow(trimmed)
                val alignments = parseTableAlignments(lines[i + 1])
                i += 2
                val rows = mutableListOf<List<String>>()
                while (i < lines.size) {
                    val rowTrim = lines[i].trim()
                    if (rowTrim.isEmpty() || !rowTrim.contains("|")) break
                    rows.add(splitTableRow(rowTrim))
                    i++
                }
                if (headers.isNotEmpty()) {
                    blocks.add(MdBlock.TableBlock(headers, rows, alignments))
                }
                continue
            }

            // 3. Blockquote
            if (trimmed.startsWith(">")) {
                flushText()
                val qLines = mutableListOf<String>()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    qLines.add(lines[i].trim().removePrefix(">").trimStart())
                    i++
                }
                val qText = qLines.joinToString("\n").trim()
                if (qText.isNotEmpty()) blocks.add(MdBlock.QuoteBlock(qText))
                continue
            }

            // 4. Horizontal rule
            if (HR_REGEX.matches(trimmed) && textBuf.lastOrNull()?.isNotBlank() != true) {
                flushText()
                blocks.add(MdBlock.DividerBlock)
                i++
                continue
            }

            textBuf.add(line)
            i++
        }
        flushText()
        return blocks
    }

    private fun splitTableRow(line: String): List<String> {
        var s = line.trim()
        if (s.startsWith("|")) s = s.substring(1)
        if (s.endsWith("|")) s = s.substring(0, s.length - 1)
        return s.split("|").map { it.trim() }
    }

    private fun parseTableAlignments(sepLine: String): List<Int> {
        return splitTableRow(sepLine).map { cell ->
            val t = cell.trim()
            val left = t.startsWith(":")
            val right = t.endsWith(":")
            when {
                left && right -> Gravity.CENTER_HORIZONTAL
                right -> Gravity.END
                else -> Gravity.START
            }
        }
    }

    private fun buildCodeCard(
        ctx: Context,
        lang: String,
        code: String,
        pal: ExpressivePalette,
        dp: (Int) -> Int,
        isSelectable: Boolean,
        addBottomMargin: Boolean
    ): LinearLayout {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BACKGROUND
            setPadding(dp(1), dp(1), dp(1), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (addBottomMargin) bottomMargin = dp(8)
            }
        }

        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadii = floatArrayOf(
                    dp(13).toFloat(), dp(13).toFloat(),
                    dp(13).toFloat(), dp(13).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }
        topBar.addView(TextView(ctx).apply {
            text = lang.ifBlank { "code" }
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(pal.onSurfaceVariant)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        topBar.addView(TextView(ctx).apply {
            text = "Копировать"
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setColor(pal.secondaryContainer)
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Niobi Code", code))
                Toast.makeText(ctx, "Код скопирован", Toast.LENGTH_SHORT).show()
            }
        })
        card.addView(topBar)

        val hScroll = makeHorizontalScroll(ctx).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(11), dp(9), dp(11), dp(10))
        }
        hScroll.addView(TextView(ctx).apply {
            text = code
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(pal.onSurface)
            setLineSpacing(dp(2).toFloat(), 1.05f)
            setTextIsSelectable(isSelectable)
        })
        card.addView(hScroll)
        return card
    }

    private fun makeHorizontalScroll(ctx: Context): HorizontalScrollView {
        val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
        return object : HorizontalScrollView(ctx) {
            private var startX = 0f
            private var startY = 0f
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    startX = ev.x; startY = ev.y
                } else if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
                    val dx = kotlin.math.abs(ev.x - startX)
                    val dy = kotlin.math.abs(ev.y - startY)
                    if (dx > touchSlop && dx > dy && (canScrollHorizontally(-1) || canScrollHorizontally(1))) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                return super.onInterceptTouchEvent(ev)
            }
            override fun onTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
                    val dx = kotlin.math.abs(ev.x - startX)
                    val dy = kotlin.math.abs(ev.y - startY)
                    if (dx > touchSlop && dx > dy && (canScrollHorizontally(-1) || canScrollHorizontally(1))) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                return super.onTouchEvent(ev)
            }
        }
    }

    private fun buildTableCard(
        ctx: Context,
        headers: List<String>,
        rows: List<List<String>>,
        alignments: List<Int>,
        pal: ExpressivePalette,
        dp: (Int) -> Int,
        isSelectable: Boolean,
        addBottomMargin: Boolean
    ): LinearLayout {
        val colCount = maxOf(headers.size, rows.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)
        val wrapper = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BACKGROUND
            setPadding(dp(1), dp(1), dp(1), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (addBottomMargin) bottomMargin = dp(8)
            }
        }

        val hScroll = makeHorizontalScroll(ctx).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val table = android.widget.TableLayout(ctx).apply {
            isStretchAllColumns = true
            isShrinkAllColumns = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val colDividerColor = Color.argb(
            120,
            Color.red(pal.outlineVariant),
            Color.green(pal.outlineVariant),
            Color.blue(pal.outlineVariant)
        )

        fun makeRow(cells: List<String>, isHeader: Boolean, rowIdx: Int): android.widget.TableRow {
            val tr = android.widget.TableRow(ctx).apply {
                if (isHeader) {
                    background = GradientDrawable().apply {
                        setColor(pal.surfaceContainerHigh)
                        setStroke(dp(1), pal.outlineVariant)
                        cornerRadii = floatArrayOf(
                            dp(13).toFloat(), dp(13).toFloat(),
                            dp(13).toFloat(), dp(13).toFloat(),
                            0f, 0f, 0f, 0f
                        )
                    }
                } else {
                    val bg = if (rowIdx % 2 == 1) {
                        Color.argb(45, Color.red(pal.surfaceContainerHigh), Color.green(pal.surfaceContainerHigh), Color.blue(pal.surfaceContainerHigh))
                    } else {
                        Color.TRANSPARENT
                    }
                    setBackgroundColor(bg)
                }
                showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
                dividerDrawable = GradientDrawable().apply {
                    setSize(dp(1), 1)
                    setColor(if (isHeader) pal.outlineVariant else colDividerColor)
                }
            }
            for (c in 0 until colCount) {
                val cellRaw = cells.getOrNull(c).orEmpty()
                val cellAlign = alignments.getOrElse(c) { Gravity.START }
                val tv = TextView(ctx).apply {
                    text = formatInlineSpan(cellRaw, pal)
                    textSize = 12.5f
                    gravity = cellAlign or Gravity.CENTER_VERTICAL
                    if (isHeader) {
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(pal.primary)
                    } else {
                        setTextColor(pal.onSurface)
                    }
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    maxWidth = dp(220)
                    setTextIsSelectable(isSelectable)
                    attachLinkHandler(this, isSelectable)
                }
                tr.addView(tv)
            }
            return tr
        }

        table.addView(makeRow(headers, isHeader = true, rowIdx = 0))
        rows.forEachIndexed { idx, r ->
            if (idx > 0) {
                table.addView(View(ctx).apply {
                    setBackgroundColor(pal.outlineVariant)
                    alpha = 0.45f
                    layoutParams = android.widget.TableLayout.LayoutParams(
                        android.widget.TableLayout.LayoutParams.MATCH_PARENT,
                        dp(1)
                    )
                })
            }
            table.addView(makeRow(r, isHeader = false, rowIdx = idx))
        }

        hScroll.addView(table)
        wrapper.addView(hScroll)
        return wrapper
    }

    private fun buildQuoteView(
        ctx: Context,
        quoteText: String,
        pal: ExpressivePalette,
        dp: (Int) -> Int,
        isSelectable: Boolean,
        addBottomMargin: Boolean
    ): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.argb(65, Color.red(pal.surfaceContainerHigh), Color.green(pal.surfaceContainerHigh), Color.blue(pal.surfaceContainerHigh)))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (addBottomMargin) bottomMargin = dp(8)
            }
        }
        row.addView(View(ctx).apply {
            background = GradientDrawable().apply {
                setColor(pal.primary)
                cornerRadius = dp(2).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(3), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                marginEnd = dp(9)
            }
        })
        row.addView(TextView(ctx).apply {
            text = formatTextBlock(quoteText, pal)
            textSize = 13.5f
            setLineSpacing(dp(2).toFloat(), 1.06f)
            setTextColor(pal.onSurfaceVariant)
            setTextIsSelectable(isSelectable)
            attachLinkHandler(this, isSelectable)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        return row
    }

    private fun formatTextBlock(raw: String, pal: ExpressivePalette): SpannableStringBuilder {
        val ssb = SpannableStringBuilder()
        val lines = raw.split("\n")
        for ((idx, line) in lines.withIndex()) {
            if (idx > 0) ssb.append("\n")
            val trimmed = line.trim()
            val hMatch = HEADING_REGEX.matchEntire(trimmed)
            if (hMatch != null) {
                val level = hMatch.groupValues[1].length
                val content = hMatch.groupValues[2].trim()
                val start = ssb.length
                ssb.append(formatInlineSpan(content, pal))
                val end = ssb.length
                val scale = when (level) {
                    1 -> 1.24f
                    2 -> 1.15f
                    3 -> 1.08f
                    else -> 1.03f
                }
                ssb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(RelativeSizeSpan(scale), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(ForegroundColorSpan(pal.primary), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                continue
            }

            val bMatch = BULLET_REGEX.matchEntire(line)
            if (bMatch != null) {
                val indentSpaces = bMatch.groupValues[1].length
                val prefix = if (indentSpaces >= 2) "    ◦ " else "• "
                val bStart = ssb.length
                ssb.append(prefix)
                ssb.setSpan(ForegroundColorSpan(pal.primary), bStart, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.append(formatInlineSpan(bMatch.groupValues[2], pal))
                continue
            }

            ssb.append(formatInlineSpan(line, pal))
        }
        return ssb
    }

    fun formatInlineSpan(line: String, pal: ExpressivePalette): SpannableStringBuilder {
        val ssb = SpannableStringBuilder()
        val n = line.length
        var i = 0
        val codeBg = Color.argb(140, Color.red(pal.bgSurface), Color.green(pal.bgSurface), Color.blue(pal.bgSurface))

        while (i < n) {
            // Inline code `...`
            if (line[i] == '`') {
                val end = line.indexOf('`', i + 1)
                if (end > i + 1) {
                    val code = line.substring(i + 1, end)
                    val s = ssb.length
                    ssb.append("\u2009$code\u2009")
                    val e = ssb.length
                    ssb.setSpan(TypefaceSpan("monospace"), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ssb.setSpan(BackgroundColorSpan(codeBg), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ssb.setSpan(ForegroundColorSpan(pal.primary), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 1
                    continue
                }
            }

            // Markdown image ![alt](url) -> кликабельная метка без торчащего '!'
            if (line[i] == '!' && i + 1 < n && line[i + 1] == '[') {
                val closeBr = line.indexOf(']', i + 2)
                if (closeBr >= i + 2 && closeBr + 1 < n && line[closeBr + 1] == '(') {
                    val closePar = line.indexOf(')', closeBr + 2)
                    if (closePar > closeBr + 2) {
                        val alt = line.substring(i + 2, closeBr).trim().ifEmpty { "Изображение" }
                        val url = line.substring(closeBr + 2, closePar).trim()
                        val s = ssb.length
                        ssb.append("🖼 $alt")
                        val e = ssb.length
                        ssb.setSpan(makeUrlSpan(url, pal), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = closePar + 1
                        continue
                    }
                }
            }

            // Markdown link [label](url)
            if (line[i] == '[') {
                val closeBr = line.indexOf(']', i + 1)
                if (closeBr > i + 1 && closeBr + 1 < n && line[closeBr + 1] == '(') {
                    val closePar = line.indexOf(')', closeBr + 2)
                    if (closePar > closeBr + 2) {
                        val label = line.substring(i + 1, closeBr)
                        val url = line.substring(closeBr + 2, closePar).trim()
                        val s = ssb.length
                        ssb.append(label)
                        val e = ssb.length
                        ssb.setSpan(makeUrlSpan(url, pal), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = closePar + 1
                        continue
                    }
                }
            }

            // Bare URL https://... or http://...
            if ((line.startsWith("https://", i) || line.startsWith("http://", i)) &&
                (i == 0 || line[i - 1].isWhitespace() || line[i - 1] in "([<\"'«")
            ) {
                var end = i
                while (end < n && !line[end].isWhitespace() && line[end] !in ")]>\"'»") {
                    end++
                }
                while (end > i + 8 && line[end - 1] in ".,;:!?") {
                    end--
                }
                if (end > i + 8) {
                    val url = line.substring(i, end)
                    val s = ssb.length
                    ssb.append(url)
                    val e = ssb.length
                    ssb.setSpan(makeUrlSpan(url, pal), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end
                    continue
                }
            }

            // Bold+Italic ***...***
            if (i + 2 < n && line.startsWith("***", i)) {
                val end = line.indexOf("***", i + 3)
                if (end > i + 3) {
                    val inner = formatInlineSpan(line.substring(i + 3, end), pal)
                    val s = ssb.length
                    ssb.append(inner)
                    ssb.setSpan(StyleSpan(Typeface.BOLD_ITALIC), s, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 3
                    continue
                }
            }

            // Bold **...**
            if (i + 1 < n && line.startsWith("**", i)) {
                val end = line.indexOf("**", i + 2)
                if (end > i + 2) {
                    val inner = formatInlineSpan(line.substring(i + 2, end), pal)
                    val s = ssb.length
                    ssb.append(inner)
                    ssb.setSpan(StyleSpan(Typeface.BOLD), s, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 2
                    continue
                }
            }

            // Strikethrough ~~...~~ (и редкий вариант --...-- без пробелов на концах)
            if (i + 1 < n && line.startsWith("~~", i)) {
                val end = line.indexOf("~~", i + 2)
                if (end > i + 2) {
                    val inner = formatInlineSpan(line.substring(i + 2, end), pal)
                    val s = ssb.length
                    ssb.append(inner)
                    ssb.setSpan(StrikethroughSpan(), s, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 2
                    continue
                }
            }
            if (i + 4 < n && (i == 0 || line[i - 1] != '-') && line.startsWith("--", i) && !line[i + 2].isWhitespace() && line[i + 2] != '-') {
                val end = line.indexOf("--", i + 2)
                if (end > i + 2 && !line[end - 1].isWhitespace()) {
                    val inner = formatInlineSpan(line.substring(i + 2, end), pal)
                    val s = ssb.length
                    ssb.append(inner)
                    ssb.setSpan(StrikethroughSpan(), s, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 2
                    continue
                }
            }

            // Italic *...*
            if (line[i] == '*' && i + 1 < n && !line[i + 1].isWhitespace()) {
                val end = line.indexOf('*', i + 1)
                if (end > i + 1 && !line[end - 1].isWhitespace()) {
                    val inner = formatInlineSpan(line.substring(i + 1, end), pal)
                    val s = ssb.length
                    ssb.append(inner)
                    ssb.setSpan(StyleSpan(Typeface.ITALIC), s, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 1
                    continue
                }
            }

            // Italic _..._ (только на границах слов, чтобы не ломать snake_case)
            if (line[i] == '_' && (i == 0 || !line[i - 1].isLetterOrDigit()) && i + 1 < n && !line[i + 1].isWhitespace()) {
                val end = line.indexOf('_', i + 1)
                if (end > i + 1 && !line[end - 1].isWhitespace() && (end + 1 >= n || !line[end + 1].isLetterOrDigit())) {
                    val inner = formatInlineSpan(line.substring(i + 1, end), pal)
                    val s = ssb.length
                    ssb.append(inner)
                    ssb.setSpan(StyleSpan(Typeface.ITALIC), s, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 1
                    continue
                }
            }

            ssb.append(line[i])
            i++
        }
        return ssb
    }
}
