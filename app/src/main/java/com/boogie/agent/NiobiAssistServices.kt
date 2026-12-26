package com.boogie.agent

import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.view.View

data class AssistScreenContext(
    val packageName: String,
    val activityName: String,
    val webUrl: String,
    val structuredData: String,
    val screenText: String,
    val capturedAtMs: Long = System.currentTimeMillis()
) {
    val isHomeScreen: Boolean
        get() = webUrl.isBlank() && (packageName.contains("launcher", ignoreCase = true) || activityName.contains("launcher", ignoreCase = true))

    fun formatForPrompt(): String = buildString {
        appendLine("[КОНТЕКСТ ТЕКУЩЕГО ЭКРАНА (Цифровой помощник)]")
        if (isHomeScreen) {
            appendLine("Открыт рабочий стол ($packageName)")
        } else {
            if (packageName.isNotBlank()) appendLine("Приложение: $packageName${if (activityName.isNotBlank()) " ($activityName)" else ""}")
            if (webUrl.isNotBlank()) appendLine("URL: $webUrl")
            if (structuredData.isNotBlank()) appendLine("Структурированные данные: ${structuredData.take(450)}")
            if (screenText.isNotBlank()) appendLine("Текст на экране:\n$screenText")
        }
    }.trim()
}

object AssistContextHolder {
    @Volatile private var latest: AssistScreenContext? = null

    fun put(ctx: AssistScreenContext) {
        latest = ctx
    }

    fun peekLatest(): AssistScreenContext? = latest

    fun getFresh(maxAgeMs: Long = 60_000L): AssistScreenContext? {
        val c = latest ?: return null
        if (System.currentTimeMillis() - c.capturedAtMs > maxAgeMs) return null
        return c
    }

    @Volatile private var pendingTaskSessionId: String? = null
    @Volatile private var overlayChatCtx: String = ""

    fun setOverlayChatContext(text: String) { overlayChatCtx = text.trim() }
    fun consumeOverlayChatContext(): String { val v = overlayChatCtx; overlayChatCtx = ""; return v }

    fun setPendingTaskSessionId(sid: String?) {
        pendingTaskSessionId = sid
    }

    fun consumeTaskSessionId(): String? {
        val v = pendingTaskSessionId
        pendingTaskSessionId = null
        return v
    }

    fun clear() {
        latest = null
    }
}

object AssistScreenshotHolder {
    @Volatile private var latestBitmap: Bitmap? = null
    @Volatile private var capturedAtMs: Long = 0L
    @Volatile var onScreenshotArrived: ((Bitmap) -> Unit)? = null

    fun put(bmp: Bitmap) {
        latestBitmap = bmp
        capturedAtMs = System.currentTimeMillis()
        onScreenshotArrived?.invoke(bmp)
    }

    fun peekInfo(): Pair<Bitmap?, Long> {
        val b = latestBitmap?.takeIf { !it.isRecycled }
        return b to capturedAtMs
    }

    fun getFresh(maxAgeMs: Long = 20_000L): Bitmap? {
        val b = latestBitmap ?: return null
        if (b.isRecycled) return null
        if (System.currentTimeMillis() - capturedAtMs > maxAgeMs) return null
        return b
    }

    fun clear() {
        latestBitmap = null
        capturedAtMs = 0L
        onScreenshotArrived = null
    }
}

class NiobiVoiceInteractionService : VoiceInteractionService()

class NiobiVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return NiobiVoiceInteractionSession(this)
    }
}

class NiobiVoiceInteractionSession(ctx: Context) : VoiceInteractionSession(ctx) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoFinishRunnable: Runnable? = null
    private var gotScreenshot = false
    private var gotAssist = false
    private val wsRegex = Regex("\\s+")

    companion object {
        private const val MAX_VISITED_NODES = 480
        private const val MAX_COLLECTED_RAW = 140
        private const val MAX_ITEM_CHARS = 200
        private const val MAX_TOTAL_CHARS = 1600

        private val UI_CHROME_EXACT = setOf(
            "назад", "поиск", "отправить", "отмена", "закрыть", "меню", "ещё", "еще",
            "дополнительные параметры", "другие параметры", "фотография профиля",
            "прикрепить медиа", "прикрепить", "голосовое сообщение",
            "записать голосовое сообщение", "видеосообщение", "записать видеосообщение",
            "эмодзи, стикеры и gif", "эмодзи", "стикеры", "команды бота",
            "веб-вкладки", "ии-редактор", "расширенный редактор", "перейти в конец",
            "перейти вниз", "таймер для удаления", "удалить черновик",
            "отправить уведомления", "отложенная отправка", "темы", "возобновить тему",
            "back", "search", "send", "cancel", "close", "menu", "more",
            "more options", "navigate up", "profile photo", "attach", "attach media",
            "emoji", "stickers", "voice message", "record voice message",
            "video message", "record video message", "scroll to bottom", "go to bottom"
        )
    }

    override fun onCreateContentView(): View = View(context).apply { alpha = 0f }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        outInsets.contentInsets.set(0, 0, 0, 0)
        outInsets.touchableRegion.setEmpty()
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        gotScreenshot = false
        gotAssist = false
        AssistScreenshotHolder.clear()
        AssistContextHolder.clear()
        val intent = Intent(context, AssistOverlayActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
            putExtra(AssistOverlayActivity.EXTRA_FROM_SESSION, true)
        }
        try {
            startAssistantActivity(intent)
        } catch (_: Exception) {
            try { context.startActivity(intent) } catch (_: Exception) {}
        }
        scheduleFinish(1350L)
    }

    private fun scheduleFinish(delayMs: Long) {
        autoFinishRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { try { finish() } catch (_: Exception) {} }
        autoFinishRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    override fun onHandleAssist(state: AssistState) {
        super.onHandleAssist(state)
        processAssistPayload(state.assistStructure, state.assistContent)
    }

    @Suppress("DEPRECATION")
    override fun onHandleAssist(data: Bundle?, structure: AssistStructure?, content: AssistContent?) {
        super.onHandleAssist(data, structure, content)
        if (!gotAssist) processAssistPayload(structure, content)
    }

    private fun cleanRawText(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val t = raw.replace(wsRegex, " ").trim()
        if (t.length < 2 || t.equals("null", ignoreCase = true)) return ""
        if (t.lowercase() in UI_CHROME_EXACT) return ""
        return if (t.length > MAX_ITEM_CHARS) t.take(MAX_ITEM_CHARS).trimEnd() else t
    }

    private fun processAssistPayload(structure: AssistStructure?, content: AssistContent?) {
        gotAssist = true
        try {
            val comp = structure?.activityComponent
            val pkg = comp?.packageName?.trim().orEmpty()
            val act = comp?.shortClassName?.trim().orEmpty()
            val webUrl = content?.webUri?.toString()?.trim().orEmpty()
            val structData = content?.structuredData?.trim().orEmpty()

            val rawItems = ArrayList<String>()
            val seenExact = HashSet<String>()
            var visited = 0

            fun addCandidate(raw: String?) {
                val cleaned = cleanRawText(raw)
                if (cleaned.isEmpty()) return
                val key = cleaned.lowercase()
                if (seenExact.add(key)) {
                    rawItems.add(cleaned)
                }
            }

            fun walk(node: AssistStructure.ViewNode?) {
                if (node == null || visited >= MAX_VISITED_NODES || rawItems.size >= MAX_COLLECTED_RAW) return
                // Отсекаем скрытые поддеревья (GONE / INVISIBLE / прозрачные)
                if (node.visibility != View.VISIBLE || node.alpha < 0.05f) return
                visited++

                val txt = cleanRawText(node.text?.toString())
                val desc = cleanRawText(node.contentDescription?.toString())
                when {
                    txt.isNotEmpty() && desc.isNotEmpty() -> {
                        val tl = txt.lowercase()
                        val dl = desc.lowercase()
                        when {
                            dl == tl || dl.contains(tl) -> addCandidate(desc)
                            tl.contains(dl) -> addCandidate(txt)
                            else -> {
                                addCandidate(txt)
                                addCandidate(desc)
                            }
                        }
                    }
                    txt.isNotEmpty() -> addCandidate(txt)
                    desc.isNotEmpty() -> addCandidate(desc)
                }

                if (webUrl.isBlank()) {
                    val dom = node.webDomain?.trim().orEmpty()
                    if (dom.isNotEmpty()) addCandidate("domain:$dom")
                }

                val cnt = node.childCount
                for (i in 0 until cnt) {
                    if (visited >= MAX_VISITED_NODES || rawItems.size >= MAX_COLLECTED_RAW) break
                    walk(node.getChildAt(i))
                }
            }

            if (structure != null) {
                for (wIdx in 0 until structure.windowNodeCount) {
                    val win = structure.getWindowNodeAt(wIdx)
                    val wTitle = win.title?.toString().orEmpty()
                    if (wTitle.equals("StatusBar", ignoreCase = true) || wTitle.equals("NavigationBar", ignoreCase = true)) {
                        continue
                    }
                    walk(win.rootViewNode)
                }
            }

            // Убираем префиксные/подстрочные дубли (например голый текст сообщения, если рядом есть версия с "Отправлено/Получено в ...")
            val lows = rawItems.map { it.lowercase() }
            val sb = StringBuilder()
            for (i in rawItems.indices) {
                val li = lows[i]
                var redundant = false
                for (j in lows.indices) {
                    if (i == j) continue
                    val lj = lows[j]
                    if (lj.length <= li.length) continue
                    if (lj.startsWith(li) && (li.length >= 6 || lj[li.length] in " ,.;:!?(")) {
                        redundant = true
                        break
                    }
                    if (li.length >= 14 && lj.contains(li)) {
                        redundant = true
                        break
                    }
                }
                if (redundant) continue
                val item = rawItems[i]
                val nextLen = sb.length + (if (sb.isNotEmpty()) 1 else 0) + item.length
                if (nextLen > MAX_TOTAL_CHARS) break
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(item)
            }

            if (pkg.isNotEmpty() || webUrl.isNotEmpty() || sb.isNotEmpty()) {
                AssistContextHolder.put(
                    AssistScreenContext(
                        packageName = pkg,
                        activityName = act,
                        webUrl = webUrl,
                        structuredData = structData,
                        screenText = sb.toString()
                    )
                )
            }
        } catch (_: Exception) {}
        if (gotScreenshot) scheduleFinish(60L) else scheduleFinish(450L)
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        gotScreenshot = true
        if (screenshot != null) {
            try {
                val copy = screenshot.copy(Bitmap.Config.ARGB_8888, false)
                if (copy != null) AssistScreenshotHolder.put(copy)
            } catch (_: Throwable) {}
        }
        if (gotAssist) scheduleFinish(60L) else scheduleFinish(450L)
    }

    override fun onHide() {
        autoFinishRunnable?.let { mainHandler.removeCallbacks(it) }
        super.onHide()
    }

    override fun onDestroy() {
        autoFinishRunnable?.let { mainHandler.removeCallbacks(it) }
        super.onDestroy()
    }
}

class NiobiRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {}
    override fun onCancel(listener: Callback?) {}
    override fun onStopListening(listener: Callback?) {}
}
