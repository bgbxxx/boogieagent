package com.boogie.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class WindowMode(val id: String, val label: String, val shortLabel: String) {
    NATIVE_RECENTS("native_recents", "Нативный (Recents — свободный фон)", "Натив"),
    GESTURE("gesture", "Жест снизу (свайп OriginOS)", "Жест"),
    SPLIT("split", "Разделённый экран (Split)", "Сплит"),
    FREEFORM("freeform", "Freeform (wm=5, быстрый)", "Freeform"),
    FULLSCREEN("fullscreen", "Полный экран (выкл)", "Выкл");

    companion object {
        fun fromId(id: String?): WindowMode = values().firstOrNull { it.id == id } ?: NATIVE_RECENTS
    }
}

enum class Status {
    IDLE,
    RUNNING,
    PAUSED,
    AWAITING_APPROVAL,
    WAITING_FOR_REPLY,
    COMPLETED,
    ABORTED
}

data class AgentAction(
    val action: String,
    val nodeId: String = "",
    val packageName: String = "",
    val hour: Int = -1,
    val minute: Int = -1,
    val seconds: Int = 0,
    val x: Int = 0,
    val y: Int = 0,
    val x2: Int = 0,
    val y2: Int = 0,
    val text: String = "",
    val contactName: String = "",
    val targetApp: String = "",
    val thought: String = "",
    val report: String = ""
)

object AgentState {
    private val _status = MutableStateFlow(Status.IDLE)
    val status: StateFlow<Status> = _status

    private val _currentStepText = MutableStateFlow("Готов к работе")
    val currentStepText: StateFlow<String> = _currentStepText

    private val _pendingAction = MutableStateFlow<AgentAction?>(null)
    val pendingAction: StateFlow<AgentAction?> = _pendingAction

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs

    private val _detailedLogs = MutableStateFlow<List<String>>(emptyList())
    val detailedLogs: StateFlow<List<String>> = _detailedLogs

    private val _finalReport = MutableStateFlow<String?>(null)
    val finalReport: StateFlow<String?> = _finalReport

    var currentGoal: String = ""
    var expectedSender: String = ""
    var expectedPackage: String = ""
    var actionLog = mutableListOf<String>()
    var detailedActionLog = mutableListOf<String>()
    var lastExecutedAction: AgentAction? = null
    var stepCount = 0
    var windowMode: WindowMode = WindowMode.NATIVE_RECENTS
    val isMiniWindowMode: Boolean
        get() = windowMode != WindowMode.FULLSCREEN

    fun setStatus(newStatus: Status, stepDesc: String = "") {
        _status.value = newStatus
        if (stepDesc.isNotEmpty()) {
            _currentStepText.value = stepDesc
        }
    }

    fun setPendingAction(action: AgentAction?) {
        _pendingAction.value = action
    }

    fun addLog(entry: String, techDetail: String? = null) {
        actionLog.add(entry)
        _logs.value = actionLog.toList()
        _currentStepText.value = entry
        val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.getDefault()).format(java.util.Date())
        val detailLine = if (!techDetail.isNullOrBlank()) "[$ts] $entry | $techDetail" else "[$ts] $entry"
        detailedActionLog.add(detailLine)
        _detailedLogs.value = detailedActionLog.toList()
    }

    fun addDetailedOnly(detail: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.getDefault()).format(java.util.Date())
        detailedActionLog.add("[$ts] $detail")
        _detailedLogs.value = detailedActionLog.toList()
    }

    fun finishTask(report: String, aborted: Boolean = false) {
        _finalReport.value = report
        _pendingAction.value = null
        _status.value = if (aborted) Status.ABORTED else Status.COMPLETED
    }

    fun consumeReport() {
        _finalReport.value = null
    }

    fun reset() {
        currentGoal = ""
        expectedSender = ""
        expectedPackage = ""
        actionLog.clear()
        detailedActionLog.clear()
        lastExecutedAction = null
        stepCount = 0
        _logs.value = emptyList()
        _detailedLogs.value = emptyList()
        _pendingAction.value = null
        _finalReport.value = null
        NotificationWatchdog.reset()
        _status.value = Status.IDLE
        _currentStepText.value = "Готов к работе"
    }
}
