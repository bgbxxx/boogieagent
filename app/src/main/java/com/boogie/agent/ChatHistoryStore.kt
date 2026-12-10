package com.boogie.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class ChatMessage(
    val role: String,
    val header: String = "",
    val body: String = "",
    val detailedLogs: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    val attachments: List<ChatAttachment> = emptyList()
)

data class ChatSession(
    val id: String,
    var title: String,
    val createdAt: Long,
    var updatedAt: Long,
    val messages: MutableList<ChatMessage>
)

object ChatHistoryStore {
    private const val FILE_NAME = "niobi_sessions.json"
    private const val MAX_SESSIONS = 60
    private const val MAX_LOG_CHARS = 80_000

    private val lock = Any()
    private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var cache: MutableList<ChatSession>? = null

    private fun getFile(context: Context): File = File(context.applicationContext.filesDir, FILE_NAME)

    private fun ensureLoaded(context: Context): MutableList<ChatSession> {
        cache?.let { return it }
        val file = getFile(context)
        val loaded = mutableListOf<ChatSession>()
        if (file.exists()) {
            try {
                val arr = JSONArray(file.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { loaded.add(sessionFromJson(it)) }
                }
            } catch (_: Exception) {}
        }
        loaded.sortByDescending { it.updatedAt }
        cache = loaded
        return loaded
    }

    private fun persistLocked(context: Context, list: List<ChatSession>) {
        val appCtx = context.applicationContext
        val snapshot = list.take(MAX_SESSIONS).map { it.copy(messages = it.messages.toMutableList()) }
        ioExecutor.execute {
            try {
                val arr = JSONArray()
                snapshot.forEach { arr.put(sessionToJson(it)) }
                val file = getFile(appCtx)
                val tmp = File(file.parentFile, "$FILE_NAME.tmp")
                tmp.writeText(arr.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(arr.toString(), Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {}
        }
    }

    private fun sessionToJson(s: ChatSession): JSONObject {
        val msgs = JSONArray()
        s.messages.forEach { m ->
            msgs.put(JSONObject().apply {
                put("role", m.role)
                put("header", m.header)
                put("body", m.body)
                put("detailedLogs", m.detailedLogs.take(MAX_LOG_CHARS))
                put("timestamp", m.timestamp)
                if (m.attachments.isNotEmpty()) {
                    val attArr = JSONArray()
                    m.attachments.forEach { attArr.put(it.toJson()) }
                    put("attachments", attArr)
                }
            })
        }
        return JSONObject().apply {
            put("id", s.id)
            put("title", s.title)
            put("createdAt", s.createdAt)
            put("updatedAt", s.updatedAt)
            put("messages", msgs)
        }
    }

    private fun sessionFromJson(obj: JSONObject): ChatSession {
        val id = obj.optString("id", "").ifBlank { UUID.randomUUID().toString() }
        val title = obj.optString("title", "Новый чат").ifBlank { "Новый чат" }
        val createdAt = obj.optLong("createdAt", System.currentTimeMillis())
        val updatedAt = obj.optLong("updatedAt", createdAt)
        val msgs = mutableListOf<ChatMessage>()
        val arr = obj.optJSONArray("messages")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val attList = mutableListOf<ChatAttachment>()
                val attArr = m.optJSONArray("attachments")
                if (attArr != null) {
                    for (j in 0 until attArr.length()) {
                        attArr.optJSONObject(j)?.let { ChatAttachment.fromJson(it) }?.let { attList.add(it) }
                    }
                }
                msgs.add(
                    ChatMessage(
                        role = m.optString("role", "agent"),
                        header = m.optString("header", ""),
                        body = m.optString("body", ""),
                        detailedLogs = m.optString("detailedLogs", ""),
                        timestamp = m.optLong("timestamp", updatedAt),
                        attachments = attList
                    )
                )
            }
        }
        return ChatSession(id, title, createdAt, updatedAt, msgs)
    }

    fun getAllSessions(context: Context): List<ChatSession> = synchronized(lock) {
        ensureLoaded(context).map { it.copy(messages = it.messages.toMutableList()) }
    }

    fun getSession(context: Context, sessionId: String): ChatSession? = synchronized(lock) {
        ensureLoaded(context).firstOrNull { it.id == sessionId }
            ?.let { it.copy(messages = it.messages.toMutableList()) }
    }

    fun createNewSession(context: Context): ChatSession {
        synchronized(lock) {
            val list = ensureLoaded(context)
            val existingEmpty = list.firstOrNull { it.messages.isEmpty() }
            if (existingEmpty != null) {
                existingEmpty.updatedAt = System.currentTimeMillis()
                list.sortByDescending { it.updatedAt }
                persistLocked(context, list)
                return existingEmpty.copy(messages = mutableListOf())
            }
            val now = System.currentTimeMillis()
            val fresh = ChatSession(UUID.randomUUID().toString(), "Новый чат", now, now, mutableListOf())
            list.add(0, fresh)
            val dropped = if (list.size > MAX_SESSIONS) {
                list.subList(MAX_SESSIONS, list.size).toList().also { list.subList(MAX_SESSIONS, list.size).clear() }
            } else emptyList()
            persistLocked(context, list)
            if (dropped.isNotEmpty()) cleanupOrphanAttachmentsAsync(context, list, dropped)
            return fresh.copy(messages = mutableListOf())
        }
    }

    fun getOrCreateActiveSession(context: Context, preferredId: String): ChatSession {
        synchronized(lock) {
            val list = ensureLoaded(context)
            val found = if (preferredId.isNotBlank()) list.firstOrNull { it.id == preferredId } else null
            if (found != null) return found.copy(messages = found.messages.toMutableList())
            if (list.isNotEmpty()) return list.first().copy(messages = list.first().messages.toMutableList())
            val now = System.currentTimeMillis()
            val fresh = ChatSession(UUID.randomUUID().toString(), "Новый чат", now, now, mutableListOf())
            list.add(0, fresh)
            persistLocked(context, list)
            return fresh.copy(messages = mutableListOf())
        }
    }

    fun appendUserMessage(
        context: Context,
        sessionId: String,
        text: String,
        attachments: List<ChatAttachment> = emptyList()
    ) {
        synchronized(lock) {
            val list = ensureLoaded(context)
            val now = System.currentTimeMillis()
            val session = list.firstOrNull { it.id == sessionId } ?: ChatSession(
                sessionId, "Новый чат", now, now, mutableListOf()
            ).also { list.add(0, it) }

            if (session.title == "Новый чат" || session.messages.none { it.role == "user" }) {
                val fallbackAtt = attachments.firstOrNull()?.let { if (it.isImage) "Фото: ${it.name}" else "Файл: ${it.name}" }.orEmpty()
                val cleanTitle = text.replace("\n", " ").replace(Regex("\\s+"), " ").trim().ifEmpty { fallbackAtt }
                session.title = if (cleanTitle.length > 38) cleanTitle.take(38) + "…" else cleanTitle.ifEmpty { "Чат" }
            }
            session.messages.add(ChatMessage(role = "user", body = text, timestamp = now, attachments = attachments))
            session.updatedAt = now
            list.sortByDescending { it.updatedAt }
            persistLocked(context, list)
        }
    }

    fun appendAgentReport(
        context: Context,
        sessionId: String,
        header: String,
        body: String,
        detailedLogs: String,
        attachments: List<ChatAttachment> = emptyList()
    ) {
        synchronized(lock) {
            val list = ensureLoaded(context)
            val now = System.currentTimeMillis()
            val session = list.firstOrNull { it.id == sessionId } ?: return
            session.messages.add(
                ChatMessage("agent", header, body, detailedLogs.take(MAX_LOG_CHARS), now, attachments)
            )
            session.updatedAt = now
            list.sortByDescending { it.updatedAt }
            persistLocked(context, list)
        }
    }

    fun replaceLastAgentReport(
        context: Context,
        sessionId: String,
        header: String,
        body: String,
        detailedLogs: String,
        attachments: List<ChatAttachment> = emptyList()
    ) {
        synchronized(lock) {
            val list = ensureLoaded(context)
            val now = System.currentTimeMillis()
            val session = list.firstOrNull { it.id == sessionId } ?: return
            val updatedMsg = ChatMessage("agent", header, body, detailedLogs.take(MAX_LOG_CHARS), now, attachments)
            val lastIdx = session.messages.indexOfLast { it.role != "user" }
            if (lastIdx >= 0 && lastIdx == session.messages.lastIndex) {
                session.messages[lastIdx] = updatedMsg
            } else {
                session.messages.add(updatedMsg)
            }
            session.updatedAt = now
            list.sortByDescending { it.updatedAt }
            persistLocked(context, list)
        }
    }

    fun importExternalSession(
        context: Context,
        title: String,
        messages: List<ChatMessage>
    ): ChatSession {
        synchronized(lock) {
            val list = ensureLoaded(context)
            val now = System.currentTimeMillis()
            val cleanTitle = title.replace("\n", " ").replace(Regex("\\s+"), " ").trim()
                .let { if (it.length > 42) it.take(42) + "…" else it }
                .ifEmpty {
                    val firstUser = messages.firstOrNull { it.role == "user" }?.body
                        ?.replace("\n", " ")?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
                    if (firstUser.length > 38) firstUser.take(38) + "…" else firstUser.ifEmpty { "Импорт из Gemini" }
                }
            val session = ChatSession(
                id = UUID.randomUUID().toString(),
                title = cleanTitle,
                createdAt = now,
                updatedAt = now,
                messages = messages.toMutableList()
            )
            list.add(0, session)
            val dropped = if (list.size > MAX_SESSIONS) {
                list.subList(MAX_SESSIONS, list.size).toList().also { list.subList(MAX_SESSIONS, list.size).clear() }
            } else emptyList()
            persistLocked(context, list)
            if (dropped.isNotEmpty()) cleanupOrphanAttachmentsAsync(context, list, dropped)
            return session.copy(messages = session.messages.toMutableList())
        }
    }

    fun deleteSession(context: Context, sessionId: String) {
        synchronized(lock) {
            val list = ensureLoaded(context)
            val removed = list.filter { it.id == sessionId }
            list.removeAll { it.id == sessionId }
            persistLocked(context, list)
            if (removed.isNotEmpty()) cleanupOrphanAttachmentsAsync(context, list, removed)
        }
    }

    private fun cleanupOrphanAttachmentsAsync(
        context: Context,
        remaining: List<ChatSession>,
        removed: List<ChatSession>
    ) {
        val appCtx = context.applicationContext
        val keptPaths = remaining.asSequence()
            .flatMap { it.messages.asSequence() }
            .flatMap { it.attachments.asSequence() }
            .map { it.localPath }
            .toHashSet()
        val toDelete = removed.asSequence()
            .flatMap { it.messages.asSequence() }
            .flatMap { it.attachments.asSequence() }
            .map { it.localPath }
            .filter { it.isNotBlank() && it !in keptPaths }
            .distinct()
            .toList()
        if (toDelete.isEmpty()) return
        ioExecutor.execute {
            val attachDirPath = File(appCtx.filesDir, "attachments").absolutePath
            for (path in toDelete) {
                try {
                    val f = File(path)
                    if (f.absolutePath.startsWith(attachDirPath) && f.exists()) {
                        f.delete()
                    }
                } catch (_: Exception) {}
            }
        }
    }

    fun exportToJsonArray(context: Context): JSONArray = synchronized(lock) {
        val arr = JSONArray()
        ensureLoaded(context).forEach { s ->
            if (s.messages.isNotEmpty()) arr.put(sessionToJson(s))
        }
        arr
    }

    fun importFromJsonArray(context: Context, arr: JSONArray): Int = synchronized(lock) {
        val list = ensureLoaded(context)
        var imported = 0
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val incoming = sessionFromJson(obj)
            val idx = list.indexOfFirst { it.id == incoming.id }
            if (idx >= 0) {
                if (incoming.updatedAt >= list[idx].updatedAt) list[idx] = incoming
            } else {
                list.add(incoming)
            }
            imported++
        }
        list.sortByDescending { it.updatedAt }
        val dropped = if (list.size > MAX_SESSIONS) {
            list.subList(MAX_SESSIONS, list.size).toList().also { list.subList(MAX_SESSIONS, list.size).clear() }
        } else emptyList()
        persistLocked(context, list)
        if (dropped.isNotEmpty()) cleanupOrphanAttachmentsAsync(context, list, dropped)
        imported
    }
}
