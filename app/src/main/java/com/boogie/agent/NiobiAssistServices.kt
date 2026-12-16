package com.boogie.agent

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

    override fun onCreateContentView(): View {
        return View(context).apply { alpha = 0f }
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        outInsets.contentInsets.set(0, 0, 0, 0)
        outInsets.visibleInsets.set(0, 0, 0, 0)
        outInsets.touchableRegion.setEmpty()
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        AssistScreenshotHolder.clear()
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
        autoFinishRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { try { finish() } catch (_: Exception) {} }
        autoFinishRunnable = r
        mainHandler.postDelayed(r, 900L)
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        if (screenshot != null) {
            try {
                val copy = screenshot.copy(Bitmap.Config.ARGB_8888, false)
                if (copy != null) AssistScreenshotHolder.put(copy)
            } catch (_: Exception) {}
        }
        autoFinishRunnable?.let { mainHandler.removeCallbacks(it) }
        mainHandler.post { try { finish() } catch (_: Exception) {} }
    }

    override fun onHide() {
        autoFinishRunnable?.let { mainHandler.removeCallbacks(it) }
        super.onHide()
    }
}

class NiobiRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {}
    override fun onCancel(listener: Callback?) {}
    override fun onStopListening(listener: Callback?) {}
}
