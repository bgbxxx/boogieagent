package com.boogie.agent

import android.app.PendingIntent
import android.content.Context
import android.content.Intent

object NotificationWatchdog {

    private val tgFamily = setOf(
        "org.telegram.messenger",
        "com.exteragram.messenger",
        "org.thunderdog.challegram"
    )

    private val lastHandledKey = java.util.concurrent.atomic.AtomicReference("")
    private val USERNAME_REGEX = Regex("@([A-Za-z0-9_]{4,})")

    fun onIncomingNotification(
        context: Context,
        pkg: String,
        rawTitle: String,
        rawText: String,
        contentIntent: PendingIntent? = null
    ) {
        if (AgentState.status.value != Status.WAITING_FOR_REPLY) return
        if (rawText.isBlank()) return

        val expectedRaw = AgentState.expectedPackage.trim().lowercase()
        val packageMatches = when {
            expectedRaw.isEmpty() -> true
            expectedRaw.contains("telegram") || expectedRaw.contains("extera") || expectedRaw == "тг" || expectedRaw == "tg" -> pkg in tgFamily
            expectedRaw.contains("vk") || expectedRaw.contains("вк") -> pkg == "com.vkontakte.android"
            else -> pkg.lowercase().contains(expectedRaw)
        }
        if (!packageMatches) return

        val title = rawTitle.trim()
        val text = rawText.trim()

        // Игнорируем пустые системные заглушки без имени отправителя
        if (title.equals("Telegram", ignoreCase = true) || title.equals("ExteraGram", ignoreCase = true)) return
        if (text.contains("проверка новых сообщений", ignoreCase = true)) return

        // Защита от дублирования одного и того же уведомления двумя контурами (Listener + Accessibility)
        val dedupKey = "$pkg|$title|$text"
        if (dedupKey == lastHandledKey.get()) return

        fun cleanAlphaNum(s: String): String = s
            .lowercase()
            .replace('ё', 'е')
            .filter { it.isLetterOrDigit() }

        val targetSender = cleanAlphaNum(AgentState.expectedSender)
        val lowerTitle = cleanAlphaNum(title)
        val goalLower = cleanAlphaNum(AgentState.currentGoal)

        val senderMatches = when {
            targetSender.isEmpty() -> true
            AgentState.expectedSender.trim().startsWith("@") -> true
            lowerTitle.isEmpty() -> false
            lowerTitle == targetSender -> true
            lowerTitle.contains(targetSender) || (lowerTitle.length >= 2 && targetSender.contains(lowerTitle)) -> true
            targetSender.length >= 4 && lowerTitle.startsWith(targetSender.take(4)) -> true
            lowerTitle.length >= 4 && goalLower.contains(lowerTitle.take(4)) -> true
            else -> false
        }

        if (!senderMatches) {
            AgentState.addLog("Пуш от «$title» пропущен (ожидаю: ${AgentState.expectedSender})")
            return
        }

        if (lastHandledKey.getAndSet(dedupKey) == dedupKey) return
        AgentState.addLog("Получен ответ от «$title»: $text")

        // 1. Приоритет: прямой переход в диалог через contentIntent самого уведомления
        var opened = false
        if (contentIntent != null) {
            try {
                contentIntent.send()
                opened = true
            } catch (_: Exception) {}
        }

        // 2. Резерв: если в исходной задаче был @username, открываем диалог по диплинку
        if (!opened && pkg in tgFamily) {
            val usernameMatch = USERNAME_REGEX.find(AgentState.currentGoal)
            if (usernameMatch != null) {
                try {
                    val uri = android.net.Uri.parse("tg://resolve?domain=${usernameMatch.groupValues[1]}")
                    val dlIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                        setPackage(pkg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(dlIntent)
                    opened = true
                } catch (_: Exception) {}
            }
        }

        // 3. Резерв: обычный запуск мессенджера
        if (!opened) {
            try {
                val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launchIntent)
                }
            } catch (_: Exception) {}
        }

        AgentAccessibilityService.instance?.startGoal(
            goal = AgentState.currentGoal,
            incomingReply = "$title: $text"
        )
    }

    fun reset() {
        lastHandledKey.set("")
    }
}
