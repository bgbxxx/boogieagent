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

    private fun processAssistPayload(structure: AssistStructure?, content: AssistContent?) {
        gotAssist = true
        try {
            val comp = structure?.activityComponent
            val pkg = comp?.packageName?.trim().orEmpty()
            val act = comp?.shortClassName?.trim().orEmpty()
            val webUrl = content?.webUri?.toString()?.trim().orEmpty()
            val structData = content?.structuredData?.trim().orEmpty()

            val sb = StringBuilder()
            val seen = LinkedHashSet<String>()
            var visited = 0
            fun walk(node: AssistStructure.ViewNode?) {
                if (node == null || visited >= 320 || sb.length >= 1800) return
                visited++
                val candidates = listOf(
                    node.text?.toString(),
                    node.contentDescription?.toString(),
                    node.webDomain?.takeIf { it.isNotBlank() }?.let { "domain:$it" }
                )
                for (raw in candidates) {
                    val t = raw?.replace(wsRegex, " ")?.trim().orEmpty()
                    if (t.length >= 2 && !t.equals("null", true) && seen.add(t)) {
                        if (sb.isNotEmpty()) sb.append(" | ")
                        sb.append(t.take(160))
                        if (sb.length >= 1800) break
                    }
                }
                val cnt = node.childCount
                for (i in 0 until cnt) {
                    if (visited >= 320 || sb.length >= 1800) break
                    walk(node.getChildAt(i))
                }
            }
            if (structure != null) {
                for (wIdx in 0 until structure.windowNodeCount) {
                    walk(structure.getWindowNodeAt(wIdx).rootViewNode)
                }
            }
            if (pkg.isNotEmpty() || webUrl.isNotEmpty() || sb.isNotEmpty()) {
                AssistContextHolder.put(
                    AssistScreenContext(
                        packageName = pkg,
                        activityName = act,
                        webUrl = webUrl,
                        structuredData = structData,
                        screenText = sb.toString().take(1800)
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
