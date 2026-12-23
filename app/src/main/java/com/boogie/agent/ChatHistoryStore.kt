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
    val attachments: List<ChatAttachment> = emptyList(),
    val id: String = UUID.randomUUID().toString(),
    val modelUsed: String = "",
    val latencyMs: Long = 0L,
    val isFallback: Boolean = false,
    val searchQueries: List<String> = emptyList(),
    val stepsCount: Int = 0
)

data class ChatSession(
    val id: String,
    var title: String,
    val createdAt: Long,
    var updatedAt: Long,
    val messages: MutableList<ChatMessage>,
    var isPinned: Boolean = false
)

data class ParsedLogMeta(
    val modelUsed: String = "",
    val latencyMs: Long = 0L,
    val isFallback: Boolean = false,
    val searchQueries: List<String> = emptyList(),
    val stepsCount: Int = 0
)

object ChatHistoryStore {
    private const val FILE_NAME = "niobi_sessions.json"
    private const val MAX_SESSIONS = 60
    private const val MAX_LOG_CHARS = 80_000

    private val lock = Any()
    private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var cache: MutableList<ChatSession>? = null

    private val CHAT_200_REGEX = Regex("""\[CHAT-API\]\s*<-\s*HTTP\s+200\s*\((\d+)ms\)\s*;\s*([^;\n]+)""")
    private val AGENT_200_REGEX = Regex("""\[API\]\s*<-\s*HTTP\s+200\s*\((\d+)ms\)\s*;\s*([^;\n]+)""")
    private val SEARCH_Q_REGEX = Regex("""\[CHAT-SEARCH\]\s*запросы:\s*(.+)""")
    private val DONE_STEPS_REGEX = Regex("""\[(?:DONE|STOP)\]\s*(?:reason=[^|]+\|\s*)?steps=(\d+)""")
    private val WHITESPACE_REGEX: Regex = Regex("\\s+")

    private fun sortSessionsLocked(list: MutableList<ChatSession>) {
        list.sortWith(
            compareByDescending<ChatSession> { it.isPinned }
                .thenByDescending { it.updatedAt }
        )
    }

    fun parseMetaFromLogs(logs: String): ParsedLogMeta {
        if (logs.isBlank()) return ParsedLogMeta()
        val chatMatch = CHAT_200_REGEX.findAll(logs).lastOrNull()
        val agentMatches = AGENT_200_REGEX.findAll(logs).toList()
        val model = chatMatch?.groupValues?.getOrNull(2)?.trim()
            ?: agentMatches.lastOrNull()?.groupValues?.getOrNull(2)?.trim()
            ?: ""
        val latency = chatMatch?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?: agentMatches.sumOf { it.groupValues.getOrNull(1)?.toLongOrNull() ?: 0L }
        val isFallback = logs.contains("[CHAT-FALLBACK]") ||
            logs.contains("[CHAT-PROVIDER]") ||
            logs.contains("[API-PROVIDER]") ||
            logs.contains("временный фоллбэк")
        val queries = SEARCH_Q_REGEX.findAll(logs)
            .flatMap { it.groupValues[1].split("|").asSequence() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        val steps = DONE_STEPS_REGEX.findAll(logs).lastOrNull()?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        return ParsedLogMeta(
            modelUsed = model,
            latencyMs = latency,
            isFallback = isFallback,
            searchQueries = queries,
            stepsCount = steps
        )
    }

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
        sortSessionsLocked(loaded)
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
                val jsonBytes = arr.toString().toByteArray(Charsets.UTF_8)
                val file = getFile(appCtx)
                val tmp = File(file.parentFile, "$FILE_NAME.tmp")
                java.io.FileOutputStream(tmp).use { fos ->
                    fos.write(jsonBytes)
                    fos.flush()
                    try { fos.fd.sync() } catch (_: Exception) {}
                }
                if (!tmp.renameTo(file)) {
                    java.io.FileOutputStream(file).use { fos ->
                        fos.write(jsonBytes)
                        fos.flush()
                        try { fos.fd.sync() } catch (_: Exception) {}
                    }
                    tmp.delete()
                }
            } catch (_: Exception) {}
        }
    }

    private fun sessionToJson(s: ChatSession): JSONObject {
        val msgs = JSONArray()
        s.messages.forEach { m ->
            msgs.put(JSONObject().apply {
                put("id", m.id)
                put("role", m.role)
                put("header", m.header)
                put("body", m.body)
                put("detailedLogs", m.detailedLogs.take(MAX_LOG_CHARS))
                put("timestamp", m.timestamp)
                if (m.modelUsed.isNotBlank()) put("modelUsed", m.modelUsed)
                if (m.latencyMs > 0L) put("latencyMs", m.latencyMs)
                if (m.isFallback) put("isFallback", true)
                if (m.stepsCount > 0) put("stepsCount", m.stepsCount)
                if (m.searchQueries.isNotEmpty()) {
                    val qArr = JSONArray()
                    m.searchQueries.forEach { qArr.put(it) }
                    put("searchQueries", qArr)
                }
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
            if (s.isPinned) put("isPinned", true)
            put("messages", msgs)
        }
    }

    private fun sessionFromJson(obj: JSONObject): ChatSession {
        val id = obj.optString("id", "").ifBlank { UUID.randomUUID().toString() }
        val title = obj.optString("title", "Новый чат").ifBlank { "Новый чат" }
        val createdAt = obj.optLong("createdAt", System.currentTimeMillis())
        val updatedAt = obj.optLong("updatedAt", createdAt)
        val isPinned = obj.optBoolean("isPinned", false)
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
                val qList = mutableListOf<String>()
                val qArr = m.optJSONArray("searchQueries")
                if (qArr != null) {
                    for (j in 0 until qArr.length()) {
                        val q = qArr.optString(j, "").trim()
                        if (q.isNotEmpty()) qList.add(q)
                    }
                }
                val msgId = m.optString("id", "").ifBlank { UUID.randomUUID().toString() }
                msgs.add(
                    ChatMessage(
                        role = m.optString("role", "agent"),
                        header = m.optString("header", ""),
                        body = m.optString("body", ""),
                        detailedLogs = m.optString("detailedLogs", ""),
                        timestamp = m.optLong("timestamp", updatedAt),
                        attachments = attList,
                        id = msgId,
                        modelUsed = m.optString("modelUsed", ""),
                        latencyMs = m.optLong("latencyMs", 0L),
                        isFallback = m.optBoolean("isFallback", false),
                        searchQueries = qList,
                        stepsCount = m.optInt("stepsCount", 0)
                    )
                )
            }
        }
        return ChatSession(id, title, createdAt, updatedAt, msgs, isPinned)
    }

    fun getAllSessions(context: Context): List<ChatSession> = synchronized(lock) {
        ensureLoaded(context).map { it.copy(messages = it.messages.toMutableList()) }
    }

    fun getSession(context: Context, sessionId: String): ChatSession? = synchronized(lock) {
        ensureLoaded(context).firstOrNull { it.id == sessionId }
            ?.let { it.copy(messages = it.messages.toMutableList()) }
    }

    fun togglePinSession(context: Context, sessionId: String): Boolean = synchronized(lock) {
        val list = ensureLoaded(context)
        val session = list.firstOrNull { it.id == sessionId } ?: return false
        session.isPinned = !session.isPinned
        sortSessionsLocked(list)
        persistLocked(context, list)
        session.isPinned
    }

    fun renameSession(context: Context, sessionId: String, newTitle: String): Boolean = synchronized(lock) {
        val clean = newTitle.replace("\n", " ").replace(WHITESPACE_REGEX, " ").trim().take(52)
        if (clean.isEmpty()) return false
        val list = ensureLoaded(context)
        val session = list.firstOrNull { it.id == sessionId } ?: return false
        session.title = clean
        persistLocked(context, list)
        true
    }

    fun createNewSession(context: Context): ChatSession {
        synchronized(lock) {
            val list = ensureLoaded(context)
            val existingEmpty = list.firstOrNull { it.messages.isEmpty() }
            if (existingEmpty != null) {
                existingEmpty.updatedAt = System.currentTimeMillis()
                sortSessionsLocked(list)
                persistLocked(context, list)
                return existingEmpty.copy(messages = mutableListOf())
            }
            val now = System.currentTimeMillis()
            val fresh = ChatSession(UUID.randomUUID().toString(), "Новый чат", now, now, mutableListOf())
            list.add(0, fresh)
            sortSessionsLocked(list)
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
        attachments: List<ChatAttachment> = emptyList(),
        messageId: String = UUID.randomUUID().toString()
    ): ChatMessage {
        synchronized(lock) {
            val list = ensureLoaded(context)
            val now = System.currentTimeMillis()
            val session = list.firstOrNull { it.id == sessionId } ?: ChatSession(
                sessionId, "Новый чат", now, now, mutableListOf()
            ).also { list.add(0, it) }

            if (session.title == "Новый чат" || session.messages.none { it.role == "user" }) {
                val fallbackAtt = attachments.firstOrNull()?.let { if (it.isImage) "Фото: ${it.name}" else "Файл: ${it.name}" }.orEmpty()
                val cleanTitle = text.replace("\n", " ").replace(WHITESPACE_REGEX, " ").trim().ifEmpty { fallbackAtt }
                session.title = if (cleanTitle.length > 38) cleanTitle.take(38) + "…" else cleanTitle.ifEmpty { "Чат" }
            }
            val msg = ChatMessage(
                role = "user",
                body = text,
                timestamp = now,
                attachments = attachments,
                id = messageId
            )
            session.messages.add(msg)
            session.updatedAt = now
            sortSessionsLocked(list)
            persistLocked(context, list)
            return msg
        }
    }

    fun appendAgentReport(
        context: Context,
        sessionId: String,
        header: String,
        body: String,
        detailedLogs: String,
        attachments: List<ChatAttachment> = emptyList(),
        modelUsed: String = "",
        latencyMs: Long = 0L,
        isFallback: Boolean = false,
        searchQueries: List<String> = emptyList(),
        stepsCount: Int = 0,
        messageId: String = UUID.randomUUID().toString()
    ): ChatMessage? {
        synchronized(lock) {
            val list = ensureLoaded(context)
            val now = System.currentTimeMillis()
            val session = list.firstOrNull { it.id == sessionId } ?: return null
            val msg = ChatMessage(
                role = "agent",
                header = header,
                body = body,
                detailedLogs = detailedLogs.take(MAX_LOG_CHARS),
                timestamp = now,
                attachments = attachments,
                id = messageId,
                modelUsed = modelUsed,
                latencyMs = latencyMs,
                isFallback = isFallback,
                searchQueries = searchQueries,
                stepsCount = stepsCount
            )
            session.messages.add(msg)
            session.updatedAt = now
            sortSessionsLocked(list)
            persistLocked(context, list)
            return msg
        }
    }

    fun replaceLastAgentReport(
        context: Context,
        sessionId: String,
        header: String,
        body: String,
        detailedLogs: String,
        attachments: List<ChatAttachment> = emptyList(),
        modelUsed: String = "",
        latencyMs: Long = 0L,
        isFallback: Boolean = false,
        searchQueries: List<String> = emptyList(),
        stepsCount: Int = 0
    ): ChatMessage? {
        synchronized(lock) {
            val list = ensureLoaded(context)
            val now = System.currentTimeMillis()
            val session = list.firstOrNull { it.id == sessionId } ?: return null
            val lastIdx = session.messages.indexOfLast { it.role != "user" }
            val reuseId = if (lastIdx >= 0 && lastIdx == session.messages.lastIndex) {
                session.messages[lastIdx].id
            } else {
                UUID.randomUUID().toString()
            }
            val updatedMsg = ChatMessage(
                role = "agent",
                header = header,
                body = body,
                detailedLogs = detailedLogs.take(MAX_LOG_CHARS),
                timestamp = now,
                attachments = attachments,
                id = reuseId,
                modelUsed = modelUsed,
                latencyMs = latencyMs,
                isFallback = isFallback,
                searchQueries = searchQueries,
                stepsCount = stepsCount
            )
            if (lastIdx >= 0 && lastIdx == session.messages.lastIndex) {
                session.messages[lastIdx] = updatedMsg
            } else {
                session.messages.add(updatedMsg)
            }
            session.updatedAt = now
            sortSessionsLocked(list)
            persistLocked(context, list)
            return updatedMsg
        }
    }

    fun deleteMessage(context: Context, sessionId: String, messageId: String): ChatSession? {
        synchronized(lock) {
            val list = ensureLoaded(context)
            val session = list.firstOrNull { it.id == sessionId } ?: return null
            val removed = session.messages.filter { it.id == messageId }
            if (removed.isEmpty()) return session.copy(messages = session.messages.toMutableList())
            session.messages.removeAll { it.id == messageId }
            session.updatedAt = System.currentTimeMillis()
            persistLocked(context, list)
            cleanupOrphanAttachmentsFromMessagesAsync(context, list, removed)
            return session.copy(messages = session.messages.toMutableList())
        }
    }

    fun truncateFromMessage(
        context: Context,
        sessionId: String,
        messageId: String,
        includeTarget: Boolean = true
    ): ChatSession? {
        synchronized(lock) {
            val list = ensureLoaded(context)
            val session = list.firstOrNull { it.id == sessionId } ?: return null
            val idx = session.messages.indexOfFirst { it.id == messageId }
            if (idx < 0) return session.copy(messages = session.messages.toMutableList())
            val cutStart = if (includeTarget) idx else idx + 1
            if (cutStart < session.messages.size) {
                val removed = session.messages.subList(cutStart, session.messages.size).toList()
                session.messages.subList(cutStart, session.messages.size).clear()
                session.updatedAt = System.currentTimeMillis()
                persistLocked(context, list)
                cleanupOrphanAttachmentsFromMessagesAsync(context, list, removed)
            }
            return session.copy(messages = session.messages.toMutableList())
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
            val cleanTitle = title.replace("\n", " ").replace(WHITESPACE_REGEX, " ").trim()
                .let { if (it.length > 42) it.take(42) + "…" else it }
                .ifEmpty {
                    val firstUser = messages.firstOrNull { it.role == "user" }?.body
                        ?.replace("\n", " ")?.replace(WHITESPACE_REGEX, " ")?.trim().orEmpty()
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
            sortSessionsLocked(list)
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
        val removedMsgs = removed.flatMap { it.messages }
        cleanupOrphanAttachmentsFromMessagesAsync(context, remaining, removedMsgs)
    }

    private fun cleanupOrphanAttachmentsFromMessagesAsync(
        context: Context,
        remaining: List<ChatSession>,
        removedMessages: List<ChatMessage>
    ) {
        val appCtx = context.applicationContext
        val keptPaths = remaining.asSequence()
            .flatMap { it.messages.asSequence() }
            .flatMap { it.attachments.asSequence() }
            .map { it.localPath }
            .toHashSet()
        val toDelete = removedMessages.asSequence()
            .flatMap { it.attachments.asSequence() }
            .map { it.localPath }
            .filter { it.isNotBlank() && it !in keptPaths }
            .distinct()
            .toList()
        if (toDelete.isEmpty()) return
        ioExecutor.execute {
            val attachDirCanon = File(appCtx.filesDir, "attachments").canonicalPath + File.separator
            for (path in toDelete) {
                try {
                    val f = File(path)
                    if (f.canonicalPath.startsWith(attachDirCanon) && f.exists()) {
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
                if (incoming.updatedAt >= list[idx].updatedAt) {
                    list[idx] = incoming.copy(isPinned = incoming.isPinned || list[idx].isPinned)
                }
            } else {
                list.add(incoming)
            }
            imported++
        }
        sortSessionsLocked(list)
        val dropped = if (list.size > MAX_SESSIONS) {
            list.subList(MAX_SESSIONS, list.size).toList().also { list.subList(MAX_SESSIONS, list.size).clear() }
        } else emptyList()
        persistLocked(context, list)
        if (dropped.isNotEmpty()) cleanupOrphanAttachmentsAsync(context, list, dropped)
        imported
    }
}
