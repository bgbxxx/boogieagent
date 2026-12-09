package com.boogie.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class ProviderStreamResult(
    val rawText: String? = null,
    val usedModel: String = "",
    val startedAtMs: Long = 0L,
    val error: String? = null,
    val isDnsError: Boolean = false
)

object MultiProviderAdapter {

    private val keyCursor = AtomicInteger(0)

    private val chatClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .callTimeout(75, TimeUnit.SECONDS)
        .build()

    private val agentClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(24, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .build()

    fun cancelActiveAgentRequests() {
        try {
            agentClient.dispatcher.cancelAll()
        } catch (_: Exception) {}
    }

    private fun buildModelsOrder(provider: AiProvider, prefs: PrefsManager, preferVision: Boolean): List<String> {
        val primary = prefs.getProviderModel(provider)
        val scanned = prefs.getScannedModelsList(provider)
            .filter { !it.contains("image", ignoreCase = true) && !it.contains("whisper", ignoreCase = true) }
        val base = if (prefs.modelSelectionMode == "auto" && scanned.isNotEmpty()) {
            (scanned + primary + provider.defaultModels).distinct()
        } else {
            (listOf(primary) + scanned + provider.defaultModels).distinct()
        }
        val prioritized = if (preferVision) {
            val vis = base.filter { provider.supportsVisionModel(it) }
            val nonVis = base.filter { !provider.supportsVisionModel(it) }
            vis + nonVis
        } else {
            base
        }
        val now = System.currentTimeMillis()
        val healthy = prioritized.filter { (GeminiApiClient.overloadedUntilMs["${provider.id}|$it"] ?: 0L) <= now }
        val cooling = prioritized
            .filter { (GeminiApiClient.overloadedUntilMs["${provider.id}|$it"] ?: 0L) > now }
            .sortedBy { GeminiApiClient.overloadedUntilMs["${provider.id}|$it"] ?: 0L }
        return healthy + cooling
    }

    private fun summarizeErr(body: String): String {
        try {
            val root = JSONObject(body)
            val err = root.optJSONObject("error")
            if (err != null) {
                val msg = err.optString("message", "").replace("\n", " ").trim()
                if (msg.isNotEmpty()) return msg.take(220)
            }
            val msg = root.optString("message", "").replace("\n", " ").trim()
            if (msg.isNotEmpty()) return msg.take(220)
        } catch (_: Exception) {}
        return body.take(220).replace("\n", " ")
    }

    // -----------------------------------------------------------------
    // CHAT STREAMING (OpenAI / Groq / DeepSeek / Claude)
    // -----------------------------------------------------------------
    suspend fun streamChat(
        provider: AiProvider,
        prefs: PrefsManager,
        systemPrompt: String,
        recentHistory: List<ChatMessage>,
        userPrompt: String,
        attachments: List<ChatAttachment>,
        sanitize: (String) -> String,
        onDelta: (String) -> Unit,
        log: (String) -> Unit
    ): ProviderStreamResult = withContext(Dispatchers.IO) {
        val keys = prefs.getProviderKeysList(provider)
        if (keys.isEmpty()) {
            return@withContext ProviderStreamResult(error = "Нет API-ключей для ${provider.displayName}")
        }
        if (provider.effectiveBaseUrl(prefs).isEmpty()) {
            return@withContext ProviderStreamResult(error = "Не задан Base URL для Своего API")
        }
        val hasImages = attachments.any { it.isImage } ||
            recentHistory.takeLast(4).any { msg -> msg.attachments.any { it.isImage } }
        val models = buildModelsOrder(provider, prefs, preferVision = hasImages)
        var lastErr = "Ошибка ${provider.displayName}"

        for (model in models) {
            val modelSlot = "${provider.id}|$model"
            val canVision = provider.supportsVisionModel(model)
            val payload = when (provider.protocol) {
                ApiProtocol.OPENAI -> buildOpenAiChatPayload(provider, model, systemPrompt, recentHistory, userPrompt, attachments, canVision)
                ApiProtocol.ANTHROPIC -> buildAnthropicChatPayload(model, systemPrompt, recentHistory, userPrompt, attachments)
                ApiProtocol.GEMINI -> return@withContext ProviderStreamResult(error = "Неверный протокол")
            }

            var overloadErrors = 0
            var rateLimitErrors = 0
            var modelNotFound = false
            var geoBlocked = false

            for (attempt in keys.indices) {
                val keyIdx = Math.floorMod(keyCursor.getAndIncrement(), keys.size)
                val apiKey = keys[keyIdx]
                val keySlot = "${provider.id}|$model|$apiKey"
                if ((GeminiApiClient.keyRateLimitedUntilMs[keySlot] ?: 0L) > System.currentTimeMillis()) {
                    lastErr = "HTTP 429 (${provider.shortName}/$model, ключ #${keyIdx + 1} на кулдауне)"
                    continue
                }

                val url = when (provider.protocol) {
                    ApiProtocol.OPENAI -> "${provider.effectiveBaseUrl(prefs)}/chat/completions"
                    ApiProtocol.ANTHROPIC -> "${provider.effectiveBaseUrl(prefs)}/messages"
                    ApiProtocol.GEMINI -> ""
                }
                log("[CHAT-API] -> ${provider.shortName}/$model ; key=${keyIdx + 1}/${keys.size} ; history=${recentHistory.size}")

                val reqBuilder = Request.Builder()
                    .url(url)
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                when (provider.protocol) {
                    ApiProtocol.OPENAI -> {
                        reqBuilder.header("Authorization", "Bearer $apiKey")
                        if (provider == AiProvider.OPENROUTER) {
                            reqBuilder.header("HTTP-Referer", "https://github.com/bgbxxx/boogieagent")
                            reqBuilder.header("X-Title", "Niobi")
                        }
                    }
                    ApiProtocol.ANTHROPIC -> {
                        reqBuilder.header("x-api-key", apiKey)
                        reqBuilder.header("anthropic-version", "2023-06-01")
                    }
                    ApiProtocol.GEMINI -> Unit
                }

                val startMs = System.currentTimeMillis()
                try {
                    chatClient.newCall(reqBuilder.build()).execute().use { resp ->
                        val code = resp.code
                        val body = resp.body
                        if (!resp.isSuccessful || body == null) {
                            val errBody = body?.string().orEmpty()
                            val snippet = summarizeErr(errBody)
                            log("[CHAT-API] <- HTTP $code (${System.currentTimeMillis() - startMs}ms) ; ${provider.shortName}/$model ; $snippet")
                            lastErr = "HTTP $code (${provider.shortName}/$model): $snippet"
                            val low = errBody.lowercase()
                            if (code == 403 && (low.contains("<html") || low.contains("unsupported_country") || low.contains("country"))) {
                                geoBlocked = true
                                return@use
                            }
                            when (code) {
                                429 -> {
                                    rateLimitErrors++
                                    GeminiApiClient.keyRateLimitedUntilMs[keySlot] = System.currentTimeMillis() + GeminiApiClient.KEY_429_COOLDOWN_MS
                                }
                                500, 502, 503, 529 -> overloadErrors++
                                404, 400 -> {
                                    if (code == 404 || low.contains("model") && (low.contains("not found") || low.contains("does not exist") || low.contains("decommissioned"))) {
                                        modelNotFound = true
                                    } else {
                                        overloadErrors++
                                    }
                                }
                            }
                            return@use
                        }

                        GeminiApiClient.overloadedUntilMs.remove(modelSlot)
                        val acc = StringBuilder()
                        val rawFallback = StringBuilder()
                        var gotSse = false
                        val reader = BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8))

                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.startsWith("data:")) {
                                val dataStr = line.removePrefix("data:").trim()
                                if (dataStr.isEmpty() || dataStr == "[DONE]") continue
                                gotSse = true
                                val delta = when (provider.protocol) {
                                    ApiProtocol.OPENAI -> extractOpenAiDelta(dataStr)
                                    ApiProtocol.ANTHROPIC -> extractAnthropicDelta(dataStr)
                                    ApiProtocol.GEMINI -> ""
                                }
                                if (delta.isNotEmpty()) {
                                    acc.append(delta)
                                    val snap = sanitize(acc.toString())
                                    withContext(Dispatchers.Main) { onDelta(snap) }
                                }
                            } else if (!gotSse) {
                                rawFallback.append(line)
                            }
                        }

                        if (!gotSse && rawFallback.isNotEmpty()) {
                            val single = when (provider.protocol) {
                                ApiProtocol.OPENAI -> extractOpenAiNonStreamText(rawFallback.toString())
                                ApiProtocol.ANTHROPIC -> extractAnthropicNonStreamText(rawFallback.toString())
                                ApiProtocol.GEMINI -> ""
                            }
                            if (single.isNotEmpty()) {
                                acc.append(single)
                                val snap = sanitize(acc.toString())
                                withContext(Dispatchers.Main) { onDelta(snap) }
                            }
                        }

                        val finalRaw = acc.toString().trim()
                        if (finalRaw.isNotEmpty()) {
                            return@withContext ProviderStreamResult(
                                rawText = finalRaw,
                                usedModel = "${provider.shortName}/$model",
                                startedAtMs = startMs
                            )
                        } else {
                            lastErr = "Пустой ответ от ${provider.shortName}/$model"
                            log("[CHAT-WARN] HTTP 200, но текст пуст (${provider.shortName}/$model)")
                        }
                    }
                } catch (e: Exception) {
                    lastErr = "${provider.shortName}/$model: ${e.message ?: "Ошибка сети"}"
                    log("[CHAT-EXC] ${provider.shortName}/$model ; ${e.javaClass.simpleName}: ${e.message}")
                    if (e is java.net.UnknownHostException) {
                        return@withContext ProviderStreamResult(
                            error = "Нет связи с API (проверь интернет или VPN/прокси).",
                            isDnsError = true
                        )
                    }
                    overloadErrors++
                }

                if (geoBlocked) {
                    return@withContext ProviderStreamResult(error = "Доступ к ${provider.displayName} ограничен по региону (HTTP 403)")
                }
                if (modelNotFound) {
                    GeminiApiClient.overloadedUntilMs[modelSlot] = System.currentTimeMillis() + 600_000L
                    break
                }
                if (overloadErrors >= 1) {
                    GeminiApiClient.overloadedUntilMs[modelSlot] = System.currentTimeMillis() + GeminiApiClient.OVERLOAD_COOLDOWN_MS
                    break
                }
                if (rateLimitErrors >= minOf(keys.size, 3)) {
                    GeminiApiClient.overloadedUntilMs[modelSlot] = System.currentTimeMillis() + GeminiApiClient.MODEL_429_COOLDOWN_MS
                    break
                }
                delay(250L)
            }
        }

        ProviderStreamResult(error = lastErr)
    }

    // -----------------------------------------------------------------
    // AGENT STEP DECISION (OpenAI / Groq / DeepSeek / Claude)
    // -----------------------------------------------------------------
    suspend fun decideAgentStep(
        provider: AiProvider,
        prefs: PrefsManager,
        systemPrompt: String,
        userMessage: String,
        screenshotBase64: String?,
        refMedia: List<Pair<String, String>>,
        isCanceled: () -> Boolean
    ): Result<String> = withContext(Dispatchers.IO) {
        val keys = prefs.getProviderKeysList(provider)
        if (keys.isEmpty()) {
            return@withContext Result.failure(Exception("Нет ключей для ${provider.displayName}"))
        }
        if (provider.effectiveBaseUrl(prefs).isEmpty()) {
            return@withContext Result.failure(Exception("Не задан Base URL для Своего API"))
        }
        val models = buildModelsOrder(provider, prefs, preferVision = screenshotBase64 != null)
        var lastError: Exception = Exception("Ошибка ${provider.displayName}")

        for (model in models) {
            if (isCanceled()) throw CancellationException("API request canceled")
            val modelSlot = "${provider.id}|$model"
            val canVision = provider.supportsVisionModel(model)
            var useJsonMode = provider.protocol == ApiProtocol.OPENAI && !model.contains("reasoner", ignoreCase = true)

            var overloadErrors = 0
            var rateLimitErrors = 0
            var modelNotFound = false
            var geoBlocked = false

            for (attempt in keys.indices) {
                if (isCanceled()) throw CancellationException("API request canceled")
                val apiKey = prefs.getNextProviderApiKey(provider) ?: break
                val keySlot = "${provider.id}|$model|$apiKey"
                if ((GeminiApiClient.keyRateLimitedUntilMs[keySlot] ?: 0L) > System.currentTimeMillis()) {
                    lastError = Exception("HTTP 429 (${provider.shortName}/$model, ключ на кулдауне)")
                    continue
                }

                var retriedWithoutJsonMode = false
                do {
                    val retryNow = false
                    val payload = when (provider.protocol) {
                        ApiProtocol.OPENAI -> buildOpenAiAgentPayload(
                            provider, model, systemPrompt, userMessage, screenshotBase64, refMedia, canVision, useJsonMode
                        )
                        ApiProtocol.ANTHROPIC -> buildAnthropicAgentPayload(
                            model, systemPrompt, userMessage, screenshotBase64, refMedia
                        )
                        ApiProtocol.GEMINI -> ""
                    }
                    val url = when (provider.protocol) {
                        ApiProtocol.OPENAI -> "${provider.effectiveBaseUrl(prefs)}/chat/completions"
                        ApiProtocol.ANTHROPIC -> "${provider.effectiveBaseUrl(prefs)}/messages"
                        ApiProtocol.GEMINI -> ""
                    }
                    val reqBuilder = Request.Builder()
                        .url(url)
                        .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    when (provider.protocol) {
                        ApiProtocol.OPENAI -> {
                        reqBuilder.header("Authorization", "Bearer $apiKey")
                        if (provider == AiProvider.OPENROUTER) {
                            reqBuilder.header("HTTP-Referer", "https://github.com/bgbxxx/boogieagent")
                            reqBuilder.header("X-Title", "Niobi")
                        }
                    }
                        ApiProtocol.ANTHROPIC -> {
                            reqBuilder.header("x-api-key", apiKey)
                            reqBuilder.header("anthropic-version", "2023-06-01")
                        }
                        ApiProtocol.GEMINI -> Unit
                    }

                    val reqStartMs = System.currentTimeMillis()
                    val imgLen = if (canVision) (screenshotBase64?.length ?: 0) else 0
                    AgentState.addDetailedOnly(
                        "[API] -> ${provider.shortName}/$model ; key=${attempt + 1}/${keys.size} ; prompt=${userMessage.length}ch ; img=${imgLen}ch"
                    )

                    var shouldRetryJson = false
                    try {
                        agentClient.newCall(reqBuilder.build()).execute().use { resp ->
                            val durMs = System.currentTimeMillis() - reqStartMs
                            val bodyStr = resp.body?.string().orEmpty()
                            val low = bodyStr.lowercase()
                            if (resp.code == 403 && (low.contains("<html") || low.contains("unsupported_country") || low.contains("country"))) {
                                AgentState.addDetailedOnly("[API] ${provider.shortName} HTTP 403 (геоблок/VPN) — пропускаю провайдер")
                                lastError = Exception("Доступ к ${provider.displayName} заблокирован (HTTP 403)")
                                geoBlocked = true
                                return@use
                            }
                            if (resp.code == 400 && useJsonMode && !retriedWithoutJsonMode && (low.contains("response_format") || low.contains("json_object") || provider == AiProvider.OPENROUTER || provider == AiProvider.NVIDIA)) {
                                useJsonMode = false
                                retriedWithoutJsonMode = true
                                shouldRetryJson = true
                                return@use
                            }
                            if (resp.code == 429) {
                                rateLimitErrors++
                                GeminiApiClient.keyRateLimitedUntilMs[keySlot] = System.currentTimeMillis() + GeminiApiClient.KEY_429_COOLDOWN_MS
                                lastError = Exception("HTTP 429 (${provider.shortName}/$model)")
                                AgentState.addDetailedOnly("[API] <- HTTP 429 (${durMs}ms) ; ${provider.shortName}/$model ; ${summarizeErr(bodyStr)}")
                                return@use
                            }
                            if (resp.code == 500 || resp.code == 502 || resp.code == 503 || resp.code == 529) {
                                overloadErrors++
                                lastError = Exception("HTTP ${resp.code} (${provider.shortName}/$model)")
                                AgentState.addDetailedOnly("[API] <- HTTP ${resp.code} (${durMs}ms) ; ${provider.shortName}/$model ; ${summarizeErr(bodyStr)}")
                                return@use
                            }
                            if (!resp.isSuccessful) {
                                val snippet = summarizeErr(bodyStr)
                                lastError = Exception("HTTP ${resp.code} (${provider.shortName}/$model): $snippet")
                                AgentState.addDetailedOnly("[API] <- HTTP ${resp.code} (${durMs}ms) ; ${provider.shortName}/$model ; $snippet")
                                if (resp.code == 404 || (low.contains("model") && (low.contains("not found") || low.contains("does not exist")))) {
                                    modelNotFound = true
                                } else {
                                    overloadErrors++
                                }
                                return@use
                            }

                            GeminiApiClient.overloadedUntilMs.remove(modelSlot)
                            val rawAnswer = when (provider.protocol) {
                                ApiProtocol.OPENAI -> extractOpenAiNonStreamText(bodyStr)
                                ApiProtocol.ANTHROPIC -> extractAnthropicNonStreamText(bodyStr)
                                ApiProtocol.GEMINI -> ""
                            }.trim()
                                .removePrefix("```json")
                                .removePrefix("```")
                                .removeSuffix("```")
                                .trim()

                            AgentState.addDetailedOnly(
                                "[API] <- HTTP 200 (${durMs}ms) ; ${provider.shortName}/$model ; raw=${rawAnswer.take(260).replace("\n", " ")}"
                            )
                            if (rawAnswer.isNotEmpty()) {
                                return@withContext Result.success(rawAnswer)
                            }
                            lastError = Exception("Пустой ответ от ${provider.shortName}/$model")
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException || isCanceled()) {
                            throw CancellationException("API request canceled")
                        }
                        if (e is java.net.UnknownHostException) {
                            AgentState.addDetailedOnly("[API] DNS недоступен (${e.message}) — прерываю перебор")
                            return@withContext Result.failure(e)
                        }
                        val durMs = System.currentTimeMillis() - reqStartMs
                        lastError = e
                        overloadErrors++
                        AgentState.addDetailedOnly("[API] EXC (${durMs}ms) ; ${provider.shortName}/$model ; ${e.javaClass.simpleName}: ${e.message}")
                    }
                    if (!shouldRetryJson && !retryNow) break
                } while (true)

                if (geoBlocked) return@withContext Result.failure(lastError)
                if (modelNotFound) {
                    GeminiApiClient.overloadedUntilMs[modelSlot] = System.currentTimeMillis() + 600_000L
                    break
                }
                if (overloadErrors >= 1) {
                    GeminiApiClient.overloadedUntilMs[modelSlot] = System.currentTimeMillis() + GeminiApiClient.OVERLOAD_COOLDOWN_MS
                    break
                }
                if (rateLimitErrors >= minOf(keys.size, 3)) {
                    GeminiApiClient.overloadedUntilMs[modelSlot] = System.currentTimeMillis() + GeminiApiClient.MODEL_429_COOLDOWN_MS
                    break
                }
                delay(300L)
            }
        }
        Result.failure(lastError)
    }

    // -----------------------------------------------------------------
    // PAYLOAD BUILDERS
    // -----------------------------------------------------------------
    private fun buildOpenAiChatPayload(
        provider: AiProvider,
        model: String,
        systemPrompt: String,
        recentHistory: List<ChatMessage>,
        userPrompt: String,
        attachments: List<ChatAttachment>,
        canVision: Boolean
    ): String {
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", systemPrompt))

        val inlineCutoff = (recentHistory.size - 4).coerceAtLeast(0)
        for ((idx, m) in recentHistory.withIndex()) {
            val role = if (m.role == "user") "user" else "assistant"
            val msgObj = buildOpenAiMessage(role, m.body, m.attachments, includeInline = idx >= inlineCutoff, canVision = canVision)
            if (msgObj != null) messages.put(msgObj)
        }

        val lastIsSame = recentHistory.lastOrNull()?.let {
            it.role == "user" && it.body.trim() == userPrompt.trim() && it.attachments.size == attachments.size
        } == true
        if (!lastIsSame) {
            val effPrompt = userPrompt.trim().ifEmpty {
                if (attachments.isNotEmpty()) "Проанализируй прикреплённые материалы и помоги по их содержимому." else ""
            }
            val curObj = buildOpenAiMessage("user", effPrompt, attachments, includeInline = true, canVision = canVision)
            if (curObj != null) messages.put(curObj)
        }

        val low = model.lowercase()
        val isReasoning = low.contains("reasoner") || low.startsWith("o1") || low.startsWith("o3") || low.startsWith("o4") || low.startsWith("gpt-5")
        return JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("stream", true)
            if (!isReasoning && provider != AiProvider.DEEPSEEK) {
                put("temperature", 0.7)
            } else if (!isReasoning) {
                put("temperature", 0.7)
            }
        }.toString()
    }

    private fun buildOpenAiMessage(
        role: String,
        text: String,
        attachments: List<ChatAttachment>,
        includeInline: Boolean,
        canVision: Boolean
    ): JSONObject? {
        if (attachments.isEmpty()) {
            if (text.isBlank()) return null
            return JSONObject().put("role", role).put("content", text)
        }
        val geminiParts = AttachmentManager.buildGeminiParts(attachments, includeInlineBinary = includeInline)
        val contentArr = JSONArray()
        var hasMultimodal = false
        val textAcc = StringBuilder()

        for (p in geminiParts) {
            val pText = p.optString("text", "")
            val inline = p.optJSONObject("inlineData")
            if (pText.isNotEmpty()) {
                contentArr.put(JSONObject().put("type", "text").put("text", pText))
                if (textAcc.isNotEmpty()) textAcc.append("\n")
                textAcc.append(pText)
            } else if (inline != null) {
                val mime = inline.optString("mimeType", "")
                val data = inline.optString("data", "")
                if (canVision && mime.startsWith("image/") && data.isNotEmpty()) {
                    hasMultimodal = true
                    contentArr.put(JSONObject().apply {
                        put("type", "image_url")
                        put("image_url", JSONObject().put("url", "data:$mime;base64,$data"))
                    })
                } else {
                    val note = "[Прикреплён бинарный файл ($mime) — текущая модель не читает этот формат напрямую]"
                    contentArr.put(JSONObject().put("type", "text").put("text", note))
                    if (textAcc.isNotEmpty()) textAcc.append("\n")
                    textAcc.append(note)
                }
            }
        }
        if (text.isNotBlank()) {
            contentArr.put(JSONObject().put("type", "text").put("text", text))
            if (textAcc.isNotEmpty()) textAcc.append("\n")
            textAcc.append(text)
        }
        if (contentArr.length() == 0) return null
        return if (hasMultimodal && role == "user") {
            JSONObject().put("role", role).put("content", contentArr)
        } else {
            JSONObject().put("role", role).put("content", textAcc.toString())
        }
    }

    private fun buildAnthropicChatPayload(
        model: String,
        systemPrompt: String,
        recentHistory: List<ChatMessage>,
        userPrompt: String,
        attachments: List<ChatAttachment>
    ): String {
        val rawMsgs = mutableListOf<Pair<String, JSONArray>>()
        val inlineCutoff = (recentHistory.size - 4).coerceAtLeast(0)

        fun toBlocks(body: String, atts: List<ChatAttachment>, includeInline: Boolean): JSONArray {
            val arr = JSONArray()
            if (atts.isNotEmpty()) {
                val gParts = AttachmentManager.buildGeminiParts(atts, includeInlineBinary = includeInline)
                for (p in gParts) {
                    val pText = p.optString("text", "")
                    val inline = p.optJSONObject("inlineData")
                    if (pText.isNotEmpty()) {
                        arr.put(JSONObject().put("type", "text").put("text", pText))
                    } else if (inline != null) {
                        val mime = inline.optString("mimeType", "")
                        val data = inline.optString("data", "")
                        if (mime.startsWith("image/") && data.isNotEmpty()) {
                            arr.put(JSONObject().apply {
                                put("type", "image")
                                put("source", JSONObject().apply {
                                    put("type", "base64")
                                    put("media_type", mime)
                                    put("data", data)
                                })
                            })
                        } else if (mime == "application/pdf" && data.isNotEmpty()) {
                            arr.put(JSONObject().apply {
                                put("type", "document")
                                put("source", JSONObject().apply {
                                    put("type", "base64")
                                    put("media_type", "application/pdf")
                                    put("data", data)
                                })
                            })
                        }
                    }
                }
            }
            if (body.isNotBlank()) {
                arr.put(JSONObject().put("type", "text").put("text", body))
            }
            return arr
        }

        for ((idx, m) in recentHistory.withIndex()) {
            val role = if (m.role == "user") "user" else "assistant"
            val blocks = toBlocks(m.body, m.attachments, includeInline = idx >= inlineCutoff)
            if (blocks.length() > 0) rawMsgs.add(role to blocks)
        }
        val lastIsSame = recentHistory.lastOrNull()?.let {
            it.role == "user" && it.body.trim() == userPrompt.trim() && it.attachments.size == attachments.size
        } == true
        if (!lastIsSame) {
            val effPrompt = userPrompt.trim().ifEmpty {
                if (attachments.isNotEmpty()) "Проанализируй прикреплённые материалы и помоги по их содержимому." else ""
            }
            val blocks = toBlocks(effPrompt, attachments, includeInline = true)
            if (blocks.length() > 0) rawMsgs.add("user" to blocks)
        }

        // Anthropic требует строгое чередование user/assistant и старт с user
        val merged = mutableListOf<Pair<String, JSONArray>>()
        for ((role, blocks) in rawMsgs) {
            if (merged.isEmpty() && role != "user") continue
            if (merged.isNotEmpty() && merged.last().first == role) {
                val target = merged.last().second
                for (i in 0 until blocks.length()) target.put(blocks.get(i))
            } else {
                merged.add(role to blocks)
            }
        }
        val msgsArr = JSONArray()
        merged.forEach { (r, b) ->
            msgsArr.put(JSONObject().put("role", r).put("content", b))
        }

        return JSONObject().apply {
            put("model", model)
            put("max_tokens", 4096)
            put("temperature", 0.7)
            put("system", systemPrompt)
            put("messages", msgsArr)
            put("stream", true)
        }.toString()
    }

    private fun buildOpenAiAgentPayload(
        provider: AiProvider,
        model: String,
        systemPrompt: String,
        userMessage: String,
        screenshotBase64: String?,
        refMedia: List<Pair<String, String>>,
        canVision: Boolean,
        useJsonMode: Boolean
    ): String {
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", systemPrompt))

        val hasAnyImg = canVision && (screenshotBase64 != null || refMedia.any { it.first.startsWith("image/") })
        if (hasAnyImg) {
            val parts = JSONArray()
            parts.put(JSONObject().put("type", "text").put("text", userMessage))
            val imgRefs = refMedia.filter { it.first.startsWith("image/") }
            if (imgRefs.isNotEmpty()) {
                parts.put(JSONObject().put("type", "text").put("text", "СПРАВОЧНЫЕ ВЛОЖЕНИЯ ПОЛЬЗОВАТЕЛЯ (НЕ экран смартфона — не кликай по координатам с них):"))
                for ((mime, b64) in imgRefs) {
                    parts.put(JSONObject().apply {
                        put("type", "image_url")
                        put("image_url", JSONObject().put("url", "data:$mime;base64,$b64"))
                    })
                }
            }
            if (screenshotBase64 != null) {
                if (imgRefs.isNotEmpty()) {
                    parts.put(JSONObject().put("type", "text").put("text", "ТЕКУЩИЙ ЭКРАН СМАРТФОНА (с жёлтой координатной сеткой для кликов):"))
                }
                parts.put(JSONObject().apply {
                    put("type", "image_url")
                    put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$screenshotBase64"))
                })
            }
            messages.put(JSONObject().put("role", "user").put("content", parts))
        } else {
            val effectiveUser = if (screenshotBase64 != null && !canVision) {
                "$userMessage\n(Примечание: текущая модель ${provider.shortName}/$model текстовая — скриншот не приложен, опирайся на JSON элементов экрана.)"
            } else {
                userMessage
            }
            messages.put(JSONObject().put("role", "user").put("content", effectiveUser))
        }

        val low = model.lowercase()
        val isReasoning = low.contains("reasoner") || low.startsWith("o1") || low.startsWith("o3") || low.startsWith("o4") || low.startsWith("gpt-5")
        return JSONObject().apply {
            put("model", model)
            put("messages", messages)
            if (isReasoning && provider == AiProvider.OPENAI) {
                put("max_completion_tokens", 1600)
            } else {
                put("max_tokens", 1400)
                if (!isReasoning) put("temperature", 0.1)
            }
            if (useJsonMode && !isReasoning) {
                put("response_format", JSONObject().put("type", "json_object"))
            }
        }.toString()
    }

    private fun buildAnthropicAgentPayload(
        model: String,
        systemPrompt: String,
        userMessage: String,
        screenshotBase64: String?,
        refMedia: List<Pair<String, String>>
    ): String {
        val parts = JSONArray()
        parts.put(JSONObject().put("type", "text").put("text", userMessage))
        val imgRefs = refMedia.filter { it.first.startsWith("image/") }
        if (imgRefs.isNotEmpty()) {
            parts.put(JSONObject().put("type", "text").put("text", "СПРАВОЧНЫЕ ВЛОЖЕНИЯ ПОЛЬЗОВАТЕЛЯ (НЕ экран смартфона — не кликай по координатам с них):"))
            for ((mime, b64) in imgRefs) {
                parts.put(JSONObject().apply {
                    put("type", "image")
                    put("source", JSONObject().apply {
                        put("type", "base64")
                        put("media_type", mime)
                        put("data", b64)
                    })
                })
            }
        }
        if (screenshotBase64 != null) {
            if (imgRefs.isNotEmpty()) {
                parts.put(JSONObject().put("type", "text").put("text", "ТЕКУЩИЙ ЭКРАН СМАРТФОНА (с жёлтой координатной сеткой для кликов):"))
            }
            parts.put(JSONObject().apply {
                put("type", "image")
                put("source", JSONObject().apply {
                    put("type", "base64")
                    put("media_type", "image/jpeg")
                    put("data", screenshotBase64)
                })
            })
        }
        return JSONObject().apply {
            put("model", model)
            put("max_tokens", 1600)
            put("temperature", 0.1)
            put("system", systemPrompt)
            put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", parts)))
        }.toString()
    }

    // -----------------------------------------------------------------
    // RESPONSE / SSE PARSERS
    // -----------------------------------------------------------------
    private fun extractOpenAiDelta(jsonStr: String): String {
        return try {
            val root = JSONObject(jsonStr)
            val delta = root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta") ?: return ""
            if (delta.isNull("content")) "" else delta.optString("content", "")
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractOpenAiNonStreamText(jsonStr: String): String {
        return try {
            val root = JSONObject(jsonStr)
            val msg = root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message") ?: return ""
            if (msg.isNull("content")) "" else msg.optString("content", "")
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractAnthropicDelta(jsonStr: String): String {
        return try {
            val root = JSONObject(jsonStr)
            if (root.optString("type") == "content_block_delta") {
                val delta = root.optJSONObject("delta") ?: return ""
                if (delta.optString("type") == "text_delta") {
                    return delta.optString("text", "")
                }
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractAnthropicNonStreamText(jsonStr: String): String {
        return try {
            val root = JSONObject(jsonStr)
            val content = root.optJSONArray("content") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until content.length()) {
                val item = content.optJSONObject(i) ?: continue
                if (item.optString("type") == "text") {
                    sb.append(item.optString("text", ""))
                }
            }
            sb.toString()
        } catch (_: Exception) {
            ""
        }
    }
}
