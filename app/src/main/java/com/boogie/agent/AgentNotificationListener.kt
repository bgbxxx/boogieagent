package com.boogie.agent

import android.app.Notification
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class AgentNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        if (AgentState.status.value == Status.WAITING_FOR_REPLY) {
            AgentState.addLog("Служба уведомлений подключена")
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (AgentState.status.value != Status.WAITING_FOR_REPLY) return

        val pkg = sbn.packageName ?: return
        if (pkg == packageName || sbn.isOngoing) return
        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val extras = notification.extras ?: return

        var title = (extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: extras.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim() ?: ""

        var text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim() ?: ""

        if (text.isBlank()) {
            @Suppress("DEPRECATION")
            val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            if (!messages.isNullOrEmpty()) {
                val lastBundle = messages.last() as? Bundle
                val msgText = lastBundle?.getCharSequence("text")?.toString()?.trim() ?: ""
                val sender = lastBundle?.getCharSequence("sender")?.toString()?.trim() ?: ""
                if (msgText.isNotEmpty()) text = msgText
                if (title.isBlank() && sender.isNotEmpty()) title = sender
            }
        }

        NotificationWatchdog.onIncomingNotification(
            context = this,
            pkg = pkg,
            rawTitle = title,
            rawText = text,
            contentIntent = notification.contentIntent
        )
    }
}
