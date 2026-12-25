package com.boogie.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class NiobiLogTag(val id: String, val label: String) {
    ALL("all", "Все"),
    API("api", "API"),
    SEARCH("search", "Поиск"),
    AGENT("agent", "Агент"),
    UI("ui", "UI"),
    ERR("err", "Ошибки");

    companion object {
        fun fromId(id: String?): NiobiLogTag =
            values().firstOrNull { it.id == id } ?: ALL
    }
}

data class NiobiLogEvent(
    val id: Long,
    val timestampMs: Long,
    val tag: NiobiLogTag,
    val summary: String,
    val detail: String = ""
)

data class VisionFrameSnapshot(
    val base64: String,
    val label: String,
    val capturedAtMs: Long
)

object NiobiEventBus {
    private const val MAX_EVENTS = 420
    private val lock = Any()
    private val seq = AtomicLong(0L)
    private val ring = ArrayDeque<NiobiLogEvent>(MAX_EVENTS + 8)
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    @Volatile private var _lastVisionFrame: VisionFrameSnapshot? = null
    val lastVisionFrame: VisionFrameSnapshot? get() = _lastVisionFrame

    private val timeFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    fun formatTime(ms: Long): String = timeFmt.get()!!.format(Date(ms))

    fun emit(tag: NiobiLogTag, summary: String, detail: String = "") {
        val cleanSum = summary.replace("\n", " ").trim()
        if (cleanSum.isEmpty()) return
        val cleanDet = detail.trim()
        val ev = NiobiLogEvent(
            id = seq.incrementAndGet(),
            timestampMs = System.currentTimeMillis(),
            tag = if (tag == NiobiLogTag.ALL) NiobiLogTag.UI else tag,
            summary = cleanSum.take(220),
            detail = if (cleanDet.isNotEmpty()) cleanDet.take(1600) else if (cleanSum.length > 220) cleanSum.take(1600) else ""
        )
        synchronized(lock) {
            if (ring.size >= MAX_EVENTS) ring.removeFirst()
            ring.addLast(ev)
        }
        _revision.value = ev.id
    }

    fun ingestRaw(rawLine: String, defaultTag: NiobiLogTag = NiobiLogTag.API) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) return
        val low = trimmed.lowercase()
        val tag = when {
            low.contains("-err]") || low.contains("-exc]") || low.contains("http 401") ||
                low.contains("http 402") || low.contains("http 403") || low.contains("http 404") ||
                low.contains("http 429") || low.contains("http 500") || low.contains("http 502") ||
                low.contains("http 503") || low.contains("ошибка") || low.contains("timeout") ||
                low.contains("exception") || low.contains("failed") -> NiobiLogTag.ERR
            low.contains("[web-search]") || low.contains("[chat-search]") || low.contains("tavily") ||
                low.contains("exa") || low.contains("serper") || low.contains("websearch") -> NiobiLogTag.SEARCH
            low.contains("[chat-api]") || low.contains("[chat-fallback]") || low.contains("[chat-provider]") ||
                low.contains("[api]") || low.contains("[api-provider]") || low.contains("[chat-req]") ||
                low.contains("[chat-resp]") -> NiobiLogTag.API
            low.contains("[diff]") || low.contains("[vision]") || low.contains("[pause]") ||
                low.contains("[wait]") || low.contains("[stop]") || low.contains("[done]") ||
                low.contains("[keybot]") -> NiobiLogTag.AGENT
            else -> defaultTag
        }
        val flat = trimmed.replace("\n", " ").trim()
        val summary = if (flat.length > 180) flat.take(177) + "…" else flat
        val detail = if (trimmed.length > 180 || trimmed.contains('\n')) trimmed else ""
        emit(tag, summary, detail)
    }

    fun recordVisionFrame(base64: String, label: String) {
        if (base64.isBlank()) return
        _lastVisionFrame = VisionFrameSnapshot(
            base64 = base64,
            label = label.ifBlank { "Последний кадр агента" },
            capturedAtMs = System.currentTimeMillis()
        )
        emit(NiobiLogTag.AGENT, "Кадр зрения: $label (${base64.length / 1024} КБ b64)")
    }

    fun getSnapshot(filter: NiobiLogTag = NiobiLogTag.ALL, maxCount: Int = 160): List<NiobiLogEvent> {
        return synchronized(lock) {
            val filtered = if (filter == NiobiLogTag.ALL) {
                ring.toList()
            } else {
                ring.filter { it.tag == filter }
            }
            if (filtered.size > maxCount) filtered.takeLast(maxCount) else filtered
        }
    }

    fun getCounts(): Map<NiobiLogTag, Int> {
        return synchronized(lock) {
            val map = HashMap<NiobiLogTag, Int>()
            map[NiobiLogTag.ALL] = ring.size
            for (ev in ring) {
                map[ev.tag] = (map[ev.tag] ?: 0) + 1
            }
            map
        }
    }

    fun exportText(filter: NiobiLogTag = NiobiLogTag.ALL): String {
        val list = getSnapshot(filter, MAX_EVENTS)
        return buildString {
            for (ev in list) {
                append('[')
                append(formatTime(ev.timestampMs))
                append("] [")
                append(ev.tag.label.uppercase(Locale.ROOT))
                append("] ")
                appendLine(ev.detail.ifBlank { ev.summary })
            }
        }.trim()
    }

    fun clear() {
        synchronized(lock) {
            ring.clear()
        }
        _revision.value = seq.incrementAndGet()
    }
}
