package com.boogie.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

class AgentAccessibilityService : AccessibilityService() {

    companion object {
        var instance: AgentAccessibilityService? = null
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var loopJob: Job? = null
    private lateinit var prefs: PrefsManager
    private lateinit var gemini: GeminiApiClient
    private var lastTypedText: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        prefs = PrefsManager(this)
        gemini = GeminiApiClient(prefs)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    }

    override fun onInterrupt() {
        stopAgent("Служба Accessibility прервана системой")\n    }\n\n    override fun onDestroy() {\n        instance = null\n        serviceScope.cancel()\n        super.onDestroy()\n    }\n\n    fun startGoal(goal: String, incomingReply: String? = null) {\n        loopJob?.cancel()\n        if (incomingReply == null) {\n            AgentState.reset()\n            AgentState.currentGoal = goal\n            AgentState.addLog("Принял задачу: $goal")\n        } else {\n            AgentState.addLog("Получен ответ собеседника: $incomingReply")\n        }\n        AgentState.setStatus(Status.RUNNING, "Анализирую экран...")\n\n        loopJob = serviceScope.launch {\n            runLoop(incomingReply)\n        }\n    }\n\n    fun approvePendingAction() {\n        val action = AgentState.pendingAction.value ?: return\n        AgentState.setPendingAction(null)\n        AgentState.setStatus(Status.RUNNING, "Подтверждено, отправляю...")\n        loopJob = serviceScope.launch {\n            executeAction(action, bypassedApproval = true)\n            delay(1500)\n            runLoop(null)\n        }\n    }\n\n    fun rejectPendingAction() {\n        stopAgent("Отправка сообщения отменена пользователем.")\n    }\n\n    fun stopAgent(reason: String) {\n        loopJob?.cancel()\n        val report = buildString {\n            appendLine("Выполнение остановлено: $reason")\n            appendLine("
Выполненные шаги:")\n            AgentState.actionLog.forEachIndexed { idx, s -> appendLine("${idx + 1}. $s") }\n        }\n        AgentState.finishTask(report, aborted = true)\n        returnToAgentApp()\n    }\n\n    private suspend fun runLoop(initialReply: String?) {\n        var replyContext = initialReply\n        while (currentCoroutineContext().isActive && AgentState.stepCount < 35) {\n            AgentState.stepCount++\n            val uiJson = dumpScreenUi()\n            val historyText = AgentState.actionLog.takeLast(12).joinToString("
")\n\n            AgentState.setStatus(Status.RUNNING, "Шаг ${AgentState.stepCount}: думаю...")\n            val result = gemini.decideNextStep(\n                goal = AgentState.currentGoal,\n                uiDumpJson = uiJson,\n                historySummary = historyText,\n                incomingReply = replyContext\n            )\n            replyContext = null\n\n            val action = result.getOrElse { err ->\n                stopAgent("Ошибка API: ${err.message}")\n                return\n            }\n\n            if (action.thought.isNotEmpty()) {\n                AgentState.addLog(action.thought)\n            }\n\n            val isSendClick = action.action == "click" && lastTypedText.isNotEmpty() && isLikelySendButton(action.x, action.y)\n            if (isSendClick) {\n                AgentState.setPendingAction(action.copy(text = lastTypedText))\n                AgentState.setStatus(Status.AWAITING_APPROVAL, "Жду подтверждения отправки")\n                return\n            }\n\n            val shouldContinue = executeAction(action, bypassedApproval = false)\n            if (!shouldContinue) return\n\n            delay(1800)\n        }\n\n        if (AgentState.stepCount >= 35) {\n            stopAgent("Достигнут лимит шагов (35) для безопасности.")\n        }\n    }\n\n    private suspend fun executeAction(action: AgentAction, bypassedApproval: Boolean): Boolean {\n        when (action.action) {\n            "open_app" -> {\n                val launchIntent = packageManager.getLaunchIntentForPackage(action.packageName)\n                if (launchIntent != null) {\n                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)\n                    startActivity(launchIntent)\n                    AgentState.addLog("Открываю приложение ${action.packageName}")\n                } else {\n                    AgentState.addLog("Не удалось открыть ${action.packageName}")\n                }\n                return true\n            }\n\n            "click" -> {\n                performTap(action.x, action.y)\n                if (bypassedApproval) {\n                    AgentState.addLog("Отправил сообщение: «$lastTypedText»")
                    lastTypedText = ""
                }
                return true
            }

            "type" -> {\n                performTap(action.x, action.y)\n                delay(400)\n                setTextAtCoordinates(action.x, action.y, action.text)\n                lastTypedText = action.text\n                AgentState.addLog("Набрал текст: «${action.text}»")\n                return true\n            }\n\n            "swipe" -> {\n                performSwipe(action.x, action.y, action.x2, action.y2)\n                return true\n            }\n\n            "back" -> {\n                performGlobalAction(GLOBAL_ACTION_BACK)\n                return true\n            }\n\n            "home" -> {\n                performGlobalAction(GLOBAL_ACTION_HOME)\n                return true\n            }\n\n            "wait_reply" -> {\n                AgentState.expectedSender = action.contactName\n                AgentState.expectedPackage = action.targetApp\n                AgentState.addLog("Сворачиваюсь и жду ответа от «${action.contactName}» в фоне...")\n                AgentState.setStatus(Status.WAITING_FOR_REPLY, "Жду ответ от ${action.contactName}")\n                returnToAgentApp()\n                return false\n            }\n\n            "done" -> {\n                val fullReport = buildString {\n                    appendLine(action.report.ifEmpty { "Задача выполнена." })\n                    appendLine("
--- Лог действий ---")\n                    AgentState.actionLog.forEachIndexed { i, step ->\n                        appendLine("${i + 1}. $step")
                    }
                }
                AgentState.finishTask(fullReport, aborted = false)
                returnToAgentApp()
                return false
            }

            else -> return true
        }
    }

    private fun isLikelySendButton(x: Int, y: Int): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findNodeAt(root, x, y) ?: return false
        val desc = (node.contentDescription?.toString() ?: "").lowercase()
        val txt = (node.text?.toString() ?: "").lowercase()
        val id = (node.viewIdResourceName ?: "").lowercase()
        return desc.contains("отправ") || desc.contains("send") ||\n                txt.contains("отправ") || txt.contains("send") ||\n                id.contains("send")\n    }\n\n    private fun findNodeAt(node: AccessibilityNodeInfo?, x: Int, y: Int): AccessibilityNodeInfo? {\n        if (node == null) return null\n        val rect = Rect()\n        node.getBoundsInScreen(rect)\n        if (!rect.contains(x, y)) return null\n        for (i in 0 until node.childCount) {\n            val child = findNodeAt(node.getChild(i), x, y)\n            if (child != null) return child\n        }\n        return node\n    }\n\n    private fun setTextAtCoordinates(x: Int, y: Int, text: String) {\n        val root = rootInActiveWindow ?: return\n        val target = findEditableNode(root, x, y) ?: root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)\n        if (target != null) {\n            val args = Bundle().apply {\n                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)\n            }\n            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)\n        }\n    }\n\n    private fun findEditableNode(node: AccessibilityNodeInfo?, x: Int, y: Int): AccessibilityNodeInfo? {\n        if (node == null) return null\n        val rect = Rect()\n        node.getBoundsInScreen(rect)\n        if (node.isEditable && rect.contains(x, y)) return node\n        for (i in 0 until node.childCount) {\n            val found = findEditableNode(node.getChild(i), x, y)\n            if (found != null) return found\n        }\n        return null\n    }\n\n    private fun performTap(x: Int, y: Int) {\n        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }\n        val gesture = GestureDescription.Builder()\n            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))\n            .build()\n        dispatchGesture(gesture, null, null)\n    }\n\n    private fun performSwipe(x1: Int, y1: Int, x2: Int, y2: Int) {\n        val path = Path().apply {\n            moveTo(x1.toFloat(), y1.toFloat())\n            lineTo(x2.toFloat(), y2.toFloat())\n        }\n        val gesture = GestureDescription.Builder()\n            .addStroke(GestureDescription.StrokeDescription(path, 0, 300))\n            .build()\n        dispatchGesture(gesture, null, null)\n    }\n\n    private fun dumpScreenUi(): String {\n        val root = rootInActiveWindow ?: return "[]"
        val elements = JSONArray()
        traverseNode(root, elements)
        return elements.toString()
    }

    private fun traverseNode(node: AccessibilityNodeInfo?, out: JSONArray) {
        if (node == null || out.length() > 90) return
        val text = node.text?.toString()?.trim() ?: ""
        val desc = node.contentDescription?.toString()?.trim() ?: ""
        val isClickable = node.isClickable
        val isEditable = node.isEditable

        if (text.isNotEmpty() || desc.isNotEmpty() || isClickable || isEditable) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                val obj = JSONObject().apply {
                    if (text.isNotEmpty()) put("text", text.take(120))\n                    if (desc.isNotEmpty()) put("desc", desc.take(80))\n                    if (isClickable) put("click", true)\n                    if (isEditable) put("input", true)\n                    put("x", rect.centerX())\n                    put("y", rect.centerY())
                }
                out.put(obj)
            }
        }
        for (i in 0 until node.childCount) {
            traverseNode(node.getChild(i), out)
        }
    }

    fun returnToAgentApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
    }
}
