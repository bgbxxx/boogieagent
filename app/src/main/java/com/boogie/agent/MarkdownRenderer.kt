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
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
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
    private val BEGIN_ENV_REGEX = Regex("""^\\begin\{([a-zA-Z*]+)\}""")
    private val CYRILLIC_WORD_REGEX = Regex("""[А-Яа-яЁё]{2,}""")
    private val CYRILLIC_LONG_WORD_REGEX = Regex("""[А-Яа-яЁё]{3,}""")
    private val MATH_OP_REGEX = Regex("""[=<>^_\\+\-*/]""")
    private val LATEX_CMD_REGEX = Regex("""\\[A-Za-z]{2,}""")
    private val BOLD_PROSE_REGEX = Regex("""\*\*[A-Za-zА-Яа-яЁё0-9][^*]*[A-Za-zА-Яа-яЁё0-9]\*\*""")
    private val MD_LINK_REGEX = Regex("""\[[^\]]+\]\(https?://[^)]+\)""")
    private const val HEAVY_CIPHER_SYMBOLS = "|<>\\{}[]§¥"
    private const val ALL_CIPHER_SYMBOLS = "|/\\<>=[]{}()~^`§¥@#%$!+-*_"

    private fun isLikelySymbolicOrCipherLine(line: String): Boolean {
        val t = line.trim()
        if (t.length < 6) return false
        if (t.contains("http://", ignoreCase = true) || t.contains("https://", ignoreCase = true)) return false
        if (t.contains("$$") || t.contains("\\(") || t.contains("\\[") || LATEX_CMD_REGEX.containsMatchIn(t)) return false
        if (BOLD_PROSE_REGEX.containsMatchIn(t) || MD_LINK_REGEX.containsMatchIn(t)) return false
        // Строка целиком обёрнута в инлайн-код (`...`) — рендерим как код
        if (t.startsWith("`") && t.endsWith("`") && t.length >= 3) return false

        var nonWs = 0
        var heavy = 0
        var syms = 0
        var letters = 0
        for (ch in t) {
            if (ch.isWhitespace()) continue
            nonWs++
            if (ch in HEAVY_CIPHER_SYMBOLS) heavy++
            if (ch in ALL_CIPHER_SYMBOLS) syms++
            if (ch.isLetter()) letters++
        }
        if (nonWs < 6) return false
        if (CYRILLIC_LONG_WORD_REGEX.findAll(t).count() >= 3) return false

        val symRatio = syms.toFloat() / nonWs.toFloat()
        if (heavy >= 3 && syms >= 6 && symRatio >= 0.36f) return true
        if (heavy >= 2 && syms >= 5 && symRatio >= 0.45f && letters <= syms) return true
        return false
    }

    private fun isBlockquoteLine(trimmed: String): Boolean {
        if (trimmed == ">") return true
        if (!trimmed.startsWith(">") || trimmed.length < 2) return false
        if (isLikelySymbolicOrCipherLine(trimmed)) return false
        val nxt = trimmed[1]
        return nxt.isWhitespace() || nxt == '>' || nxt.isLetterOrDigit() || nxt in "«\"'(*_~`["
    }

    private fun isValidInlineCodeOpen(line: String, i: Int): Boolean {
        if (i == 0) return true
        val prev = line[i - 1]
        if (prev.isWhitespace()) return true
        if (prev in "([{\"«':=,;/—–*") return true
        if (prev == '-') return i == 1 || line[i - 2].isWhitespace()
        return false
    }

    private fun isValidInlineCodeClose(line: String, end: Int): Boolean {
        val n = line.length
        if (end + 1 >= n) return true
        val nxt = line[end + 1]
        if (nxt.isWhitespace()) return true
        if (nxt in ".,;:!?)]}\"»'—–-*") return true
        if (nxt == '/') return end + 2 < n && line[end + 2] == '`'
        if ((nxt in 'А'..'я') || nxt == 'Ё' || nxt == 'ё') return true
        return false
    }

    private val LATEX_SYMBOLS = mapOf(
        // Греческие строчные
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ",
        "epsilon" to "ε", "varepsilon" to "ε", "zeta" to "ζ", "eta" to "η",
        "theta" to "θ", "vartheta" to "ϑ", "iota" to "ι", "kappa" to "κ",
        "lambda" to "λ", "mu" to "μ", "nu" to "ν", "xi" to "ξ",
        "pi" to "π", "varpi" to "ϖ", "rho" to "ρ", "varrho" to "ϱ",
        "sigma" to "σ", "varsigma" to "ς", "tau" to "τ", "upsilon" to "υ",
        "phi" to "φ", "varphi" to "φ", "chi" to "χ", "psi" to "ψ", "omega" to "ω",
        // Греческие заглавные
        "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ",
        "Xi" to "Ξ", "Pi" to "Π", "Sigma" to "Σ", "Upsilon" to "Υ",
        "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
        // Операторы и отношения
        "cdot" to "·", "times" to "×", "div" to "÷", "pm" to "±", "mp" to "∓",
        "le" to "≤", "leq" to "≤", "leqslant" to "≤",
        "ge" to "≥", "geq" to "≥", "geqslant" to "≥",
        "ne" to "≠", "neq" to "≠", "approx" to "≈", "equiv" to "≡",
        "sim" to "∼", "simeq" to "≃", "cong" to "≅", "propto" to "∝",
        "ll" to "≪", "gg" to "≫",
        // Стрелки и логика
        "implies" to "⇒", "Rightarrow" to "⇒", "Leftarrow" to "⇐",
        "iff" to "⇔", "Leftrightarrow" to "⇔",
        "to" to "→", "rightarrow" to "→", "longrightarrow" to "→",
        "leftarrow" to "←", "longleftarrow" to "←", "leftrightarrow" to "↔",
        "mapsto" to "↦", "uparrow" to "↑", "downarrow" to "↓",
        "forall" to "∀", "exists" to "∃", "nexists" to "∄",
        "neg" to "¬", "lnot" to "¬", "land" to "∧", "lor" to "∨",
        "therefore" to "∴", "because" to "∵",
        // Множества и анализ
        "in" to "∈", "notin" to "∉", "ni" to "∋",
        "subset" to "⊂", "subseteq" to "⊆", "supset" to "⊃", "supseteq" to "⊇",
        "cup" to "∪", "cap" to "∩", "setminus" to "∖",
        "emptyset" to "∅", "varnothing" to "∅",
        "infty" to "∞", "partial" to "∂", "nabla" to "∇",
        "sum" to "∑", "prod" to "∏", "int" to "∫", "iint" to "∬", "oint" to "∮",
        // Геометрия и прочее
        "perp" to "⊥", "parallel" to "∥", "angle" to "∠", "measuredangle" to "∡",
        "triangle" to "△", "square" to "□", "circ" to "°", "degree" to "°",
        "prime" to "′", "ldots" to "…", "cdots" to "⋯", "dots" to "…", "vdots" to "⋮",
        "mid" to " | ", "vert" to "|", "Vert" to "‖", "langle" to "⟨", "rangle" to "⟩",
        "lfloor" to "⌊", "rfloor" to "⌋", "lceil" to "⌈", "rceil" to "⌉",
        "star" to "⋆", "ast" to "∗", "oplus" to "⊕", "otimes" to "⊗",
        "hbar" to "ℏ", "ell" to "ℓ", "Re" to "Re", "Im" to "Im",
        "quad" to "  ", "qquad" to "    ", "enspace" to " ", "thinspace" to " "
    )

    private val LATEX_FUNCTIONS = setOf(
        "sin", "cos", "tan", "cot", "sec", "csc", "tg", "ctg",
        "arcsin", "arccos", "arctan", "arccot", "arctg", "arcctg",
        "sinh", "cosh", "tanh", "coth", "sh", "ch", "th", "cth",
        "log", "ln", "lg", "exp", "lim", "limsup", "liminf",
        "max", "min", "sup", "inf", "det", "dim", "ker", "deg",
        "gcd", "lcm", "mod", "bmod", "pmod", "arg", "Pr", "sgn", "const"
    )

    private val MATHBB_MAP = mapOf(
        'R' to "ℝ", 'N' to "ℕ", 'Z' to "ℤ", 'Q' to "ℚ",
        'C' to "ℂ", 'P' to "ℙ", 'E' to "𝔼", 'H' to "ℍ"
    )

    private sealed class MdBlock {
        data class TextBlock(val text: String) : MdBlock()
        data class CodeBlock(val lang: String, val code: String) : MdBlock()
        data class MathBlock(val latex: String) : MdBlock()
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
        if (raw.contains("```") || raw.contains("$$") || raw.contains("\\[") || raw.contains("\\begin{")) return true
        val lines = raw.lines()
        for (i in lines.indices) {
            val l = lines[i].trim()
            if (isBlockquoteLine(l)) return true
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
                        setLineSpacing(dp(2).toFloat(), 1.08f)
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
                is MdBlock.MathBlock -> {
                    container.addView(buildMathCard(ctx, block.latex, pal, dp, isSelectable, !isLast))
                }
                is MdBlock.TableBlock -> {
                    container.addView(buildTableCard(ctx, block.headers, block.rows, block.alignments, pal, dp, isSelectable, !isLast))
                }
                is MdBlock.QuoteBlock -> {
                    container.addView(buildQuoteView(ctx, block.text, pal, dp, isSelectable, !isLast))
                }
                is MdBlock.DividerBlock -> {
                    container.addView(View(ctx).apply {
                        setBackgroundColor(
                            Color.argb(
                                105,
                                Color.red(pal.onSurfaceVariant),
                                Color.green(pal.onSurfaceVariant),
                                Color.blue(pal.onSurfaceVariant)
                            )
                        )
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            dp(1).coerceAtLeast(1)
                        ).apply {
                            topMargin = dp(6)
                            bottomMargin = dp(10)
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

            // 2. Display math block: $$...$$ or \[...\] or standalone \begin{cases|aligned|...}
            if (trimmed.startsWith("$$")) {
                flushText()
                val afterOpen = trimmed.removePrefix("$$")
                if (afterOpen.contains("$$")) {
                    val inner = afterOpen.substringBefore("$$").trim()
                    if (inner.isNotEmpty()) blocks.add(MdBlock.MathBlock(inner))
                    i++
                } else {
                    val mLines = mutableListOf<String>()
                    if (afterOpen.isNotBlank()) mLines.add(afterOpen)
                    i++
                    while (i < lines.size) {
                        val cur = lines[i]
                        val closeIdx = cur.indexOf("$$")
                        if (closeIdx >= 0) {
                            val before = cur.substring(0, closeIdx)
                            if (before.isNotBlank()) mLines.add(before)
                            i++
                            break
                        }
                        mLines.add(cur)
                        i++
                    }
                    val expr = mLines.joinToString("\n").trim()
                    if (expr.isNotEmpty()) blocks.add(MdBlock.MathBlock(expr))
                }
                continue
            }

            if (trimmed.startsWith("\\[")) {
                flushText()
                val afterOpen = trimmed.removePrefix("\\[")
                if (afterOpen.contains("\\]")) {
                    val inner = afterOpen.substringBefore("\\]").trim()
                    if (inner.isNotEmpty()) blocks.add(MdBlock.MathBlock(inner))
                    i++
                } else {
                    val mLines = mutableListOf<String>()
                    if (afterOpen.isNotBlank()) mLines.add(afterOpen)
                    i++
                    while (i < lines.size) {
                        val cur = lines[i]
                        val closeIdx = cur.indexOf("\\]")
                        if (closeIdx >= 0) {
                            val before = cur.substring(0, closeIdx)
                            if (before.isNotBlank()) mLines.add(before)
                            i++
                            break
                        }
                        mLines.add(cur)
                        i++
                    }
                    val expr = mLines.joinToString("\n").trim()
                    if (expr.isNotEmpty()) blocks.add(MdBlock.MathBlock(expr))
                }
                continue
            }

            val unwrappedDollar = if (trimmed.startsWith("$") && !trimmed.startsWith("$$") && trimmed.endsWith("$") && trimmed.length > 2) {
                trimmed.substring(1, trimmed.length - 1).trim()
            } else {
                trimmed
            }
            val envMatch = BEGIN_ENV_REGEX.find(unwrappedDollar)
            if (envMatch != null) {
                flushText()
                val envName = envMatch.groupValues[1]
                val endTag = "\\end{$envName}"
                if (unwrappedDollar.contains(endTag)) {
                    blocks.add(MdBlock.MathBlock(unwrappedDollar))
                    i++
                } else {
                    val mLines = mutableListOf(trimmed.removePrefix("$"))
                    i++
                    while (i < lines.size) {
                        val cur = lines[i]
                        mLines.add(cur.trimEnd().removeSuffix("$"))
                        i++
                        if (cur.contains(endTag)) break
                    }
                    blocks.add(MdBlock.MathBlock(mLines.joinToString("\n").trim()))
                }
                continue
            }

            // 3. Markdown table (header + separator + rows)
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

            // 4. Blockquote
            if (isBlockquoteLine(trimmed)) {
                flushText()
                val qLines = mutableListOf<String>()
                while (i < lines.size && isBlockquoteLine(lines[i].trim())) {
                    qLines.add(lines[i].trim().removePrefix(">").trimStart())
                    i++
                }
                val qText = qLines.joinToString("\n").trim()
                if (qText.isNotEmpty()) blocks.add(MdBlock.QuoteBlock(qText))
                continue
            }

            // 5. Horizontal rule
            if (HR_REGEX.matches(trimmed)) {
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

    private fun buildMathCard(
        ctx: Context,
        latex: String,
        pal: ExpressivePalette,
        dp: (Int) -> Int,
        isSelectable: Boolean,
        addBottomMargin: Boolean
    ): LinearLayout {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.argb(95, Color.red(pal.bgSurface), Color.green(pal.bgSurface), Color.blue(pal.bgSurface)))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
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
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val formatted = formatMathSpan(latex, pal)
        val isMultiLine = formatted.contains('\n')
        hScroll.addView(TextView(ctx).apply {
            text = formatted
            textSize = 15f
            gravity = if (isMultiLine) Gravity.START else Gravity.CENTER_HORIZONTAL
            setLineSpacing(dp(3).toFloat(), 1.12f)
            setTextColor(pal.onSurface)
            setTextIsSelectable(isSelectable)
            if (isSelectable) {
                highlightColor = Color.argb(110, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        })
        card.addView(hScroll)
        return card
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
            if (isLikelySymbolicOrCipherLine(line)) {
                ssb.append(line)
                continue
            }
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

    private fun findClosingDollar(line: String, from: Int): Int {
        var j = from
        val n = line.length
        while (j < n) {
            val c = line[j]
            if (c == '\\' && j + 1 < n) {
                j += 2
                continue
            }
            if (c == '$') return j
            j++
        }
        return -1
    }

    private fun isLikelyInlineMath(inner: String, line: String, closeIdx: Int): Boolean {
        if (inner.isBlank()) return false
        val hasBackslash = inner.contains('\\')
        if (!hasBackslash) {
            if (inner.first().isWhitespace() || inner.last().isWhitespace()) return false
            if (closeIdx + 1 < line.length && line[closeIdx + 1].isDigit()) return false
            if (inner.first().isDigit() && CYRILLIC_WORD_REGEX.containsMatchIn(inner) && !MATH_OP_REGEX.containsMatchIn(inner)) {
                return false
            }
        }
        return true
    }

    private fun readLatexGroup(src: String, start: Int): Pair<String, Int> {
        val n = src.length
        var p = start
        while (p < n && src[p].isWhitespace()) p++
        if (p >= n) return "" to n
        if (src[p] == '{') {
            var depth = 0
            val contentStart = p + 1
            var j = p
            while (j < n) {
                val c = src[j]
                if (c == '\\' && j + 1 < n) {
                    j += 2
                    continue
                }
                if (c == '{') depth++
                else if (c == '}') {
                    depth--
                    if (depth == 0) {
                        return src.substring(contentStart, j) to (j + 1)
                    }
                }
                j++
            }
            return src.substring(contentStart) to n
        }
        if (src[p] == '\\') {
            var j = p + 1
            if (j < n && src[j].isLetter()) {
                while (j < n && src[j].isLetter()) j++
            } else if (j < n) {
                j++
            }
            return src.substring(p, j) to j
        }
        return src[p].toString() to (p + 1)
    }

    private fun needsFracParens(text: String): Boolean {
        val t = text.trim()
        if (t.length <= 1) return false
        if ((t.startsWith("(") && t.endsWith(")")) || (t.startsWith("[") && t.endsWith("]"))) return false
        for (idx in t.indices) {
            val c = t[idx]
            if (c == '/' || c == '=' || c == ',' || c == ';') return true
            if (idx > 0 && (c == '+' || c == '-' || c == '−' || c == ' ')) return true
        }
        return false
    }

    private fun needsSqrtParens(text: String): Boolean {
        val t = text.trim()
        if (t.length <= 2) return false
        if (t.startsWith("(") && t.endsWith(")")) return false
        return t.any { it == '+' || it == '-' || it == '−' || it == '/' || it == ' ' || it == '·' || it == '×' }
    }

    private fun splitLatexRows(body: String): List<String> {
        val rows = mutableListOf<String>()
        val cur = StringBuilder()
        var depth = 0
        var i = 0
        val n = body.length
        while (i < n) {
            val c = body[i]
            if (c == '{') {
                depth++
                cur.append(c)
                i++
            } else if (c == '}') {
                if (depth > 0) depth--
                cur.append(c)
                i++
            } else if (depth == 0 && c == '\\' && i + 1 < n && body[i + 1] == '\\') {
                rows.add(cur.toString().trim())
                cur.setLength(0)
                i += 2
                // пропускаем опциональный отступ [4pt]
                while (i < n && body[i] == ' ') i++
                if (i < n && body[i] == '[') {
                    val close = body.indexOf(']', i + 1)
                    if (close > i) i = close + 1
                }
            } else {
                cur.append(c)
                i++
            }
        }
        val tail = cur.toString().trim()
        if (tail.isNotEmpty()) rows.add(tail)
        return rows
    }

    fun formatMathSpan(rawLatex: String, pal: ExpressivePalette, depth: Int = 0): SpannableStringBuilder {
        val ssb = SpannableStringBuilder()
        if (depth > 12) {
            ssb.append(rawLatex)
            return ssb
        }
        val src = rawLatex.trim()
        val n = src.length
        var i = 0

        while (i < n) {
            val c = src[i]

            // Экранированные и LaTeX-команды
            if (c == '\\') {
                if (i + 1 >= n) {
                    i++
                    continue
                }
                val next = src[i + 1]
                if (!next.isLetter()) {
                    when (next) {
                        '\\' -> ssb.append('\n')
                        ',', ';', ':', ' ' -> ssb.append(' ')
                        '!' -> {}
                        '{', '}', '%', '$', '_', '&', '#' -> ssb.append(next)
                        '|' -> ssb.append('‖')
                        else -> ssb.append(next)
                    }
                    i += 2
                    continue
                }

                var j = i + 1
                while (j < n && src[j].isLetter()) j++
                val cmd = src.substring(i + 1, j)
                i = j

                when (cmd) {
                    "begin" -> {
                        val (envName, afterName) = readLatexGroup(src, i)
                        val endToken = "\\end{$envName}"
                        val endIdx = src.indexOf(endToken, afterName)
                        if (endIdx >= afterName) {
                            val envBody = src.substring(afterName, endIdx).trim()
                            i = endIdx + endToken.length
                            val rows = splitLatexRows(envBody)
                            when (envName.removeSuffix("*")) {
                                "cases" -> {
                                    rows.forEachIndexed { rIdx, rowText ->
                                        if (rIdx > 0) ssb.append('\n')
                                        val brace = when {
                                            rows.size <= 1 -> "{ "
                                            rIdx == 0 -> "⎧ "
                                            rIdx == rows.lastIndex -> "⎩ "
                                            else -> "⎨ "
                                        }
                                        val bs = ssb.length
                                        ssb.append(brace)
                                        ssb.setSpan(ForegroundColorSpan(pal.primary), bs, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                        ssb.append(formatMathSpan(rowText.replace("&", "  "), pal, depth + 1))
                                    }
                                }
                                "pmatrix", "bmatrix", "vmatrix", "matrix" -> {
                                    val (lBr, rBr) = when (envName.removeSuffix("*")) {
                                        "pmatrix" -> "(" to ")"
                                        "bmatrix" -> "[" to "]"
                                        "vmatrix" -> "|" to "|"
                                        else -> "" to ""
                                    }
                                    rows.forEachIndexed { rIdx, rowText ->
                                        if (rIdx > 0) ssb.append('\n')
                                        if (lBr.isNotEmpty()) ssb.append(lBr)
                                        val cols = rowText.split("&")
                                        cols.forEachIndexed { cIdx, col ->
                                            if (cIdx > 0) ssb.append("   ")
                                            ssb.append(formatMathSpan(col.trim(), pal, depth + 1))
                                        }
                                        if (rBr.isNotEmpty()) ssb.append(rBr)
                                    }
                                }
                                else -> {
                                    rows.forEachIndexed { rIdx, rowText ->
                                        if (rIdx > 0) ssb.append('\n')
                                        ssb.append(formatMathSpan(rowText.replace("&", " "), pal, depth + 1))
                                    }
                                }
                            }
                        }
                    }
                    "end" -> {
                        val (_, afterName) = readLatexGroup(src, i)
                        i = afterName
                    }
                    "frac", "dfrac", "tfrac", "cfrac" -> {
                        val (numRaw, afterNum) = readLatexGroup(src, i)
                        val (denRaw, afterDen) = readLatexGroup(src, afterNum)
                        i = afterDen
                        val numSpan = formatMathSpan(numRaw, pal, depth + 1)
                        val denSpan = formatMathSpan(denRaw, pal, depth + 1)
                        val numParen = needsFracParens(numSpan.toString())
                        val denParen = needsFracParens(denSpan.toString())
                        if (numParen) ssb.append('(')
                        ssb.append(numSpan)
                        if (numParen) ssb.append(')')
                        ssb.append('/')
                        if (denParen) ssb.append('(')
                        ssb.append(denSpan)
                        if (denParen) ssb.append(')')
                    }
                    "sqrt" -> {
                        var p = i
                        while (p < n && src[p].isWhitespace()) p++
                        if (p < n && src[p] == '[') {
                            val close = src.indexOf(']', p + 1)
                            if (close > p) {
                                val deg = src.substring(p + 1, close).trim()
                                if (deg.isNotEmpty()) {
                                    val ds = ssb.length
                                    ssb.append(formatMathSpan(deg, pal, depth + 1))
                                    val de = ssb.length
                                    ssb.setSpan(SuperscriptSpan(), ds, de, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                    ssb.setSpan(RelativeSizeSpan(0.70f), ds, de, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                }
                                p = close + 1
                            }
                        }
                        val (radRaw, afterRad) = readLatexGroup(src, p)
                        i = afterRad
                        val radSpan = formatMathSpan(radRaw, pal, depth + 1)
                        ssb.append('√')
                        val wrap = needsSqrtParens(radSpan.toString())
                        if (wrap) ssb.append('(')
                        ssb.append(radSpan)
                        if (wrap) ssb.append(')')
                    }
                    "vec", "overrightarrow" -> {
                        val (arg, afterArg) = readLatexGroup(src, i)
                        i = afterArg
                        val argSpan = formatMathSpan(arg, pal, depth + 1)
                        val plain = argSpan.toString().trim()
                        if (plain.length == 1) {
                            ssb.append(argSpan)
                            ssb.append('\u20D7')
                        } else {
                            val vs = ssb.length
                            ssb.append("vec(")
                            ssb.setSpan(ForegroundColorSpan(pal.onSurfaceVariant), vs, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            ssb.append(argSpan)
                            val ve = ssb.length
                            ssb.append(')')
                            ssb.setSpan(ForegroundColorSpan(pal.onSurfaceVariant), ve, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                    "overline", "bar" -> {
                        val (arg, afterArg) = readLatexGroup(src, i)
                        i = afterArg
                        val argSpan = formatMathSpan(arg, pal, depth + 1)
                        ssb.append(argSpan)
                        if (argSpan.length == 1) ssb.append('\u0304')
                    }
                    "hat" -> {
                        val (arg, afterArg) = readLatexGroup(src, i)
                        i = afterArg
                        val argSpan = formatMathSpan(arg, pal, depth + 1)
                        ssb.append(argSpan)
                        if (argSpan.length == 1) ssb.append('\u0302')
                    }
                    "text", "textrm", "mathrm", "operatorname", "mbox" -> {
                        val (arg, afterArg) = readLatexGroup(src, i)
                        i = afterArg
                        ssb.append(arg)
                    }
                    "mathbf", "boldsymbol", "bm", "textbf" -> {
                        val (arg, afterArg) = readLatexGroup(src, i)
                        i = afterArg
                        val bs = ssb.length
                        ssb.append(formatMathSpan(arg, pal, depth + 1))
                        ssb.setSpan(StyleSpan(Typeface.BOLD), bs, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    "mathbb" -> {
                        val (arg, afterArg) = readLatexGroup(src, i)
                        i = afterArg
                        for (ch in arg) {
                            ssb.append(MATHBB_MAP[ch] ?: ch.toString())
                        }
                    }
                    "left", "right", "big", "Big", "bigg", "Bigg", "displaystyle", "textstyle", "limits" -> {
                        if (cmd == "left" || cmd == "right") {
                            var p = i
                            while (p < n && src[p].isWhitespace()) p++
                            if (p < n && src[p] == '.') {
                                i = p + 1
                            }
                        }
                    }
                    else -> {
                        val sym = LATEX_SYMBOLS[cmd]
                        if (sym != null) {
                            ssb.append(sym)
                        } else if (cmd in LATEX_FUNCTIONS) {
                            ssb.append(cmd)
                        } else {
                            ssb.append(cmd)
                        }
                    }
                }
                continue
            }

            // Степень ^ и индекс _
            if (c == '^' || c == '_') {
                val isSup = c == '^'
                val (arg, afterArg) = readLatexGroup(src, i + 1)
                i = afterArg
                val cleanArg = arg.trim()
                if (isSup && (cleanArg == "\\circ" || cleanArg == "\\degree" || cleanArg == "°")) {
                    ssb.append('°')
                } else if (cleanArg.isNotEmpty()) {
                    val s = ssb.length
                    ssb.append(formatMathSpan(cleanArg, pal, depth + 1))
                    val e = ssb.length
                    if (e > s) {
                        ssb.setSpan(if (isSup) SuperscriptSpan() else SubscriptSpan(), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(RelativeSizeSpan(0.75f), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                continue
            }

            // Скобки группировки { ... } внутри формулы просто разворачиваем
            if (c == '{') {
                val (arg, afterArg) = readLatexGroup(src, i)
                i = afterArg
                ssb.append(formatMathSpan(arg, pal, depth + 1))
                continue
            }
            if (c == '}') {
                i++
                continue
            }

            // Пробелы внутри формул сжимаем
            if (c.isWhitespace()) {
                if (ssb.isNotEmpty() && ssb.last() != ' ' && ssb.last() != '\n') {
                    ssb.append(' ')
                }
                while (i < n && src[i].isWhitespace()) i++
                continue
            }

            // Латинские переменные курсивом (стандарт математической типографики)
            if (c in 'A'..'Z' || c in 'a'..'z') {
                var j = i + 1
                while (j < n && (src[j] in 'A'..'Z' || src[j] in 'a'..'z')) j++
                val word = src.substring(i, j)
                val s = ssb.length
                ssb.append(word)
                if (word.lowercase() !in LATEX_FUNCTIONS) {
                    ssb.setSpan(StyleSpan(Typeface.ITALIC), s, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                i = j
                continue
            }

            ssb.append(c)
            i++
        }
        return ssb
    }

    fun formatInlineSpan(line: String, pal: ExpressivePalette): SpannableStringBuilder {
        val ssb = SpannableStringBuilder()
        if (isLikelySymbolicOrCipherLine(line)) {
            ssb.append(line)
            return ssb
        }
        val n = line.length
        var i = 0
        val codeBg = Color.argb(140, Color.red(pal.bgSurface), Color.green(pal.bgSurface), Color.blue(pal.bgSurface))

        while (i < n) {
            // Экранированные символы Markdown (\`, \*, \_, \~, \$, \[, \])
            if (line[i] == '\\' && i + 1 < n && line[i + 1] in "`*_~$[]") {
                ssb.append(line[i + 1])
                i += 2
                continue
            }

            // Inline code `...` и ``...`` (с защитой от случайных ` в шифрах и ASCII)
            if (line[i] == '`') {
                var tickEnd = i
                while (tickEnd < n && line[tickEnd] == '`') tickEnd++
                val tickCount = tickEnd - i
                if (tickCount >= 2) {
                    val delim = "`".repeat(tickCount)
                    var searchFrom = tickEnd
                    var found = -1
                    while (searchFrom < n) {
                        val idx = line.indexOf(delim, searchFrom)
                        if (idx < 0) break
                        val after = idx + tickCount
                        val prevOk = idx == 0 || line[idx - 1] != '`'
                        val nextOk = after >= n || line[after] != '`'
                        if (prevOk && nextOk) {
                            found = idx
                            break
                        }
                        searchFrom = idx + 1
                    }
                    if (found > tickEnd) {
                        var code = line.substring(tickEnd, found)
                        if (code.length >= 2 && code.startsWith(" ") && code.endsWith(" ") && code.isNotBlank()) {
                            code = code.substring(1, code.length - 1)
                        }
                        val s = ssb.length
                        ssb.append("\u2009$code\u2009")
                        val e = ssb.length
                        ssb.setSpan(TypefaceSpan("monospace"), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(BackgroundColorSpan(codeBg), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(ForegroundColorSpan(pal.primary), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = found + tickCount
                        continue
                    }
                } else if (isValidInlineCodeOpen(line, i)) {
                    var searchFrom = i + 1
                    var found = -1
                    while (searchFrom < n) {
                        val idx = line.indexOf('`', searchFrom)
                        if (idx < 0) break
                        if (idx > i + 1 && line[idx - 1] != '`' && (idx + 1 >= n || line[idx + 1] != '`')) {
                            if (isValidInlineCodeClose(line, idx)) {
                                found = idx
                                break
                            }
                        }
                        searchFrom = idx + 1
                    }
                    if (found > i + 1) {
                        val code = line.substring(i + 1, found)
                        val s = ssb.length
                        ssb.append("\u2009$code\u2009")
                        val e = ssb.length
                        ssb.setSpan(TypefaceSpan("monospace"), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(BackgroundColorSpan(codeBg), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(ForegroundColorSpan(pal.primary), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = found + 1
                        continue
                    }
                }
                ssb.append(line, i, tickEnd)
                i = tickEnd
                continue
            }

            // Inline LaTeX: $$...$$, \(...\), $...$
            if (i + 1 < n && line[i] == '$' && line[i + 1] == '$') {
                val end = line.indexOf("$$", i + 2)
                if (end > i + 2) {
                    ssb.append(formatMathSpan(line.substring(i + 2, end), pal))
                    i = end + 2
                    continue
                }
            }
            if (i + 1 < n && line[i] == '\\' && line[i + 1] == '(') {
                val end = line.indexOf("\\)", i + 2)
                if (end > i + 2) {
                    ssb.append(formatMathSpan(line.substring(i + 2, end), pal))
                    i = end + 2
                    continue
                }
            }
            if (line[i] == '$' && (i == 0 || line[i - 1] != '\\') && (i + 1 >= n || line[i + 1] != '$')) {
                val end = findClosingDollar(line, i + 1)
                if (end > i + 1) {
                    val inner = line.substring(i + 1, end)
                    if (isLikelyInlineMath(inner, line, end)) {
                        ssb.append(formatMathSpan(inner, pal))
                        i = end + 1
                        continue
                    }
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
            if (i + 4 < n && (i == 0 || line[i - 1].isWhitespace() || line[i - 1] in "([«\"'") && line.startsWith("--", i) && !line[i + 2].isWhitespace() && line[i + 2] != '-') {
                val end = line.indexOf("--", i + 2)
                if (end > i + 2 && !line[end - 1].isWhitespace() && (end + 2 >= n || line[end + 2].isWhitespace() || line[end + 2] in ".,;:!?)]»\"'")) {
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
