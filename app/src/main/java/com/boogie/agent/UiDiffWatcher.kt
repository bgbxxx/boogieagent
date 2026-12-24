package com.boogie.agent

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs

class UiDiffWatcher(
    private val ownPackageName: String,
    private val getActiveRoot: () -> AccessibilityNodeInfo?
) {
    private val diffLock = Any()
    private var diffWatchJob: Job? = null

    @Volatile var isActive: Boolean = false
        private set
    @Volatile private var diffSampleQueued: Boolean = false
    private var diffWatchStartMs: Long = 0L
    @Volatile private var lastDiffSampleMs: Long = 0L
    private var lastObservedTexts: List<Pair<String, Int>> = emptyList()
    private val uiDiffTimeline = mutableListOf<String>()
    private var lastDiffPkg: String = ""
    private val seenIncomingKeys = LinkedHashSet<String>()

    @Volatile var lastIncomingMessageMs: Long = 0L
        private set
    @Volatile var incomingMessageSignal: CompletableDeferred<Unit>? = null

    private val noisyTimeRangeRegex = Regex("\\b\\d{1,2}:\\d{2}\\s*/\\s*\\d{1,2}:\\d{2}\\b")
    private val msgTsRegex = Regex(
        "(?:получено в|received at)[\\u200d\\s]*(\\d{1,2}):(\\d{2})(?::(\\d{2}))?(?:\\s*([ap]m))?",
        RegexOption.IGNORE_CASE
    )
    private val normDlRuRegex = Regex(
        "загружено\\s+[\\d.,]+\\s*(?:kb|mb|gb|кб|мб|гб)?\\s*из\\s+[\\d.,]+\\s*(?:kb|mb|gb|кб|мб|гб)?,?",
        RegexOption.IGNORE_CASE
    )
    private val normDlEnRegex = Regex(
        "downloaded\\s+[\\d.,]+\\s*(?:kb|mb|gb)?\\s*of\\s+[\\d.,]+\\s*(?:kb|mb|gb)?,?",
        RegexOption.IGNORE_CASE
    )
    private val normReceivedAtRegex = Regex(
        "((?:получено в|received at)[\\u200d\\s]*\\d{1,2}:\\d{2}(?::\\d{2})?(?:\\s*[ap]m)?).*$",
        RegexOption.IGNORE_CASE
    )
    private val normReactionsRegex = Regex("реакции:.*$", RegexOption.IGNORE_CASE)
    private val normWsRegex = Regex("\\s+")
    private val lastSeenTimeRegex = Regex("\\bв\\s+\\d{1,2}:\\d{2}\\b")

    fun normalizeMessageCore(text: String): String {
        return text.lowercase()
            .replace(normDlRuRegex, "")
            .replace(normDlEnRegex, "")
            .replace(normReceivedAtRegex, "$1")
            .replace(normReactionsRegex, "")
            .replace(",", " ")
            .replace(normWsRegex, " ")
            .trim()
    }

    private fun isNoisyDiffText(text: String): Boolean {
        val low = text.lowercase().trim()
        if (low.isEmpty()) return true
        if (low == "в сети" || low == "online" || low == "печатает" || low == "typing") return true
        if (low.endsWith(" печатает") || low.endsWith(" печатают") || low.endsWith(" в сети")) return true
        if (low.contains("записывает голосовое") || low.contains("записывает видео") ||
            low.contains("отправляет видео") || low.contains("отправляет фото") ||
            low.contains("выбирает стикер")
        ) return true
        if (low.contains("участник") && low.contains("в сети")) return true
        if (low.contains("загружено ") && low.contains(" из ")) return true
        if (noisyTimeRangeRegex.containsMatchIn(low)) return true
        if (low.contains("мин.") && low.contains("сек.") && low.contains(" из ")) return true
        val isLastSeen = low.length <= 56 && (low.contains("был(а) ") || low.contains("last seen") ||
            ((low.startsWith("был ") || low.startsWith("была ")) &&
                (low.contains("в сети") || low.contains("недавно") || low.contains("только что") ||
                    low.contains("давно") || low.contains("назад") || lastSeenTimeRegex.containsMatchIn(low))))
        if (isLastSeen) return true
        if (low == "отложенная отправка" || low == "соединение..." || low == "обновление..." ||
            low == "подключение..." || low.endsWith(" соединение...") || low.endsWith(" обновление...")
        ) return true
        return false
    }

    private fun isMessageTimestampStale(text: String): Boolean {
        val m = msgTsRegex.find(text) ?: return false
        var h = m.groupValues[1].toIntOrNull() ?: return false
        val min = m.groupValues[2].toIntOrNull() ?: return false
        val sec = m.groupValues[3].toIntOrNull() ?: 0
        val ampm = m.groupValues[4].lowercase()
        if (ampm == "pm" && h in 1..11) h += 12
        else if (ampm == "am" && h == 12) h = 0
        if (h !in 0..23 || min !in 0..59 || sec !in 0..59) return false

        val cal = Calendar.getInstance()
        val nowSec = cal.get(Calendar.HOUR_OF_DAY) * 3600 +
            cal.get(Calendar.MINUTE) * 60 +
            cal.get(Calendar.SECOND)
        val msgSec = h * 3600 + min * 60 + sec
        var diff = abs(nowSec - msgSec)
        if (diff > 43200) diff = 86400 - diff
        return diff > 150
    }

    private fun isIncomingChatMessage(text: String): Boolean {
        val low = text.lowercase()
        if (low.contains("отправлено в") || low.contains("sent at") || low.endsWith("отправка")) return false
        if (low.contains("загружено ") && low.contains(" из ")) return false
        if (!(low.contains("получено в") || low.contains("received at"))) return false
        return !isMessageTimestampStale(text)
    }

    fun isPeerTypingOnScreen(): Boolean {
        val items = UiTreeDumper.extractScreenTextItems(getActiveRoot())
        return items.any { (txt, _) ->
            val low = txt.lowercase()
            low == "печатает" || low.endsWith(" печатает") || low.contains("печатает...") ||
                low == "typing" || low.endsWith(" typing") || low.contains("записывает")
        }
    }

    private fun rememberIncomingKey(core: String): Boolean {
        if (core.isEmpty() || !seenIncomingKeys.add(core)) return false
        while (seenIncomingKeys.size > 300) {
            val it = seenIncomingKeys.iterator()
            if (it.hasNext()) { it.next(); it.remove() } else break
        }
        return true
    }

    private fun seedSeenIncoming(items: List<Pair<String, Int>>) {
        for ((txt, _) in items) {
            if (isIncomingChatMessage(txt)) {
                rememberIncomingKey(normalizeMessageCore(txt))
            }
        }
    }

    fun refreshBaselineNow() {
        val root = getActiveRoot()
        val pkg = root?.packageName?.toString() ?: ""
        if (pkg.isNotEmpty() && pkg != ownPackageName && !RomAdapter.isLauncherPackage(pkg) && !pkg.contains("systemui")) {
            val items = UiTreeDumper.extractScreenTextItems(root)
            synchronized(diffLock) {
                lastDiffPkg = pkg
                lastObservedTexts = items
                seedSeenIncoming(items)
            }
        }
    }

    fun start(scope: CoroutineScope, reset: Boolean) {
        val root = getActiveRoot()
        val pkg = root?.packageName?.toString() ?: ""
        val validPkg = pkg.isNotEmpty() && pkg != ownPackageName && !RomAdapter.isLauncherPackage(pkg) && !pkg.contains("systemui")
        val initialItems = if (validPkg) UiTreeDumper.extractScreenTextItems(root) else emptyList()
        var baselineSize = 0
        var loggedPkg = ""
        synchronized(diffLock) {
            if (reset) {
                uiDiffTimeline.clear()
                diffWatchStartMs = SystemClock.elapsedRealtime()
            } else if (diffWatchStartMs == 0L) {
                diffWatchStartMs = SystemClock.elapsedRealtime()
            }
            if (validPkg) {
                lastDiffPkg = pkg
                lastObservedTexts = initialItems
                seedSeenIncoming(initialItems)
            } else {
                lastObservedTexts = emptyList()
            }
            baselineSize = lastObservedTexts.size
            loggedPkg = lastDiffPkg
        }
        lastDiffSampleMs = 0L
        diffSampleQueued = false
        isActive = true
        diffWatchJob?.cancel()
        diffWatchJob = scope.launch {
            while (isActive && this@UiDiffWatcher.isActive) {
                delay(240L)
                sampleIfNeeded()
            }
        }
        AgentState.addDetailedOnly("[DIFF] Старт наблюдения (reset=$reset, baseline=$baselineSize, pkg=$loggedPkg)")
    }

    fun stop(clearLog: Boolean = false) {
        isActive = false
        diffSampleQueued = false
        diffWatchJob?.cancel()
        diffWatchJob = null
        incomingMessageSignal?.complete(Unit)
        incomingMessageSignal = null
        if (clearLog) {
            synchronized(diffLock) {
                uiDiffTimeline.clear()
                seenIncomingKeys.clear()
                diffWatchStartMs = 0L
                lastObservedTexts = emptyList()
                lastDiffPkg = ""
                lastIncomingMessageMs = 0L
            }
        }
    }

    fun onWindowContentChanged(scope: CoroutineScope, nowElapsedMs: Long) {
        if (!isActive || (nowElapsedMs - lastDiffSampleMs) < 180L || diffSampleQueued) return
        diffSampleQueued = true
        scope.launch {
            try {
                sampleIfNeeded()
            } finally {
                diffSampleQueued = false
            }
        }
    }

    fun wakeWaitingSignal() {
        incomingMessageSignal?.complete(Unit)
    }

    fun sampleIfNeeded(force: Boolean = false) {
        if (!isActive) return
        if (AgentState.status.value == Status.PAUSED) return
        val now = SystemClock.elapsedRealtime()
        if (!force && (now - lastDiffSampleMs) < 160L) return
        lastDiffSampleMs = now

        val root = getActiveRoot() ?: return
        val pkg = root.packageName?.toString() ?: ""
        if (pkg.isEmpty() || pkg == ownPackageName || pkg.contains("systemui") || RomAdapter.isLauncherPackage(pkg)) return

        val curItems = UiTreeDumper.extractScreenTextItems(root)
        if (curItems.isEmpty()) return
        val winRect = Rect().also { root.getBoundsInScreen(it) }

        var gotIncomingMsg = false
        val newEntries = mutableListOf<String>()

        synchronized(diffLock) {
            if (lastDiffPkg.isNotEmpty() && pkg != lastDiffPkg) {
                lastDiffPkg = pkg
                uiDiffTimeline.clear()
                diffWatchStartMs = now
                lastObservedTexts = curItems
                seedSeenIncoming(curItems)
                return
            }
            lastDiffPkg = pkg

            val prevSet = lastObservedTexts.map { it.first }.toHashSet()
            val curSet = curItems.map { it.first }.toHashSet()
            val added = curItems.filter { it.first !in prevSet }
            val removed = lastObservedTexts.filter { it.first !in curSet }
            val keptCount = curItems.count { it.first in prevSet }

            if (added.size >= 14 && keptCount < 2) {
                lastObservedTexts = curItems
                seedSeenIncoming(curItems)
                return
            }

            if (added.isNotEmpty()) {
                val topScrollEdge = winRect.top + (winRect.height() * 0.25f).toInt()
                val dt = String.format(Locale.US, "%.1f", (now - diffWatchStartMs) / 1000.0)
                val usedRemoved = HashSet<Int>()

                for ((newTxt, newBottom) in added) {
                    if (isNoisyDiffText(newTxt)) continue

                    var matchedIdx = -1
                    var bestDist = 260
                    for (i in removed.indices) {
                        if (i in usedRemoved) continue
                        val (_, oldBottom) = removed[i]
                        if (oldBottom < topScrollEdge && newBottom > winRect.top + (winRect.height() * 0.55f).toInt()) continue
                        val dist = abs(oldBottom - newBottom)
                        if (dist < bestDist) {
                            bestDist = dist
                            matchedIdx = i
                        }
                    }

                    val oldTxt = if (matchedIdx != -1) removed[matchedIdx].first else null
                    if (oldTxt != null) {
                        usedRemoved.add(matchedIdx)
                        if (normalizeMessageCore(oldTxt) == normalizeMessageCore(newTxt)) {
                            continue
                        }
                    }

                    if (isIncomingChatMessage(newTxt)) {
                        val core = normalizeMessageCore(newTxt)
                        if (rememberIncomingKey(core)) {
                            gotIncomingMsg = true
                        }
                    }

                    val entry = if (oldTxt != null) {
                        "+${dt}с [ИЗМЕНЕНО]: «${oldTxt.take(70)}» -> «${newTxt.take(140)}»"
                    } else {
                        "+${dt}с [ПОЯВИЛОСЬ]: «${newTxt.take(140)}»"
                    }
                    if (uiDiffTimeline.lastOrNull() != entry) {
                        uiDiffTimeline.add(entry)
                        if (uiDiffTimeline.size > 25) uiDiffTimeline.removeAt(0)
                        newEntries.add(entry)
                    }
                }
            }
            lastObservedTexts = curItems
        }

        for (entry in newEntries) {
            AgentState.addDetailedOnly("[DIFF] $entry")
        }
        if (gotIncomingMsg) {
            lastIncomingMessageMs = now
            incomingMessageSignal?.complete(Unit)
        }
    }

    fun formatTimeline(curPkg: String): String {
        return synchronized(diffLock) {
            if (uiDiffTimeline.isEmpty() ||
                (lastDiffPkg.isNotEmpty() && curPkg.isNotEmpty() && curPkg != lastDiffPkg && curPkg != ownPackageName)
            ) {
                ""
            } else {
                uiDiffTimeline.takeLast(8)
                    .map { line ->
                        if (line.length <= 165) line
                        else {
                            val arrow = line.indexOf(" -> ")
                            if (arrow > 45) line.take(42) + "…" + line.substring(arrow).take(120)
                            else line.take(162) + "…"
                        }
                    }
                    .joinToString("\n")
            }
        }
    }
}
