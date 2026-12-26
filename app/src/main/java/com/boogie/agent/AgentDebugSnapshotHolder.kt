package com.boogie.agent

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class AgentDebugSnapshot(
    val packageName: String,
    val capturedAtMs: Long,
    val nodeCount: Int,
    val uiDumpJson: String,
    val screenshotBase64: String?
)

object AgentDebugSnapshotHolder {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile var latest: AgentDebugSnapshot? = null
        private set

    private var pendingJob: Job? = null

    fun isCaptureScheduled(): Boolean = pendingJob?.isActive == true

    fun scheduleDelayedCapture(
        context: Context,
        delaySec: Int = 3,
        onCaptured: ((AgentDebugSnapshot?) -> Unit)? = null
    ): Boolean {
        if (AgentAccessibilityService.instance == null) return false
        val appCtx = context.applicationContext
        pendingJob?.cancel()
        pendingJob = scope.launch {
            delay(delaySec.coerceIn(1, 10) * 1000L)
            val svc = AgentAccessibilityService.instance
            val snap = svc?.captureDebugSnapshot()
            if (snap != null) {
                latest = snap
                NiobiEventBus.emit(
                    NiobiLogTag.AGENT,
                    "Dev-снимок экрана: ${snap.packageName.ifBlank { "unknown" }} (${snap.nodeCount} нод, ${snap.uiDumpJson.length} симв.)"
                )
            }
            mainHandler.post {
                val msg = if (snap != null) {
                    "Снимок агента готов (${snap.nodeCount} нод) — вернись в dev settings"
                } else {
                    "Не удалось снять экран (проверь Спец. возможности)"
                }
                Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show()
                onCaptured?.invoke(snap)
            }
        }
        return true
    }

    fun clear() {
        pendingJob?.cancel()
        pendingJob = null
        latest = null
    }
}
