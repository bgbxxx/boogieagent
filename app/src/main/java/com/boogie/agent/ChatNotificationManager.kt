package com.boogie.agent

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlin.math.abs

object ChatNotificationManager {
    private const val CHANNEL_ID = "niobi_chat_replies_v1"
    private const val CHANNEL_NAME = "Ответы Niobi"
    private const val NOTIF_ID_BASE = 2200
    private const val NOTIF_ID_SPAN = 50_000
    private const val ERROR_ACCENT_COLOR = 0xFFFF1724.toInt()

    @Volatile private var foregroundActivityName: String? = null
    @Volatile private var activeMainSessionId: String = ""
    @Volatile private var activeAssistSessionId: String = ""

    private val fencedCodeRegex = Regex("""```[a-zA-Z0-9_+-]*\s*""")
    private val mdLinkRegex = Regex("""\[([^\]]+)\]\(([^)]+)\)""")
    private val mdHeadingRegex = Regex("""(?m)^\s{0,3}#{1,6}\s+""")
    private val mdQuoteRegex = Regex("""(?m)^\s*>\s?""")
    private val mdFormatRegex = Regex("""[*_~`]+""")
    private val markerTagRegex = Regex("""\[\[\s*(?:SWITCH_TO_AGENT|MEMORY|WEB_SEARCH|GEN_IMAGE)\b[^\]]*\]\]""", RegexOption.IGNORE_CASE)
    private val multiSpaceRegex = Regex("""[ \t]+""")
    private val multiNewlineRegex = Regex("""\n{2,}""")

    fun onActivityResumed(activity: Activity) {
        val name = activity.javaClass.simpleName
        foregroundActivityName = name
        if (name == "MainActivity" && activeMainSessionId.isNotBlank()) {
            cancelForSession(activity, activeMainSessionId)
        } else if (name == "AssistOverlayActivity" && activeAssistSessionId.isNotBlank()) {
            cancelForSession(activity, activeAssistSessionId)
        }
    }

    fun onActivityPaused(activity: Activity) {
        if (foregroundActivityName == activity.javaClass.simpleName) {
            foregroundActivityName = null
        }
    }

    fun setActiveMainSession(context: Context, sessionId: String) {
        activeMainSessionId = sessionId
        if (sessionId.isNotBlank()) {
            cancelForSession(context, sessionId)
        }
    }

    fun setActiveAssistSession(context: Context, sessionId: String) {
        activeAssistSessionId = sessionId
        if (sessionId.isNotBlank()) {
            cancelForSession(context, sessionId)
        }
    }

    fun clearActiveAssistSession(sessionId: String? = null) {
        if (sessionId == null || activeAssistSessionId == sessionId) {
            activeAssistSessionId = ""
        }
    }

    fun isDeviceLockedOrScreenOff(context: Context): Boolean {
        val appCtx = context.applicationContext
        val pm = try {
            appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        } catch (_: Exception) {
            null
        }
        if (pm != null && !pm.isInteractive) return true

        val km = try {
            appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        } catch (_: Exception) {
            null
        }
        return km?.isKeyguardLocked == true
    }

    fun isSessionVisibleInForeground(context: Context, sessionId: String): Boolean {
        if (sessionId.isBlank()) return false
        if (isDeviceLockedOrScreenOff(context)) return false
        val fg = foregroundActivityName ?: return false
        return (fg == "MainActivity" && activeMainSessionId == sessionId) ||
            (fg == "AssistOverlayActivity" && activeAssistSessionId == sessionId)
    }

    private fun notificationIdForSession(sessionId: String): Int {
        val h = abs(sessionId.hashCode() and 0x7FFFFFFF)
        return NOTIF_ID_BASE + (h % NOTIF_ID_SPAN)
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing != null) return
            val ch = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Уведомления о завершении фоновой генерации ответов и ошибках"
                enableVibration(true)
                setShowBadge(true)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun cleanPreviewText(raw: String, isError: Boolean): Pair<String, String> {
        val cleaned = raw
            .replace("\r\n", "\n")
            .replace(markerTagRegex, "")
            .replace(fencedCodeRegex, "")
            .replace(mdLinkRegex, "$1")
            .replace(mdHeadingRegex, "")
            .replace(mdQuoteRegex, "")
            .replace(mdFormatRegex, "")
            .replace(multiSpaceRegex, " ")
            .replace(multiNewlineRegex, "\n")
            .trim()

        if (cleaned.isEmpty()) {
            val fallback = if (isError) "Не удалось получить ответ" else "Ответ готов • нажми, чтобы открыть"
            return fallback to fallback
        }

        val oneLine = cleaned.replace("\n", " ").replace(multiSpaceRegex, " ").trim()
        val shortPreview = if (oneLine.length > 140) oneLine.take(139).trimEnd() + "…" else oneLine
        val bigPreview = if (cleaned.length > 380) cleaned.take(379).trimEnd() + "…" else cleaned
        return shortPreview to bigPreview
    }

    fun notifyGenerationFinishedIfBackground(
        context: Context,
        sessionId: String,
        isError: Boolean,
        header: String,
        replyText: String
    ) {
        if (sessionId.isBlank()) return
        val appCtx = context.applicationContext
        if (isSessionVisibleInForeground(appCtx, sessionId)) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appCtx,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        try {
            ensureChannel(appCtx)
            val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return
            val notifId = notificationIdForSession(sessionId)

            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(MainActivity.EXTRA_OPEN_SESSION_ID, sessionId)
            }
            val pendingIntent = PendingIntent.getActivity(
                appCtx,
                notifId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val (shortPreview, bigPreview) = cleanPreviewText(replyText, isError)
            val title = if (isError) {
                if (header.startsWith("Ошибка", ignoreCase = true) && header.length <= 36) header
                else "Ошибка ответа Niobi"
            } else {
                "Niobi ответил"
            }
            val accent = if (isError) ERROR_ACCENT_COLOR else DynamicTheme.getPalette(appCtx).primary

            val builder = NotificationCompat.Builder(appCtx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setColor(accent)
                .setContentTitle(title)
                .setContentText(shortPreview)
                .setStyle(NotificationCompat.BigTextStyle().bigText(bigPreview))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(if (isError) NotificationCompat.CATEGORY_ERROR else NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

            if (!isError && header.isNotBlank() && !header.equals("Niobi", ignoreCase = true)) {
                builder.setSubText(header.take(40))
            }

            nm.notify(notifId, builder.build())
        } catch (_: Throwable) {}
    }

    fun cancelForSession(context: Context, sessionId: String) {
        if (sessionId.isBlank()) return
        try {
            val nm = context.applicationContext.getSystemService(NotificationManager::class.java) ?: return
            nm.cancel(notificationIdForSession(sessionId))
        } catch (_: Exception) {}
    }
}
