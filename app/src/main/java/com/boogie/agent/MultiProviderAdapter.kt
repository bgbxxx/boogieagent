package com.boogie.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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

data class ProviderStreamResult(
    val rawText: String? = null,
    val usedModel: String = "",
    val startedAtMs: Long = 0L,
    val error: String? = null,
    val isDnsError: Boolean = false,
    val isFallback: Boolean = false,
    val finishReason: String = "",
    val streamBroken: Boolean = false
)

object MultiProviderAdapter {
    internal val visionDisabledKeys = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val VISION_DISABLED_COOLDOWN_MS = 1_800_000L

    private val noTemperatureModels = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val chatClient = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(22, TimeUnit.SECONDS)
        .writeTimeout(18, TimeUnit.SECONDS)
        .callTimeout(95, TimeUnit.SECONDS)
        .build()

    private val agentClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(32, TimeUnit.SECONDS)
        .writeTimeout(22, TimeUnit.SECONDS)
        .callTimeout(48, TimeUnit.SECONDS)
        .build()

    fun cancelActiveAgentRequests() {
        try {
            agentClient.dispatcher.cancelAll()
        } catch (_: Exception) {}
    }

    fun cancelActiveChatRequests() {
        try {
            chatClient.dispatcher.cancelAll()
        } catch (_: Exception) {}
    }

    private fun scaledClient(base: OkHttpClient, prefs: PrefsManager): OkHttpClient {
        val mul = prefs.effectiveTimeoutMultiplier
        if (kotlin.math.abs(mul - 1.0f) <= 0.02f) return base
        return base.newBuilder()
            .connectTimeout((base.connectTimeoutMillis * mul).toLong().coerceIn(3_000L, 60_000L), TimeUnit.MILLISECONDS)
            .readTimeout((base.readTimeoutMillis * mul).toLong().coerceIn(6_000L, 180_000L), TimeUnit.MILLISECONDS)
            .writeTimeout((base.writeTimeoutMillis * mul).toLong().coerceIn(6_000L, 180_000L), TimeUnit.MILLISECONDS)
            .callTimeout((base.callTimeoutMillis * mul).toLong().coerceIn(10_000L, 300_000L), TimeUnit.MILLISECONDS)
            .build()
    }

    internal fun providerScopeKey(provider: AiProvider, baseUrl: String): String {
        return if (provider == AiProvider.CUSTOM) "custom|${baseUrl.lowercase()}" else provider.id
    }

    internal fun modelCacheKey(provScope: String, model: String): String = "$provScope|$model"

    private fun isNonChatModel(model: String): Boolean {
        val low = model.lowercase()
        return low.contains("gpt-image") ||
            low.contains("-image") ||
            low.contains("/image") ||
            low.endsWith("image") ||
            low.contains("whisper") ||
            low.contains("embedding") ||
            low.contains("tts")
    }

    private fun buildModelsOrder(
        provider: AiProvider,
        prefs: PrefsManager,
        provScope: String,
        preferVision: Boolean,
        hasOtherProviders: Boolean,
        customEndpoint: CustomEndpoint? = null,
        preferredTier: ChatTier = ChatTier.BALANCED,
        stickyModel: String? = null
    ): List<String> {
        val primary = customEndpoint?.defaultModel?.trim()?.ifEmpty { provider.defaultModel } ?: prefs.getProviderModel(provider)
        if (prefs.isDevStrictModelActive) {
            return listOf(primary)
        }
        val scanned = (customEndpoint?.scannedModels ?: prefs.getScannedModelsList(provider)).filter { !isNonChatModel(it) }
        val rawBase = if ((provider == AiProvider.CUSTOM || customEndpoint != null) && scanned.isNotEmpty()) {
            if (prefs.modelSelectionMode == "auto") scanned else (listOf(primary) + scanned).distinct()
        } else if (prefs.modelSelectionMode == "auto" && scanned.isNotEmpty()) {
            (scanned + primary + provider.defaultModels).distinct()
        } else {
            (listOf(primary) + scanned + provider.defaultModels).distinct()
        }
        val base = rawBase.filter { it.isNotBlank() && !isNonChatModel(it) }.distinct()
            .ifEmpty { rawBase.filter { it.isNotBlank() }.distinct() }

        val tierSorted = if (prefs.modelSelectionMode == "auto") {
            when (preferredTier) {
                ChatTier.FAST -> {
                    val fast = base.filter { FastChatRouter.isFastModelName(it) }
                    val rest = base.filter { !FastChatRouter.isFastModelName(it) }
                    fast + rest
                }
                ChatTier.SMART -> {
                    val smart = base.filter { FastChatRouter.isSmartModelName(it) }
                    val rest = base.filter { !FastChatRouter.isSmartModelName(it) }
                    smart + rest
                }
                ChatTier.BALANCED -> base
            }
        } else {
            base
        }
        val prioritized = if (preferVision) {
            val vis = tierSorted.filter { provider.supportsVisionModel(it) }
            val nonVis = tierSorted.filter { !provider.supportsVisionModel(it) }
            vis + nonVis
        } else {
            tierSorted
        }
        val now = System.currentTimeMillis()
        val manualMode = prefs.modelSelectionMode == "manual"
        val unblocked = prioritized.filter {
            val isManualPrimary = manualMode && it.equals(primary, ignoreCase = true)
            (GeminiApiClient.modelBlockedUntilMs[modelCacheKey(provScope, it)] ?: 0L) <= now &&
                (isManualPrimary || !ModelAvailabilityTester.isFreshlyUnavailable(provScope, it, now))
        }
        val rawHealthy = unblocked.filter {
            (GeminiApiClient.overloadedUntilMs[modelCacheKey(provScope, it)] ?: 0L) <= now
        }
        val healthy = if (preferVision) {
            val vis = ModelAvailabilityTester.prioritizeHealthyForRouting(
                provScope, rawHealthy.filter { provider.supportsVisionModel(it) }, keepFirst = manualMode, nowMs = now
            )
            val nonVis = ModelAvailabilityTester.prioritizeHealthyForRouting(
                provScope, rawHealthy.filter { !provider.supportsVisionModel(it) }, keepFirst = false, nowMs = now
            )
            vis + nonVis
        } else {
            ModelAvailabilityTester.prioritizeHealthyForRouting(
                provScope, rawHealthy, keepFirst = manualMode, nowMs = now
            )
        }
        val cooling = unblocked
            .filter { (GeminiApiClient.overloadedUntilMs[modelCacheKey(provScope, it)] ?: 0L) > now }
            .sortedBy { GeminiApiClient.overloadedUntilMs[modelCacheKey(provScope, it)] ?: 0L }

        val ordered = if (hasOtherProviders) {
            healthy.toMutableList()
        } else {
            (healthy + cooling.take(4)).ifEmpty { prioritized.take(3) }.toMutableList()
        }
        if (!prefs.isDevStrictModelActive && !stickyModel.isNullOrBlank()) {
            val st = stickyModel.trim()
            val stSlot = modelCacheKey(provScope, st)
            val stVisionOk = !preferVision || provider.supportsVisionModel(st)
            val stUsable = stVisionOk &&
                (GeminiApiClient.modelBlockedUntilMs[stSlot] ?: 0L) <= now &&
                (GeminiApiClient.overloadedUntilMs[stSlot] ?: 0L) <= now &&
                !ModelAvailabilityTester.isFreshlyUnavailable(provScope, st, now)
            if (stUsable) {
                ordered.removeAll { it.equals(st, ignoreCase = true) }
                ordered.add(0, st)
            }
        }
        return ordered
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
    // CHAT STREAMING (OpenAI / Groq / Mistral / NVIDIA / OpenRouter / DeepSeek / Claude / Custom)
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
        log: (String) -> Unit,
        hasOtherProviders: Boolean = false,
        customEndpoint: CustomEndpoint? = null,
        preferredTier: ChatTier = ChatTier.BALANCED
    ): ProviderStreamResult = withContext(Dispatchers.IO) {
        val provLabel = customEndpoint?.name?.takeIf { it.isNotBlank() } ?: provider.shortName
        val keys = if (customEndpoint != null) {
            listOf(customEndpoint.apiKey.trim()).filter { it.isNotEmpty() }
        } else {
            prefs.getProviderKeysList(provider)
        }
        if (keys.isEmpty()) {
            return@withContext ProviderStreamResult(error = "Нет API-ключей для $provLabel")
        }
        val baseUrl = customEndpoint?.normalizedBaseUrl() ?: provider.effectiveBaseUrl(prefs)
        if (baseUrl.isEmpty()) {
            return@withContext ProviderStreamResult(error = "Не задан Base URL для $provLabel")
        }
        val provScope = providerScopeKey(provider, baseUrl)
        val now0 = System.currentTimeMillis()
        val currentHasImages = attachments.any { it.isImage }
        val activeKeys = keys.filter { k ->
            (GeminiApiClient.providerBlockedUntilMs["$provScope|$k"] ?: 0L) <= now0 &&
                (!currentHasImages || (visionDisabledKeys["$provScope|$k"] ?: 0L) <= now0)
        }
        if (activeKeys.isEmpty()) {
            val allBlockedForAuth = keys.all { k ->
                (GeminiApiClient.providerBlockedUntilMs["$provScope|$k"] ?: 0L) > now0
            }
            if (!allBlockedForAuth && currentHasImages) {
                log("[CHAT-PROVIDER] $provLabel: ключи не поддерживают изображения (кэш 403) — пропускаю")
                return@withContext ProviderStreamResult(error = "$provLabel: ключ не поддерживает изображения (403)")
            }
            log("[CHAT-PROVIDER] $provLabel: все ключи на паузе (401/402/403) — пропускаю")
            return@withContext ProviderStreamResult(error = "$provLabel: требуется подписка или рабочий ключ (401/402/403)")
        }

        val hasImages = attachments.any { it.isImage } ||
            recentHistory.takeLast(4).any { msg -> msg.attachments.any { it.isImage } }
        val stickyEntry = GeminiApiClient.getStickyModel("chat", prefs, requireVision = hasImages)
        val stickyModelForHere = stickyEntry
            ?.takeIf { it.provider == provider && it.customEndpointId == customEndpoint?.id.orEmpty() }
            ?.model
        val models = buildModelsOrder(provider, prefs, provScope, preferVision = hasImages, hasOtherProviders = hasOtherProviders, customEndpoint = customEndpoint, preferredTier = preferredTier, stickyModel = stickyModelForHere)
        if (stickyModelForHere != null && stickyEntry != null && models.firstOrNull()?.equals(stickyModelForHere, ignoreCase = true) == true) {
            log("[STICKY] Приоритет последней живой модели: $provLabel/$stickyModelForHere (осталось ${GeminiApiClient.formatStickyRemaining(stickyEntry.expiresAtMs)})")
        }
        if (models.isEmpty()) {
            log("[CHAT-PROVIDER] $provLabel: все модели на кулдауне — пропускаю")
            return@withContext ProviderStreamResult(error = "$provLabel: все модели временно недоступны")
        }

        val primaryExpected = customEndpoint?.defaultModel?.trim()?.ifEmpty { provider.defaultModel }
            ?: prefs.getProviderModel(provider)
        var lastErr = "Ошибка $provLabel"
        var consecutiveGatewayErrors = 0
        var lastGatewayCode = 0

        for ((modelIdx, model) in models.withIndex()) {
            if (!isActive) throw CancellationException("Chat stream canceled")
            val modelSlot = modelCacheKey(provScope, model)
            val canVision = provider.supportsVisionModel(model)

            var overloadErrors = 0
            var rateLimitErrors = 0
            var noVisionKeyErrors = 0
            var concurrent429Keys = 0
            var deadKeyErrors = 0
            var modelBlocked = false
            var geoBlocked = false

            for (attempt in activeKeys.indices) {
                if (!isActive) throw CancellationException("Chat stream canceled")
                val apiKey = prefs.getNextProviderApiKey(provider)?.takeIf { it in activeKeys } ?: activeKeys[attempt]
                val keySlot = "$modelSlot|$apiKey"
                if ((GeminiApiClient.keyRateLimitedUntilMs[keySlot] ?: 0L) > System.currentTimeMillis()) {
                    lastErr = "HTTP 429 ($provLabel/$model, ключ #${attempt + 1} на кулдауне)"
                    continue
                }
                if ((GeminiApiClient.providerBlockedUntilMs["$provScope|$apiKey"] ?: 0L) > System.currentTimeMillis()) {
                    deadKeyErrors++
                    continue
                }

                var retriedTemp = false
                do {
                var shouldRetryTemp = false
                val payload = when (provider.protocol) {
                    ApiProtocol.OPENAI -> buildOpenAiChatPayload(model, systemPrompt, recentHistory, userPrompt, attachments, canVision && (visionDisabledKeys["$provScope|$apiKey"] ?: 0L) <= System.currentTimeMillis())
                    ApiProtocol.ANTHROPIC -> buildAnthropicChatPayload(model, systemPrompt, recentHistory, userPrompt, attachments)
                    ApiProtocol.GEMINI -> return@withContext ProviderStreamResult(error = "Неверный протокол")
                }
                val url = when (provider.protocol) {
                    ApiProtocol.OPENAI -> "$baseUrl/chat/completions"
                    ApiProtocol.ANTHROPIC -> "$baseUrl/messages"
                    ApiProtocol.GEMINI -> ""
                }
                log("[CHAT-API] -> $provLabel/$model ; key=${attempt + 1}/${activeKeys.size} ; history=${recentHistory.size}")

                val reqBuilder = Request.Builder()
                    .url(url)
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                when (provider.protocol) {
                    ApiProtocol.OPENAI -> {
                        reqBuilder.header("Authorization", "Bearer $apiKey")
                        if (provider == AiProvider.OPENROUTER) {
                            reqBuilder.header("HTTP-Referer", "https://github.com/bgbxxx/niobi")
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
                val call = scaledClient(chatClient, prefs).newCall(reqBuilder.build())
                val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                    if (cause != null) call.cancel()
                }
                try {
                    call.execute().use { resp ->
                        val code = resp.code
                        val body = resp.body
                        if (!resp.isSuccessful || body == null) {
                            val errBody = body?.string().orEmpty()
                            val snippet = summarizeErr(errBody)
                            log("[CHAT-API] <- HTTP $code (${System.currentTimeMillis() - startMs}ms) ; $provLabel/$model ; $snippet")
                            if (prefs.isDevVerboseHttpActive && errBody.isNotBlank()) {
                                NiobiEventBus.emit(
                                    NiobiLogTag.API,
                                    "[VERBOSE] HTTP $code $provLabel/$model (${errBody.length}ch)",
                                    errBody.take(1500)
                                )
                            }
                            lastErr = "HTTP $code ($provLabel/$model): $snippet"
                            val low = errBody.lowercase()
                            if (code == 403 && (low.contains("<html") || low.contains("<!doctype html") || low.contains("unsupported_country") || low.contains("country"))) {
                                geoBlocked = true
                                return@use
                            }
                            if (code == 400 && !retriedTemp && low.contains("temperature")) {
                                noTemperatureModels.add(model.lowercase())
                                retriedTemp = true
                                shouldRetryTemp = true
                                log("[CHAT-API] $provLabel/$model не поддерживает temperature — повторяю без него")
                                return@use
                            }
                            when (code) {
                                401, 402 -> {
                                    consecutiveGatewayErrors = 0
                                    deadKeyErrors++
                                    GeminiApiClient.providerBlockedUntilMs["$provScope|$apiKey"] =
                                        System.currentTimeMillis() + GeminiApiClient.PROVIDER_BLOCKED_COOLDOWN_MS
                                }
                                403 -> {
                                    consecutiveGatewayErrors = 0
                                    val isNoVision = (low.contains("image input") || low.contains("vision") || low.contains("multimodal") || low.contains("image")) &&
                                        (low.contains("not enabled") || low.contains("not supported") || low.contains("disabled") || low.contains("not allowed") || low.contains("does not support") || low.contains("doesn't support"))
                                    val isKeyNoVision = isNoVision && (
                                        low.contains("for this key") || low.contains("this key") || low.contains("your key") ||
                                            low.contains("api key") || low.contains("account") || low.contains("plan") || low.contains("tier") ||
                                            (!low.contains("this model") && !low.contains("model does not"))
                                        )
                                    if (isKeyNoVision) {
                                        noVisionKeyErrors++
                                        visionDisabledKeys["$provScope|$apiKey"] =
                                            System.currentTimeMillis() + VISION_DISABLED_COOLDOWN_MS
                                    } else if (low.contains("ip limit") || low.contains("active ip") || low.contains("too many ip") || low.contains("balance") || low.contains("top-up") || low.contains("top up") || low.contains("billing") || low.contains("payment") || low.contains("credit") || low.contains("subscription") || low.contains("suspended") || low.contains("banned") || low.contains("invalid api key")) {
                                        deadKeyErrors++
                                        GeminiApiClient.providerBlockedUntilMs["$provScope|$apiKey"] =
                                            System.currentTimeMillis() + GeminiApiClient.PROVIDER_BLOCKED_COOLDOWN_MS
                                    } else {
                                        modelBlocked = true
                                    }
                                }
                                429 -> {
                                    consecutiveGatewayErrors = 0
                                    val isConc = low.contains("concurrent") || low.contains("parallel")
                                    if (isConc) concurrent429Keys++ else rateLimitErrors++
                                    GeminiApiClient.keyRateLimitedUntilMs[keySlot] = System.currentTimeMillis() + if (isConc) 12_000L else GeminiApiClient.KEY_429_COOLDOWN_MS
                                }
                                502, 504, in 520..524 -> {
                                    overloadErrors++
                                    consecutiveGatewayErrors++
                                    lastGatewayCode = code
                                }
                                500, 503, 529 -> {
                                    consecutiveGatewayErrors = 0
                                    overloadErrors++
                                }
                                404, 400 -> {
                                    consecutiveGatewayErrors = 0
                                    if (code == 404 ||
                                        low.contains("image model") ||
                                        low.contains("images/generations") ||
                                        (low.contains("model") && (low.contains("not found") || low.contains("does not exist") || low.contains("decommissioned") || low.contains("not supported")))
                                    ) {
                                        modelBlocked = true
                                    } else {
                                        overloadErrors++
                                    }
                                }
                                else -> {
                                    consecutiveGatewayErrors = 0
                                    overloadErrors++
                                }
                            }
                            return@use
                        }

                        val headersMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                        var firstTokenMs = 0L
                        consecutiveGatewayErrors = 0
                        GeminiApiClient.overloadedUntilMs.remove(modelSlot)
                        GeminiApiClient.unblockModel(modelSlot)
                        val acc = StringBuilder()
                        val rawFallback = StringBuilder()
                        var gotSse = false
                        var sawDone = false
                        var lastFinishReason = ""
                        var streamReadInterrupted = false
                        val reader = BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8))

                        try {
                            while (isActive) {
                                val line = reader.readLine() ?: break
                                if (line.startsWith("data:")) {
                                    val dataStr = line.removePrefix("data:").trim()
                                    if (dataStr.isEmpty()) continue
                                    if (dataStr == "[DONE]") {
                                        sawDone = true
                                        continue
                                    }
                                    gotSse = true
                                    val fr = when (provider.protocol) {
                                        ApiProtocol.OPENAI -> extractOpenAiFinishReason(dataStr)
                                        ApiProtocol.ANTHROPIC -> extractAnthropicStopReason(dataStr)
                                        ApiProtocol.GEMINI -> ""
                                    }
                                    if (fr.isNotEmpty()) {
                                        lastFinishReason = fr
                                        if (fr.equals("stop", ignoreCase = true) || fr.equals("end_turn", ignoreCase = true)) {
                                            sawDone = true
                                        }
                                    }
                                    val delta = when (provider.protocol) {
                                        ApiProtocol.OPENAI -> extractOpenAiDelta(dataStr)
                                        ApiProtocol.ANTHROPIC -> extractAnthropicDelta(dataStr)
                                        ApiProtocol.GEMINI -> ""
                                    }
                                    if (delta.isNotEmpty()) {
                                        if (firstTokenMs == 0L) firstTokenMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                                        acc.append(delta)
                                        val snap = sanitize(acc.toString())
                                        withContext(Dispatchers.Main) { onDelta(snap) }
                                    }
                                } else if (!gotSse) {
                                    rawFallback.append(line)
                                }
                            }
                        } catch (readEx: Exception) {
                            if (readEx is CancellationException || !isActive) throw CancellationException("Chat stream canceled")
                            if (acc.isNotEmpty()) {
                                streamReadInterrupted = true
                                log("[CHAT-WARN] Обрыв SSE $provLabel/$model после ${acc.length} симв. (${readEx.javaClass.simpleName}) — дописываю")
                            } else {
                                throw readEx
                            }
                        }
                        if (!isActive) throw CancellationException("Chat stream canceled")

                        if (!gotSse && rawFallback.isNotEmpty()) {
                            val rawStr = rawFallback.toString()
                            val fr = when (provider.protocol) {
                                ApiProtocol.OPENAI -> extractOpenAiFinishReason(rawStr)
                                ApiProtocol.ANTHROPIC -> extractAnthropicStopReason(rawStr)
                                ApiProtocol.GEMINI -> ""
                            }
                            if (fr.isNotEmpty()) lastFinishReason = fr
                            val single = when (provider.protocol) {
                                ApiProtocol.OPENAI -> extractOpenAiNonStreamText(rawStr)
                                ApiProtocol.ANTHROPIC -> extractAnthropicNonStreamText(rawStr)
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
                            val totalMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                            val effTtft = if (firstTokenMs > 0L) firstTokenMs else headersMs
                            val visionOkNow = canVision && (visionDisabledKeys["$provScope|$apiKey"] ?: 0L) <= System.currentTimeMillis()
                            GeminiApiClient.recordStickyModel("chat", prefs, provider, customEndpoint?.id.orEmpty(), model, visionCapable = visionOkNow)
                            ModelAvailabilityTester.recordPassiveOk(provScope, model, effTtft)
                            val sseCutShort = streamReadInterrupted || (gotSse && !sawDone && lastFinishReason.isEmpty() && finalRaw.length >= 600)
                            val usedFallback = modelIdx > 0 ||
                                (prefs.modelSelectionMode == "manual" && !model.equals(primaryExpected, ignoreCase = true))
                            ProviderStatsStore.recordSuccess(
                                providerName = provLabel,
                                model = model,
                                latencyMs = totalMs,
                                isFallback = usedFallback,
                                ttftMs = effTtft,
                                outputChars = finalRaw.length,
                                providerId = provider.id,
                                customEndpointId = customEndpoint?.id.orEmpty()
                            )
                            return@withContext ProviderStreamResult(
                                rawText = finalRaw,
                                usedModel = "$provLabel/$model",
                                startedAtMs = startMs,
                                isFallback = usedFallback,
                                finishReason = lastFinishReason,
                                streamBroken = sseCutShort
                            )
                        } else {
                            lastErr = "Пустой ответ от $provLabel/$model"
                            log("[CHAT-WARN] HTTP 200, но текст пуст ($provLabel/$model)")
                            overloadErrors++
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException || !isActive) throw CancellationException("Chat stream canceled")
                    log("[CHAT-EXC] $provLabel/$model ; ${e.javaClass.simpleName}: ${e.message}")
                    if (e is java.net.UnknownHostException) {
                        GeminiApiClient.clearStickyModel("chat", provider, customEndpoint?.id.orEmpty(), model)
                        return@withContext ProviderStreamResult(
                            error = "Нет DNS-связи с $provLabel (проверь интернет, VPN или Base URL).",
                            isDnsError = true
                        )
                    }
                    lastErr = if (e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException) {
                        "Таймаут ответа от $provLabel/$model"
                    } else {
                        "$provLabel/$model: ${e.message ?: "Ошибка сети"}"
                    }
                    overloadErrors++
                } finally {
                    cancelHandle?.dispose()
                }
                if (!shouldRetryTemp) break
                } while (true)

                if (geoBlocked || noVisionKeyErrors > 0 || deadKeyErrors > 0 || consecutiveGatewayErrors > 0 || modelBlocked || overloadErrors >= 1 || rateLimitErrors >= 1 || concurrent429Keys >= 1) {
                    GeminiApiClient.clearStickyModel("chat", provider, customEndpoint?.id.orEmpty(), model)
                }
                if (geoBlocked) {
                    val geoMsg = "Доступ к ${provider.displayName} ограничен по региону (HTTP 403)"
                    ProviderStatsStore.recordError(provLabel, geoMsg)
                    return@withContext ProviderStreamResult(error = geoMsg)
                }
                if (noVisionKeyErrors > 0 && (deadKeyErrors + noVisionKeyErrors) >= activeKeys.size) {
                    log("[CHAT-PROVIDER] $provLabel: ключ не поддерживает изображения (403) — пропускаю шлюз на 30 мин для фото")
                    ProviderStatsStore.recordError(provLabel, lastErr)
                    return@withContext ProviderStreamResult(error = lastErr)
                }
                if (deadKeyErrors >= activeKeys.size) {
                    log("[CHAT-PROVIDER] $provLabel: нет доступа по ключу/подписке (401/402/403) — прекращаю перебор моделей")
                    ProviderStatsStore.recordError(provLabel, lastErr)
                    return@withContext ProviderStreamResult(error = lastErr)
                }
                if (consecutiveGatewayErrors >= 3) {
                    log("[CHAT-PROVIDER] $provLabel: $consecutiveGatewayErrors× HTTP $lastGatewayCode подряд (шлюз недоступен) — пропускаю провайдер")
                    ProviderStatsStore.recordError(provLabel, lastErr)
                    return@withContext ProviderStreamResult(error = lastErr)
                }
                if (modelBlocked) {
                    GeminiApiClient.markModelBlocked(modelSlot, GeminiApiClient.MODEL_BLOCKED_COOLDOWN_MS)
                    break
                }
                if (overloadErrors >= 1) {
                    GeminiApiClient.overloadedUntilMs[modelSlot] = System.currentTimeMillis() + GeminiApiClient.OVERLOAD_COOLDOWN_MS
                    break
                }
                if (rateLimitErrors >= minOf(activeKeys.size, 3)) {
                    GeminiApiClient.overloadedUntilMs[modelSlot] = System.currentTimeMillis() + GeminiApiClient.MODEL_429_COOLDOWN_MS
                    break
                }
                delay(200L)
            }
            if (concurrent429Keys >= activeKeys.size) {
                log("[CHAT-PROVIDER] $provLabel: лимит параллельных запросов (429) — пропускаю остальные модели")
                break
            }
        }

        ProviderStatsStore.recordError(provLabel, lastErr)
        ProviderStreamResult(error = lastErr)
    }

    // -----------------------------------------------------------------
    // AGENT STEP DECISION (OpenAI / Groq / Mistral / NVIDIA / OpenRouter / DeepSeek / Claude / Custom)
    // -----------------------------------------------------------------
    suspend fun decideAgentStep(
        provider: AiProvider,
        prefs: PrefsManager,
        systemPrompt: String,
        userMessage: String,
        screenshotBase64: String?,
        refMedia: List<Pair<String, String>>,
        isCanceled: () -> Boolean,
        hasOtherProviders: Boolean = false,
        customEndpoint: CustomEndpoint? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        val provLabel = customEndpoint?.name?.takeIf { it.isNotBlank() } ?: provider.shortName
        val keys = if (customEndpoint != null) {
            listOf(customEndpoint.apiKey.trim()).filter { it.isNotEmpty() }
        } else {
            prefs.getProviderKeysList(provider)
        }
        if (keys.isEmpty()) {
            return@withContext Result.failure(Exception("Нет ключей для $provLabel"))
        }
        val baseUrl = customEndpoint?.normalizedBaseUrl() ?: provider.effectiveBaseUrl(prefs)
        if (baseUrl.isEmpty()) {
            return@withContext Result.failure(Exception("Не задан Base URL для $provLabel"))
        }
        val provScope = providerScopeKey(provider, baseUrl)
        val now0 = System.currentTimeMillis()
        val activeKeys = keys.filter { k ->
            (GeminiApiClient.providerBlockedUntilMs["$provScope|$k"] ?: 0L) <= now0
        }
        if (activeKeys.isEmpty()) {
            AgentState.addDetailedOnly("[API-PROVIDER] $provLabel: ключи на паузе (401/402) — пропускаю")
            return@withContext Result.failure(Exception("$provLabel: требуется подписка или рабочий ключ (401/402)"))
        }

        val stickyEntry = GeminiApiClient.getStickyModel("agent", prefs, requireVision = screenshotBase64 != null)
        val stickyModelForHere = stickyEntry
            ?.takeIf { it.provider == provider && it.customEndpointId == customEndpoint?.id.orEmpty() }
            ?.model
        val models = buildModelsOrder(provider, prefs, provScope, preferVision = screenshotBase64 != null, hasOtherProviders = hasOtherProviders, customEndpoint = customEndpoint, stickyModel = stickyModelForHere)
        if (stickyModelForHere != null && stickyEntry != null && models.firstOrNull()?.equals(stickyModelForHere, ignoreCase = true) == true) {
            AgentState.addDetailedOnly("[STICKY] Приоритет последней живой модели: $provLabel/$stickyModelForHere (осталось ${GeminiApiClient.formatStickyRemaining(stickyEntry.expiresAtMs)})")
        }
        if (models.isEmpty()) {
            AgentState.addDetailedOnly("[API-PROVIDER] $provLabel: все модели на кулдауне — пропускаю")
            return@withContext Result.failure(Exception("$provLabel: все модели временно недоступны"))
        }
        var lastError: Exception = Exception("Ошибка $provLabel")
        var consecutiveGatewayErrors = 0
        var lastGatewayCode = 0

        for (model in models) {
            if (isCanceled() || !isActive) throw CancellationException("API request canceled")
            val modelSlot = modelCacheKey(provScope, model)
            val canVision = provider.supportsVisionModel(model)
            var useJsonMode = provider.protocol == ApiProtocol.OPENAI && !model.contains("reasoner", ignoreCase = true)

            var overloadErrors = 0
            var rateLimitErrors = 0
            var concurrent429Keys = 0
            var deadKeyErrors = 0
            var modelBlocked = false
            var geoBlocked = false

            for (attempt in activeKeys.indices) {
                if (isCanceled() || !isActive) throw CancellationException("API request canceled")
                val apiKey = prefs.getNextProviderApiKey(provider)?.takeIf { it in activeKeys } ?: activeKeys[attempt]
                val keySlot = "$modelSlot|$apiKey"
                if ((GeminiApiClient.keyRateLimitedUntilMs[keySlot] ?: 0L) > System.currentTimeMillis()) {
                    lastError = Exception("HTTP 429 ($provLabel/$model, ключ на кулдауне)")
                    continue
                }
                if ((GeminiApiClient.providerBlockedUntilMs["$provScope|$apiKey"] ?: 0L) > System.currentTimeMillis()) {
                    deadKeyErrors++
                    continue
                }

                var useTemp = model.lowercase() !in noTemperatureModels
                var retriedWithoutTemp = false
                var retriedWithoutJsonMode = false
                var retriedWithoutVision = false
                var effectiveVision = canVision && (visionDisabledKeys["$provScope|$apiKey"] ?: 0L) <= System.currentTimeMillis()
                do {
                    val payload = when (provider.protocol) {
                        ApiProtocol.OPENAI -> buildOpenAiAgentPayload(
                            provider, model, systemPrompt, userMessage, screenshotBase64, refMedia, effectiveVision, useJsonMode, useTemp
                        )
                        ApiProtocol.ANTHROPIC -> buildAnthropicAgentPayload(
                            model, systemPrompt, userMessage, screenshotBase64, refMedia, useTemp
                        )
                        ApiProtocol.GEMINI -> ""
                    }
                    val url = when (provider.protocol) {
                        ApiProtocol.OPENAI -> "$baseUrl/chat/completions"
                        ApiProtocol.ANTHROPIC -> "$baseUrl/messages"
                        ApiProtocol.GEMINI -> ""
                    }
                    val reqBuilder = Request.Builder()
                        .url(url)
                        .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    when (provider.protocol) {
                        ApiProtocol.OPENAI -> {
                            reqBuilder.header("Authorization", "Bearer $apiKey")
                            if (provider == AiProvider.OPENROUTER) {
                                reqBuilder.header("HTTP-Referer", "https://github.com/bgbxxx/niobi")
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
                    val imgLen = if (effectiveVision) (screenshotBase64?.length ?: 0) else 0
                    AgentState.addDetailedOnly(
                        "[API] -> $provLabel/$model ; key=${attempt + 1}/${activeKeys.size} ; prompt=${userMessage.length}ch ; img=${imgLen}ch"
                    )

                    var shouldRetryJson = false
                    val call = scaledClient(agentClient, prefs).newCall(reqBuilder.build())
                    val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                        if (cause != null) call.cancel()
                    }
                    try {
                        call.execute().use { resp ->
                            val durMs = System.currentTimeMillis() - reqStartMs
                            val bodyStr = resp.body?.string().orEmpty()
                            if (prefs.isDevVerboseHttpActive) {
                                NiobiEventBus.emit(
                                    NiobiLogTag.API,
                                    "[VERBOSE-AGENT] HTTP ${resp.code} (${durMs}ms) $provLabel/$model (${bodyStr.length}ch)",
                                    bodyStr.take(1500)
                                )
                            }
                            val low = bodyStr.lowercase()
                            if (resp.code == 403 && (low.contains("<html") || low.contains("<!doctype html") || low.contains("unsupported_country") || low.contains("country"))) {
                                AgentState.addDetailedOnly("[API] $provLabel HTTP 403 (геоблок/VPN) — пропускаю провайдер")
                                lastError = Exception("Доступ к ${provider.displayName} заблокирован (HTTP 403)")
                                geoBlocked = true
                                return@use
                            }
                            if (resp.code == 400 && useTemp && !retriedWithoutTemp && low.contains("temperature")) {
                                noTemperatureModels.add(model.lowercase())
                                useTemp = false
                                retriedWithoutTemp = true
                                if (useJsonMode && (low.contains("response_format") || low.contains("json_object"))) {
                                    useJsonMode = false
                                    retriedWithoutJsonMode = true
                                }
                                shouldRetryJson = true
                                AgentState.addDetailedOnly("[API] $provLabel/$model не поддерживает temperature — повторяю без него")
                                return@use
                            }
                            if (resp.code == 400 && useJsonMode && !retriedWithoutJsonMode &&
                                (low.contains("response_format") || low.contains("json_object") ||
                                    provider == AiProvider.OPENROUTER || provider == AiProvider.NVIDIA || provider == AiProvider.CUSTOM)
                            ) {
                                useJsonMode = false
                                retriedWithoutJsonMode = true
                                shouldRetryJson = true
                                return@use
                            }
                            if (resp.code == 401 || resp.code == 402) {
                                deadKeyErrors++
                                GeminiApiClient.providerBlockedUntilMs["$provScope|$apiKey"] =
                                    System.currentTimeMillis() + GeminiApiClient.PROVIDER_BLOCKED_COOLDOWN_MS
                                val snippet = summarizeErr(bodyStr)
                                lastError = Exception("HTTP ${resp.code} ($provLabel/$model): $snippet")
                                AgentState.addDetailedOnly("[API] <- HTTP ${resp.code} (${durMs}ms) ; $provLabel/$model ; $snippet")
                                return@use
                            }
                            if (resp.code == 403) {
                                consecutiveGatewayErrors = 0
                                val isNoVision = (low.contains("image input") || low.contains("vision") || low.contains("multimodal")) &&
                                    (low.contains("not enabled") || low.contains("not supported") || low.contains("disabled") || low.contains("not allowed"))
                                if (isNoVision) {
                                    visionDisabledKeys["$provScope|$apiKey"] = System.currentTimeMillis() + VISION_DISABLED_COOLDOWN_MS
                                    if (effectiveVision && !retriedWithoutVision && (screenshotBase64 != null || refMedia.isNotEmpty())) {
                                        retriedWithoutVision = true
                                        effectiveVision = false
                                        shouldRetryJson = true
                                        AgentState.addDetailedOnly("[API] $provLabel: ключ не поддерживает vision — отключаю картинки на 30 мин и повторяю текстом")
                                        return@use
                                    }
                                }
                                if (low.contains("ip limit") || low.contains("active ip") || low.contains("too many ip") || low.contains("balance") || low.contains("top-up") || low.contains("top up") || low.contains("billing") || low.contains("payment") || low.contains("credit") || low.contains("subscription") || low.contains("suspended") || low.contains("banned") || low.contains("invalid api key")) {
                                    deadKeyErrors++
                                    GeminiApiClient.providerBlockedUntilMs["$provScope|$apiKey"] =
                                        System.currentTimeMillis() + GeminiApiClient.PROVIDER_BLOCKED_COOLDOWN_MS
                                } else {
                                    modelBlocked = true
                                }
                                val snippet = summarizeErr(bodyStr)
                                lastError = Exception("HTTP 403 ($provLabel/$model): $snippet")
                                AgentState.addDetailedOnly("[API] <- HTTP 403 (${durMs}ms) ; $provLabel/$model ; $snippet")
                                return@use
                            }
                            if (resp.code == 429) {
                                consecutiveGatewayErrors = 0
                                val isConc = low.contains("concurrent") || low.contains("parallel")
                                if (isConc) concurrent429Keys++ else rateLimitErrors++
                                GeminiApiClient.keyRateLimitedUntilMs[keySlot] = System.currentTimeMillis() + if (isConc) 12_000L else GeminiApiClient.KEY_429_COOLDOWN_MS
                                lastError = Exception("HTTP 429 ($provLabel/$model)")
                                AgentState.addDetailedOnly("[API] <- HTTP 429 (${durMs}ms) ; $provLabel/$model ; ${summarizeErr(bodyStr)}")
                                return@use
                            }
                            if (resp.code == 500 || resp.code == 502 || resp.code == 503 || resp.code == 504 || resp.code == 529 || resp.code in 520..524) {
                                overloadErrors++
                                if (resp.code == 502 || resp.code == 504 || resp.code in 520..524) {
                                    consecutiveGatewayErrors++
                                    lastGatewayCode = resp.code
                                } else {
                                    consecutiveGatewayErrors = 0
                                }
                                lastError = Exception("HTTP ${resp.code} ($provLabel/$model)")
                                AgentState.addDetailedOnly("[API] <- HTTP ${resp.code} (${durMs}ms) ; $provLabel/$model ; ${summarizeErr(bodyStr)}")
                                return@use
                            }
                            if (!resp.isSuccessful) {
                                consecutiveGatewayErrors = 0
                                val snippet = summarizeErr(bodyStr)
                                lastError = Exception("HTTP ${resp.code} ($provLabel/$model): $snippet")
                                AgentState.addDetailedOnly("[API] <- HTTP ${resp.code} (${durMs}ms) ; $provLabel/$model ; $snippet")
                                if (resp.code == 404 ||
                                    low.contains("image model") ||
                                    low.contains("images/generations") ||
                                    (low.contains("model") && (low.contains("not found") || low.contains("does not exist") || low.contains("decommissioned")))
                                ) {
                                    modelBlocked = true
                                } else {
                                    overloadErrors++
                                }
                                return@use
                            }

                            consecutiveGatewayErrors = 0
                            GeminiApiClient.overloadedUntilMs.remove(modelSlot)
                            GeminiApiClient.unblockModel(modelSlot)
                            val parsedRaw = when (provider.protocol) {
                                ApiProtocol.OPENAI -> extractOpenAiNonStreamText(bodyStr)
                                ApiProtocol.ANTHROPIC -> extractAnthropicNonStreamText(bodyStr)
                                ApiProtocol.GEMINI -> ""
                            }.trim()
                                .removePrefix("```json")
                                .removePrefix("```")
                                .removeSuffix("```")
                                .trim()
                            val rawAnswer = when {
                                parsedRaw.isEmpty() || parsedRaw.startsWith("{") -> parsedRaw
                                parsedRaw.startsWith("thought\":") || parsedRaw.startsWith("steps\":") || parsedRaw.startsWith("scratchpad\":") -> "{\"" + parsedRaw
                                parsedRaw.startsWith("\"thought\":") || parsedRaw.startsWith("\"steps\":") || parsedRaw.startsWith("\"scratchpad\":") -> "{" + parsedRaw
                                parsedRaw.take(380).let { it.contains("\"scratchpad\":") || it.contains("\"steps\":") } -> "{\"thought\":\"" + parsedRaw
                                else -> parsedRaw
                            }

                            if (rawAnswer.isNotEmpty()) {
                                AgentState.addDetailedOnly(
                                    "[API] <- HTTP 200 (${durMs}ms) ;$provLabel/$model ; raw=${rawAnswer.take(260).replace("\n", " ")}"
                                )
                            } else {
                                AgentState.addDetailedOnly(
                                    "[API] <- HTTP 200 (${durMs}ms) ;$provLabel/$model ; EMPTY raw | body=${bodyStr.take(220).replace("\n", " ")}"
                                )
                            }
                            if (rawAnswer.isNotEmpty()) {
                                GeminiApiClient.recordStickyModel("agent", prefs, provider, customEndpoint?.id.orEmpty(), model, visionCapable = effectiveVision)
                                ModelAvailabilityTester.recordPassiveOk(provScope, model, durMs)
                                val usedFb = models.firstOrNull()?.let { !model.equals(it, ignoreCase = true) } == true
                                ProviderStatsStore.recordSuccess(
                                    providerName = provLabel,
                                    model = model,
                                    latencyMs = durMs,
                                    isFallback = usedFb,
                                    ttftMs = durMs,
                                    outputChars = rawAnswer.length,
                                    providerId = provider.id,
                                    customEndpointId = customEndpoint?.id.orEmpty()
                                )
                                AgentState.lastUsedModel = "$provLabel/$model"
                                return@withContext Result.success(rawAnswer)
                            }
                            lastError = Exception("Пустой ответ от $provLabel/$model")
                            overloadErrors++
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException || isCanceled() || !isActive) {
                            throw CancellationException("API request canceled")
                        }
                        if (e is java.net.UnknownHostException) {
                            GeminiApiClient.clearStickyModel("agent", provider, customEndpoint?.id.orEmpty(), model)
                            AgentState.addDetailedOnly("[API] DNS недоступен для $provLabel (${e.message})")
                            return@withContext Result.failure(e)
                        }
                        val durMs = System.currentTimeMillis() - reqStartMs
                        lastError = if (e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException) {
                            Exception("Таймаут ответа от $provLabel/$model")
                        } else {
                            e
                        }
                        overloadErrors++
                        AgentState.addDetailedOnly("[API] EXC (${durMs}ms) ; $provLabel/$model ; ${e.javaClass.simpleName}:${e.message}")
                    } finally {
                        cancelHandle?.dispose()
                    }
                    if (!shouldRetryJson) break
                } while (true)

                if (geoBlocked || deadKeyErrors > 0 || consecutiveGatewayErrors > 0 || modelBlocked || overloadErrors >= 1 || rateLimitErrors >= 1 || concurrent429Keys >= 1) {
                    GeminiApiClient.clearStickyModel("agent", provider, customEndpoint?.id.orEmpty(), model)
                }
                if (geoBlocked) {
                    ProviderStatsStore.recordError(provLabel, lastError.message ?: "HTTP 403 геоблок")
                    return@withContext Result.failure(lastError)
                }
                if (deadKeyErrors >= activeKeys.size) {
                    AgentState.addDetailedOnly("[API-PROVIDER] $provLabel: нет доступа по ключу/подписке (401/402) — пропускаю провайдер")
                    ProviderStatsStore.recordError(provLabel, lastError.message ?: "HTTP 401/402")
                    return@withContext Result.failure(lastError)
                }
                if (consecutiveGatewayErrors >= 3) {
                    AgentState.addDetailedOnly("[API-PROVIDER] $provLabel: $consecutiveGatewayErrors× HTTP $lastGatewayCode подряд (шлюз недоступен) — пропускаю провайдер")
                    ProviderStatsStore.recordError(provLabel, lastError.message ?: "HTTP $lastGatewayCode")
                    return@withContext Result.failure(lastError)
                }
                if (modelBlocked) {
                    GeminiApiClient.markModelBlocked(modelSlot, GeminiApiClient.MODEL_BLOCKED_COOLDOWN_MS)
                    break
                }
                if (overloadErrors >= 1) {
                    GeminiApiClient.overloadedUntilMs[modelSlot] = System.currentTimeMillis() + GeminiApiClient.OVERLOAD_COOLDOWN_MS
                    break
                }
                if (rateLimitErrors >= minOf(activeKeys.size, 3)) {
                    GeminiApiClient.overloadedUntilMs[modelSlot] = System.currentTimeMillis() + GeminiApiClient.MODEL_429_COOLDOWN_MS
                    break
                }
                delay(250L)
            }
            if (concurrent429Keys >= activeKeys.size) {
                AgentState.addDetailedOnly("[API-PROVIDER] $provLabel: лимит параллельных запросов (429) — пропускаю остальные модели")
                break
            }
        }
        Result.failure(lastError)
    }

    // -----------------------------------------------------------------
    // PAYLOAD BUILDERS
    // -----------------------------------------------------------------
    private fun mergeOpenAiConsecutiveMessages(rawList: List<JSONObject>): JSONArray {
        val merged = mutableListOf<JSONObject>()
        for (msg in rawList) {
            val role = msg.optString("role", "")
            val content = msg.opt("content") ?: continue
            if (merged.isEmpty() && role == "assistant") continue
            val prev = merged.lastOrNull()
            if (prev != null && prev.optString("role") == role && role != "system") {
                val prevContent = prev.opt("content")
                if (prevContent is String && content is String) {
                    prev.put("content", "$prevContent\n\n$content")
                } else {
                    val arr = JSONArray()
                    fun appendAny(c: Any?) {
                        when (c) {
                            is JSONArray -> for (i in 0 until c.length()) arr.put(c.get(i))
                            is String -> if (c.isNotBlank()) arr.put(JSONObject().put("type", "text").put("text", c))
                        }
                    }
                    appendAny(prevContent)
                    appendAny(content)
                    prev.put("content", arr)
                }
            } else {
                merged.add(msg)
            }
        }
        val out = JSONArray()
        merged.forEach { out.put(it) }
        return out
    }

    private fun buildOpenAiChatPayload(
        model: String,
        systemPrompt: String,
        recentHistory: List<ChatMessage>,
        userPrompt: String,
        attachments: List<ChatAttachment>,
        canVision: Boolean
    ): String {
        val rawMsgs = mutableListOf<JSONObject>()
        rawMsgs.add(JSONObject().put("role", "system").put("content", systemPrompt))

        val inlineCutoff = (recentHistory.size - 4).coerceAtLeast(0)
        for ((idx, m) in recentHistory.withIndex()) {
            val role = if (m.role == "user") "user" else "assistant"
            val msgObj = buildOpenAiMessage(role, m.body, m.attachments, includeInline = idx >= inlineCutoff, canVision = canVision)
            if (msgObj != null) rawMsgs.add(msgObj)
        }

        val lastIsSame = recentHistory.lastOrNull()?.let {
            it.role == "user" && it.body.trim() == userPrompt.trim() && it.attachments.size == attachments.size
        } == true
        if (!lastIsSame) {
            val effPrompt = userPrompt.trim().ifEmpty {
                if (attachments.isNotEmpty()) "Проанализируй прикреплённые материалы и помоги по их содержимому." else ""
            }
            val curObj = buildOpenAiMessage("user", effPrompt, attachments, includeInline = true, canVision = canVision)
            if (curObj != null) rawMsgs.add(curObj)
        }

        val messages = mergeOpenAiConsecutiveMessages(rawMsgs)
        val low = model.lowercase()
        val isReasoning = low.contains("reasoner") || low.startsWith("o1") || low.startsWith("o3") || low.startsWith("o4") || low.startsWith("gpt-5") || low.startsWith("gpt-6") || low.contains("thinking") || low.contains("hydrogen") || low.contains("-r1") || low.contains("glm-5")
        return JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("stream", true)
            if (!isReasoning) {
                put("max_tokens", 8192)
                if (low !in noTemperatureModels) put("temperature", 0.7)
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
            put("max_tokens", 8192)
            if (model.lowercase() !in noTemperatureModels) put("temperature", 0.7)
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
        useJsonMode: Boolean,
        includeTemperature: Boolean = true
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
        val isReasoning = low.contains("reasoner") || low.startsWith("o1") || low.startsWith("o3") || low.startsWith("o4") || low.startsWith("gpt-5") || low.startsWith("gpt-6") || low.contains("thinking") || low.contains("hydrogen") || low.contains("-r1") || low.contains("glm-5")
        return JSONObject().apply {
            put("model", model)
            put("messages", messages)
            if (isReasoning && provider == AiProvider.OPENAI) {
                put("max_completion_tokens", 2400)
            } else {
                put("max_tokens", if (isReasoning || provider == AiProvider.CUSTOM) 4096 else 1400)
                if (!isReasoning && includeTemperature) put("temperature", 0.1)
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
        refMedia: List<Pair<String, String>>,
        includeTemperature: Boolean = true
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
            if (includeTemperature) put("temperature", 0.1)
            put("system", systemPrompt)
            put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", parts)))
        }.toString()
    }

    // -----------------------------------------------------------------
    // RESPONSE / SSE PARSERS
    // -----------------------------------------------------------------
    private fun extractOpenAiFinishReason(jsonStr: String): String {
        return try {
            val root = JSONObject(jsonStr)
            val ch = root.optJSONArray("choices")?.optJSONObject(0) ?: return ""
            if (ch.isNull("finish_reason")) "" else ch.optString("finish_reason", "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractAnthropicStopReason(jsonStr: String): String {
        return try {
            val root = JSONObject(jsonStr)
            if (root.optString("type", "") == "message_stop") return "end_turn"
            val delta = root.optJSONObject("delta")
            if (delta != null && !delta.isNull("stop_reason")) {
                return delta.optString("stop_reason", "").trim()
            }
            if (!root.isNull("stop_reason")) root.optString("stop_reason", "").trim() else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractOpenAiContentValue(raw: Any?): String {
        if (raw == null || raw === JSONObject.NULL) return ""
        return when (raw) {
            is JSONArray -> buildString {
                for (i in 0 until raw.length()) {
                    when (val item = raw.opt(i)) {
                        is String -> append(item)
                        is JSONObject -> {
                            val t = item.optString("type", "").lowercase()
                            if (t == "thinking" || t == "reasoning" || t == "thought" || t == "redacted_thinking") continue
                            if (t.isEmpty() || t == "text" || t == "output_text") append(item.optString("text", ""))
                        }
                    }
                }
            }
            is JSONObject -> {
                val t = raw.optString("type", "").lowercase()
                if (t.isEmpty() || t == "text" || t == "output_text") raw.optString("text", "") else ""
            }
            is String -> {
                val tr = raw.trim()
                if (tr.startsWith("[{\"type\":") && tr.endsWith("]") && (tr.contains("\"thinking\"") || tr.contains("\"text\""))) {
                    try { extractOpenAiContentValue(JSONArray(tr)) } catch (_: Exception) { raw }
                } else raw
            }
            else -> ""
        }
    }

    private fun extractOpenAiDelta(jsonStr: String): String {
        return try {
            val root = JSONObject(jsonStr)
            val delta = root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta") ?: return ""
            if (delta.isNull("content")) "" else extractOpenAiContentValue(delta.opt("content"))
        } catch (_: Exception) { "" }
    }

    private fun extractOpenAiNonStreamText(jsonStr: String): String {
        return try {
            val root = JSONObject(jsonStr)
            val msg = root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message") ?: return ""
            if (msg.isNull("content")) "" else extractOpenAiContentValue(msg.opt("content"))
        } catch (_: Exception) { "" }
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
