package com.boogie.agent

import android.app.Notification
import android.content.Intent
import android.os.Parcelable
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
        var title = (extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: extras.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim() ?: ""

        var text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim() ?: ""

        // Разбираем MessagingStyle (используется в ExteraGram и свежем Telegram)
        if (text.isBlank()) {
            @Suppress("DEPRECATION")
            val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            if (!messages.isNullOrEmpty()) {
                val lastBundle = messages.last() as? android.os.Bundle
                val msgText = lastBundle?.getCharSequence("text")?.toString()?.trim() ?: ""
                val sender = lastBundle?.getCharSequence("sender")?.toString()?.trim() ?: ""
                if (msgText.isNotEmpty()) text = msgText
                if (title.isBlank() && sender.isNotEmpty()) title = sender
            }
        }

        if (text.isBlank()) return
        if (title.equals("Telegram", ignoreCase = true) || title.equals("ExteraGram", ignoreCase = true)) return

        val targetSender = AgentState.expectedSender.trim().lowercase()
        val lowerTitle = title.lowercase()
        val senderMatches = when {
            targetSender.isEmpty() -> true
            targetSender.startsWith("@") -> true
            lowerTitle.contains(targetSender) -> true
            targetSender.length >= 3 && lowerTitle.contains(targetSender.take(3)) -> true
            else -> false
        }

        if (senderMatches) {
            AgentState.addLog("Перехватил пуш от «$title»: $text")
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
