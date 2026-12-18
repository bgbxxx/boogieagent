package com.boogie.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object ProviderKeyValidator {

    private val client = GeminiKeyValidator.sharedHttpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .callTimeout(24, TimeUnit.SECONDS)
        .build()

    private fun clearProviderBlock(provider: AiProvider, base: String, key: String) {
        val scope = if (provider == AiProvider.CUSTOM) "custom|${base.lowercase()}" else provider.id
        GeminiApiClient.providerBlockedUntilMs.remove("$scope|$key")
    }

    suspend fun validateKey(
        provider: AiProvider,
        apiKey: String,
        prefs: PrefsManager? = null
    ): KeyValidationResult = withContext(Dispatchers.IO) {
        if (provider == AiProvider.GEMINI) {
            return@withContext GeminiKeyValidator.validateKey(apiKey)
        }
        val clean = apiKey.trim()
        val minLen = if (provider == AiProvider.CUSTOM) 4 else 16
        if (clean.length < minLen) {
            return@withContext KeyValidationResult(clean, KeyCheckStatus.INVALID, "Слишком короткий ключ")
        }
        if (provider == AiProvider.NVIDIA) {
            val res = validateNvidiaKey(clean)
            if (res.status == KeyCheckStatus.VALID || res.status == KeyCheckStatus.RATE_LIMITED) {
                clearProviderBlock(provider, provider.baseUrl, clean)
            }
            return@withContext res
        }

        val base = if (prefs != null) provider.effectiveBaseUrl(prefs) else provider.baseUrl
        if (base.isEmpty()) {
            return@withContext KeyValidationResult(clean, KeyCheckStatus.INVALID, "Укажи и сохрани Base URL для Своего API")
        }

        val checkUrl = if (provider == AiProvider.OPENROUTER) {
            "$base/key"
        } else {
            "$base/models"
        }
        val reqBuilder = Request.Builder()
            .url(checkUrl)
            .get()

        when (provider.protocol) {
            ApiProtocol.OPENAI -> reqBuilder.header("Authorization", "Bearer $clean")
            ApiProtocol.ANTHROPIC -> {
                reqBuilder.header("x-api-key", clean)
                reqBuilder.header("anthropic-version", "2023-06-01")
            }
            ApiProtocol.GEMINI -> Unit
        }

        try {
            GeminiKeyValidator.executeCancellable(client, reqBuilder.build()) { resp ->
                val code = resp.code
                val body = resp.body?.string().orEmpty()
                val low = body.lowercase()
                when {
                    resp.isSuccessful -> {
                        if (provider == AiProvider.MISTRAL) {
                            val probeModel = try {
                                val arr = JSONObject(body).optJSONArray("data")
                                var picked = "mistral-small-latest"
                                if (arr != null) {
                                    for (i in 0 until arr.length()) {
                                        val id = arr.optJSONObject(i)?.optString("id", "").orEmpty()
                                        if (id == "mistral-small-latest" || id == "ministral-8b-latest") {
                                            picked = id
                                            break
                                        }
                                    }
                                }
                                picked
                            } catch (_: Exception) { "mistral-small-latest" }
                            val probeRes = probeOpenAiChat(provider, base, clean, probeModel)
                            if (probeRes.status == KeyCheckStatus.VALID || probeRes.status == KeyCheckStatus.RATE_LIMITED) {
                                clearProviderBlock(provider, base, clean)
                            }
                            probeRes
                        } else {
                            clearProviderBlock(provider, base, clean)
                            if (provider == AiProvider.OPENROUTER) {
                                val isFree = try {
                                    JSONObject(body).optJSONObject("data")?.optBoolean("is_free_tier", true) ?: true
                                } catch (_: Exception) { true }
                                KeyValidationResult(
                                    clean,
                                    KeyCheckStatus.VALID,
                                    if (isFree) "OpenRouter OK (Free tier)" else "OpenRouter OK (Paid tier)"
                                )
                            } else {
                                val cnt = try {
                                    JSONObject(body).optJSONArray("data")?.length() ?: 0
                                } catch (_: Exception) { 0 }
                                KeyValidationResult(
                                    clean,
                                    KeyCheckStatus.VALID,
                                    if (cnt > 0) "${provider.shortName} OK • моделей: $cnt" else "${provider.shortName} HTTP 200 OK"
                                )
                            }
                        }
                    }
                    code == 429 -> {
                        clearProviderBlock(provider, base, clean)
                        KeyValidationResult(
                            clean,
                            KeyCheckStatus.RATE_LIMITED,
                            "Ключ живой, но достигнут лимит (429)"
                        )
                    }
                    code == 402 -> {
                        val msg = extractErrMsg(body)
                        KeyValidationResult(
                            clean,
                            KeyCheckStatus.INVALID,
                            msg.ifBlank { "Требуется подписка или баланс (HTTP 402)" }
                        )
                    }
                    code == 403 && (low.contains("<html") || low.contains("<!doctype html") || low.contains("unsupported_country") || low.contains("region") || low.contains("country")) -> KeyValidationResult(
                        clean,
                        KeyCheckStatus.GEO_BLOCKED,
                        "Ограничение региона — включи VPN/прокси"
                    )
                    code == 401 || code == 403 || code == 400 -> {
                        val msg = extractErrMsg(body)
                        KeyValidationResult(
                            clean,
                            KeyCheckStatus.INVALID,
                            msg.ifBlank { "Отклонён ${provider.shortName} (HTTP $code)" }
                        )
                    }
                    else -> KeyValidationResult(clean, KeyCheckStatus.NETWORK_ERROR, "HTTP $code")
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            KeyValidationResult(
                clean,
                KeyCheckStatus.NETWORK_ERROR,
                e.message?.take(65) ?: "Ошибка соединения"
            )
        }
    }

    private suspend fun probeOpenAiChat(provider: AiProvider, base: String, clean: String, model: String): KeyValidationResult {
        val payload = JSONObject().apply {
            put("model", model)
            put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "ok")))
            put("max_tokens", 1)
        }.toString()
        val req = Request.Builder()
            .url("$base/chat/completions")
            .header("Authorization", "Bearer $clean")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return try {
            GeminiKeyValidator.executeCancellable(client, req) { resp ->
                val code = resp.code
                val body = resp.body?.string().orEmpty()
                val low = body.lowercase()
                when {
                    resp.isSuccessful -> KeyValidationResult(clean, KeyCheckStatus.VALID, "${provider.shortName} OK ($model)")
                    code == 429 -> KeyValidationResult(clean, KeyCheckStatus.RATE_LIMITED, "${provider.shortName} живой, временный лимит (429)")
                    code == 402 -> {
                        val msg = extractErrMsg(body)
                        KeyValidationResult(clean, KeyCheckStatus.INVALID, msg.ifBlank { "Требуется подписка/баланс (HTTP 402)" })
                    }
                    code == 403 && (low.contains("<html") || low.contains("country") || low.contains("region")) ->
                        KeyValidationResult(clean, KeyCheckStatus.GEO_BLOCKED, "Ограничение региона — включи VPN/прокси")
                    code == 401 || code == 403 -> {
                        val msg = extractErrMsg(body)
                        KeyValidationResult(clean, KeyCheckStatus.INVALID, msg.ifBlank { "Отклонён ${provider.shortName} (HTTP $code)" })
                    }
                    code in 500..599 -> KeyValidationResult(clean, KeyCheckStatus.NETWORK_ERROR, "${provider.shortName} HTTP $code")
                    else -> KeyValidationResult(clean, KeyCheckStatus.VALID, "${provider.shortName} OK (HTTP $code)")
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            KeyValidationResult(clean, KeyCheckStatus.NETWORK_ERROR, e.message?.take(65) ?: "Ошибка соединения")
        }
    }

    private suspend fun validateNvidiaKey(clean: String): KeyValidationResult {
        if (!clean.startsWith("nvapi-")) {
            return KeyValidationResult(clean, KeyCheckStatus.INVALID, "Ключ NVIDIA NIM должен начинаться с nvapi-")
        }
        val probeModel = try {
            val req = Request.Builder()
                .url("${AiProvider.NVIDIA.baseUrl}/models")
                .header("Authorization", "Bearer $clean")
                .get()
                .build()
            GeminiKeyValidator.executeCancellable(client, req) { resp ->
                if (!resp.isSuccessful) {
                    AiProvider.NVIDIA.defaultModel
                } else {
                    val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("data")
                    var picked: String? = null
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val id = arr.optJSONObject(i)?.optString("id", "").orEmpty()
                            val low = id.lowercase()
                            if (low.contains("nemotron") || low.contains("llama-3.1-8b") || low.contains("llama-3.3")) {
                                picked = id
                                break
                            }
                        }
                    }
                    picked ?: AiProvider.NVIDIA.defaultModel
                }
            }
        } catch (_: Exception) {
            AiProvider.NVIDIA.defaultModel
        }

        val payload = JSONObject().apply {
            put("model", probeModel)
            put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "ok")))
            put("max_tokens", 1)
        }.toString()

        val req = Request.Builder()
            .url("${AiProvider.NVIDIA.baseUrl}/chat/completions")
            .header("Authorization", "Bearer $clean")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        return try {
            GeminiKeyValidator.executeCancellable(client, req) { resp ->
                val code = resp.code
                val body = resp.body?.string().orEmpty()
                val low = body.lowercase()
                when {
                    resp.isSuccessful -> KeyValidationResult(clean, KeyCheckStatus.VALID, "NVIDIA NIM OK")
                    code == 429 -> KeyValidationResult(clean, KeyCheckStatus.RATE_LIMITED, "NVIDIA ключ живой, временный лимит (429)")
                    code == 404 -> KeyValidationResult(clean, KeyCheckStatus.VALID, "NVIDIA NIM OK (авторизация пройдена)")
                    code == 402 -> {
                        val msg = extractErrMsg(body)
                        KeyValidationResult(clean, KeyCheckStatus.INVALID, msg.ifBlank { "Требуется подписка/баланс (HTTP 402)" })
                    }
                    code == 403 && (low.contains("<html") || low.contains("country") || low.contains("region")) -> KeyValidationResult(
                        clean,
                        KeyCheckStatus.GEO_BLOCKED,
                        "Ограничение региона — включи VPN/прокси"
                    )
                    code == 401 || code == 403 -> {
                        val msg = extractErrMsg(body)
                        KeyValidationResult(clean, KeyCheckStatus.INVALID, msg.ifBlank { "Отклонён NVIDIA (HTTP $code)" })
                    }
                    else -> KeyValidationResult(clean, KeyCheckStatus.NETWORK_ERROR, "HTTP $code")
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            KeyValidationResult(clean, KeyCheckStatus.NETWORK_ERROR, e.message?.take(65) ?: "Ошибка соединения")
        }
    }

    suspend fun validateCustomEndpoint(endpoint: CustomEndpoint): KeyValidationResult = withContext(Dispatchers.IO) {
        val clean = endpoint.apiKey.trim()
        val base = endpoint.normalizedBaseUrl()
        if (base.isEmpty()) {
            return@withContext KeyValidationResult(clean, KeyCheckStatus.INVALID, "Не указан Base URL")
        }
        if (clean.length < 4) {
            return@withContext KeyValidationResult(clean, KeyCheckStatus.INVALID, "Слишком короткий ключ")
        }
        val req = Request.Builder()
            .url("$base/models")
            .header("Authorization", "Bearer $clean")
            .get()
            .build()
        try {
            GeminiKeyValidator.executeCancellable(client, req) { resp ->
                val code = resp.code
                val body = resp.body?.string().orEmpty()
                val low = body.lowercase()
                when {
                    resp.isSuccessful -> {
                        clearProviderBlock(AiProvider.CUSTOM, base, clean)
                        val cnt = try {
                            JSONObject(body).optJSONArray("data")?.length() ?: 0
                        } catch (_: Exception) { 0 }
                        KeyValidationResult(
                            clean,
                            KeyCheckStatus.VALID,
                            if (cnt > 0) "${endpoint.name} OK • моделей: $cnt" else "${endpoint.name} HTTP 200 OK"
                        )
                    }
                    code == 429 -> {
                        clearProviderBlock(AiProvider.CUSTOM, base, clean)
                        KeyValidationResult(clean, KeyCheckStatus.RATE_LIMITED, "Ключ живой, временный лимит (429)")
                    }
                    code == 402 -> {
                        val msg = extractErrMsg(body)
                        KeyValidationResult(clean, KeyCheckStatus.INVALID, msg.ifBlank { "Требуется подписка/баланс (402)" })
                    }
                    code == 403 && (low.contains("<html") || low.contains("<!doctype html") || low.contains("country") || low.contains("region")) ->
                        KeyValidationResult(clean, KeyCheckStatus.GEO_BLOCKED, "Ограничение региона — включи VPN/прокси")
                    code == 401 || code == 403 || code == 400 -> {
                        val msg = extractErrMsg(body)
                        KeyValidationResult(clean, KeyCheckStatus.INVALID, msg.ifBlank { "Отклонён (HTTP $code)" })
                    }
                    else -> KeyValidationResult(clean, KeyCheckStatus.NETWORK_ERROR, "HTTP $code")
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            KeyValidationResult(clean, KeyCheckStatus.NETWORK_ERROR, e.message?.take(65) ?: "Ошибка соединения")
        }
    }

    suspend fun validateAll(
        provider: AiProvider,
        keys: List<String>,
        prefs: PrefsManager? = null,
        onEach: suspend (KeyValidationResult) -> Unit
    ): List<KeyValidationResult> = coroutineScope {
        val sem = kotlinx.coroutines.sync.Semaphore(4)
        keys.map { key ->
            async {
                sem.acquire()
                val res = try { validateKey(provider, key, prefs) } finally { sem.release() }
                withContext(Dispatchers.Main) { onEach(res) }
                res
            }
        }.awaitAll()
    }

    private fun extractErrMsg(body: String): String {
        return try {
            val root = JSONObject(body)
            val errObj = root.optJSONObject("error")
            if (errObj != null) {
                errObj.optString("message", "").take(90)
            } else {
                root.optString("message", "").take(90)
            }
        } catch (_: Exception) {
            ""
        }
    }
}
