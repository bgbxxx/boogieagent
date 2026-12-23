package com.boogie.agent

import android.os.Handler
import android.os.Looper
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class ModelHealthState(val rank: Int) {
    OK(0),
    UNTESTED(1),
    BUSY(2),
    UNAVAILABLE(3)
}

data class ModelHealthInfo(
    val state: ModelHealthState,
    val latencyMs: Long = 0L,
    val httpCode: Int = 0,
    val detail: String = "",
    val checkedAtMs: Long = 0L,
    val isFromPassive: Boolean = false,
    val noVision: Boolean = false
)

object ModelAvailabilityTester {
    const val PROBE_CACHE_TTL_MS = 15 * 60_000L
    const val MAX_BULK_PROBE_DEFAULT = 20
    const val MAX_BULK_PROBE_GEMINI = 5

    private val probeCache = ConcurrentHashMap<String, ModelHealthInfo>()
    private val passiveOkCache = ConcurrentHashMap<String, ModelHealthInfo>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val probeClient = GeminiKeyValidator.sharedHttpClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .callTimeout(9, TimeUnit.SECONDS)
        .build()

    class ProbeHandle {
        private val cancelled = AtomicBoolean(false)
        private val activeCalls = ConcurrentHashMap.newKeySet<Call>()

        fun isCancelled(): Boolean = cancelled.get()

        fun track(call: Call) {
            if (cancelled.get()) {
                try { call.cancel() } catch (_: Exception) {}
                return
            }
            activeCalls.add(call)
        }

        fun untrack(call: Call) {
            activeCalls.remove(call)
        }

        fun cancel() {
            cancelled.set(true)
            for (c in activeCalls) {
                try { c.cancel() } catch (_: Exception) {}
            }
            activeCalls.clear()
        }
    }

    private data class SingleProbeResult(
        val info: ModelHealthInfo,
        val abortEndpoint: Boolean = false,
        val abortReason: String = ""
    )

    private fun resolveScopeAndKeys(
        prefs: PrefsManager,
        provider: AiProvider,
        customEndpoint: CustomEndpoint?
    ): Triple<String, String, List<String>> {
        val baseUrl = if (provider == AiProvider.CUSTOM) {
            customEndpoint?.normalizedBaseUrl().orEmpty().ifBlank { provider.effectiveBaseUrl(prefs) }
        } else {
            provider.effectiveBaseUrl(prefs)
        }
        val provScope = if (provider == AiProvider.GEMINI) {
            "gemini"
        } else {
            MultiProviderAdapter.providerScopeKey(provider, baseUrl)
        }
        val keys = if (provider == AiProvider.CUSTOM && customEndpoint != null) {
            val k = customEndpoint.apiKey.trim()
            if (k.isNotEmpty()) listOf(k) else emptyList()
        } else {
            prefs.getProviderKeysList(provider)
        }
        return Triple(provScope, baseUrl, keys)
    }

    private fun cacheKey(provScope: String, model: String): String = "$provScope|$model"

    fun recordPassiveOk(provScope: String, model: String, latencyMs: Long) {
        if (model.isBlank()) return
        val now = System.currentTimeMillis()
        val key = cacheKey(provScope, model)
        val info = ModelHealthInfo(
            state = ModelHealthState.OK,
            latencyMs = latencyMs.coerceAtLeast(0L),
            httpCode = 200,
            detail = "",
            checkedAtMs = now,
            isFromPassive = true
        )
        passiveOkCache[key] = info
        // Если модель реально ответила в бою, старый ошибочный результат теста больше не актуален
        val prevProbe = probeCache[key]
        if (prevProbe != null && prevProbe.state != ModelHealthState.OK) {
            probeCache.remove(key)
        }
    }

    fun getHealth(
        prefs: PrefsManager,
        provider: AiProvider,
        model: String,
        customEndpoint: CustomEndpoint? = null,
        nowMs: Long = System.currentTimeMillis()
    ): ModelHealthInfo {
        val (provScope, _, keys) = resolveScopeAndKeys(prefs, provider, customEndpoint)
        val cKey = cacheKey(provScope, model)

        val isGemini = provider == AiProvider.GEMINI
        val modelBlocked = (GeminiApiClient.modelBlockedUntilMs[cKey] ?: 0L) > nowMs
        val modelOverloaded = if (isGemini) {
            (GeminiApiClient.overloadedUntilMs[model] ?: 0L) > nowMs
        } else {
            (GeminiApiClient.overloadedUntilMs[cKey] ?: 0L) > nowMs
        }
        val allKeysRateLimited = keys.isNotEmpty() && keys.all { k ->
            val ks = if (isGemini) "$model|$k" else "$cKey|$k"
            (GeminiApiClient.keyRateLimitedUntilMs[ks] ?: 0L) > nowMs
        }
        val allKeysProvBlocked = keys.isNotEmpty() && keys.all { k ->
            (GeminiApiClient.providerBlockedUntilMs["$provScope|$k"] ?: 0L) > nowMs
        }
        val allKeysNoVision = !isGemini && keys.isNotEmpty() && keys.all { k ->
            (MultiProviderAdapter.visionDisabledKeys["$provScope|$k"] ?: 0L) > nowMs
        }

        val cachedProbe = probeCache[cKey]?.takeIf { nowMs - it.checkedAtMs <= PROBE_CACHE_TTL_MS }
        if (cachedProbe != null && (nowMs - cachedProbe.checkedAtMs <= 30_000L || cachedProbe.state == ModelHealthState.OK && !modelBlocked && !allKeysProvBlocked && !modelOverloaded && !allKeysRateLimited)) {
            return cachedProbe.copy(noVision = allKeysNoVision || cachedProbe.noVision)
        }

        if (allKeysProvBlocked) {
            return ModelHealthInfo(
                state = ModelHealthState.UNAVAILABLE,
                detail = "Ключ на паузе (401/402/403)",
                checkedAtMs = nowMs,
                isFromPassive = true,
                noVision = allKeysNoVision
            )
        }
        if (modelBlocked) {
            return ModelHealthInfo(
                state = ModelHealthState.UNAVAILABLE,
                detail = "Блок (404 / limit: 0)",
                checkedAtMs = nowMs,
                isFromPassive = true,
                noVision = allKeysNoVision
            )
        }
        if (cachedProbe != null && cachedProbe.state != ModelHealthState.OK) {
            return cachedProbe.copy(noVision = allKeysNoVision || cachedProbe.noVision)
        }
        if (modelOverloaded) {
            return ModelHealthInfo(
                state = ModelHealthState.BUSY,
                detail = "Перегруз (429/503)",
                checkedAtMs = nowMs,
                isFromPassive = true,
                noVision = allKeysNoVision
            )
        }
        if (allKeysRateLimited) {
            return ModelHealthInfo(
                state = ModelHealthState.BUSY,
                detail = "Лимит 429 (все ключи)",
                checkedAtMs = nowMs,
                isFromPassive = true,
                noVision = allKeysNoVision
            )
        }
        val passiveOk = passiveOkCache[cKey]?.takeIf { nowMs - it.checkedAtMs <= PROBE_CACHE_TTL_MS }
        if (passiveOk != null) {
            return passiveOk.copy(noVision = allKeysNoVision)
        }
        return ModelHealthInfo(
            state = ModelHealthState.UNTESTED,
            noVision = allKeysNoVision
        )
    }

    fun isFreshlyUnavailable(
        provScope: String,
        model: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val cached = probeCache[cacheKey(provScope, model)] ?: return false
        if (nowMs - cached.checkedAtMs > PROBE_CACHE_TTL_MS) return false
        return cached.state == ModelHealthState.UNAVAILABLE
    }

    fun isFreshlyOk(
        provScope: String,
        model: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val cKey = cacheKey(provScope, model)
        if ((GeminiApiClient.modelBlockedUntilMs[cKey] ?: 0L) > nowMs) return false
        val ovKey = if (provScope == "gemini") model else cKey
        if ((GeminiApiClient.overloadedUntilMs[ovKey] ?: 0L) > nowMs) return false
        val p = probeCache[cKey]
        if (p != null && nowMs - p.checkedAtMs <= PROBE_CACHE_TTL_MS) {
            return p.state == ModelHealthState.OK
        }
        val ok = passiveOkCache[cKey]
        return ok != null && nowMs - ok.checkedAtMs <= PROBE_CACHE_TTL_MS && ok.state == ModelHealthState.OK
    }

    fun prioritizeHealthyForRouting(
        provScope: String,
        models: List<String>,
        keepFirst: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): List<String> {
        if (models.size <= 1) return models
        if (keepFirst) {
            val head = models.first()
            val (ok, rest) = models.drop(1).partition { isFreshlyOk(provScope, it, nowMs) }
            return listOf(head) + ok + rest
        }
        val (ok, rest) = models.partition { isFreshlyOk(provScope, it, nowMs) }
        return ok + rest
    }

    fun getLastCheckedAgeLabel(info: ModelHealthInfo, nowMs: Long = System.currentTimeMillis()): String {
        if (info.checkedAtMs <= 0L || info.state == ModelHealthState.UNTESTED) return ""
        val sec = ((nowMs - info.checkedAtMs) / 1000L).coerceAtLeast(0L)
        return when {
            sec < 60L -> "только что"
            sec < 3600L -> "${sec / 60L} мин назад"
            else -> "${sec / 3600L} ч назад"
        }
    }

    fun probeSingleModelAsync(
        prefs: PrefsManager,
        provider: AiProvider,
        model: String,
        customEndpoint: CustomEndpoint? = null,
        onResult: (ModelHealthInfo) -> Unit
    ): ProbeHandle {
        val handle = ProbeHandle()
        val (provScope, baseUrl, keys) = resolveScopeAndKeys(prefs, provider, customEndpoint)
        Thread({
            val res = probeOneModel(provider, provScope, baseUrl, keys, model, handle)
            if (!handle.isCancelled()) {
                storeProbeResult(provider, provScope, model, res.info)
                mainHandler.post {
                    if (!handle.isCancelled()) onResult(res.info)
                }
            }
        }, "NiobiModelProbeOne").apply { isDaemon = true; start() }
        return handle
    }

    fun probeBatchAsync(
        prefs: PrefsManager,
        provider: AiProvider,
        models: List<String>,
        customEndpoint: CustomEndpoint? = null,
        onProgress: (model: String, info: ModelHealthInfo, done: Int, total: Int) -> Unit,
        onComplete: (abortedReason: String?) -> Unit
    ): ProbeHandle {
        val handle = ProbeHandle()
        val (provScope, baseUrl, keys) = resolveScopeAndKeys(prefs, provider, customEndpoint)
        if (models.isEmpty() || keys.isEmpty()) {
            mainHandler.post { onComplete(if (keys.isEmpty()) "Нет ключей" else null) }
            return handle
        }
        val concurrency = if (provider == AiProvider.GEMINI) 1 else 2
        val total = models.size
        val doneCount = AtomicInteger(0)
        val abortedMsg = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val executor = Executors.newFixedThreadPool(concurrency) { r ->
            Thread(r, "NiobiModelProbe").apply { isDaemon = true }
        }

        Thread({
            try {
                val futures = models.map { m ->
                    executor.submit {
                        if (handle.isCancelled() || abortedMsg.get() != null) return@submit
                        val res = probeOneModel(provider, provScope, baseUrl, keys, m, handle)
                        if (handle.isCancelled()) return@submit
                        storeProbeResult(provider, provScope, m, res.info)
                        if (res.abortEndpoint && abortedMsg.compareAndSet(null, res.abortReason)) {
                            // Помечаем остальные непроверенные модели этого же шлюза, если они были без кэша
                            val abortInfo = res.info.copy(checkedAtMs = System.currentTimeMillis())
                            for (other in models) {
                                if (other != m) {
                                    val ck = cacheKey(provScope, other)
                                    val prev = probeCache[ck]
                                    if (prev == null || System.currentTimeMillis() - prev.checkedAtMs > 5_000L) {
                                        probeCache[ck] = abortInfo
                                    }
                                }
                            }
                        }
                        val done = doneCount.incrementAndGet()
                        mainHandler.post {
                            if (!handle.isCancelled()) onProgress(m, res.info, done, total)
                        }
                    }
                }
                for (f in futures) {
                    try { f.get() } catch (_: Exception) {}
                }
            } finally {
                executor.shutdownNow()
                mainHandler.post {
                    if (!handle.isCancelled()) onComplete(abortedMsg.get())
                }
            }
        }, "NiobiModelProbeCoord").apply { isDaemon = true; start() }

        return handle
    }

    private fun storeProbeResult(provider: AiProvider, provScope: String, model: String, info: ModelHealthInfo) {
        val ck = cacheKey(provScope, model)
        probeCache[ck] = info
        if (info.state == ModelHealthState.OK) {
            if (provider == AiProvider.GEMINI) {
                GeminiApiClient.overloadedUntilMs.remove(model)
                GeminiApiClient.modelBlockedUntilMs.remove("gemini|$model")
            } else {
                GeminiApiClient.overloadedUntilMs.remove(ck)
                GeminiApiClient.modelBlockedUntilMs.remove(ck)
            }
        }
    }

    private fun summarizeErr(body: String): String {
        if (body.isBlank()) return ""
        try {
            val root = JSONObject(body)
            val err = root.optJSONObject("error")
            if (err != null) {
                val msg = err.optString("message", "").replace("\n", " ").trim()
                if (msg.isNotEmpty()) return msg.take(120)
            }
            val msg = root.optString("message", "").replace("\n", " ").trim()
            if (msg.isNotEmpty()) return msg.take(120)
        } catch (_: Exception) {}
        return body.take(100).replace("\n", " ").trim()
    }

    private fun probeOneModel(
        provider: AiProvider,
        provScope: String,
        baseUrl: String,
        keys: List<String>,
        model: String,
        handle: ProbeHandle
    ): SingleProbeResult {
        if (keys.isEmpty()) {
            return SingleProbeResult(
                ModelHealthInfo(ModelHealthState.UNAVAILABLE, detail = "Нет ключа", checkedAtMs = System.currentTimeMillis()),
                abortEndpoint = true,
                abortReason = "Нет API-ключа"
            )
        }
        val maxKeyTries = if (provider == AiProvider.GEMINI) minOf(keys.size, 2) else 1
        var lastResult = SingleProbeResult(
            ModelHealthInfo(ModelHealthState.UNTESTED, checkedAtMs = System.currentTimeMillis())
        )
        for (i in 0 until maxKeyTries) {
            if (handle.isCancelled()) break
            val apiKey = keys[i]
            val r = probeWithKey(provider, provScope, baseUrl, apiKey, model, handle)
            lastResult = r
            if (r.info.state == ModelHealthState.OK || r.abortEndpoint) return r
            // Повторяем на втором ключе Gemini только при временном 429 (без limit: 0)
            if (!(provider == AiProvider.GEMINI && r.info.httpCode == 429 && r.info.state == ModelHealthState.BUSY)) {
                return r
            }
        }
        return lastResult
    }

    private fun probeWithKey(
        provider: AiProvider,
        provScope: String,
        baseUrl: String,
        apiKey: String,
        model: String,
        handle: ProbeHandle
    ): SingleProbeResult {
        val lowModel = model.lowercase()
        val isReasoning = lowModel.contains("reason") || lowModel.startsWith("o1") ||
            lowModel.startsWith("o3") || lowModel.startsWith("o4") ||
            lowModel.contains("gpt-5") || lowModel.contains("gpt-6")
        var useCompletionTokens = isReasoning
        var omitMaxTokens = false
        var retriedTokenParam = false

        while (!handle.isCancelled()) {
            val req = when (provider.protocol) {
                ApiProtocol.GEMINI -> {
                    val url = GeminiKeyValidator.buildGenerateUrl(model, apiKey, stream = false)
                    val body = JSONObject().apply {
                        put("contents", JSONArray().put(JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().put(JSONObject().put("text", "ok")))
                        }))
                        put("generationConfig", JSONObject().apply {
                            put("maxOutputTokens", 16)
                        })
                    }.toString()
                    Request.Builder().url(url).post(body.toRequestBody(jsonMediaType)).build()
                }
                ApiProtocol.OPENAI -> {
                    if (baseUrl.isBlank()) {
                        return SingleProbeResult(
                            ModelHealthInfo(ModelHealthState.UNAVAILABLE, detail = "Нет Base URL", checkedAtMs = System.currentTimeMillis()),
                            abortEndpoint = true,
                            abortReason = "Не указан Base URL"
                        )
                    }
                    val body = JSONObject().apply {
                        put("model", model)
                        put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
                        put("stream", false)
                        if (!omitMaxTokens) {
                            if (useCompletionTokens) put("max_completion_tokens", 16)
                            else put("max_tokens", 16)
                        }
                    }.toString()
                    Request.Builder()
                        .url("$baseUrl/chat/completions")
                        .header("Authorization", "Bearer $apiKey")
                        .apply {
                            if (provider == AiProvider.OPENROUTER) {
                                header("HTTP-Referer", "https://github.com/bgbxxx/boogieagent")
                                header("X-Title", "Niobi")
                            }
                        }
                        .post(body.toRequestBody(jsonMediaType))
                        .build()
                }
                ApiProtocol.ANTHROPIC -> {
                    val body = JSONObject().apply {
                        put("model", model)
                        put("max_tokens", 16)
                        put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
                    }.toString()
                    Request.Builder()
                        .url("$baseUrl/messages")
                        .header("x-api-key", apiKey)
                        .header("anthropic-version", "2023-06-01")
                        .post(body.toRequestBody(jsonMediaType))
                        .build()
                }
            }

            val startMs = System.currentTimeMillis()
            val call = probeClient.newCall(req)
            handle.track(call)
            try {
                call.execute().use { resp ->
                    val dur = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                    val code = resp.code
                    val errBody = if (resp.isSuccessful) "" else resp.body?.string().orEmpty()
                    val now = System.currentTimeMillis()
                    val noVision = provider != AiProvider.GEMINI &&
                        (MultiProviderAdapter.visionDisabledKeys["$provScope|$apiKey"] ?: 0L) > now

                    if (resp.isSuccessful) {
                        return SingleProbeResult(
                            ModelHealthInfo(
                                state = ModelHealthState.OK,
                                latencyMs = dur,
                                httpCode = code,
                                detail = "",
                                checkedAtMs = now,
                                isFromPassive = false,
                                noVision = noVision
                            )
                        )
                    }

                    val low = errBody.lowercase()
                    val snippet = summarizeErr(errBody)

                    if (code == 400 && !retriedTokenParam && provider.protocol == ApiProtocol.OPENAI &&
                        (low.contains("max_tokens") || low.contains("max_completion_tokens"))
                    ) {
                        retriedTokenParam = true
                        if (useCompletionTokens) {
                            useCompletionTokens = false
                        } else if (low.contains("max_completion_tokens")) {
                            useCompletionTokens = true
                        } else {
                            omitMaxTokens = true
                        }
                        return@use
                    }

                    return when (code) {
                        401 -> SingleProbeResult(
                            ModelHealthInfo(ModelHealthState.UNAVAILABLE, dur, 401, "401: неверный ключ", now, noVision = noVision),
                            abortEndpoint = true,
                            abortReason = "HTTP 401: неверный ключ"
                        )
                        402 -> {
                            val isFreeMixed = (provider == AiProvider.OPENROUTER || provider == AiProvider.CUSTOM) &&
                                (low.contains("free model") || low.contains("add credits") || low.contains("switch to a free"))
                            SingleProbeResult(
                                ModelHealthInfo(
                                    ModelHealthState.UNAVAILABLE,
                                    dur,
                                    402,
                                    if (isFreeMixed) "402: платная модель" else "402: нет баланса",
                                    now,
                                    noVision = noVision
                                ),
                                abortEndpoint = !isFreeMixed,
                                abortReason = "HTTP 402: недостаточно средств"
                            )
                        }
                        403 -> {
                            val isGeo = low.contains("<html") || low.contains("<!doctype html") ||
                                low.contains("unsupported_country") || low.contains("country")
                            val isKeyWide = low.contains("ip limit") || low.contains("active ip") ||
                                low.contains("too many ip") || low.contains("billing") ||
                                low.contains("suspended") || low.contains("banned") ||
                                low.contains("invalid api key")
                            val label = when {
                                isGeo -> "403: геоблок / VPN"
                                low.contains("ip limit") || low.contains("active ip") -> "403: лимит IP"
                                snippet.isNotEmpty() -> "403: ${snippet.take(40)}"
                                else -> "403: нет доступа"
                            }
                            SingleProbeResult(
                                ModelHealthInfo(ModelHealthState.UNAVAILABLE, dur, 403, label, now, noVision = noVision),
                                abortEndpoint = isGeo || isKeyWide,
                                abortReason = label
                            )
                        }
                        404 -> SingleProbeResult(
                            ModelHealthInfo(ModelHealthState.UNAVAILABLE, dur, 404, "404: не найдена", now, noVision = noVision)
                        )
                        429 -> {
                            val isZero = low.contains("limit: 0")
                            if (isZero) {
                                SingleProbeResult(
                                    ModelHealthInfo(ModelHealthState.UNAVAILABLE, dur, 429, "429: limit 0", now, noVision = noVision)
                                )
                            } else {
                                SingleProbeResult(
                                    ModelHealthInfo(ModelHealthState.BUSY, dur, 429, "429: лимит", now, noVision = noVision)
                                )
                            }
                        }
                        500, 502, 503, 504, 529, in 520..524 -> SingleProbeResult(
                            ModelHealthInfo(ModelHealthState.BUSY, dur, code, "$code: перегруз", now, noVision = noVision)
                        )
                        else -> SingleProbeResult(
                            ModelHealthInfo(
                                ModelHealthState.UNAVAILABLE,
                                dur,
                                code,
                                if (snippet.isNotEmpty()) "$code: ${snippet.take(36)}" else "HTTP $code",
                                now,
                                noVision = noVision
                            )
                        )
                    }
                }
            } catch (_: UnknownHostException) {
                return SingleProbeResult(
                    ModelHealthInfo(ModelHealthState.BUSY, System.currentTimeMillis() - startMs, 0, "Нет сети / DNS", System.currentTimeMillis()),
                    abortEndpoint = true,
                    abortReason = "Нет DNS-связи с сервером (проверь сеть/VPN)"
                )
            } catch (_: SocketTimeoutException) {
                return SingleProbeResult(
                    ModelHealthInfo(ModelHealthState.BUSY, System.currentTimeMillis() - startMs, 0, "Таймаут", System.currentTimeMillis())
                )
            } catch (e: Exception) {
                if (handle.isCancelled()) {
                    return SingleProbeResult(
                        ModelHealthInfo(ModelHealthState.UNTESTED, checkedAtMs = System.currentTimeMillis())
                    )
                }
                return SingleProbeResult(
                    ModelHealthInfo(
                        ModelHealthState.BUSY,
                        System.currentTimeMillis() - startMs,
                        0,
                        e.message?.take(32) ?: "Ошибка сети",
                        System.currentTimeMillis()
                    )
                )
            } finally {
                handle.untrack(call)
            }
            if (!retriedTokenParam) break
        }
        return SingleProbeResult(
            ModelHealthInfo(ModelHealthState.UNTESTED, checkedAtMs = System.currentTimeMillis())
        )
    }
}
