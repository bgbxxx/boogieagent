package com.boogie.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.AlarmClock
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        stopAgent("Служба Accessibility прервана системой")
    }

    override fun onDestroy() {
        instance = null
        serviceScope.cancel()
        super.onDestroy()
    }

    fun startGoal(goal: String, incomingReply: String? = null) {
        loopJob?.cancel()
        if (incomingReply == null) {
            AgentState.reset()
            AgentState.currentGoal = goal
            AgentState.addLog("Принял задачу: $goal")
        } else {
            AgentState.addLog("Получен ответ собеседника: $incomingReply")
        }
        AgentState.setStatus(Status.RUNNING, "Анализирую экран...")

        loopJob = serviceScope.launch {
            if (incomingReply != null) delay(900)
            runLoop(incomingReply)
        }
    }

    fun approvePendingAction() {
        val action = AgentState.pendingAction.value ?: return
        loopJob?.cancel()
        AgentState.setPendingAction(null)
        AgentState.setStatus(Status.RUNNING, "Подтверждено, отправляю...")
        loopJob = serviceScope.launch {
            executeAction(action, bypassedApproval = true)
            delay(700)
            runLoop(null)
        }
    }

    fun stopAgent(reason: String) {
        loopJob?.cancel()
        val report = buildString {
            appendLine("Выполнение остановлено: $reason")
            appendLine("\nВыполненные шаги:")
            AgentState.actionLog.forEachIndexed { idx, s -> appendLine("${idx + 1}. $s") }
        }
        AgentState.finishTask(report, aborted = true)
    }

    private suspend fun runLoop(initialReply: String?) {
        var replyContext = initialReply
        while (currentCoroutineContext().isActive && AgentState.stepCount < 35) {
            AgentState.stepCount++
            val uiJson = dumpScreenUi()
            val historyText = AgentState.actionLog.takeLast(12).joinToString("\n")

            AgentState.setStatus(Status.RUNNING, "Шаг ${AgentState.stepCount}: думаю...")
            val result = gemini.decideNextStep(
                goal = AgentState.currentGoal,
                uiDumpJson = uiJson,
                historySummary = historyText,
                incomingReply = replyContext
            )
            replyContext = null

            val action = result.getOrElse { err ->
                stopAgent("Ошибка API: ${err.message}")
                return
            }

            if (action.thought.isNotEmpty()) {
                AgentState.addLog(action.thought)
            }

            val isSendClick = action.action == "click" && lastTypedText.isNotEmpty() && isLikelySendButton(action.x, action.y)
            if (isSendClick) {
                AgentState.setPendingAction(action.copy(text = lastTypedText))
                AgentState.setStatus(Status.AWAITING_APPROVAL, "Жду подтверждения отправки")
                return
            }

            val shouldContinue = executeAction(action, bypassedApproval = false)
            if (!shouldContinue) return

            delay(700)
        }

        if (AgentState.stepCount >= 35) {
            stopAgent("Достигнут лимит шагов (35) для безопасности.")
        }
    }

    private suspend fun executeAction(action: AgentAction, bypassedApproval: Boolean): Boolean {
        when (action.action) {
            "set_alarm" -> {
                if (action.hour in 0..23 && action.minute in 0..59) {
                    val ok = executeSetAlarm(action.hour, action.minute, action.text)
                    val fmt = String.format("%02d:%02d", action.hour, action.minute)
                    AgentState.addLog(if (ok) "Поставил и включил будильник на $fmt" else "Не удалось поставить будильник")
                } else {
                    AgentState.addLog("Некорректное время будильника")
                }
                delay(400)
                return true
            }
            "set_timer" -> {
                val ok = executeSetTimer(action.seconds, action.text)
                AgentState.addLog(if (ok) "Запустил таймер на ${action.seconds} сек." else "Не удалось запустить таймер")
                delay(400)
                return true
            }
            "web_search" -> {
                val ok = executeWebSearch(action.text)
                AgentState.addLog(if (ok) "Открыл в браузере: ${action.text}" else "Не удалось открыть браузер")
                delay(1200)
                return true
            }
            "dial" -> {
                val ok = executeDial(action.text)
                AgentState.addLog(if (ok) "Открыл набор номера: ${action.text}" else "Не удалось открыть звонилку")
                delay(600)
                return true
            }
            "open_app" -> {
                val ok = launchAppSmart(action.packageName)
                AgentState.addLog(if (ok) "Открыл приложение: ${action.packageName}" else "Не удалось найти приложение: ${action.packageName}")
                delay(900)
                return true
            }
            "click" -> {
                performTap(action.x, action.y)
                if (bypassedApproval) {
                    AgentState.addLog("Отправил сообщение: «$lastTypedText»")
                    lastTypedText = ""
                }
                return true
            }
            "type" -> {
                performTap(action.x, action.y)
                delay(200)
                setTextAtCoordinates(action.x, action.y, action.text)
                lastTypedText = action.text
                AgentState.addLog("Набрал текст: «${action.text}»")
                return true
            }
            "swipe" -> {
                performSwipe(action.x, action.y, action.x2, action.y2)
                return true
            }
            "back" -> {
                performGlobalAction(GLOBAL_ACTION_BACK)
                return true
            }
            "home" -> {
                performGlobalAction(GLOBAL_ACTION_HOME)
                return true
            }
            "wait_reply" -> {
                AgentState.expectedSender = action.contactName
                AgentState.expectedPackage = action.targetApp
                AgentState.addLog("Сворачиваюсь и жду ответа от «${action.contactName}»...")
                AgentState.setStatus(Status.WAITING_FOR_REPLY, "Жду ответ от ${action.contactName}")
                returnToAgentApp()
                return false
            }
            "done" -> {
                val fullReport = buildString {
                    appendLine(action.report.ifEmpty { "Задача выполнена." })
                    appendLine("\n--- Лог действий ---")
                    AgentState.actionLog.forEachIndexed { i, step ->
                        appendLine("${i + 1}. $step")
                    }
                }
                AgentState.finishTask(fullReport, aborted = false)
                returnToAgentApp()
                return false
            }
            else -> return true
        }
    }

    private fun launchAppSmart(query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return false
        return try {
            packageManager.getLaunchIntentForPackage(q)?.let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(it)
                return true
            }
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val apps = packageManager.queryIntentActivities(mainIntent, 0)
            val lowerQ = q.lowercase()
            val match = apps.firstOrNull {
                it.loadLabel(packageManager).toString().lowercase().contains(lowerQ) ||
                        it.activityInfo.packageName.lowercase().contains(lowerQ)
            }
            if (match != null) {
                packageManager.getLaunchIntentForPackage(match.activityInfo.packageName)?.let {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(it)
                    return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun executeSetAlarm(hour: Int, minute: Int, label: String): Boolean = try {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            putExtra(AlarmClock.EXTRA_MESSAGE, label.ifEmpty { "Boogie Agent" })
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
        true
    } catch (_: Exception) { false }

    private fun executeSetTimer(seconds: Int, label: String): Boolean = try {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceAtLeast(1))
            putExtra(AlarmClock.EXTRA_MESSAGE, label.ifEmpty { "Таймер" })
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
        true
    } catch (_: Exception) { false }

    private fun executeWebSearch(queryOrUrl: String): Boolean = try {
        val q = queryOrUrl.trim()
        val uri = if (q.startsWith("http://") || q.startsWith("https://")) {
            Uri.parse(q)
        } else {
            Uri.parse("[https://www.google.com/search?q=](https://www.google.com/search?q=)" + Uri.encode(q))
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
        true
    } catch (_: Exception) { false }

    private fun executeDial(phone: String): Boolean = try {
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + phone.trim())).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
        true
    } catch (_: Exception) { false }

    private fun isLikelySendButton(x: Int, y: Int): Boolean {
        val root = rootInActiveWindow ?: return false
        val sendNode = findSendButtonNode(root)
        if (sendNode != null) {
            val rect = Rect()
            sendNode.getBoundsInScreen(rect)
            if (kotlin.math.abs(rect.centerX() - x) < 250 && kotlin.math.abs(rect.centerY() - y) < 250) {
                return true
            }
        }
        val node = findNodeAt(root, x, y) ?: return false
        val desc = (node.contentDescription?.toString() ?: "").lowercase()
        val txt = (node.text?.toString() ?: "").lowercase()
        val id = (node.viewIdResourceName ?: "").lowercase()
        return desc.contains("отправ") || desc.contains("send") ||
                txt.contains("отправ") || txt.contains("send") ||
                id.contains("send")
    }

    private fun findNodeAt(node: AccessibilityNodeInfo?, x: Int, y: Int): AccessibilityNodeInfo? {
        if (node == null) return null
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.contains(x, y)) return null
        for (i in 0 until node.childCount) {
            val child = findNodeAt(node.getChild(i), x, y)
            if (child != null) return child
        }
        return node
    }

    private fun setTextAtCoordinates(x: Int, y: Int, text: String) {
        val root = rootInActiveWindow ?: return
        val target = findEditableNode(root, x, y) ?: root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (target != null) {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            val pkg = (root.packageName?.toString() ?: "").lowercase()
            val isMessenger = pkg.contains("telegram") || pkg.contains("exteragram") || pkg.contains("vkontakte") || pkg.contains("whatsapp")
            if (!isMessenger && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
        }
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?, x: Int, y: Int): AccessibilityNodeInfo? {
        if (node == null) return null
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (node.isEditable && rect.contains(x, y)) return node
        for (i in 0 until node.childCount) {
            val found = findEditableNode(node.getChild(i), x, y)
            if (found != null) return found
        }
        return null
    }

    private fun findSendButtonNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val desc = (node.contentDescription?.toString() ?: "").lowercase()
        val txt = (node.text?.toString() ?: "").lowercase()
        val id = (node.viewIdResourceName ?: "").lowercase()
        val isSend = (desc.contains("отправ") || desc.contains("send") || txt == "отправить" || txt == "send" || id.contains("send"))
        val isEmoji = (desc.contains("эмодзи") || desc.contains("emoji") || desc.contains("стикер") || desc.contains("sticker") || desc.contains("клавиатур"))
        if (isSend && !isEmoji) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) return node
        }
        for (i in 0 until node.childCount) {
            val found = findSendButtonNode(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun performTap(x: Int, y: Int) {
        val root = rootInActiveWindow
        if (lastTypedText.isNotEmpty() && root != null) {
            val sendNode = findSendButtonNode(root)
            if (sendNode != null) {
                val rect = Rect()
                sendNode.getBoundsInScreen(rect)
                if (kotlin.math.abs(rect.centerX() - x) < 250 && kotlin.math.abs(rect.centerY() - y) < 250) {
                    if (sendNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        lastTypedText = ""
                        return
                    }
                    val path = Path().apply { moveTo(rect.centerX().toFloat(), rect.centerY().toFloat()) }
                    val gesture = GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(path, 0, 120))
                        .build()
                    dispatchGesture(gesture, null, null)
                    lastTypedText = ""
                    return
                }
            }
        }
        var target = findNodeAt(root, x, y)
        while (target != null && !target.isClickable) { target = target.parent }
        val desc = (target?.contentDescription?.toString() ?: "").lowercase()
        val id = (target?.viewIdResourceName ?: "").lowercase()
        if (target != null && (desc.contains("send") || desc.contains("отправ") || id.contains("send"))) {
            if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
        }
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 120))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun performSwipe(x1: Int, y1: Int, x2: Int, y2: Int) {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 300))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun dumpScreenUi(): String {
        val root = rootInActiveWindow ?: return "[]"
        val elements = JSONArray()
        traverseNode(root, elements, 0)
        return elements.toString()
    }

    private fun traverseNode(node: AccessibilityNodeInfo?, out: JSONArray, depth: Int) {
        if (node == null || out.length() >= 60 || depth > 25 || !node.isVisibleToUser) return
        val text = node.text?.toString()?.trim() ?: ""
        val desc = node.contentDescription?.toString()?.trim() ?: ""
        val isClickable = node.isClickable
        val isEditable = node.isEditable
        val isCheckable = node.isCheckable

        if (text.isNotEmpty() || desc.isNotEmpty() || isClickable || isEditable || isCheckable) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                val obj = JSONObject().apply {
                    if (text.isNotEmpty()) put("text", text.take(120))
                    if (desc.isNotEmpty()) put("desc", desc.take(80))
                    if (isClickable) put("click", true)
                    if (isEditable) put("input", true)
                    if (isCheckable) put("checked", node.isChecked)
                    put("x", rect.centerX())
                    put("y", rect.centerY())
                }
                out.put(obj)
            }
        }
        for (i in 0 until node.childCount) {
            if (out.length() >= 60) break
            traverseNode(node.getChild(i), out, depth + 1)
        }
    }

    fun returnToAgentApp() {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        } catch (_: Exception) {}
    }
}
