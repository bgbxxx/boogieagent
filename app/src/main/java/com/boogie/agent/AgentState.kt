package com.boogie.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class WindowMode(val id: String, val label: String, val shortLabel: String) {
    NATIVE_RECENTS("native_recents", "Нативный (Recents — свободный фон)", "Натив"),
    GESTURE("gesture", "Жест оболочки (мини-окно)", "Жест"),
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
    ABORTED,
    PROVISIONING_KEY
}

data class TaskReport(
    val report: String,
    val detailedLogs: String,
    val suggestSwitchToChat: Boolean = false,
    val suggestedChatPrompt: String = "",
    val modelUsed: String = "",
    val latencyMs: Long = 0L,
    val stepsCount: Int = 0
)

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
    private val logLock = Any()
    private const val MAX_DETAILED_LOG_LINES = 1200
    private const val MAX_ACTION_LOG_LINES = 600
    private val wsRegex = Regex("\\s+")
    private val tsFmt = object : ThreadLocal<java.text.SimpleDateFormat>() {
        override fun initialValue() = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.getDefault())
    }
    private fun nowTs(): String = tsFmt.get()!!.format(java.util.Date())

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

    private val _finalReport = MutableStateFlow<TaskReport?>(null)
    val finalReport: StateFlow<TaskReport?> = _finalReport

    private val _historyRevision = MutableStateFlow(0)
    val historyRevision: StateFlow<Int> = _historyRevision

    fun notifyHistoryChanged() {
        _historyRevision.value = _historyRevision.value + 1
    }

    @Volatile var currentGoal: String = ""
    @Volatile var expectedSender: String = ""
    @Volatile var expectedPackage: String = ""
    @Volatile var taskScratchpad: String = ""
    @Volatile var attachedPayload: String = ""
    @Volatile var attachedFilesContext: String = ""
    @Volatile var attachedInlineMedia: List<Pair<String, String>> = emptyList()
    @Volatile var attachedFiles: List<ChatAttachment> = emptyList()
    @Volatile var awaitingClipboardKey: Boolean = false
    @Volatile var pendingCapturedKey: String = ""
    @Volatile var isKeyProvisioningActive: Boolean = false
    val actionLog = mutableListOf<String>()
    val detailedActionLog = mutableListOf<String>()
    @Volatile var lastExecutedAction: AgentAction? = null
    @Volatile var stepCount = 0
    @Volatile var lastUsedModel: String = ""
    @Volatile var taskStartedAtMs: Long = 0L
    @Volatile var windowMode: WindowMode = WindowMode.NATIVE_RECENTS
    @Volatile var hideWaitsInReport: Boolean = false
    val isMiniWindowMode: Boolean
        get() = windowMode != WindowMode.FULLSCREEN

    fun setStatus(newStatus: Status, stepDesc: String = "") {
        _status.value = newStatus
        if (stepDesc.isNotEmpty()) _currentStepText.value = stepDesc
        val info = if (stepDesc.isNotEmpty()) "${newStatus.name}: $stepDesc" else newStatus.name
        NiobiEventBus.emit(NiobiLogTag.AGENT, "Статус -> $info")
    }

    fun setProgressMessage(stepDesc: String) {
        if (_status.value == Status.RUNNING && stepDesc.isNotEmpty()) _currentStepText.value = stepDesc
    }

    fun setPendingAction(action: AgentAction?) {
        _pendingAction.value = action
    }

    private fun isWaitLogEntry(entry: String): Boolean {
        val low = entry.trim().lowercase()
        return low.startsWith("жду") ||
            low.startsWith("ждем") ||
            low.startsWith("ждём") ||
            low.startsWith("ожидаю") ||
            low.startsWith("остаюсь ждать") ||
            low.startsWith("продолжаю ждать") ||
            low.startsWith("сворачиваюсь и жду") ||
            low.startsWith("выполнено: wait") ||
            low.contains("жду ответ") ||
            low.contains("жду и наблюдаю") ||
            low.contains("жду и остаюсь") ||
            low.contains("остаюсь в чате") ||
            low.contains("жду новое сообщение") ||
            low.contains("жду новые сообщ") ||
            low.contains("жду новых сообщ") ||
            low.contains("жду следующее сообщение") ||
            low.contains("собеседник еще не ответил") ||
            low.contains("собеседник ещё не ответил") ||
            low.contains("собеседник печатает")
    }

    fun getActionLogSnapshot(): List<String> = synchronized(logLock) { actionLog.toList() }

    fun getActionLogTail(limit: Int): List<String> = synchronized(logLock) {
        if (limit <= 0 || actionLog.isEmpty()) emptyList()
        else if (actionLog.size <= limit) actionLog.toList()
        else actionLog.subList(actionLog.size - limit, actionLog.size).toList()
    }

    fun getDetailedLogSnapshot(): String = synchronized(logLock) {
        detailedActionLog.joinToString("\n")
    }

    fun addLog(entry: String, techDetail: String? = null) {
        _currentStepText.value = entry
        NiobiEventBus.emit(NiobiLogTag.AGENT, entry, techDetail.orEmpty())
        val ts = nowTs()
        val detailLine = if (!techDetail.isNullOrBlank()) "[$ts] $entry | $techDetail" else "[$ts] $entry"
        synchronized(logLock) {
            detailedActionLog.add(detailLine)
            if (detailedActionLog.size > MAX_DETAILED_LOG_LINES) detailedActionLog.removeAt(0)
            _detailedLogs.value = detailedActionLog.toList()

            val isWait = isWaitLogEntry(entry)
            if (isWait && hideWaitsInReport) {
                return
            }
            if (isWait && actionLog.lastOrNull()?.let { isWaitLogEntry(it) } == true) {
                val low = entry.trim().lowercase()
                if (low.startsWith("жду ответа в чате") || low.startsWith("жду и наблюдаю")) {
                    actionLog[actionLog.lastIndex] = entry
                    _logs.value = actionLog.toList()
                }
                return
            }
            actionLog.add(entry)
            if (actionLog.size > MAX_ACTION_LOG_LINES) actionLog.removeAt(0)
            _logs.value = actionLog.toList()
        }
    }

    fun addDetailedOnly(detail: String) {
        NiobiEventBus.ingestRaw(detail, defaultTag = NiobiLogTag.AGENT)
        val ts = nowTs()
        synchronized(logLock) {
            detailedActionLog.add("[$ts] $detail")
            if (detailedActionLog.size > MAX_DETAILED_LOG_LINES) detailedActionLog.removeAt(0)
            _detailedLogs.value = detailedActionLog.toList()
        }
    }

    fun finishTask(
        report: String,
        aborted: Boolean = false,
        suggestSwitchToChat: Boolean = false,
        suggestedChatPrompt: String = ""
    ) {
        val snapshot = getDetailedLogSnapshot()
        val elapsed = if (taskStartedAtMs > 0L) (System.currentTimeMillis() - taskStartedAtMs).coerceAtLeast(0L) else 0L
        _finalReport.value = TaskReport(
            report = report,
            detailedLogs = snapshot,
            suggestSwitchToChat = suggestSwitchToChat,
            suggestedChatPrompt = suggestedChatPrompt,
            modelUsed = lastUsedModel,
            latencyMs = elapsed,
            stepsCount = stepCount
        )
        _pendingAction.value = null
        _status.value = if (aborted) Status.ABORTED else Status.COMPLETED
    }

    fun consumeReport() {
        _finalReport.value = null
    }

    fun appendScratchpad(note: String) {
        val clean = note.replace("\n", " ").replace(wsRegex, " ").trim().take(360)
        if (clean.isEmpty()) return
        synchronized(logLock) {
            val lines = taskScratchpad.lines().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            if (lines.none { it.equals(clean, ignoreCase = true) }) {
                lines.add(clean)
                while (lines.size > 5) lines.removeAt(0)
                while (lines.size > 1 && lines.sumOf { it.length + 1 } > 1400) lines.removeAt(0)
                taskScratchpad = lines.joinToString("\n")
            }
        }
    }

    fun reset() {
        currentGoal = ""
        expectedSender = ""
        expectedPackage = ""
        taskScratchpad = ""
        attachedPayload = ""
        attachedFilesContext = ""
        attachedInlineMedia = emptyList()
        attachedFiles = emptyList()
        synchronized(logLock) {
            actionLog.clear()
            detailedActionLog.clear()
            _logs.value = emptyList()
            _detailedLogs.value = emptyList()
        }
        lastExecutedAction = null
        stepCount = 0
        lastUsedModel = ""
        taskStartedAtMs = System.currentTimeMillis()
        _pendingAction.value = null
        _finalReport.value = null
        NotificationWatchdog.reset()
        _status.value = Status.IDLE
        _currentStepText.value = "Готов к работе"
    }
}
