package com.boogie.agent

import android.app.Notification
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class AgentNotificationListener : NotificationListenerService() {

    private val tgFamily = setOf(
        "org.telegram.messenger",
        "com.exteragram.messenger",
        "org.thunderdog.challegram"
    )

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (AgentState.status.value != Status.WAITING_FOR_REPLY) return

        val pkg = sbn.packageName ?: return
        val expectedRaw = AgentState.expectedPackage.trim().lowercase()

        val packageMatches = when {
            expectedRaw.isEmpty() -> true
            expectedRaw.contains("telegram") || expectedRaw.contains("extera") || expectedRaw == "тг" || expectedRaw == "tg" -> pkg in tgFamily
            expectedRaw.contains("vk") || expectedRaw.contains("вк") -> pkg == "com.vkontakte.android"
            else -> pkg.lowercase().contains(expectedRaw)
        }
        if (!packageMatches) return

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""

        if (title.isBlank() || text.isBlank()) return
        // Игнорируем служебные сводки Telegram ("2 новых сообщения")
        if (title.equals("Telegram", ignoreCase = true) || title.equals("ExteraGram", ignoreCase = true)) return

        val targetSender = AgentState.expectedSender.trim().lowercase()
        val senderMatches = when {
            targetSender.isEmpty() -> true
            // Если в targetSender был @username, в заголовке пуша его не будет — принимаем входящее от чата
            targetSender.startsWith("@") -> true
            title.lowercase().contains(targetSender) -> true
            targetSender.length >= 3 && title.lowercase().contains(targetSender.take(3)) -> true
            else -> false
        }

        if (senderMatches) {
            try {
                val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launchIntent)
                }
            } catch (_: Exception) {}

            AgentAccessibilityService.instance?.startGoal(
                goal = AgentState.currentGoal,
                incomingReply = "$title: $text"
            )
        }
    }
}
