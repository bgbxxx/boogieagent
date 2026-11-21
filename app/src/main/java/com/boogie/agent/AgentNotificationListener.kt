package com.boogie.agent

import android.app.Notification
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class AgentNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (AgentState.status.value != Status.WAITING_FOR_REPLY) return

        val pkg = sbn.packageName ?: return
        val expectedPkg = AgentState.expectedPackage
        if (expectedPkg.isNotEmpty() && pkg != expectedPkg) return

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""

        if (title.isBlank() || text.isBlank()) return

        val targetSender = AgentState.expectedSender.trim().lowercase()
        if (targetSender.isEmpty() || title.lowercase().contains(targetSender)) {
            val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
            }
            AgentAccessibilityService.instance?.startGoal(
                goal = AgentState.currentGoal,
                incomingReply = "$title: $text"
            )
        }
    }
}
