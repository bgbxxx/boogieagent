package com.boogie.agent

import android.content.Context

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class DirectChatResult(
    val reply: String,
    val detailedLogs: String,
    val isError: Boolean = false,
    val suggestSwitchToAgent: Boolean = false,
    val suggestedAgentGoal: String = "",
    val generatedAttachments: List<ChatAttachment> = emptyList(),
    val providerName: String = "Gemini",
    val modelUsed: String = "",
    val latencyMs: Long = 0L,
    val isFallback: Boolean = false,
    val searchQueries: List<String> = emptyList(),
    val memoryApplied: String = ""
)

object GeminiChatClient {
    private val keyCursor = AtomicInteger(0)
    @Volatile private var liveLogSnapshot: String = ""
    fun getLiveLogSnapshot(): String = liveLogSnapshot
    private val keyRateLimitedUntilMs get() = GeminiApiClient.keyRateLimitedUntilMs
    private val modelOverloadedUntilMs get() = GeminiApiClient.overloadedUntilMs
    private const val KEY_429_COOLDOWN_MS = 65_000L
    private const val KEY_DAILY_429_COOLDOWN_MS = 600_000L
    private const val MODEL_503_COOLDOWN_MS = 300_000L
    private const val MODEL_429_COOLDOWN_MS = 300_000L

    private val searchDisabledUntilMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val noThinkingChatModels = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private const val SEARCH_COOLDOWN_MS = 1_800_000L
    private const val MODEL_TRANSPORT_COOLDOWN_MS = 60_000L
    private const val HTTP1_FALLBACK_COOLDOWN_MS = 600_000L
    @Volatile private var forceHttp1UntilMs: Long = 0L
    private val SWITCH_AGENT_REGEX = Regex("""\[\[\s*SWITCH_TO_AGENT(?:\s*:\s*([^\]]*))?\s*\]\s*[^\w\s\]]{0,2}\s*\]""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val FILE_OPEN_LINE_REGEX = Regex("""^[ \t]*\[\[\s*FILE\s*:\s*([^\]\r\n]+?)\s*\]\][ \t]*(?:\r?\n|$)""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    private val FILE_OPEN_STREAM_REGEX = Regex("""^[ \t]*\[\[\s*FILE\s*:[^\r\n]*$""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    private val FILE_CLOSE_TAG_REGEX = Regex("""(?:\r?\n)?[ \t]*\[\[\s*/\s*FILE\s*\]\][ \t]*""", RegexOption.IGNORE_CASE)

    private data class ExtractedFileBlock(val name: String, val content: String)

    private fun unwrapOuterCodeFence(content: String): String {
        val trimmed = content.trim('\r', '\n')
        val openFence = Regex("""^```[a-zA-Z0-9_+-]*[ \t]*\r?\n""").find(trimmed) ?: return trimmed
        val closeFence = Regex("""\r?\n```[ \t]*$""").find(trimmed) ?: return trimmed
        if (closeFence.range.first < openFence.range.last) return trimmed
        val inner = trimmed.substring(openFence.range.last + 1, closeFence.range.first)
        return if (!Regex("""^```""", RegexOption.MULTILINE).containsMatchIn(inner)) inner else trimmed
    }

    private fun extractFileBlocks(
        raw: String,
        allowUnclosed: Boolean,
        replacement: ((String) -> String)? = null
    ): Pair<List<ExtractedFileBlock>, String> {
        val files = mutableListOf<ExtractedFileBlock>()
        val sb = StringBuilder(raw.length)
        var cursor = 0

        while (cursor < raw.length) {
            val openMatch = FILE_OPEN_LINE_REGEX.find(raw, cursor) ?: break
            val fname = openMatch.groupValues[1].trim().trim('`', '"', '\'')
            val contentStart = openMatch.range.last + 1
            val closeMatch = FILE_CLOSE_TAG_REGEX.find(raw, contentStart)
            val nextOpen = FILE_OPEN_LINE_REGEX.find(raw, contentStart)

            val hasValidClose = closeMatch != null && (nextOpen == null || closeMatch.range.first < nextOpen.range.first)
            if (hasValidClose) {
                sb.append(raw, cursor, openMatch.range.first)
                val body = unwrapOuterCodeFence(raw.substring(contentStart, closeMatch!!.range.first))
                if (fname.isNotEmpty()) {
                    files.add(ExtractedFileBlock(fname, body))
                    replacement?.let { sb.append(it(fname)) }
                }
                var nextPos = closeMatch.range.last + 1
                if (nextPos < raw.length && raw[nextPos] == '\r') nextPos++
                if (nextPos < raw.length && raw[nextPos] == '\n') nextPos++
                cursor = nextPos
            } else if (allowUnclosed) {
                val endPos = nextOpen?.range?.first ?: raw.length
                val body = unwrapOuterCodeFence(raw.substring(contentStart, endPos))
                sb.append(raw, cursor, openMatch.range.first)
                if (fname.isNotEmpty() && body.isNotBlank()) {
                    files.add(ExtractedFileBlock(fname, body))
                    replacement?.let { sb.append(it(fname)) }
                }
                cursor = endPos
            } else {
                break
            }
        }

        if (cursor < raw.length) {
            sb.append(raw, cursor, raw.length)
        }
        return files to sb.toString()
    }
    private val GEN_IMAGE_REGEX = Regex("""\[\[\s*GEN_IMAGE\s*:\s*([^\]]+)\s*\]\s*[^\w\s\]]{0,2}\s*\]""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val MEMORY_UPDATE_REGEX = Regex("""\[\[\s*MEMORY\s*:\s*([^\]]+)\s*\]\s*[^\w\s\]]{0,2}\s*\]""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val WEB_SEARCH_REGEX = Regex("""\[\[\s*WEB_SEARCH\s*:\s*([^\]]+)\s*\]\s*[^\w\s\]]{0,2}\s*\]""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val NO_INTERNET_REFUSAL_REGEX = Regex(
        """((нет|не\s+имею|отсутствует)\s+(прямого\s+)?доступа\s+(в|к)\s+(интернет|сети|актуальн|новост|данным\s+в\s+реальном\s+времени))|(не\s+могу\s+(получить|проверить|найти|сказать|узнать)\s+(актуальн|свеж|текущ))|(мои\s+знания\s+ограничены|база\s+знаний\s+ограничена|не\s+располагаю\s+актуальн)|((don't|do\s+not)\s+have\s+(access\s+to\s+)?(the\s+)?(internet|real-time|live|current)\s+(data|info|news|prices)?)""",
        RegexOption.IGNORE_CASE
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(24, TimeUnit.SECONDS)
        .writeTimeout(18, TimeUnit.SECONDS)
        .callTimeout(95, TimeUnit.SECONDS)
        .build()

    private val clientHttp1 by lazy {
        client.newBuilder()
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .build()
    }

    private fun resolveChatClient(timeoutMul: Float): OkHttpClient {
        val base = if (System.currentTimeMillis() < forceHttp1UntilMs) clientHttp1 else client
        return if (kotlin.math.abs(timeoutMul - 1.0f) > 0.02f) {
            base.newBuilder()
                .connectTimeout((base.connectTimeoutMillis * timeoutMul).toLong().coerceIn(3_000L, 60_000L), TimeUnit.MILLISECONDS)
                .readTimeout((base.readTimeoutMillis * timeoutMul).toLong().coerceIn(6_000L, 180_000L), TimeUnit.MILLISECONDS)
                .writeTimeout((base.writeTimeoutMillis * timeoutMul).toLong().coerceIn(6_000L, 180_000L), TimeUnit.MILLISECONDS)
                .callTimeout((base.callTimeoutMillis * timeoutMul).toLong().coerceIn(10_000L, 300_000L), TimeUnit.MILLISECONDS)
                .build()
        } else {
            base
        }
    }

    private fun isTlsOrStreamResetError(e: Throwable): Boolean {
        if (e is javax.net.ssl.SSLException) return true
        val cls = e.javaClass.simpleName
        val msg = e.message.orEmpty()
        return cls.contains("StreamReset", ignoreCase = true) ||
            msg.contains("stream was reset", ignoreCase = true) ||
            msg.contains("BAD_DECRYPT", ignoreCase = true) ||
            msg.contains("BAD_RECORD_MAC", ignoreCase = true) ||
            msg.contains("unexpected end of stream", ignoreCase = true)
    }

    private fun isDeprecatedAiStudioFallback(model: String, primaryModel: String, allVertexKeys: Boolean): Boolean {
        if (allVertexKeys) return false
        if (model.equals(primaryModel, ignoreCase = true)) return false
        val low = model.lowercase(Locale.ROOT)
        return low == "gemini-2.5-flash-lite" ||
            low == "gemini-2.5-flash" ||
            low == "gemini-2.5-pro" ||
            low == "gemini-4-argon" ||
            low.startsWith("gemini-2.0")
    }

    fun clearTransportAndSearchCooldowns() {
        searchDisabledUntilMs.clear()
        forceHttp1UntilMs = 0L
        try {
            client.connectionPool.evictAll()
        } catch (_: Exception) {}
    }

    fun cancelActiveChatRequests() {
        try {
            client.dispatcher.cancelAll()
            clientHttp1.dispatcher.cancelAll()
            FastChatRouter.cancelActiveRouterRequests()
            MultiProviderAdapter.cancelActiveChatRequests()
        } catch (_: Exception) {}
    }

    private fun ts(): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())

    private fun sanitizeStreamingReply(raw: String): String {
        val bm = CloudRevealController.BREATHE_MARK_STR
        val dm = CloudRevealController.DOTS_MARK_STR
        val (_, withClosedFiles) = extractFileBlocks(raw, allowUnclosed = false) { fname -> "Файл: $fname\n" }
        var s = withClosedFiles
            .replace(GEN_IMAGE_REGEX, dm)
            .replace(WEB_SEARCH_REGEX, "${bm}Ищу в интернете…")
            .replace(MEMORY_UPDATE_REGEX, "")
        val openFileMatch = FILE_OPEN_STREAM_REGEX.find(s)
        if (openFileMatch != null) {
            val prefix = s.substring(0, openFileMatch.range.first).trimEnd()
            s = if (prefix.isEmpty()) dm else "$prefix\n\n$dm"
        }
        val openSearchIdx = s.indexOf("[[WEB_SEARCH", ignoreCase = true)
        if (openSearchIdx >= 0) {
            val prefix = s.substring(0, openSearchIdx).trimEnd()
            s = if (prefix.isEmpty()) "${bm}Ищу в интернете…" else "$prefix\n\n${bm}Ищу в интернете…"
        }
        val openImageIdx = s.indexOf("[[GEN_IMAGE", ignoreCase = true)
        if (openImageIdx >= 0) {
            val prefix = s.substring(0, openImageIdx).trimEnd()
            s = if (prefix.isEmpty()) dm else "$prefix\n\n$dm"
        }
        for (marker in listOf("[[SWITCH_TO_AGENT", "[[MEMORY")) {
            val idx = s.indexOf(marker, ignoreCase = true)
            if (idx >= 0) s = s.substring(0, idx)
        }
        for (tagPrefix in listOf("[[SWITCH_TO_AGENT", "[[GEN_IMAGE", "[[WEB_SEARCH", "[[MEMORY", "[[FILE:")) {
            val maxCheck = minOf(tagPrefix.length, s.length)
            for (len in maxCheck downTo 1) {
                if (s.takeLast(len).equals(tagPrefix.substring(0, len), ignoreCase = true)) {
                    s = s.substring(0, s.length - len)
                    break
                }
            }
        }
        return s.trimEnd()
    }

    private fun isErrorOrNoiseMessage(m: ChatMessage): Boolean {
        if (m.role == "user") return false
        val hdr = m.header.trim()
        val b = m.body.trim()
        if (hdr.startsWith("Ошибка", ignoreCase = true)) return true
        if (b.startsWith("Не удалось получить ответ (") || b.startsWith("Нет связи с API") || b.startsWith("Нет связи с Google API")) return true
        if (b == "(Генерация остановлена)" || b == "•••") return true
        return false
    }

    private fun cleanHistoricalBody(raw: String): String {
        return raw
            .replace(SWITCH_AGENT_REGEX, "")
            .replace(WEB_SEARCH_REGEX, "")
            .replace(MEMORY_UPDATE_REGEX, "")
            .replace(CloudRevealController.BREATHE_MARK_STR, "")
            .replace(CloudRevealController.DOTS_MARK_STR, "")
            .trim()
    }

    private fun looksLikeNoInternetRefusal(reply: String): Boolean {
        val t = reply.trim()
        if (t.isEmpty() || t.length > 700) return false
        return NO_INTERNET_REFUSAL_REGEX.containsMatchIn(t)
    }

    private fun filterCleanHistory(history: List<ChatMessage>, currentPrompt: String): List<ChatMessage> {
        val raw = history.filter { it.body.isNotBlank() || it.attachments.isNotEmpty() }
        val dropIndices = HashSet<Int>()
        for (i in raw.indices) {
            if (isErrorOrNoiseMessage(raw[i])) {
                dropIndices.add(i)
                // Если прямо перед ошибкой был user-вопрос, который позже повторили — тоже убираем дубль
                if (i > 0 && raw[i - 1].role == "user") {
                    val q = raw[i - 1].body.trim()
                    val repeatedLater = q.equals(currentPrompt.trim(), ignoreCase = true) ||
                        ((i + 1) until raw.size).any { j -> raw[j].role == "user" && raw[j].body.trim().equals(q, ignoreCase = true) }
                    if (repeatedLater) dropIndices.add(i - 1)
                }
            }
        }
        val kept = mutableListOf<ChatMessage>()
        for (i in raw.indices) {
            if (i in dropIndices) continue
            val m = raw[i]
            val cleanedBody = if (m.role == "user") m.body else cleanHistoricalBody(m.body)
            if (cleanedBody.isBlank() && m.attachments.isEmpty()) continue
            kept.add(if (cleanedBody == m.body) m else m.copy(body = cleanedBody))
        }
        return kept.takeLast(16)
    }

    private fun parseFinalReply(raw: String, fallbackPrompt: String): Triple<String, Boolean, String> {
        val match = SWITCH_AGENT_REGEX.find(raw)
        if (match == null) {
            return Triple(raw.trim(), false, "")
        }
        val goal = match.groupValues.getOrNull(1)?.trim().orEmpty().ifEmpty { fallbackPrompt.trim() }
        val clean = raw.replace(SWITCH_AGENT_REGEX, "").trim().ifEmpty {
            "В режиме чата я не могу управлять смартфоном — для выполнения этого действия нужен режим Агента."
        }
        return Triple(clean, true, goal)
    }

    private fun summarizeApiError(errBody: String): String {
        try {
            val err = JSONObject(errBody).optJSONObject("error")
            if (err != null) {
                val msg = err.optString("message", "").replace("\n", " ").trim()
                val details = err.optJSONArray("details")
                val extras = mutableListOf<String>()
                if (details != null) {
                    for (i in 0 until details.length()) {
                        val d = details.optJSONObject(i) ?: continue
                        val retry = d.optString("retryDelay", "")
                        if (retry.isNotEmpty()) extras.add("retry=$retry")
                        val violations = d.optJSONArray("violations")
                        if (violations != null) {
                            for (j in 0 until violations.length()) {
                                val v = violations.optJSONObject(j) ?: continue
                                val qId = v.optString("quotaId", "")
                                val qMetric = v.optString("quotaMetric", "").substringAfterLast("/")
                                val qVal = v.optString("quotaValue", "")
                                val parts = listOfNotNull(
                                    qId.takeIf { it.isNotEmpty() },
                                    qMetric.takeIf { it.isNotEmpty() && it != qId },
                                    qVal.takeIf { it.isNotEmpty() }?.let { "limit=$it" }
                                )
                                if (parts.isNotEmpty()) extras.add(parts.joinToString("/"))
                            }
                        }
                    }
                }
                val shortMsg = msg
                    .replace(Regex("For more information on this error, head to:\\s*\\S+"), "")
                    .replace(Regex("To monitor your current usage, head to:\\s*\\S+"), "")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .take(220)
                return if (extras.isNotEmpty()) {
                    "${extras.distinct().take(4).joinToString("; ")} | $shortMsg"
                } else {
                    shortMsg
                }
            }
        } catch (_: Exception) {}
        return errBody.take(300).replace("\n", " ")
    }

    private val WEB_HINT_REGEX = Regex(
        """(поищи|загугл|прогугл|найди(?!(?:\s+\S+){0,2}\s+(?:площадь|объ[её]м|периметр|длину|угол|углы|высоту|радиус|диаметр|корень|корни|значени|предел|производн|интеграл|вероятност|ответ|ошибк|баг|решени|произведен|сумм|разност|частно))|проверь\s+(?:в\s+(?:сети|интернет\w*|инет\w*)|актуальн|курс|цен|погод|новост|лимит|тариф|инф|сайт|ссылк|расписан|наличи|верси|статус|дату)|чекн\w*\s+(?:в\s+(?:сети|интернет\w*|инет\w*)|актуальн|курс|цен|погод|новост|лимит|тариф|инф|сайт|ссылк|расписан|наличи|верси|статус|дату)|в\s+инет|в\s+интернет|в\s+сети|(?<![А-Яа-яЁёA-Za-z0-9_])курс\w*|погод|новост|актуальн|сейчас|(?<![А-Яа-яЁёA-Za-z0-9_])цен[аеуы](?![А-Яа-яЁёA-Za-z0-9_])|(?<![А-Яа-яЁёA-Za-z0-9_])стои[тм](?![А-Яа-яЁёA-Za-z0-9_])|тариф|подписк|бесплатн|free\s*tier|лимит|сколько|когда|где|кто\s+так|выш(ел|ла|ли)|202[5-9]|сегодня|вчера|завтра|(?<![А-Яа-яЁёA-Za-z0-9_])матч|(?<![А-Яа-яЁёA-Za-z0-9_])сч[её]т(?![А-Яа-яЁёA-Za-z0-9_])|(?<![А-Яа-яЁёA-Za-z0-9_])сайт|ссылк|дискограф|(?<![А-Яа-яЁёA-Za-z0-9_])трек|релиз|расписан|\bapi\b|(?<![А-Яа-яЁёA-Za-z0-9_])апи(?:шк\w*|[- ]?ключ\w*)?(?![А-Яа-яЁёA-Za-z0-9_])|модел[ьией]|верси[яию]|документац|\bdocs\b|есть\s+ли|поддержива|доступн)""",
        RegexOption.IGNORE_CASE
    )
    private val PROACTIVE_WEB_REGEX = Regex(
        """(поищи|загугл|прогугл|чекн[иь].*(?:инет|интернет|сети)|в\s+(?:инете|интернете|сети)\s+(?:чекн|посмотр|поищ|найд)|найди\s+в\s+(?:сети|интернете|инете)|погод|курс\s+(?:доллар|евро|валют|биткоин|рубл|ton|btc|eth)|новост|сегодня|вчера|202[6-9]|актуальн|сейчас\s+доступн|какие\s+модел[иь].*доступн|free\s*tier|есть\s+(?:ли\s+)?(?:api|апи)|api\s*ключ|тариф|подписк|цен[аыу]\s+на|стоимост|выш(?:ел|ла|ли))""",
        RegexOption.IGNORE_CASE
    )
    private val SELF_TOPIC_REGEX = Regex("(ниоби|niobi|пасхалк|easter)", RegexOption.IGNORE_CASE)

    private fun buildWebFallbackSummary(searchQuery: String, webResp: WebSearchResponse): String {
        return buildString {
            appendLine("Найдено в сети по запросу «$searchQuery»:")
            webResp.hits.take(5).forEachIndexed { idx, h ->
                val d = if (h.date.isNotBlank()) " (${h.date})" else ""
                appendLine("${idx + 1}. **${h.title}**$d")
                if (h.snippet.isNotBlank()) appendLine("   ${h.snippet}")
            }
        }.trim()
    }

    suspend fun streamReply(
        context: Context,
        prefs: PrefsManager,
        history: List<ChatMessage>,
        userPrompt: String,
        attachments: List<ChatAttachment> = emptyList(),
        onDelta: (String) -> Unit
    ): DirectChatResult {
        ProviderStatsStore.attachContext(context)
        GeminiApiClient.attachBlockCache(context)
        val searchProviderKeys = prefs.getSearchKeyCandidates()
        val cleanUserQuestion = userPrompt.substringAfter("Запрос пользователя:", userPrompt).trim().ifEmpty { userPrompt.trim() }
        val stickyHintProv = if (prefs.isDevStrictModelActive) null else GeminiApiClient.getStickyModel("chat", prefs, requireVision = attachments.any { it.isImage })?.provider
        val primaryProv = stickyHintProv?.takeIf { it in prefs.getProviderCandidateOrder() }
            ?: prefs.getProviderCandidateOrder().firstOrNull()
            ?: prefs.activeProvider
        val routeLogs = StringBuilder()
        val recentForRoute = filterCleanHistory(history, userPrompt).takeLast(4)
        val routePlan = FastChatRouter.route(
            prefs = prefs,
            recentHistory = recentForRoute,
            userPrompt = cleanUserQuestion,
            attachments = attachments
        ) { msg ->
            routeLogs.appendLine("[${ts()}] $msg")
            NiobiEventBus.ingestRaw(msg, defaultTag = NiobiLogTag.API)
        }
        fun prependRouteLogs(res: DirectChatResult): DirectChatResult {
            val rLog = routeLogs.toString().trimEnd()
            if (rLog.isEmpty()) return res
            return res.copy(detailedLogs = "$rLog\n${res.detailedLogs.trimEnd()}")
        }

        // Проактивный поиск в 1 проход для внешних провайдеров (по решению роутера или эвристике)
        val shouldProactiveSearch = primaryProv != AiProvider.GEMINI &&
            attachments.isEmpty() &&
            !SELF_TOPIC_REGEX.containsMatchIn(cleanUserQuestion) &&
            (routePlan.needSearch || (cleanUserQuestion.length in 5..220 && PROACTIVE_WEB_REGEX.containsMatchIn(cleanUserQuestion)))

        if (shouldProactiveSearch) {
            val preLogs = StringBuilder()
            if (routeLogs.isNotEmpty()) preLogs.append(routeLogs.toString())
            val searchQuery = routePlan.searchQuery.ifBlank { cleanUserQuestion }.take(180)
            preLogs.appendLine("[${ts()}] [WEB-SEARCH] Поиск в 1 проход (${primaryProv.shortName}) -> «$searchQuery»")
            NiobiEventBus.emit(NiobiLogTag.SEARCH, "Поиск в 1 проход (${primaryProv.shortName}) -> «$searchQuery»")
            withContext(Dispatchers.Main) {
                onDelta("${CloudRevealController.BREATHE_MARK_STR}Ищу в интернете…")
            }
            val webResp = WebSearchEngine.search(searchQuery, maxResults = 8, providerKeys = searchProviderKeys) { msg ->
                preLogs.appendLine("[${ts()}] $msg")
                NiobiEventBus.ingestRaw(msg, defaultTag = NiobiLogTag.SEARCH)
            }
            if (webResp.hits.isNotEmpty()) {
                val augmentedPrompt = buildString {
                    appendLine(cleanUserQuestion)
                    appendLine()
                    appendLine(WebSearchEngine.formatForPrompt(webResp))
                    appendLine()
                    append("Ответь на вопрос пользователя, опираясь на эти свежие результаты поиска (учитывай даты и конкретные факты). НЕ выводи маркер [[WEB_SEARCH:...]] и НЕ пиши, что у тебя нет доступа в интернет.")
                }
                val historyForProactive = if (history.lastOrNull()?.let {
                        it.role == "user" && it.body.trim() == userPrompt.trim() && it.attachments.size == attachments.size
                    } == true
                ) {
                    history.dropLast(1)
                } else {
                    history
                }
                val onePass = streamReplyInternal(
                    context = context,
                    prefs = prefs,
                    history = historyForProactive,
                    userPrompt = augmentedPrompt,
                    attachments = attachments,
                    onDelta = onDelta,
                    allowClientWebSearch = false,
                    routePlan = routePlan.copy(needSearch = false)
                )
                val mergedLogs = buildString {
                    append(preLogs.toString().trimEnd())
                    appendLine()
                    append(onePass.detailedLogs.trimEnd())
                }
                if (onePass.isError) {
                    return onePass.copy(
                        reply = buildWebFallbackSummary(searchQuery, webResp),
                        detailedLogs = mergedLogs,
                        isError = false,
                        searchQueries = listOf(searchQuery)
                    )
                }
                val cleanReply = onePass.reply.replace(WEB_SEARCH_REGEX, "").trim().ifEmpty { onePass.reply }
                return onePass.copy(
                    reply = cleanReply,
                    detailedLogs = mergedLogs,
                    searchQueries = (onePass.searchQueries + searchQuery).distinct()
                )
            }
        }

        val first = prependRouteLogs(
            streamReplyInternal(
                context = context,
                prefs = prefs,
                history = history,
                userPrompt = userPrompt,
                attachments = attachments,
                onDelta = onDelta,
                allowClientWebSearch = true,
                routePlan = routePlan
            )
        )
        if (first.isError) return first

        val wsMatch = WEB_SEARCH_REGEX.find(first.reply)
        val autoRefusalFallback = wsMatch == null &&
            first.searchQueries.isEmpty() &&
            first.generatedAttachments.isEmpty() &&
            userPrompt.isNotBlank() &&
            looksLikeNoInternetRefusal(first.reply)

        if (wsMatch == null && !autoRefusalFallback) {
            return first
        }

        val searchQuery = wsMatch?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
            ?: cleanUserQuestion.take(180)
        if (searchQuery.isEmpty()) {
            return first.copy(reply = first.reply.replace(WEB_SEARCH_REGEX, "").trim())
        }

        val extraLogs = StringBuilder()
        if (autoRefusalFallback) {
            extraLogs.appendLine("[${ts()}] [WEB-SEARCH] Автоподхват после отказа модели без интернета -> «$searchQuery»")
        } else {
            extraLogs.appendLine("[${ts()}] [WEB-SEARCH] Модель запросила поиск -> «$searchQuery»")
        }
        withContext(Dispatchers.Main) {
            onDelta("${CloudRevealController.BREATHE_MARK_STR}Ищу в интернете…")
        }

        NiobiEventBus.emit(NiobiLogTag.SEARCH, "Веб-поиск -> «$searchQuery»")
        val webResp = WebSearchEngine.search(searchQuery, maxResults = 8, providerKeys = searchProviderKeys) { msg ->
            extraLogs.appendLine("[${ts()}] $msg")
            NiobiEventBus.ingestRaw(msg, defaultTag = NiobiLogTag.SEARCH)
        }
        val webBlock = WebSearchEngine.formatForPrompt(webResp)
        val augmentedPrompt = buildString {
            appendLine(cleanUserQuestion)
            appendLine()
            appendLine(webBlock)
            appendLine()
            if (webResp.hits.isNotEmpty()) {
                append("Ответь на вопрос пользователя, опираясь на эти свежие результаты поиска (учитывай даты и конкретные факты). НЕ выводи маркер [[WEB_SEARCH:...]] и НЕ пиши, что у тебя нет доступа в интернет.")
            } else {
                append("Поиск в интернете по этому запросу не дал результатов. Честно сообщи об этом и ответь на основе известных данных, не выводи маркер [[WEB_SEARCH:...]].")
            }
        }

        // Убираем дубль исходного вопроса из хвоста истории для второго прохода
        val historyForPass2 = if (history.lastOrNull()?.let {
                it.role == "user" && it.body.trim() == userPrompt.trim() && it.attachments.size == attachments.size
            } == true
        ) {
            history.dropLast(1)
        } else {
            history
        }

        val second = streamReplyInternal(
            context = context,
            prefs = prefs,
            history = historyForPass2,
            userPrompt = augmentedPrompt,
            attachments = attachments,
            onDelta = onDelta,
            allowClientWebSearch = false
        )

        val mergedLogs = buildString {
            append(first.detailedLogs.trimEnd())
            appendLine()
            append(extraLogs.toString().trimEnd())
            appendLine()
            append(second.detailedLogs.trimEnd())
        }

        if (second.isError && webResp.hits.isNotEmpty()) {
            return second.copy(
                reply = buildWebFallbackSummary(searchQuery, webResp),
                detailedLogs = mergedLogs,
                isError = false,
                searchQueries = listOf(searchQuery)
            )
        }

        val cleanReply = second.reply.replace(WEB_SEARCH_REGEX, "").trim().ifEmpty { second.reply }
        return second.copy(
            reply = cleanReply,
            detailedLogs = mergedLogs,
            searchQueries = (second.searchQueries + searchQuery).distinct()
        )
    }

    private suspend fun streamReplyInternal(
        context: Context,
        prefs: PrefsManager,
        history: List<ChatMessage>,
        userPrompt: String,
        attachments: List<ChatAttachment> = emptyList(),
        onDelta: (String) -> Unit,
        allowClientWebSearch: Boolean = true,
        routePlan: ChatRoutePlan = ChatRoutePlan()
    ): DirectChatResult = withContext(Dispatchers.IO) {
        ProviderStatsStore.attachContext(context)
        GeminiApiClient.attachBlockCache(context)
        val logBuf = StringBuilder()
        liveLogSnapshot = "[${ts()}] [CHAT] старт запроса"
        fun log(msg: String) {
            logBuf.appendLine("[${ts()}] $msg")
            liveLogSnapshot = logBuf.toString()
            NiobiEventBus.ingestRaw(msg, defaultTag = NiobiLogTag.API)
        }

        val attSummary = if (attachments.isNotEmpty()) {
            " | вложения(${attachments.size}): " + attachments.joinToString(", ") { "${it.name} (${AttachmentManager.formatSize(it.sizeBytes)})" }
        } else ""
        log("[CHAT-REQ] Вы: ${userPrompt.trim()}$attSummary")

        val rawProviders = prefs.getProviderCandidateOrder()
        val strictMode = prefs.isDevStrictModelActive
        val verboseHttp = prefs.isDevVerboseHttpActive
        val timeoutMul = prefs.effectiveTimeoutMultiplier
        val recent = filterCleanHistory(history, userPrompt)
        val hasAnyChatImages = attachments.any { it.isImage } ||
            recent.takeLast(4).any { msg -> msg.attachments.any { it.isImage } }
        val chatSticky = if (strictMode) null else GeminiApiClient.getStickyModel("chat", prefs, requireVision = hasAnyChatImages)
        val baseProviders = if (strictMode && rawProviders.isNotEmpty()) {
            log("[DEV-STRICT] Фиксация провайдера и модели (фолбэки отключены)")
            rawProviders.filter { it == prefs.activeProvider }.ifEmpty { rawProviders.take(1) }
        } else {
            rawProviders
        }
        val providers = if (chatSticky != null && chatSticky.provider in baseProviders && baseProviders.firstOrNull() != chatSticky.provider) {
            listOf(chatSticky.provider) + baseProviders.filter { it != chatSticky.provider }
        } else {
            baseProviders
        }
        if (providers.isEmpty()) {
            val err = "Не заданы API-ключи. Открой Настройки (или импортируй бэкап) и добавь ключ для Gemini, Groq, DeepSeek, OpenAI или Claude."
            log("[CHAT-ERR] Список API-ключей пуст")
            return@withContext DirectChatResult(err, logBuf.toString(), isError = true, providerName = prefs.activeProvider.shortName)
        }
        val includeFullSelfKnowledge = NiobiSelfKnowledge.isSelfRelated(userPrompt, recent)
        val nowStr = SimpleDateFormat("dd.MM.yyyy HH:mm (EEEE)", Locale("ru")).format(Date())
        val mem = prefs.userMemory.trim()
        fun buildSysPrompt(useSearch: Boolean): String = buildString {
            appendLine("Ты — Niobi, персональный ИИ-ассистент на смартфоне Android. Сейчас включён режим прямого диалога (без управления экраном).")
            appendLine("Текущие дата и время: $nowStr.")
            appendLine(
                if (includeFullSelfKnowledge) NiobiSelfKnowledge.buildChatKnowledge(prefs)
                else NiobiSelfKnowledge.buildCompactChatStub(prefs)
            )
            if (useSearch) {
                appendLine("У тебя подключён поиск Google (google_search): используй его, чтобы проверять факты, дискографии, новости и любые детали, в которых не уверен на 100%. Никогда не выдумывай несуществующие названия или факты.")
            } else {
                appendLine("Доступа к поиску в интернете сейчас нет. Если не уверен в фактах, названиях треков, датах или новостях — честно скажи об этом и ни в коем случае не выдумывай их.")
                appendLine("Если пользователь спрашивает актуальные данные из интернета (погоду, курс, новости, расписание), которых ты не знаешь без поиска — честно скажи, что в чате сейчас нет доступа в сеть, и добавь в конце [[SWITCH_TO_AGENT: понятная задача посмотреть это в браузере или приложении]].")
            }
            appendLine("ВАЖНО О ГРАНИЦАХ РЕЖИМА ЧАТА:")
            appendLine("- Сейчас ты НЕ можешь управлять смартфоном: ставить будильники и таймеры, открывать приложения, отправлять сообщения в Telegram/ВК, звонить, менять настройки, смотреть экран или шторку уведомлений.")
            appendLine("- КАТЕГОРИЧЕСКИ ЗАПРЕЩЕНО притворяться или утверждать, что ты выполнил действие на телефоне (никогда не пиши «поставил будильник», «открыл приложение», «отправил сообщение» и т.п.)!")
            appendLine("- Если пользователь просит выполнить действие на смартфоне (включая короткое уточнение по контексту, например «в 7» после вопроса про будильник), честно и кратко ответь, что в режиме чата это сделать невозможно, и В САМОМ КОНЦЕ ответа с новой строки добавь служебный маркер строго в формате:")
            appendLine("[[SWITCH_TO_AGENT: понятная полная формулировка задачи для агента]]")
            appendLine("Пример: если речь шла о будильнике на 7 утра, честно скажи, что в режиме чата поставить будильник нельзя, и добавь в конце: [[SWITCH_TO_AGENT: Поставь будильник на 07:00]]")
            appendLine("- Для обычных вопросов, бесед, советов и учёбы маркер НЕ добавляй.")
            if (mem.isNotEmpty()) {
                appendLine("Контекст и память о пользователе (используй фоново, только когда это уместно; ПРИОРИТЕТ ВСЕГДА у текущей нити диалога и предыдущих сообщений — никогда не выводи список тем из памяти в ответ на короткие реплики вроде «го», «давай», «сравни»):")
                appendLine(mem)
            }
            appendLine("САМООБНОВЛЕНИЕ ПАМЯТИ: если пользователь явно просит запомнить/забыть что-то о себе или сообщил важный новый постоянный факт (которого ещё нет в памяти выше), добавь в самом конце маркер [[MEMORY: + краткий факт]] или [[MEMORY: - устаревший факт]]. Без явной необходимости маркер не добавляй.")
            appendLine("Если пользователь прикрепил фото, скриншот, PDF, аудио или текстовый файл — внимательно анализируй именно его содержимое и не выдумывай детали, которых там нет.")
            appendLine("СОЗДАНИЕ И РЕДАКТИРОВАНИЕ ФАЙЛОВ:")
            appendLine("- Если пользователь просит создать, сгенерировать или отредактировать файл, документ, код, таблицу (.csv), конфиг или текст — можешь вернуть готовый файл в блоке строго такого формата:")
            appendLine("[[FILE:имя_файла.ext]]")
            appendLine("полное содержимое файла")
            appendLine("[[/FILE]]")
            appendLine("- При редактировании прикреплённого файла возвращай полную обновлённую версию внутри [[FILE:...]][[/FILE]] и кратко поясни, что изменено.")
            appendLine("- Теги [[FILE:имя_файла.ext]] и [[/FILE]] всегда ставь с новой строки, не оборачивай содержимое внутри них в тройные кавычки ``` и не упоминай синтаксис тега в пояснительном тексте.")
            appendLine("ГЕНЕРАЦИЯ И РЕДАКТИРОВАНИЕ КАРТИНОК:")
            appendLine("- Если пользователь просит нарисовать, сгенерировать или отредактировать изображение/фото — добавь в конце ответа маркер:")
            appendLine("[[GEN_IMAGE: подробное описание желаемого изображения или правок на английском языке]]")
            appendLine("- НИКОГДА не пиши, что ты не умеешь или не можешь генерировать изображения — у тебя есть встроенный генератор через маркер [[GEN_IMAGE: ...]]. Напиши 1 короткую фразу и добавь маркер.")
            if (!useSearch && allowClientWebSearch) {
                appendLine("ПОИСК В ИНТЕРНЕТЕ:")
                appendLine("- У тебя ЕСТЬ встроенный поиск в интернете. Если вопрос касается актуальных событий, новостей, цен, курсов, погоды, дат после 2025 года или фактов, в которых ты не уверен — верни ТОЛЬКО маркер:")
                appendLine("[[WEB_SEARCH: короткий точный поисковый запрос]]")
                appendLine("- НИКОГДА не пиши, что у тебя нет доступа в интернет, и не предлагай переключаться в Агента ради поиска информации в сети — просто используй [[WEB_SEARCH: ...]].")
            }
            append("Отвечай по делу, ясно и на языке пользователя (обычно по-русски). Не выводи служебный JSON действий.")
        }

        val contents = JSONArray()
        val inlineCutoff = (recent.size - 4).coerceAtLeast(0)
        val rawTurns = mutableListOf<Pair<String, JSONArray>>()
        for ((idx, m) in recent.withIndex()) {
            val role = if (m.role == "user") "user" else "model"
            val partsArr = JSONArray()
            if (m.attachments.isNotEmpty()) {
                AttachmentManager.buildGeminiParts(
                    attachments = m.attachments,
                    includeInlineBinary = idx >= inlineCutoff
                ).forEach { partsArr.put(it) }
            }
            if (m.body.isNotBlank()) {
                partsArr.put(JSONObject().put("text", m.body))
            }
            if (partsArr.length() > 0) {
                rawTurns.add(role to partsArr)
            }
        }
        val lastIsSameUser = recent.lastOrNull()?.let {
            it.role == "user" && it.body.trim() == userPrompt.trim() && it.attachments.size == attachments.size
        } == true
        if (!lastIsSameUser) {
            val curParts = JSONArray()
            if (attachments.isNotEmpty()) {
                AttachmentManager.buildGeminiParts(attachments, includeInlineBinary = true).forEach { curParts.put(it) }
            }
            val effectivePrompt = userPrompt.trim().ifEmpty {
                if (attachments.isNotEmpty()) "Проанализируй прикреплённые материалы и помоги по их содержимому." else ""
            }
            if (effectivePrompt.isNotEmpty()) {
                curParts.put(JSONObject().put("text", effectivePrompt))
            }
            if (curParts.length() > 0) {
                rawTurns.add("user" to curParts)
            }
        }
        val mergedTurns = mutableListOf<Pair<String, JSONArray>>()
        for ((role, parts) in rawTurns) {
            if (mergedTurns.isEmpty() && role != "user") continue
            if (mergedTurns.isNotEmpty() && mergedTurns.last().first == role) {
                val target = mergedTurns.last().second
                for (i in 0 until parts.length()) target.put(parts.get(i))
            } else {
                mergedTurns.add(role to parts)
            }
        }
        mergedTurns.forEach { (r, p) ->
            contents.put(JSONObject().apply {
                put("role", r)
                put("parts", p)
            })
        }

        fun finalizeChatText(
            rawFinal: String,
            provider: AiProvider,
            modelLabel: String,
            startMs: Long,
            searchQueries: Set<String> = emptySet(),
            searchSources: Set<String> = emptySet(),
            providerLabel: String = provider.shortName,
            isFallback: Boolean = false,
            ttftMs: Long = 0L
        ): DirectChatResult {
            val genAtts = mutableListOf<ChatAttachment>()
            val (extractedFiles, withoutFilesRaw) = extractFileBlocks(rawFinal, allowUnclosed = true)
            for (ef in extractedFiles) {
                AttachmentManager.createGeneratedTextFile(context, ef.name, ef.content)?.let { att ->
                    genAtts.add(att)
                    log("[CHAT-FILE] создан файл: ${att.name} (${AttachmentManager.formatSize(att.sizeBytes)})")
                }
            }
            var processedRaw = withoutFilesRaw.replace(Regex("\n{3,}"), "\n\n").trim()

            val memAppliedList = mutableListOf<String>()
            for (mm in MEMORY_UPDATE_REGEX.findAll(processedRaw)) {
                val op = mm.groupValues[1].trim()
                if (op.isNotEmpty()) {
                    val resMem = prefs.applyMemoryUpdate(op)
                    if (resMem.isNotEmpty()) {
                        memAppliedList.add(resMem)
                        log("[CHAT-MEM] $resMem")
                    }
                }
            }
            processedRaw = processedRaw.replace(MEMORY_UPDATE_REGEX, "").trim()

            val imgMatch = GEN_IMAGE_REGEX.find(processedRaw)
            var imgFailNote = ""
            if (imgMatch != null) {
                val imgPrompt = imgMatch.groupValues[1].trim()
                processedRaw = processedRaw.replace(GEN_IMAGE_REGEX, "").trim()
                val wantsEditPrev = Regex("(отредактир|измен|исправ|добавь|убери|перекрас|сделай.*на|этом фото|этой картинк|прошл|edit|modify)", RegexOption.IGNORE_CASE)
                    .containsMatchIn(userPrompt)
                val srcImg = attachments.lastOrNull { it.isImage }
                    ?: if (wantsEditPrev) recent.reversed().flatMap { it.attachments }.firstOrNull { it.isImage } else null
                val genImg = generateImage(context, prefs, imgPrompt, srcImg, ::log)
                if (genImg != null) {
                    genAtts.add(genImg)
                    log("[CHAT-IMG] сгенерировано изображение: ${genImg.name} (${AttachmentManager.formatSize(genImg.sizeBytes)})")
                } else {
                    imgFailNote = "\n\n(Не удалось сгенерировать изображение — модель генерации сейчас перегружена или недоступна на текущих ключах.)"
                }
            }

            val (parsedCleanRaw, suggestAgentRaw, agentGoalRaw) = parseFinalReply(processedRaw, userPrompt)
            val hasGenImg = genAtts.any { it.isImage }
            val looksImgRefusal = hasGenImg && Regex(
                "(не могу|не умею|невозможно|нет возможности|cannot|can't).{0,60}(генер|нарис|созда|изображ|картин|инструмент|image)",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(parsedCleanRaw)
            val parsedClean = if (looksImgRefusal) "Готово! Изображение прикреплено ниже." else parsedCleanRaw
            val suggestAgent = if (hasGenImg) false else suggestAgentRaw
            val agentGoal = if (hasGenImg) "" else agentGoalRaw
            val cleanReply = (parsedClean + imgFailNote).trim().ifEmpty {
                if (genAtts.isNotEmpty()) "Готово! Файл прикреплён ниже." else parsedClean
            }
            val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            if (searchQueries.isNotEmpty()) {
                log("[CHAT-SEARCH] запросы: ${searchQueries.joinToString(" | ")}")
            }
            if (searchSources.isNotEmpty()) {
                log("[CHAT-SEARCH] источники: ${searchSources.take(5).joinToString(" ; ")}")
            }
            if (suggestAgent) {
                log("[CHAT-MODE] предложено переключение на Агента: $agentGoal")
            }
            if (providerLabel.equals("Gemini", ignoreCase = true)) {
                ProviderStatsStore.recordSuccess(
                    providerName = "Gemini",
                    model = modelLabel,
                    latencyMs = elapsedMs,
                    isFallback = isFallback,
                    ttftMs = if (ttftMs > 0L) ttftMs else elapsedMs,
                    outputChars = cleanReply.length,
                    providerId = AiProvider.GEMINI.id
                )
            }
            log("[CHAT-API] <- HTTP 200 (${elapsedMs}ms) ; $modelLabel ; chars=${cleanReply.length} ; genAtts=${genAtts.size}")
            log("[CHAT-RESP] $providerLabel: $cleanReply")
            return DirectChatResult(
                reply = cleanReply,
                detailedLogs = logBuf.toString(),
                isError = false,
                suggestSwitchToAgent = suggestAgent,
                suggestedAgentGoal = agentGoal,
                generatedAttachments = genAtts,
                providerName = providerLabel,
                modelUsed = modelLabel,
                latencyMs = elapsedMs,
                isFallback = isFallback,
                searchQueries = searchQueries.toList(),
                memoryApplied = memAppliedList.joinToString("; ")
            )
        }

        var lastError = "Неизвестная ошибка сети"
        var lastProviderName = providers.firstOrNull()?.shortName ?: prefs.activeProvider.shortName
        var triedProviders = 0
        var dnsErrors = 0

        for ((provIdx, provider) in providers.withIndex()) {
            if (!isActive) throw CancellationException("Chat canceled")
            triedProviders++
            lastProviderName = provider.shortName
            val hasOtherProviders = provIdx < providers.lastIndex
            if (provIdx > 0) {
                log("[CHAT-PROVIDER] Автопереключение на провайдер: ${provider.displayName}")
            }
            if (provider == AiProvider.CUSTOM) {
                val rawEndpoints = prefs.getCustomEndpointsForRouting(isPrimaryProvider = (provider == prefs.activeProvider))
                val endpoints = if (chatSticky?.provider == AiProvider.CUSTOM && chatSticky.customEndpointId.isNotEmpty()) {
                    val stickyEp = rawEndpoints.firstOrNull { it.id == chatSticky.customEndpointId }
                    if (stickyEp != null) listOf(stickyEp) + rawEndpoints.filter { it.id != stickyEp.id } else rawEndpoints
                } else {
                    rawEndpoints
                }
                if (endpoints.isEmpty()) continue
                var epDns = 0
                for ((epIdx, ep) in endpoints.withIndex()) {
                    if (!isActive) throw CancellationException("Chat canceled")
                    lastProviderName = ep.name
                    val moreAfter = hasOtherProviders || epIdx < endpoints.lastIndex
                    if (provIdx > 0 || epIdx > 0) {
                        log("[CHAT-PROVIDER] Кастомный шлюз: ${ep.name} (${ep.normalizedBaseUrl()})")
                    }
                    val ext = MultiProviderAdapter.streamChat(
                        provider = AiProvider.CUSTOM,
                        prefs = prefs,
                        systemPrompt = buildSysPrompt(useSearch = false),
                        recentHistory = recent,
                        userPrompt = userPrompt,
                        attachments = attachments,
                        sanitize = ::sanitizeStreamingReply,
                        onDelta = onDelta,
                        log = ::log,
                        hasOtherProviders = moreAfter,
                        customEndpoint = ep,
                        preferredTier = routePlan.tier
                    )
                    if (!ext.rawText.isNullOrBlank()) {
                        val fullRaw = autoContinueExternalReply(
                            provider = AiProvider.CUSTOM,
                            prefs = prefs,
                            systemPrompt = buildSysPrompt(useSearch = false),
                            recentHistory = recent,
                            userPrompt = userPrompt,
                            attachments = attachments,
                            initialRaw = ext.rawText,
                            initialFinishReason = ext.finishReason,
                            initialStreamBroken = ext.streamBroken,
                            onDelta = onDelta,
                            log = ::log,
                            customEndpoint = ep
                        )
                        return@withContext finalizeChatText(
                            rawFinal = fullRaw,
                            provider = AiProvider.CUSTOM,
                            modelLabel = ext.usedModel,
                            startMs = ext.startedAtMs,
                            providerLabel = ep.name,
                            isFallback = provIdx > 0 || epIdx > 0 || ext.isFallback
                        )
                    }
                    if (ext.isDnsError) {
                        epDns++
                        lastError = ext.error ?: "Нет DNS-связи с ${ep.name}"
                        continue
                    }
                    lastError = ext.error ?: "Ошибка ${ep.name}"
                }
                if (epDns >= endpoints.size) dnsErrors++
                continue
            }
            if (provider != AiProvider.GEMINI) {
                val ext = MultiProviderAdapter.streamChat(
                    provider = provider,
                    prefs = prefs,
                    systemPrompt = buildSysPrompt(useSearch = false),
                    recentHistory = recent,
                    userPrompt = userPrompt,
                    attachments = attachments,
                    sanitize = ::sanitizeStreamingReply,
                    onDelta = onDelta,
                    log = ::log,
                    hasOtherProviders = hasOtherProviders,
                    preferredTier = routePlan.tier
                )
                if (!ext.rawText.isNullOrBlank()) {
                    val fullRaw = autoContinueExternalReply(
                        provider = provider,
                        prefs = prefs,
                        systemPrompt = buildSysPrompt(useSearch = false),
                        recentHistory = recent,
                        userPrompt = userPrompt,
                        attachments = attachments,
                        initialRaw = ext.rawText,
                        initialFinishReason = ext.finishReason,
                        initialStreamBroken = ext.streamBroken,
                        onDelta = onDelta,
                        log = ::log
                    )
                    return@withContext finalizeChatText(
                        rawFinal = fullRaw,
                        provider = provider,
                        modelLabel = ext.usedModel,
                        startMs = ext.startedAtMs,
                        isFallback = provIdx > 0 || ext.isFallback
                    )
                }
                if (ext.isDnsError) {
                    dnsErrors++
                    lastError = ext.error ?: "Нет DNS-связи с ${provider.shortName}"
                    continue
                }
                lastError = ext.error ?: "Ошибка ${provider.displayName}"
                continue
            }

            val keys = prefs.getProviderKeysList(AiProvider.GEMINI)
            if (keys.isEmpty()) continue

            val desiredThinkBudget = when (prefs.thinkingMode) {
                "off" -> 0
                "always" -> if (routePlan.thinkLevel >= 2) 2048 else 1024
                else -> when (routePlan.thinkLevel) {
                    2 -> 2048
                    1 -> 512
                    else -> 0
                }
            }

            fun buildPayload(useSearch: Boolean, thinkBudget: Int?): String {
                return JSONObject().apply {
                    put("systemInstruction", JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().put("text", buildSysPrompt(useSearch))))
                    })
                    put("contents", contents)
                    if (useSearch) {
                        put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                    }
                    put("safetySettings", JSONArray().apply {
                        listOf(
                            "HARM_CATEGORY_HARASSMENT",
                            "HARM_CATEGORY_HATE_SPEECH",
                            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                            "HARM_CATEGORY_DANGEROUS_CONTENT"
                        ).forEach { cat ->
                            put(JSONObject().apply {
                                put("category", cat)
                                put("threshold", "BLOCK_NONE")
                            })
                        }
                    })
                    put("generationConfig", JSONObject().apply {
                        put("temperature", 0.7)
                        put("maxOutputTokens", 8192)
                        if (thinkBudget != null) {
                            put("thinkingConfig", JSONObject().put("thinkingBudget", thinkBudget))
                        }
                    })
                }.toString()
            }

            val primaryModel = prefs.getProviderModel(AiProvider.GEMINI)
            val nowMs = System.currentTimeMillis()
            val hasVertexKeys = keys.any { GeminiKeyValidator.isVertexOnlyKey(it) }
            val allVertexKeys = keys.all { GeminiKeyValidator.isVertexOnlyKey(it) }
            val scanned = prefs.getScannedModelsList(AiProvider.GEMINI).filter { !it.contains("image", ignoreCase = true) }
            val defaults = listOf(
                "gemini-flash-latest",
                "gemini-3.8-flash",
                "gemini-3.7-flash",
                "gemini-3.6-flash",
                "gemini-3-flash-preview",
                "gemini-3.5-flash-lite",
                "gemini-flash-lite-latest"
            )
            val baseModels = if (prefs.modelSelectionMode == "auto" && scanned.isNotEmpty()) {
                (scanned + primaryModel + defaults).toMutableList()
            } else {
                (listOf(primaryModel) + scanned + defaults).toMutableList()
            }
            if (allVertexKeys) {
                baseModels.add("gemini-2.5-flash-lite")
                baseModels.add("gemini-2.5-flash")
            }
            val rawModels = baseModels
                .filter { it.isNotEmpty() && !isDeprecatedAiStudioFallback(it, primaryModel, allVertexKeys) }
                .distinct()
            val manualPrimary = prefs.modelSelectionMode == "manual"
            val unblockedModels = rawModels.filter {
                (GeminiApiClient.modelBlockedUntilMs["gemini|$it"] ?: 0L) <= nowMs &&
                    ((manualPrimary && it.equals(primaryModel, ignoreCase = true)) || !ModelAvailabilityTester.isFreshlyUnavailable("gemini", it, nowMs))
            }
            val healthyModels = ModelAvailabilityTester.prioritizeHealthyForRouting(
                "gemini",
                unblockedModels.filter { (modelOverloadedUntilMs[it] ?: 0L) <= nowMs },
                keepFirst = manualPrimary,
                nowMs = nowMs
            )
            val coolingModels = unblockedModels
                .filter { (modelOverloadedUntilMs[it] ?: 0L) > nowMs }
                .sortedBy { modelOverloadedUntilMs[it] ?: 0L }
            val modelsToTry = if (hasOtherProviders) {
                healthyModels
            } else {
                (healthyModels + coolingModels).ifEmpty { rawModels.take(3) }
            }
            if (modelsToTry.isEmpty() && hasOtherProviders) {
                log("[CHAT-PROVIDER] Все модели Gemini на кулдауне — пробую следующий провайдер")
                continue
            }
            var geminiGeoBlocked = false
            var geminiDnsError = false
            var geminiSafetyBlocked = false
            var geminiTransportFailed = false
            var consecutiveEmptyModels = 0
            var consecutiveTransportFailModels = 0
            var searchFailedThisRequest = false
            fun extractSafetyBlockReason(dataStr: String): String {
                return try {
                    val root = JSONObject(dataStr)
                    val pf = root.optJSONObject("promptFeedback")
                    val br = pf?.optString("blockReason", "")?.trim().orEmpty()
                    if (br.isNotEmpty() && !br.equals("BLOCK_REASON_UNSPECIFIED", ignoreCase = true)) {
                        return br
                    }
                    val cand = root.optJSONArray("candidates")?.optJSONObject(0)
                    val fr = cand?.optString("finishReason", "")?.trim().orEmpty()
                    if (fr.equals("SAFETY", ignoreCase = true) ||
                        fr.equals("PROHIBITED_CONTENT", ignoreCase = true) ||
                        fr.equals("BLOCKLIST", ignoreCase = true) ||
                        fr.equals("SPII", ignoreCase = true) ||
                        fr.equals("IMAGE_SAFETY", ignoreCase = true)
                    ) {
                        fr
                    } else {
                        ""
                    }
                } catch (_: Exception) {
                    ""
                }
            }
            val pTrim = userPrompt.substringAfter("Запрос пользователя:", userPrompt).trim().ifEmpty { userPrompt.trim() }
            // Включаем google_search только когда роутер или явный web-триггер просят свежие данные
            // (если поиск выключен, отвечающая модель всё равно может запросить его маркером [[WEB_SEARCH:...]])
            val skipSearchForMedia = !allowClientWebSearch ||
                (!routePlan.needSearch && !WEB_HINT_REGEX.containsMatchIn(pTrim)) ||
                (SELF_TOPIC_REGEX.containsMatchIn(pTrim) && !WEB_HINT_REGEX.containsMatchIn(pTrim))

            val effModelsToTry = ArrayList<String>().apply {
                if (strictMode) {
                    add(primaryModel)
                } else if (modelsToTry.isNotEmpty()) {
                    val nowM = System.currentTimeMillis()
                    if (!manualPrimary && routePlan.tier == ChatTier.FAST) {
                        val fastHead = modelsToTry.filter { it.contains("lite", ignoreCase = true) }
                        val flashMid = modelsToTry.filter { !it.contains("lite", ignoreCase = true) && it.contains("flash", ignoreCase = true) }
                        val restTail = modelsToTry.filter { it !in fastHead && it !in flashMid }
                        addAll(fastHead)
                        addAll(flashMid)
                        addAll(restTail)
                    } else if (!manualPrimary && routePlan.tier == ChatTier.BALANCED) {
                        val flashHead = modelsToTry.filter { it.contains("flash", ignoreCase = true) && !it.contains("lite", ignoreCase = true) }
                        val smartMid = modelsToTry.filter { it !in flashHead && !it.contains("lite", ignoreCase = true) }
                        val liteTail = modelsToTry.filter { it.contains("lite", ignoreCase = true) }
                        addAll(flashHead)
                        addAll(smartMid)
                        addAll(liteTail)
                    } else {
                        val liteTail = ArrayList<String>()
                        for (m in modelsToTry) {
                            if (m.contains("lite", ignoreCase = true) && m != primaryModel) liteTail.add(m)
                            else add(m)
                        }
                        if (size <= 1 && !primaryModel.contains("lite", ignoreCase = true)) {
                            for (cand in AiProvider.GEMINI.defaultModels) {
                                if (cand in this || cand.contains("lite", ignoreCase = true)) continue
                                if ((modelOverloadedUntilMs[cand] ?: 0L) > nowM) continue
                                if ((GeminiApiClient.modelBlockedUntilMs["gemini|$cand"] ?: 0L) > nowM) continue
                                if (ModelAvailabilityTester.isFreshlyUnavailable("gemini", cand, nowM)) continue
                                add(cand)
                                if (size >= 3) break
                            }
                        }
                        for (m in liteTail) {
                            if (m !in this) add(m)
                        }
                    }
                }
            }
            if (!strictMode && chatSticky?.provider == AiProvider.GEMINI) {
                val stModel = chatSticky.model
                val stUsable = (GeminiApiClient.modelBlockedUntilMs["gemini|$stModel"] ?: 0L) <= nowMs &&
                    (modelOverloadedUntilMs[stModel] ?: 0L) <= nowMs &&
                    !ModelAvailabilityTester.isFreshlyUnavailable("gemini", stModel, nowMs)
                if (stUsable) {
                    effModelsToTry.removeAll { it.equals(stModel, ignoreCase = true) }
                    effModelsToTry.add(0, stModel)
                    log("[STICKY] Приоритет последней живой модели: Gemini/$stModel (осталось ${GeminiApiClient.formatStickyRemaining(chatSticky.expiresAtMs, nowMs)})")
                } else {
                    GeminiApiClient.clearStickyModel("chat", AiProvider.GEMINI, "", stModel)
                }
            }

            for (model in effModelsToTry) {
            var rateLimitErrors = 0
            var search429Errors = 0
            var overloadErrors = 0
            var transportErrors = 0
            var notFoundErrors = 0
            var modelNotFound = false
            var modelZeroLimit = false
            var emptyOkErrors = 0
            var timedOut = false
            var skippedCoolingKeys = 0
            var modelAllowsSearch = true
            var gotReply: DirectChatResult? = null

            for (attempt in keys.indices) {
                val keyIdx = Math.floorMod(keyCursor.getAndIncrement(), keys.size)
                val apiKey = keys[keyIdx]
                val keySlot = "$model|$apiKey"
                if ((keyRateLimitedUntilMs[keySlot] ?: 0L) > System.currentTimeMillis()) {
                    skippedCoolingKeys++
                    lastError = "HTTP 429 ($model, ключ #${keyIdx + 1} на кулдауне)"
                    continue
                }

                val isVertex = GeminiKeyValidator.isVertexOnlyKey(apiKey)
                val effModel = if (isVertex) GeminiKeyValidator.mapModelForVertex(model) else model
                val globalSearchBucket = if (isVertex) "vertex|*" else "aistudio|*"
                val searchBucket = if (isVertex) "vertex|$effModel" else "aistudio|$effModel"
                val searchKeyBucket = "$searchBucket|$apiKey"
                val url = GeminiKeyValidator.buildGenerateUrl(model, apiKey, stream = true)
                val tag = if (isVertex) " [vertex]" else ""

                val nowAttemptMs = System.currentTimeMillis()
                var shouldDelay = false
                var attemptSearch = !skipSearchForMedia && !searchFailedThisRequest && modelAllowsSearch &&
                    (searchDisabledUntilMs[globalSearchBucket] ?: 0L) <= nowAttemptMs &&
                    (searchDisabledUntilMs[searchBucket] ?: 0L) <= nowAttemptMs &&
                    (searchDisabledUntilMs[searchKeyBucket] ?: 0L) <= nowAttemptMs
                var fellBackFromSearch = false
                var retryWithoutSearch: Boolean
                var retriedNoThinking = false

                do {
                    retryWithoutSearch = false
                    val supportsThinking = !effModel.contains("2.0", ignoreCase = true) && effModel !in noThinkingChatModels
                    val thinkBudgetForReq: Int? = if (supportsThinking) desiredThinkBudget else null
                    val searchTag = if (attemptSearch) "on" else "off"
                    val thinkTag = thinkBudgetForReq?.toString() ?: "auto"
                    log("[CHAT-API] -> $effModel$tag ; key=${keyIdx + 1}/${keys.size} ; history=${recent.size} ; search=$searchTag ; think=$thinkTag")

                    val reqBodyStr = buildPayload(useSearch = attemptSearch, thinkBudget = thinkBudgetForReq)
                    val req = Request.Builder()
                        .url(url)
                        .post(reqBodyStr.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()

                    val call = resolveChatClient(timeoutMul).newCall(req)
                    val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                        if (cause != null) call.cancel()
                    }
                    try {
                        val startMs = System.currentTimeMillis()
                        call.execute().use { resp ->
                            val code = resp.code
                            val body = resp.body
                            if (!resp.isSuccessful || body == null) {
                                val errBody = body?.string().orEmpty()
                                val errSnippet = summarizeApiError(errBody)
                                log("[CHAT-API] <- HTTP $code (${System.currentTimeMillis() - startMs}ms) ; $effModel ; $errSnippet")
                                if (verboseHttp && errBody.isNotBlank()) {
                                    NiobiEventBus.emit(
                                        NiobiLogTag.API,
                                        "[VERBOSE] HTTP $code $effModel (${errBody.length}ch)",
                                        errBody.take(1500)
                                    )
                                }
                                if ((code == 400 || code == 403) &&
                                    (errBody.contains("User location is not supported", ignoreCase = true) ||
                                     (errBody.contains("FAILED_PRECONDITION", ignoreCase = true) && errBody.contains("location", ignoreCase = true)))) {
                                    lastError = "Регион не поддерживается Google API — включи VPN"
                                    log("[CHAT-WARN] $lastError — прекращаю попытки Gemini")
                                    geminiGeoBlocked = true
                                    return@use
                                }
                                if (code == 403 && (errBody.contains("<html", ignoreCase = true) || errBody.contains("<!DOCTYPE html", ignoreCase = true))) {
                                    lastError = "Доступ к Google API заблокирован (HTTP 403 — проверь VPN/прокси)"
                                    log("[CHAT-WARN] $lastError — прекращаю попытки Gemini")
                                    geminiGeoBlocked = true
                                    return@use
                                }
                                if (code == 400 && thinkBudgetForReq != null && !retriedNoThinking && errBody.contains("thinking", ignoreCase = true)) {
                                    noThinkingChatModels.add(effModel)
                                    retriedNoThinking = true
                                    retryWithoutSearch = true
                                    log("[CHAT-API] $effModel не поддерживает thinkingConfig — повторяю без него")
                                    return@use
                                }
                                if (code == 429 && errBody.contains("limit: 0", ignoreCase = true)) {
                                    lastError = "HTTP 429 ($effModel): FreeTier limit: 0"
                                    log("[CHAT-FALLBACK] У $effModel квота limit: 0 — скрываю модель на 6 ч")
                                    modelOverloadedUntilMs[model] = System.currentTimeMillis() + GeminiApiClient.ZERO_LIMIT_COOLDOWN_MS
                                    GeminiApiClient.markModelBlocked("gemini|$model", GeminiApiClient.ZERO_LIMIT_COOLDOWN_MS)
                                    modelZeroLimit = true
                                    return@use
                                }
                                if (attemptSearch && (code == 400 || code == 403 || code == 429)) {
                                    if (code == 400) {
                                        log("[CHAT-SEARCH] $effModel вернула HTTP 400 с google_search — повторяю без поиска")
                                        modelAllowsSearch = false
                                        searchFailedThisRequest = true
                                        attemptSearch = false
                                        fellBackFromSearch = true
                                        retryWithoutSearch = true
                                        return@use
                                    }
                                    if (code == 429) {
                                        val now429 = System.currentTimeMillis()
                                        searchDisabledUntilMs[searchKeyBucket] = maxOf(
                                            searchDisabledUntilMs[searchKeyBucket] ?: 0L,
                                            now429 + SEARCH_COOLDOWN_MS
                                        )
                                        search429Errors++
                                        if (search429Errors >= 2 || keys.size <= 1) {
                                            searchFailedThisRequest = true
                                            searchDisabledUntilMs[searchBucket] = maxOf(
                                                searchDisabledUntilMs[searchBucket] ?: 0L,
                                                now429 + SEARCH_COOLDOWN_MS
                                            )
                                            searchDisabledUntilMs[globalSearchBucket] = maxOf(
                                                searchDisabledUntilMs[globalSearchBucket] ?: 0L,
                                                now429 + SEARCH_COOLDOWN_MS
                                            )
                                            log("[CHAT-SEARCH] $effModel вернула 2x HTTP 429 с google_search — отключаю поиск Google на 30 мин, повторяю без поиска")
                                            attemptSearch = false
                                            retryWithoutSearch = true
                                        } else {
                                            log("[CHAT-SEARCH] $effModel вернула HTTP 429 на ключе #${keyIdx + 1} — пробую следующий ключ с google_search")
                                        }
                                        return@use
                                    }
                                    log("[CHAT-SEARCH] $effModel вернула HTTP 403 с google_search — отключаю поиск на ключе #${keyIdx + 1}")
                                    searchDisabledUntilMs[searchKeyBucket] = maxOf(
                                        searchDisabledUntilMs[searchKeyBucket] ?: 0L,
                                        System.currentTimeMillis() + SEARCH_COOLDOWN_MS
                                    )
                                    attemptSearch = false
                                    retryWithoutSearch = true
                                    return@use
                                }
                                lastError = "HTTP $code ($effModel): $errSnippet"
                                when (code) {
                                    429 -> {
                                        rateLimitErrors++
                                        val isDaily429 = errBody.contains("PerDay", ignoreCase = true) ||
                                            errBody.contains("daily", ignoreCase = true)
                                        keyRateLimitedUntilMs[keySlot] = System.currentTimeMillis() +
                                            if (isDaily429) KEY_DAILY_429_COOLDOWN_MS else KEY_429_COOLDOWN_MS
                                        shouldDelay = true
                                    }
                                    503, 500 -> {
                                        overloadErrors++
                                        shouldDelay = true
                                    }
                                    404 -> {
                                        notFoundErrors++
                                        if (!isVertex || allVertexKeys || notFoundErrors >= keys.size) {
                                            modelNotFound = true
                                        }
                                    }
                                }
                                return@use
                            }

                            if (fellBackFromSearch) {
                                searchDisabledUntilMs[searchBucket] = System.currentTimeMillis() + SEARCH_COOLDOWN_MS
                                log("[CHAT-SEARCH] Без поиска ответ прошёл — отключаю google_search ($searchBucket) на 30 мин")
                            }

                            val acc = StringBuilder()
                            val rawFallback = StringBuilder()
                            val searchQueries = LinkedHashSet<String>()
                            val searchSources = LinkedHashSet<String>()
                            var gotSse = false
                            var firstTokenMs = 0L
                            var lastFinishReason = ""
                            var safetyBlockReason = ""
                            var lastVerboseMeta = ""
                            var streamBroken = false
                            val reader = BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8))

                            try {
                            while (isActive) {
                                val line = reader.readLine() ?: break
                                if (line.startsWith("data:")) {
                                    val dataStr = line.removePrefix("data:").trim()
                                    if (dataStr.isEmpty() || dataStr == "[DONE]") continue
                                    gotSse = true
                                    extractGroundingFromChunk(dataStr, searchQueries, searchSources)
                                    val br = extractSafetyBlockReason(dataStr)
                                    if (br.isNotEmpty()) safetyBlockReason = br
                                    val fr = extractFinishReasonFromChunk(dataStr)
                                    if (fr.isNotEmpty()) lastFinishReason = fr
                                    if (verboseHttp && (br.isNotEmpty() || fr.isNotEmpty() || dataStr.contains("promptFeedback") || dataStr.contains("usageMetadata"))) {
                                        lastVerboseMeta = dataStr
                                    }
                                    val chunkText = extractTextFromChunk(dataStr)
                                    if (chunkText.isNotEmpty()) {
                                        if (firstTokenMs == 0L) firstTokenMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                                        acc.append(chunkText)
                                        val snapshot = sanitizeStreamingReply(acc.toString())
                                        withContext(Dispatchers.Main) { onDelta(snapshot) }
                                    }
                                } else if (!gotSse) {
                                    rawFallback.append(line)
                                }
                            }
                            } catch (readEx: Exception) {
                                if (readEx is CancellationException || !isActive) throw CancellationException("Chat canceled")
                                if (isTlsOrStreamResetError(readEx)) {
                                    try { client.connectionPool.evictAll() } catch (_: Exception) {}
                                    val nowTls = System.currentTimeMillis()
                                    if (nowTls >= forceHttp1UntilMs) {
                                        log("[CHAT-NET] Сбой TLS/HTTP2 во время SSE (${readEx.javaClass.simpleName}) — сброс сокетов и переход на HTTP/1.1 на 10 мин")
                                    }
                                    forceHttp1UntilMs = nowTls + HTTP1_FALLBACK_COOLDOWN_MS
                                }
                                if (acc.isNotEmpty()) {
                                    streamBroken = true
                                    log("[CHAT-WARN] Обрыв SSE $effModel после ${acc.length} симв. (${readEx.javaClass.simpleName}) — дописываю")
                                } else {
                                    throw readEx
                                }
                            }

                            if (!gotSse && rawFallback.isNotEmpty()) {
                                val rawStr = rawFallback.toString()
                                extractGroundingFromChunk(rawStr, searchQueries, searchSources)
                                val br = extractSafetyBlockReason(rawStr)
                                if (br.isNotEmpty()) safetyBlockReason = br
                                val fr = extractFinishReasonFromChunk(rawStr)
                                if (fr.isNotEmpty()) lastFinishReason = fr
                                val singleText = extractTextFromChunk(rawStr)
                                if (singleText.isNotEmpty()) {
                                    acc.append(singleText)
                                    val snapshot = sanitizeStreamingReply(acc.toString())
                                    withContext(Dispatchers.Main) { onDelta(snapshot) }
                                }
                            }

                            if (acc.isNotEmpty() && lastFinishReason.isEmpty() && safetyBlockReason.isEmpty() && !streamBroken) {
                                val trimmedAcc = acc.toString().trimEnd()
                                if (gotSse && !trimmedAcc.endsWith("]]")) {
                                    streamBroken = true
                                    log("[CHAT-WARN] SSE EOF без finishReason ($effModel, ${acc.length} симв., gotSse=true) — включаю автодописывание")
                                } else {
                                    log("[CHAT-WARN] SSE EOF без finishReason ($effModel, ${acc.length} симв., gotSse=$gotSse)")
                                }
                            }
                            var nextJoinNeedsSpace = acc.isNotEmpty() && acc.last() == ' '
                            var combinedRaw = acc.toString().trim()
                            var contAttempt = 0
                            while (isActive && combinedRaw.isNotEmpty() && contAttempt < 4 && looksTruncatedReply(combinedRaw, lastFinishReason, streamBroken)) {
                                val wasBroken = streamBroken
                                streamBroken = false
                                contAttempt++
                                val reasonTag = lastFinishReason.ifEmpty { if (wasBroken) "SSE_EOF" else "TRUNCATED" }
                                log("[CHAT-CONT] $effModel оборвал ответ (finishReason=$reasonTag, ${combinedRaw.length} симв.) — дописываю часть ${contAttempt + 1}/5...")
                                val contContents = JSONArray()
                                for (i in 0 until contents.length()) {
                                    contContents.put(contents.get(i))
                                }
                                contContents.put(JSONObject().apply {
                                    put("role", "model")
                                    put("parts", JSONArray().put(JSONObject().put("text", combinedRaw)))
                                })
                                contContents.put(JSONObject().apply {
                                    put("role", "user")
                                    put("parts", JSONArray().put(JSONObject().put("text", "Продолжи свой предыдущий ответ ровно с места обрыва, без повторения уже написанного текста и без вступлений.")))
                                })
                                val contPayload = JSONObject().apply {
                                    put("systemInstruction", JSONObject().apply {
                                        put("parts", JSONArray().put(JSONObject().put("text", buildSysPrompt(useSearch = false))))
                                    })
                                    put("contents", contContents)
                                    put("safetySettings", JSONArray().apply {
                                        listOf(
                                            "HARM_CATEGORY_HARASSMENT",
                                            "HARM_CATEGORY_HATE_SPEECH",
                                            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                                            "HARM_CATEGORY_DANGEROUS_CONTENT"
                                        ).forEach { cat ->
                                            put(JSONObject().apply {
                                                put("category", cat)
                                                put("threshold", "BLOCK_NONE")
                                            })
                                        }
                                    })
                                    put("generationConfig", JSONObject().apply {
                                        put("temperature", 0.7)
                                        put("maxOutputTokens", 8192)
                                    })
                                }.toString()

                                val contReq = Request.Builder()
                                    .url(url)
                                    .post(contPayload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                                    .build()
                                val contCall = resolveChatClient(timeoutMul).newCall(contReq)
                                val contCancel = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                                    if (cause != null) contCall.cancel()
                                }
                                var nextFinish = ""
                                var nextBroken = false
                                val partAcc = StringBuilder()
                                try {
                                    contCall.execute().use { cResp ->
                                        val cBody = cResp.body
                                        if (cResp.isSuccessful && cBody != null) {
                                            var cGotSse = false
                                            val cRawFb = StringBuilder()
                                            val cReader = BufferedReader(InputStreamReader(cBody.byteStream(), Charsets.UTF_8))
                                            try {
                                                while (isActive) {
                                                    val cLine = cReader.readLine() ?: break
                                                    if (cLine.startsWith("data:")) {
                                                        val cData = cLine.removePrefix("data:").trim()
                                                        if (cData.isEmpty() || cData == "[DONE]") continue
                                                        cGotSse = true
                                                        val fr = extractFinishReasonFromChunk(cData)
                                                        if (fr.isNotEmpty()) nextFinish = fr
                                                        val cChunk = extractTextFromChunk(cData)
                                                        if (cChunk.isNotEmpty()) {
                                                            partAcc.append(cChunk)
                                                            val mergedLive = mergeContinuationChunk(combinedRaw, partAcc.toString(), nextJoinNeedsSpace)
                                                            val snap = sanitizeStreamingReply(mergedLive)
                                                            withContext(Dispatchers.Main) { onDelta(snap) }
                                                        }
                                                    } else if (!cGotSse) {
                                                        cRawFb.append(cLine)
                                                    }
                                                }
                                            } catch (cReadEx: Exception) {
                                                if (cReadEx is CancellationException || !isActive) throw CancellationException("Chat canceled")
                                                if (isTlsOrStreamResetError(cReadEx)) {
                                                    try { client.connectionPool.evictAll() } catch (_: Exception) {}
                                                    forceHttp1UntilMs = System.currentTimeMillis() + HTTP1_FALLBACK_COOLDOWN_MS
                                                }
                                                if (partAcc.isNotEmpty()) {
                                                    nextBroken = true
                                                    log("[CHAT-CONT] Обрыв дописывания (${cReadEx.javaClass.simpleName}) после +${partAcc.length} симв.")
                                                } else {
                                                    throw cReadEx
                                                }
                                            }
                                            if (!cGotSse && cRawFb.isNotEmpty()) {
                                                val fbStr = cRawFb.toString()
                                                val fr = extractFinishReasonFromChunk(fbStr)
                                                if (fr.isNotEmpty()) nextFinish = fr
                                                partAcc.append(extractTextFromChunk(fbStr))
                                            }
                                            if (cGotSse && partAcc.isNotEmpty() && nextFinish.isEmpty() && !partAcc.toString().trimEnd().endsWith("]]")) {
                                                nextBroken = true
                                            }
                                        } else {
                                            log("[CHAT-CONT] HTTP ${cResp.code} при дописывании $effModel — останавливаю дописывание")
                                        }
                                    }
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (cEx: Exception) {
                                    log("[CHAT-CONT] Ошибка дописывания (${cEx.javaClass.simpleName}: ${cEx.message?.take(100)})")
                                    break
                                } finally {
                                    contCancel?.dispose()
                                }
                                val addedRaw = partAcc.toString().trimEnd()
                                if (addedRaw.isBlank()) break
                                val nextCombined = mergeContinuationChunk(combinedRaw, addedRaw, nextJoinNeedsSpace)
                                if (nextCombined.length <= combinedRaw.length + 2) break
                                nextJoinNeedsSpace = partAcc.isNotEmpty() && partAcc.last() == ' '
                                combinedRaw = nextCombined
                                lastFinishReason = nextFinish
                                streamBroken = nextBroken
                                log("[CHAT-CONT] +${addedRaw.trim().length} симв. (всего=${combinedRaw.length}, finish=${nextFinish.ifEmpty { if (nextBroken) "SSE_EOF" else "EMPTY" }})")
                                val snapFinal = sanitizeStreamingReply(combinedRaw)
                                withContext(Dispatchers.Main) { onDelta(snapFinal) }
                            }

                            if (verboseHttp) {
                                val metaDetail = lastVerboseMeta.ifBlank { rawFallback.toString() }.take(1500)
                                NiobiEventBus.emit(
                                    NiobiLogTag.API,
                                    "[VERBOSE] SSE $effModel len=${combinedRaw.length} finish=${lastFinishReason.ifEmpty { "NONE" }} block=${safetyBlockReason.ifEmpty { "NONE" }}",
                                    metaDetail
                                )
                            }
                            val rawFinal = combinedRaw
                            if (rawFinal.isNotEmpty()) {
                                modelOverloadedUntilMs.remove(model)
                                GeminiApiClient.unblockModel("gemini|$model")
                                GeminiApiClient.recordStickyModel("chat", prefs, AiProvider.GEMINI, "", model, visionCapable = true)
                                ModelAvailabilityTester.recordPassiveOk("gemini", model, System.currentTimeMillis() - startMs)
                                if (model != primaryModel) {
                                    log("[CHAT-FALLBACK] Ответ от $effModel (основная $primaryModel сохранена)")
                                }
                                gotReply = finalizeChatText(
                                    rawFinal = rawFinal,
                                    provider = AiProvider.GEMINI,
                                    modelLabel = effModel,
                                    startMs = startMs,
                                    searchQueries = searchQueries,
                                    searchSources = searchSources,
                                    isFallback = provIdx > 0 || (prefs.modelSelectionMode == "manual" && model != primaryModel),
                                    ttftMs = firstTokenMs
                                )
                                return@use
                            } else if (safetyBlockReason.isNotEmpty()) {
                                lastError = "Фильтр Gemini заблокировал запрос ($safetyBlockReason)"
                                log("[CHAT-WARN] Фильтр Gemini ($safetyBlockReason) на $effModel — прерываю перебор Gemini")
                                geminiSafetyBlocked = true
                            } else {
                                emptyOkErrors++
                                lastError = "Пустой ответ от модели ($effModel)"
                                log("[CHAT-WARN] HTTP 200, но текст ответа пуст ($effModel, finish=${lastFinishReason.ifEmpty { "NONE" }})")
                            }
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException || !isActive) throw CancellationException("Chat canceled")
                        log("[CHAT-EXC] $effModel ; ${e.javaClass.simpleName}: ${e.message}")
                        if (e is java.net.UnknownHostException) {
                            dnsErrors++
                            geminiDnsError = true
                            lastError = "Нет связи с Google API (проверь интернет или VPN/прокси)."
                            break
                        }
                        if (isTlsOrStreamResetError(e)) {
                            transportErrors++
                            try { client.connectionPool.evictAll() } catch (_: Exception) {}
                            val nowTls = System.currentTimeMillis()
                            if (nowTls >= forceHttp1UntilMs) {
                                log("[CHAT-NET] Сбой TLS/HTTP2 (${e.javaClass.simpleName}) — сброс сокетов и переход на HTTP/1.1 на 10 мин")
                            }
                            forceHttp1UntilMs = nowTls + HTTP1_FALLBACK_COOLDOWN_MS
                            lastError = "Сбой TLS/HTTP2 ($effModel): ${e.javaClass.simpleName}"
                            shouldDelay = true
                        } else if (e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException) {
                            lastError = "Превышено время ожидания ответа от $effModel"
                            overloadErrors++
                            timedOut = true
                        } else {
                            transportErrors++
                            lastError = e.message ?: "Ошибка соединения"
                            shouldDelay = true
                        }
                    } finally {
                        cancelHandle?.dispose()
                    }
                } while (retryWithoutSearch)

                gotReply?.let { return@withContext it }
                if (geminiGeoBlocked || geminiDnsError || geminiSafetyBlocked || modelZeroLimit || emptyOkErrors >= 1 || transportErrors >= 1 || timedOut || overloadErrors >= 1 || modelNotFound || rateLimitErrors >= 1) {
                    GeminiApiClient.clearStickyModel("chat", AiProvider.GEMINI, "", model)
                }
                if (geminiGeoBlocked || geminiDnsError || geminiSafetyBlocked) break
                if (modelZeroLimit) break
                if (emptyOkErrors >= 1) {
                    consecutiveEmptyModels++
                    if (consecutiveEmptyModels >= 3) {
                        log("[CHAT-WARN] 3 модели Gemini подряд вернули пустой HTTP 200 — переключаю провайдер")
                        geminiSafetyBlocked = true
                    }
                    break
                }

                if (transportErrors >= 2) {
                    modelOverloadedUntilMs[model] = System.currentTimeMillis() + MODEL_TRANSPORT_COOLDOWN_MS
                    consecutiveTransportFailModels++
                    log("[CHAT-FALLBACK] 2 сетевых/TLS-обрыва на $model — переключаю модель")
                    if (consecutiveTransportFailModels >= 2 && hasOtherProviders) {
                        log("[CHAT-PROVIDER] Серия TLS-обрывов до Google API — пробую следующий провайдер")
                        geminiTransportFailed = true
                    }
                    break
                }
                val overloadLimit = 1
                if (timedOut || overloadErrors >= overloadLimit) {
                    modelOverloadedUntilMs[model] = System.currentTimeMillis() + MODEL_503_COOLDOWN_MS
                    log("[CHAT-FALLBACK] Переключаю с $model (перегруз/таймаут)")
                    break
                }
                if (modelNotFound) {
                    GeminiApiClient.markModelBlocked("gemini|$model", GeminiApiClient.NOT_FOUND_COOLDOWN_MS)
                    log("[CHAT-FALLBACK] Модель $model недоступна (404) — скрываю на 12 ч")
                    break
                }
                if (model != primaryModel && rateLimitErrors >= 3) {
                    modelOverloadedUntilMs[model] = System.currentTimeMillis() + MODEL_429_COOLDOWN_MS
                    log("[CHAT-FALLBACK] У $model 3x429 подряд, ставлю модель на кулдаун и пробую следующую")
                    break
                }
                if (model == primaryModel && rateLimitErrors >= keys.size) {
                    modelOverloadedUntilMs[model] = System.currentTimeMillis() + MODEL_429_COOLDOWN_MS
                    log("[CHAT-FALLBACK] У основной $model все ключи в 429, ставлю на кулдаун")
                    break
                }
                if (shouldDelay) {
                    delay(250L)
                }
            }
                if (skippedCoolingKeys >= keys.size) {
                    GeminiApiClient.clearStickyModel("chat", AiProvider.GEMINI, "", model)
                }
                if (geminiGeoBlocked || geminiDnsError || geminiSafetyBlocked || geminiTransportFailed) break
            }
        }

        val failMsg = if (triedProviders > 0 && dnsErrors >= triedProviders) {
            "Нет связи с API (проверь интернет или VPN/прокси)."
        } else {
            "Не удалось получить ответ ($lastError)"
        }
        if (lastProviderName.equals("Gemini", ignoreCase = true)) {
            ProviderStatsStore.recordError("Gemini", failMsg)
        }
        log("[CHAT-ERR] $failMsg")
        return@withContext DirectChatResult(failMsg, logBuf.toString(), isError = true, providerName = lastProviderName)
    }

    private fun generateImage(
        context: Context,
        prefs: PrefsManager,
        prompt: String,
        sourceImage: ChatAttachment?,
        log: (String) -> Unit
    ): ChatAttachment? {
        val keys = prefs.getProviderKeysList(AiProvider.GEMINI)
        if (keys.isEmpty()) return generateImageViaPollinations(context, prompt, log)
        val scannedImg = prefs.getScannedModelsList(AiProvider.GEMINI).filter { it.contains("image", ignoreCase = true) }
        val imgModels = (scannedImg + listOf(
            "gemini-3.1-flash-image",
            "gemini-3.1-flash-lite-image",
            "gemini-3-pro-image",
            "gemini-2.5-flash-image"
        )).distinct()
        val parts = JSONArray()
        if (sourceImage != null) {
            AttachmentManager.buildGeminiParts(listOf(sourceImage), includeInlineBinary = true).forEach { parts.put(it) }
        }
        parts.put(JSONObject().put("text", prompt))
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", parts)
            }))
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().put("IMAGE").put("TEXT"))
            })
        }.toString()

        for (model in imgModels) {
            if ((GeminiApiClient.modelBlockedUntilMs["img|$model"] ?: 0L) > System.currentTimeMillis()) {
                continue
            }
            for (attempt in 0 until minOf(keys.size, 3)) {
                val apiKey = keys[Math.floorMod(keyCursor.getAndIncrement(), keys.size)]
                if (GeminiKeyValidator.isVertexOnlyKey(apiKey)) continue
                val url = GeminiKeyValidator.buildGenerateUrl(model, apiKey, stream = false)
                log("[CHAT-IMG] -> $model ; src=${sourceImage?.name ?: "none"}")
                val req = Request.Builder()
                    .url(url)
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                var skipModel = false
                try {
                    client.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            log("[CHAT-IMG] <- HTTP ${resp.code} ; $model ; ${summarizeApiError(body)}")
                            if (resp.code == 404 || (resp.code == 429 && body.contains("limit: 0", ignoreCase = true))) {
                                GeminiApiClient.markModelBlocked("img|$model", 600_000L)
                                skipModel = true
                            } else if (resp.code == 503) {
                                skipModel = true
                            }
                            return@use
                        }
                        val cands = JSONObject(body).optJSONArray("candidates") ?: return@use
                        val pArr = cands.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts") ?: return@use
                        for (i in 0 until pArr.length()) {
                            val inline = pArr.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                            val mime = inline.optString("mimeType", "image/png")
                            val data = inline.optString("data", "")
                            if (mime.startsWith("image/") && data.isNotEmpty()) {
                                return AttachmentManager.createGeneratedImageFile(context, data, mime)
                            }
                        }
                    }
                } catch (e: Exception) {
                    log("[CHAT-IMG] EXC $model ; ${e.javaClass.simpleName}: ${e.message}")
                }
                if (skipModel) break
            }
        }
        return generateImageViaPollinations(context, prompt, log)
    }

    private fun generateImageViaPollinations(
        context: Context,
        prompt: String,
        log: (String) -> Unit
    ): ChatAttachment? {
        return try {
            val encoded = java.net.URLEncoder.encode(prompt.trim().take(500), "UTF-8").replace("+", "%20")
            val seed = (System.currentTimeMillis() % 100000L).toInt()
            val url = "https://image.pollinations.ai/prompt/$encoded?width=1024&height=1024&nologo=true&seed=$seed"
            log("[CHAT-IMG] -> pollinations.ai (fallback)")
            val imgClient = client.newBuilder()
                .readTimeout(45, TimeUnit.SECONDS)
                .callTimeout(55, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Niobi-Android/${BuildConfig.VERSION_NAME}")
                .get()
                .build()
            imgClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    log("[CHAT-IMG] <- pollinations HTTP ${resp.code}")
                    return null
                }
                val mime = resp.header("Content-Type")?.substringBefore(";")?.trim().orEmpty()
                val bytes = resp.body?.bytes() ?: return null
                if (bytes.size < 1024 || (!mime.startsWith("image/") && mime.isNotEmpty())) {
                    log("[CHAT-IMG] <- pollinations invalid payload (${bytes.size}b, mime=$mime)")
                    return null
                }
                val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                AttachmentManager.createGeneratedImageFile(context, b64, mime.ifEmpty { "image/jpeg" })
            }
        } catch (e: Exception) {
            log("[CHAT-IMG] EXC pollinations ; ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun extractGroundingFromChunk(
        jsonStr: String,
        queriesOut: MutableSet<String>,
        sourcesOut: MutableSet<String>
    ) {
        try {
            val root = JSONObject(jsonStr)
            val first = root.optJSONArray("candidates")?.optJSONObject(0) ?: return
            val gm = first.optJSONObject("groundingMetadata") ?: return
            val qArr = gm.optJSONArray("webSearchQueries")
            if (qArr != null) {
                for (i in 0 until qArr.length()) {
                    val q = qArr.optString(i, "").trim()
                    if (q.isNotEmpty()) queriesOut.add(q)
                }
            }
            val chunks = gm.optJSONArray("groundingChunks")
            if (chunks != null) {
                for (i in 0 until chunks.length()) {
                    val web = chunks.optJSONObject(i)?.optJSONObject("web") ?: continue
                    val title = web.optString("title", "").trim()
                    val uri = web.optString("uri", "").trim()
                    if (title.isNotEmpty() || uri.isNotEmpty()) {
                        sourcesOut.add(if (title.isNotEmpty() && uri.isNotEmpty()) "$title ($uri)" else title.ifEmpty { uri })
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun extractFinishReasonFromChunk(jsonStr: String): String {
        return try {
            val root = JSONObject(jsonStr)
            val first = root.optJSONArray("candidates")?.optJSONObject(0) ?: return ""
            first.optString("finishReason", "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    private val FENCE_LINE_REGEX = Regex("""(?m)^\s*```""")
    private val HR_DASH_REGEX = Regex("^[-—–]{3,}\$")
    private val BULLET_STAR_REGEX = Regex("""^\s*\*\s+""")
    private val UNESCAPED_STAR_REGEX = Regex("""(?<!\\)\*""")

    private val DANGLING_TAIL_WORD_REGEX = Regex(
        """(?:^|[\s,(«—–])(?:и|а|но|или|либо|что|чтобы|если|когда|потому|поэтому|однако|прич[её]м|например|для|без|при|через|после|перед|между|среди|кроме|вместо|из-за|из-под|в|во|к|ко|с|со|о|об|от|до|из|по|за|под|над|про|у|the|and|or|but|with|for|from|into|because|to)$""",
        RegexOption.IGNORE_CASE
    )

    private fun looksTruncatedReply(
        text: String,
        finishReason: String,
        streamBroken: Boolean = false
    ): Boolean {
        val fr = finishReason.uppercase()
        if (fr == "MAX_TOKENS" || fr == "LENGTH") return true
        val t = text.trimEnd()
        if (t.isEmpty()) return false
        if (streamBroken && !t.endsWith("]]")) return true
        if (t.length >= 20 && FENCE_LINE_REGEX.findAll(t).count() % 2 == 1) return true

        val last = t.last()
        val lastLine = t.substringAfterLast('\n').trimEnd()
        if (t.length >= 45) {
            if (last in charArrayOf('[', '(', '{', '«', ',', '\\', '/')) return true
            if ((last == '-' || last == '—' || last == '–') && !lastLine.matches(HR_DASH_REGEX)) return true
            if (DANGLING_TAIL_WORD_REGEX.containsMatchIn(lastLine)) return true
            if (last.isLetterOrDigit()) {
                val noEscDollar = lastLine.replace("\\$", "").replace("$$", "")
                val dollarCount = noEscDollar.count { it == '$' }
                if (dollarCount % 2 == 1) {
                    val afterDollar = noEscDollar.substringAfterLast('$')
                    if (afterDollar.contains('\\') || afterDollar.contains('{') || afterDollar.firstOrNull()?.isLetter() == true) {
                        return true
                    }
                }
                if (lastLine.count { it == '(' } > lastLine.count { it == ')' }) {
                    return true
                }
            }
        }

        if (t.length < 450) return false
        if (!streamBroken && (fr == "STOP" || fr == "END_TURN")) return false
        val lineNoBullet = lastLine.replaceFirst(BULLET_STAR_REGEX, "")
        val unescapedStars = UNESCAPED_STAR_REGEX.findAll(lineNoBullet).count()
        if (unescapedStars % 2 == 1) return true
        if (t.length >= 900 && last.isLetterOrDigit()) {
            return true
        }
        return false
    }

    private fun mergeContinuationChunk(
        existing: String,
        addition: String,
        forceSpaceIfNoOverlap: Boolean = false
    ): String {
        val addRaw = addition.trimEnd()
        if (addRaw.isBlank()) return existing
        if (existing.isEmpty()) return addRaw.trimStart()
        val addTrimmed = addRaw.trimStart(' ', '\t', '\r', '\n')
        val leadingWs = addRaw.substring(0, addRaw.length - addTrimmed.length)
        val tailWindow = existing.takeLast(minOf(160, existing.length))
        val maxOverlap = minOf(tailWindow.length, addTrimmed.length)
        var overlapLen = 0
        for (len in maxOverlap downTo 4) {
            if (tailWindow.endsWith(addTrimmed.substring(0, len))) {
                overlapLen = len
                break
            }
        }
        val cleanAdd = if (overlapLen > 0) addTrimmed.substring(overlapLen) else addTrimmed
        if (cleanAdd.isEmpty()) return existing
        if (overlapLen == 0 && leadingWs.isNotEmpty()) {
            val sep = if (leadingWs.contains('\n')) "\n" else " "
            return "$existing$sep$cleanAdd"
        }
        val needSpace = overlapLen == 0 &&
            cleanAdd.first().isLetterOrDigit() &&
            (forceSpaceIfNoOverlap || existing.last() in ".,:;!?")
        return if (needSpace) "$existing $cleanAdd" else "$existing$cleanAdd"
    }

    private suspend fun autoContinueExternalReply(
        provider: AiProvider,
        prefs: PrefsManager,
        systemPrompt: String,
        recentHistory: List<ChatMessage>,
        userPrompt: String,
        attachments: List<ChatAttachment>,
        initialRaw: String,
        initialFinishReason: String = "",
        initialStreamBroken: Boolean = false,
        onDelta: (String) -> Unit,
        log: (String) -> Unit,
        customEndpoint: CustomEndpoint? = null
    ): String {
        var combined = initialRaw
        var lastFinish = initialFinishReason
        var lastBroken = initialStreamBroken
        var contStep = 0
        while (currentCoroutineContext().isActive && contStep < 3 && looksTruncatedReply(combined, lastFinish, lastBroken)) {
            contStep++
            val why = lastFinish.ifEmpty { if (lastBroken) "SSE_EOF" else "HEURISTIC" }
            log("[CHAT-CONT] ответ оборван ($why, ${combined.length} симв.) — дописываю часть ${contStep + 1}/4...")
            val extHistory = recentHistory.toMutableList()
            val lastIsUser = extHistory.lastOrNull()?.let { it.role == "user" && it.body.trim() == userPrompt.trim() } == true
            if (!lastIsUser && userPrompt.isNotBlank()) {
                extHistory.add(ChatMessage(role = "user", body = userPrompt))
            }
            extHistory.add(ChatMessage(role = "agent", body = combined))
            val contPrompt = "Продолжи свой предыдущий ответ ровно с места обрыва. Не повторяй уже написанное и не добавляй вступлений."
            val basePrefix = combined
            val nextPart = MultiProviderAdapter.streamChat(
                provider = provider,
                prefs = prefs,
                systemPrompt = systemPrompt,
                recentHistory = extHistory,
                userPrompt = contPrompt,
                attachments = emptyList(),
                sanitize = { partSnap ->
                    val merged = mergeContinuationChunk(basePrefix, sanitizeStreamingReply(partSnap))
                    merged
                },
                onDelta = onDelta,
                log = log,
                hasOtherProviders = false,
                customEndpoint = customEndpoint
            )
            val rawPart = nextPart.rawText?.trim().orEmpty()
            if (rawPart.isEmpty()) break
            val updated = mergeContinuationChunk(combined, rawPart)
            if (updated.length <= combined.length + 10) break
            combined = updated
            lastFinish = nextPart.finishReason
            lastBroken = nextPart.streamBroken
            withContext(Dispatchers.Main) { onDelta(sanitizeStreamingReply(combined)) }
        }
        return combined
    }

    private fun extractTextFromChunk(jsonStr: String): String {
        return try {
            val root = JSONObject(jsonStr)
            val candidates = root.optJSONArray("candidates") ?: return ""
            val first = candidates.optJSONObject(0) ?: return ""
            val content = first.optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""
            val out = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                if (p.optBoolean("thought", false)) continue
                val t = p.optString("text", "")
                if (t.isNotEmpty()) out.append(t)
            }
            out.toString()
        } catch (_: Exception) {
            ""
        }
    }
}
