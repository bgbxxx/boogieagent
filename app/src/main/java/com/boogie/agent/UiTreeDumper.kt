package com.boogie.agent

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class UiDumpResult(
    val json: String,
    val nodeCount: Int,
    val hasBlindListRows: Boolean,
    val informativeTextCount: Int
)

object UiTreeDumper {

    private val wsRegex = Regex("\\s+")
    private val tabCountRegex = Regex(
        """(?:Посмотреть\s+(\d+)\s+вклад|(\d+)\s+(?:открыт\w*\s+)?вклад|(\d+)\s+open\s+tab|(\d+)\s+tabs?)""",
        RegexOption.IGNORE_CASE
    )
    private val ignoredDiffChrome = setOf(
        "отправить", "прикрепить медиа", "прикрепить", "голосовое сообщение",
        "видеосообщение", "записать видеосообщение", "записать голосовое сообщение", "команды бота", "эмодзи", "стикеры",
        "эмодзи, стикеры и gif", "веб-вкладки", "ии-редактор", "расширенный редактор",
        "ответ для", "отмена ответа", "нажмите для вызова меню", "фотография профиля",
        "назад", "поиск", "ещё", "другие параметры", "дополнительные параметры",
        "перейти вниз", "отложенная отправка", "send", "attach media", "attach", "voice message",
        "video message", "emoji", "back", "search", "more options"
    )

    private data class DumpCandidate(
        val node: AccessibilityNodeInfo,
        val rect: Rect,
        val text: String,
        val desc: String,
        val isClickable: Boolean,
        val isEditable: Boolean,
        val isCheckable: Boolean,
        val isChecked: Boolean,
        val isBlindRow: Boolean,
        val informativePieces: Int
    )

    fun isBrowserPackage(pkg: String): Boolean {
        val low = pkg.lowercase()
        return low.contains("browser") || low.contains("chrome") || low.contains("firefox") ||
            low.contains("opera") || low.contains("edge") || low.contains("yandex") ||
            low.contains("duckduckgo") || low.contains("vivaldi") || low.contains("kiwibrowser") ||
            low.contains("fenix") || low.contains("ucmobile") || low.contains("arc.android")
    }

    fun isMessengerPackage(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p.contains("telegram") || p.contains("exteragram") ||
            p.contains("vkontakte") || p.contains("whatsapp") ||
            p.contains("discord") || p.contains("viber") || p.contains("messenger")
    }

    fun extractNodeSnippet(uiJson: String, nodeId: String): String {
        val idx = uiJson.indexOf("\"i\":\"$nodeId\"")
        if (idx < 0) return ""
        val start = uiJson.lastIndexOf('{', idx).coerceAtLeast(0)
        val end = uiJson.indexOf('}', idx).let { if (it < 0) (idx + 180).coerceAtMost(uiJson.length) else it + 1 }
        return uiJson.substring(start, end)
    }

    fun parseBrowserTabCount(uiJson: String): Int {
        val m = tabCountRegex.find(uiJson) ?: return -1
        for (g in 1..4) {
            val n = m.groupValues.getOrNull(g)?.toIntOrNull()
            if (n != null && n > 0) return n
        }
        return -1
    }

    fun extractAttachedPayload(raw: String): Pair<String, String> {
        val trimmed = raw.trim()
        val lines = trimmed.lines()
        val tsRegex = Regex("^\\[\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\]")
        val tsIndices = lines.indices.filter { tsRegex.containsMatchIn(lines[it].trimStart()) }

        if (tsIndices.size >= 3) {
            val firstIdx = tsIndices.first()
            val lastIdx = tsIndices.last()
            val before = lines.subList(0, firstIdx).joinToString("\n").trim()
            val after = if (lastIdx + 1 < lines.size) lines.subList(lastIdx + 1, lines.size).joinToString("\n").trim() else ""
            val logLines = lines.subList(firstIdx, lastIdx + 1).toMutableList()
            var gluedTail = ""

            if (before.isEmpty() && after.isEmpty() && logLines.isNotEmpty()) {
                val lastLine = logLines.last()
                val mRect = Regex("(miniRect=\\d+,\\d+-\\d+,\\d+)\\s+(.+)$").find(lastLine)
                if (mRect != null) {
                    logLines[logLines.lastIndex] = lastLine.substring(0, mRect.range.first) + mRect.groupValues[1]
                    gluedTail = mRect.groupValues[2].trim()
                } else {
                    val mCmd = Regex("\\s+((?:скинь|отправь|перешли|напиши|пошли)\\s+.{2,140})$", RegexOption.IGNORE_CASE).find(lastLine)
                    if (mCmd != null) {
                        logLines[logLines.lastIndex] = lastLine.substring(0, mCmd.range.first).trimEnd()
                        gluedTail = mCmd.groupValues[1].trim()
                    }
                }
            }

            val cmd = listOf(before, after, gluedTail).filter { it.isNotEmpty() }.joinToString(" ").trim()
            if (cmd.isNotEmpty()) {
                return Pair(cmd, logLines.joinToString("\n").trim())
            }
        }

        if (trimmed.length > 700 && lines.size >= 4) {
            val firstLine = lines.first().trim()
            val lastLine = lines.last().trim()
            val cmdHint = Regex("(?:скинь|отправ|перешл|напиш|пошл|встав)", RegexOption.IGNORE_CASE)
            if (lastLine.length in 5..140 && cmdHint.containsMatchIn(lastLine)) {
                val body = lines.dropLast(1).joinToString("\n").trim()
                if (body.length > 450) return Pair(lastLine, body)
            }
            if (firstLine.length in 5..140 && cmdHint.containsMatchIn(firstLine)) {
                val body = lines.drop(1).joinToString("\n").trim()
                if (body.length > 450) return Pair(firstLine, body)
            }
        }
        return Pair(trimmed, "")
    }

    fun extractScreenTextItems(root: AccessibilityNodeInfo?): List<Pair<String, Int>> {
        if (root == null) return emptyList()
        val items = mutableListOf<Pair<String, Int>>()
        val seen = HashSet<String>()
        val tempRect = Rect()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 26 || !n.isVisibleToUser) return
            val cls = n.className?.toString() ?: ""
            if (n.isEditable || cls.contains("EditText")) return
            val rawText = n.text?.toString()?.trim() ?: ""
            val rawDesc = n.contentDescription?.toString()?.trim() ?: ""
            val candidate = when {
                rawText.isNotEmpty() -> rawText
                rawDesc.length >= 2 && rawDesc.lowercase() !in ignoredDiffChrome -> rawDesc
                else -> ""
            }
            val lowCand = candidate.lowercase()
            if (candidate.isNotEmpty() && lowCand !in ignoredDiffChrome && lowCand != "null" &&
                !lowCand.startsWith("отправить от имени") && !lowCand.startsWith("send as")
            ) {
                val normFull = candidate.replace("\n", " ").replace(wsRegex, " ").trim()
                val norm = if (normFull.length > 220) normFull.take(155) + " … " + normFull.takeLast(60) else normFull
                if (norm.isNotEmpty()) {
                    n.getBoundsInScreen(tempRect)
                    if (tempRect.width() > 0 && tempRect.height() > 0 && seen.add(norm)) {
                        items.add(Pair(norm, tempRect.bottom))
                    }
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return items
    }

    fun isCurrentChatGroup(root: AccessibilityNodeInfo?): Boolean {
        val winRect = Rect().also { root?.getBoundsInScreen(it) }
        val headerMaxY = if (!winRect.isEmpty) {
            winRect.top + maxOf((winRect.height() * 0.22f).toInt(), 220)
        } else Int.MAX_VALUE
        val items = extractScreenTextItems(root)
        return items.any { (txt, bottom) ->
            if (bottom > headerMaxY || txt.length > 90) return@any false
            val low = txt.lowercase()
            low.contains("участник") || low.contains("подписчик") ||
                low.contains("members") || low.contains("subscribers") ||
                low.contains("печатают") || low.contains("записывают") || low.contains("отправляют") ||
                (low.contains("и ещё ") && (low.contains("печата") || low.contains("записыва") || low.contains("отправля")))
        }
    }

    fun findAllEditables(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null || !node.isVisibleToUser) return
        if (node.isEditable) out.add(node)
        for (i in 0 until node.childCount) {
            findAllEditables(node.getChild(i), out)
        }
    }

    fun findEditableChild(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val found = findEditableChild(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    fun findEditableNode(node: AccessibilityNodeInfo?, x: Int, y: Int): AccessibilityNodeInfo? {
        if (node == null) return null
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (node.isEditable && rect.contains(x, y)) return node
        for (i in 0 until node.childCount) {
            val found = findEditableNode(node.getChild(i), x, y)
            if (found != null) return found
        }
        return null
    }

    fun extractChatHeaderTitle(root: AccessibilityNodeInfo?): String {
        if (root == null) return ""
        val candidates = mutableListOf<Pair<Int, String>>()
        fun scanHeader(n: AccessibilityNodeInfo?) {
            if (n == null || !n.isVisibleToUser) return
            val t = n.text?.toString()?.trim() ?: ""
            if (t.length in 2..45) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.top in 50..240 && r.left in 100..800) {
                    val low = t.lowercase()
                    val isStatus = low == "в сети" || low.startsWith("был") || low.contains("печатает") ||
                        low.contains("записывает") || low.contains("участник") || low.contains("подписчик") ||
                        low == "telegram" || low == "exteragram"
                    if (!isStatus) {
                        candidates.add(Pair(r.top, t))
                    }
                }
            }
            for (i in 0 until n.childCount) scanHeader(n.getChild(i))
        }
        scanHeader(root)
        return candidates.minByOrNull { it.first }?.second ?: ""
    }

    fun findSendButtonNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val rootRect = Rect().also { node.getBoundsInScreen(it) }
        val minRightX = if (rootRect.width() > 0) rootRect.left + (rootRect.width() * 0.45f).toInt() else 0
        val candidates = mutableListOf<Triple<Int, Int, AccessibilityNodeInfo>>()

        fun scan(n: AccessibilityNodeInfo?) {
            if (n == null || !n.isVisibleToUser) return
            val desc = (n.contentDescription?.toString() ?: "").lowercase().trim()
            val txt = (n.text?.toString() ?: "").lowercase().trim()
            val id = (n.viewIdResourceName ?: "").lowercase()

            val isSendAs = desc.contains("от имени") || desc.contains("от лица") || desc.contains("send as") ||
                txt.contains("от имени") || txt.contains("send as") || id.contains("send_as") || id.contains("sendas")
            val isExcluded = isSendAs ||
                desc.contains("эмодзи") || desc.contains("emoji") || desc.contains("стикер") ||
                desc.contains("sticker") || desc.contains("клавиатур") || desc.contains("прикреп") ||
                desc.contains("attach") || desc.contains("команд") || desc.contains("голосов") ||
                desc.contains("видеосообщ")

            val isExact = desc == "отправить" || desc == "send" || txt == "отправить" || txt == "send"
            val isSend = isExact || desc.contains("отправ") || desc.contains("send") || desc.contains("submit") ||
                txt == "submit" || id.contains("send") || id.contains("submit")

            if (isSend && !isExcluded) {
                val rect = Rect()
                n.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0 && rect.centerX() >= minRightX) {
                    val priority = if (isExact) 2 else 1
                    candidates.add(Triple(priority, rect.right, n))
                }
            }
            for (i in 0 until n.childCount) {
                scan(n.getChild(i))
            }
        }

        scan(node)
        return candidates
            .sortedWith(compareByDescending<Triple<Int, Int, AccessibilityNodeInfo>> { it.first }.thenByDescending { it.second })
            .firstOrNull()?.third
    }

    fun findContentRectsUnder(
        root: AccessibilityNodeInfo?,
        targetRect: Rect,
        screenW: Int,
        screenH: Int
    ): List<Rect> {
        if (root == null) return emptyList()
        return try {
            val screenArea = (screenW.toLong() * screenH.toLong()).coerceAtLeast(1L)
            val hits = ArrayList<Rect>()
            var totalNodes = 0
            val tmp = Rect()
            fun walk(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || totalNodes >= 280 || depth > 26 || hits.size >= 24) return
                totalNodes++
                val ok = try { node.getBoundsInScreen(tmp); !tmp.isEmpty && tmp.width() > 6 && tmp.height() > 6 } catch (_: Exception) { false }
                if (ok && Rect.intersects(tmp, targetRect)) {
                    val area = tmp.width().toLong() * tmp.height().toLong()
                    val hasLabel = !node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank()
                    val isInter = node.isClickable || node.isLongClickable || node.isEditable || node.isCheckable
                    val cc = node.childCount
                    if ((hasLabel && cc <= 2 && area < screenArea * 8L / 100L) ||
                        (isInter && cc <= 2 && area < screenArea * 6L / 100L)
                    ) {
                        val cl = Rect(
                            maxOf(tmp.left, targetRect.left),
                            maxOf(tmp.top, targetRect.top),
                            minOf(tmp.right, targetRect.right),
                            minOf(tmp.bottom, targetRect.bottom)
                        )
                        if (cl.width() > 8 && cl.height() > 8) hits.add(cl)
                    }
                }
                val cnt = node.childCount
                for (i in 0 until cnt) {
                    if (totalNodes >= 280 || hits.size >= 24) break
                    walk(node.getChild(i), depth + 1)
                }
            }
            walk(root, 0)
            hits
        } catch (_: Exception) { emptyList() }
    }

    fun dumpScreenUi(
        root: AccessibilityNodeInfo?,
        goal: String,
        hasCompletedWaitReply: Boolean,
        realSw: Int,
        realSh: Int,
        nodeMap: ConcurrentHashMap<String, AccessibilityNodeInfo>
    ): UiDumpResult {
        nodeMap.clear()
        if (root == null) return UiDumpResult("[]", 0, hasBlindListRows = false, informativeTextCount = 0)

        var hasBlindListRows = false
        var informativeTextCount = 0
        val winRect = Rect().also { root.getBoundsInScreen(it) }
        val pkgL = (root.packageName?.toString() ?: "").lowercase()
        val goalL = goal.lowercase()
        val stayInChat = goalL.contains("не выходи") || goalL.contains("останься") ||
            goalL.contains("оставайся") || goalL.contains("не сворачивай") ||
            goalL.contains("пока не остановлю") || goalL.contains("пока я тебя не остановлю")
        val hideOldChatText = !stayInChat && !hasCompletedWaitReply &&
            (pkgL.contains("telegram") || pkgL.contains("exteragram") || pkgL.contains("vkontakte")) &&
            (goalL.contains("жди от") || goalL.contains("жди ответ") ||
                goalL.contains("дождись") || goalL.contains("как ответит") || goalL.contains("когда ответит"))

        val screenBounds = Rect(0, 0, realSw.coerceAtLeast(1080), realSh.coerceAtLeast(1920))
        val priorityCandidates = mutableListOf<DumpCandidate>()
        val textCandidates = mutableListOf<DumpCandidate>()
        collectDumpCandidates(root, priorityCandidates, textCandidates, 0, hideOldChatText, screenBounds)

        val minInputTop = if (winRect.height() > 0) winRect.top + (winRect.height() * 0.55f).toInt() else 1200
        val hasBottomChatInput = priorityCandidates.any { it.isEditable && it.rect.top > minInputTop }

        val combined = ArrayList<DumpCandidate>(priorityCandidates.size + textCandidates.size)
        for (cand in priorityCandidates) {
            if (cand.isBlindRow && hasBottomChatInput) continue
            combined.add(cand)
        }
        for (cand in textCandidates) {
            combined.add(cand)
        }

        // Пространственная дедупликация: убираем дубли с тем же текстом/описанием рядом (<=22px)
        val deduped = ArrayList<DumpCandidate>(combined.size)
        for (cand in combined) {
            val cx = cand.rect.centerX()
            val cy = cand.rect.centerY()
            val cKey = (cand.text.lowercase() + "|" + cand.desc.lowercase())
            val dupIdx = deduped.indexOfFirst { ex ->
                val dx = abs(ex.rect.centerX() - cx)
                val dy = abs(ex.rect.centerY() - cy)
                if (cand.text.isEmpty() && cand.desc.isEmpty()) {
                    ex.text.isEmpty() && ex.desc.isEmpty() && ex.isBlindRow == cand.isBlindRow &&
                        ex.isEditable == cand.isEditable && ex.isCheckable == cand.isCheckable &&
                        dx <= 16 && dy <= 16
                } else {
                    (ex.text.lowercase() + "|" + ex.desc.lowercase()) == cKey &&
                        ex.isEditable == cand.isEditable && ex.isCheckable == cand.isCheckable &&
                        dx <= 22 && dy <= 22
                }
            }
            if (dupIdx >= 0) {
                val ex = deduped[dupIdx]
                val candScore = (if (cand.isEditable) 8 else 0) + (if (cand.isCheckable) 4 else 0) + (if (cand.isClickable) 2 else 0)
                val exScore = (if (ex.isEditable) 8 else 0) + (if (ex.isCheckable) 4 else 0) + (if (ex.isClickable) 2 else 0)
                val candArea = cand.rect.width().toLong() * cand.rect.height().toLong()
                val exArea = ex.rect.width().toLong() * ex.rect.height().toLong()
                if (candScore > exScore || (candScore == exScore && candArea < exArea)) {
                    deduped[dupIdx] = cand
                }
            } else {
                deduped.add(cand)
            }
        }

        val selected = deduped.take(65).sortedWith(
            compareBy<DumpCandidate> { it.rect.centerY() / 24 }.thenBy { it.rect.centerX() }
        )

        val elements = JSONArray()
        for (cand in selected) {
            if (cand.informativePieces > 0 && !cand.isEditable) {
                informativeTextCount += cand.informativePieces
            }
            if (cand.isBlindRow) hasBlindListRows = true
            val id = "n${elements.length() + 1}"
            nodeMap[id] = cand.node

            val obj = JSONObject().apply {
                put("i", id)
                if (cand.text.isNotEmpty()) put("t", cand.text)
                if (cand.desc.isNotEmpty()) put("d", cand.desc) else if (cand.isBlindRow) put("d", "list_row")
                if (cand.isClickable || cand.isBlindRow) put("c", 1)
                if (cand.isEditable) put("e", 1)
                if (cand.isCheckable) put("k", cand.isChecked)
                put("x", cand.rect.centerX())
                put("y", cand.rect.centerY())
            }
            elements.put(obj)
        }
        return UiDumpResult(elements.toString(), elements.length(), hasBlindListRows, informativeTextCount)
    }

    private fun compactUiStr(raw: String?, maxLen: Int): String {
        if (raw.isNullOrBlank()) return ""
        val norm = raw.replace('\n', ' ').replace('\r', ' ').replace(wsRegex, " ").trim()
        if (norm.length <= maxLen) return norm
        val head = (maxLen * 0.72f).toInt().coerceAtLeast(16)
        val tail = (maxLen - head - 1).coerceAtLeast(8)
        return norm.take(head).trimEnd() + "…" + norm.takeLast(tail).trimStart()
    }

    private fun mergeRedundantTextAndDesc(rawText: String, rawDesc: String, isEditable: Boolean): Pair<String, String> {
        val t = compactUiStr(rawText, 95)
        val d = compactUiStr(rawDesc, 64)
        if (t.isEmpty() || d.isEmpty()) return Pair(t, d)
        val tl = t.lowercase()
        val dl = d.lowercase()
        if (tl == dl || tl.contains(dl)) return Pair(t, "")
        if (!isEditable && dl.contains(tl) && d.length <= 95) return Pair(d, "")
        return Pair(t, d)
    }

    private fun tryMergeAtomicClickableCard(
        node: AccessibilityNodeInfo,
        rect: Rect,
        screenBounds: Rect
    ): Pair<String, Int>? {
        if (!node.isClickable || node.isEditable || node.isCheckable || node.childCount == 0) return null
        val sw = screenBounds.width().coerceAtLeast(1)
        val sh = screenBounds.height().coerceAtLeast(1)
        if (rect.height() > (sh * 0.28f).toInt()) return null
        if (rect.width().toLong() * rect.height().toLong() > sw.toLong() * sh.toLong() * 35L / 100L) return null

        val parts = LinkedHashSet<String>()
        var visited = 0
        var hasSeparateInteractive = false

        fun walk(cur: AccessibilityNodeInfo?, d: Int) {
            if (cur == null || hasSeparateInteractive || d > 5) return
            if (++visited > 16) {
                hasSeparateInteractive = true
                return
            }
            if (!cur.isVisibleToUser) return
            if (cur !== node && (cur.isClickable || cur.isEditable || cur.isCheckable)) {
                hasSeparateInteractive = true
                return
            }
            val t = compactUiStr(cur.text?.toString(), 70)
            val desc = compactUiStr(cur.contentDescription?.toString(), 55)
            val best = when {
                t.isNotEmpty() && desc.isNotEmpty() -> if (desc.lowercase().contains(t.lowercase())) desc else t
                t.isNotEmpty() -> t
                else -> desc
            }
            if (best.isNotEmpty()) {
                val bl = best.lowercase()
                if (parts.none { it.lowercase() == bl || it.lowercase().contains(bl) }) {
                    parts.add(best)
                }
            }
            for (i in 0 until cur.childCount) {
                walk(cur.getChild(i), d + 1)
                if (hasSeparateInteractive) return
            }
        }

        walk(node, 0)
        if (hasSeparateInteractive || parts.isEmpty()) return null
        val merged = compactUiStr(parts.joinToString(" · "), 95)
        val pieces = parts.count { it.length >= 2 }.coerceAtLeast(if (merged.length >= 2) 1 else 0)
        return Pair(merged, pieces)
    }

    private fun collectDumpCandidates(
        node: AccessibilityNodeInfo?,
        priorityOut: MutableList<DumpCandidate>,
        textOut: MutableList<DumpCandidate>,
        depth: Int,
        hideOldChatText: Boolean,
        screenBounds: Rect
    ) {
        if (node == null || depth > 26 || !node.isVisibleToUser) return
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() < 6 || rect.height() < 6 || !Rect.intersects(rect, screenBounds)) return

        val mergedCard = tryMergeAtomicClickableCard(node, rect, screenBounds)
        if (mergedCard != null) {
            if (priorityOut.size < 55) {
                priorityOut.add(
                    DumpCandidate(
                        node = node,
                        rect = rect,
                        text = mergedCard.first,
                        desc = "",
                        isClickable = true,
                        isEditable = false,
                        isCheckable = false,
                        isChecked = false,
                        isBlindRow = false,
                        informativePieces = mergedCard.second
                    )
                )
            }
            return
        }

        val rawText = node.text?.toString()?.trim() ?: ""
        val rawDesc = node.contentDescription?.toString()?.trim() ?: ""
        val (text, desc) = mergeRedundantTextAndDesc(rawText, rawDesc, node.isEditable)
        val hasLabel = text.isNotEmpty() || desc.isNotEmpty()
        val selfInteractive = node.isClickable || node.isEditable || node.isCheckable
        val inheritedClick = hasLabel && node.parent?.isClickable == true
        val isClickable = node.isClickable || inheritedClick
        val isInteractive = selfInteractive || inheritedClick

        val isBlindListRow = !selfInteractive && !hasLabel &&
            node.childCount == 0 && rect.width() > 500 && rect.height() in 105..480 && rect.top in 270..1300

        val isEmptyWrapperContainer = node.isClickable && !node.isEditable && !node.isCheckable &&
            !hasLabel && node.childCount > 0 && !(rect.width() <= 180 && rect.height() <= 180 && node.childCount <= 2)
        val isOversizedEmptyClickable = node.isClickable && !node.isEditable && !node.isCheckable &&
            !hasLabel && !isBlindListRow && (rect.width() > 260 || rect.height() > 260)

        if ((isInteractive || hasLabel || isBlindListRow) && !isEmptyWrapperContainer && !isOversizedEmptyClickable) {
            val cand = DumpCandidate(
                node = node,
                rect = rect,
                text = text,
                desc = desc,
                isClickable = isClickable,
                isEditable = node.isEditable,
                isCheckable = node.isCheckable,
                isChecked = node.isChecked,
                isBlindRow = isBlindListRow,
                informativePieces = if (text.length >= 2 && !node.isEditable) 1 else 0
            )
            if (isBlindListRow || isInteractive || desc.isNotEmpty() || rect.top < 260) {
                if (priorityOut.size < 55) priorityOut.add(cand)
            } else if (!hideOldChatText) {
                if (textOut.size < 45) textOut.add(cand)
            }
        }
        for (i in 0 until node.childCount) {
            collectDumpCandidates(node.getChild(i), priorityOut, textOut, depth + 1, hideOldChatText, screenBounds)
        }
    }
}
