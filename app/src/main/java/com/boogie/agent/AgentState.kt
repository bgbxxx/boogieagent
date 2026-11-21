package com.boogie.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class Status {
    IDLE,
    RUNNING,
    AWAITING_APPROVAL,
    WAITING_FOR_REPLY,
    COMPLETED,
    ABORTED
}

data class AgentAction(
    val action: String,          // open_app, click, type, swipe, back, home, wait_reply, done
    val packageName: String = "",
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

    private val _finalReport = MutableStateFlow<String?>(null)
    val finalReport: StateFlow<String?> = _finalReport

    var currentGoal: String = ""
    var expectedSender: String = ""
    var expectedPackage: String = ""
    var conversationHistory = mutableListOf<Pair<String, String>>()
    var actionLog = mutableListOf<String>()
    var stepCount = 0

    fun setStatus(newStatus: Status, stepDesc: String = "") {
        _status.value = newStatus
        if (stepDesc.isNotEmpty()) {
            _currentStepText.value = stepDesc
        }
    }

    fun setPendingAction(action: AgentAction?) {
        _pendingAction.value = action
    }

    fun addLog(entry: String) {
        actionLog.add(entry)
        _logs.value = actionLog.toList()
        _currentStepText.value = entry
    }

    fun finishTask(report: String, aborted: Boolean = false) {
        _finalReport.value = report
        _pendingAction.value = null
        _status.value = if (aborted) Status.ABORTED else Status.COMPLETED
    }

    fun reset() {
        currentGoal = ""
        expectedSender = ""
        expectedPackage = ""
        conversationHistory.clear()
        actionLog.clear()
        stepCount = 0
        _logs.value = emptyList()
        _pendingAction.value = null
        _finalReport.value = null
        _status.value = Status.IDLE
        _currentStepText.value = "Готов к работе"
    }
}
