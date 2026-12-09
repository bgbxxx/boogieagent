package com.boogie.agent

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

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .build()

    suspend fun validateKey(
        provider: AiProvider,
        apiKey: String,
        prefs: PrefsManager? = null
    ): KeyValidationResult = withContext(Dispatchers.IO) {
        if (provider == AiProvider.GEMINI) {
            return@withContext GeminiKeyValidator.validateKey(apiKey)
        }
        val clean = apiKey.trim()
        if (clean.length < 16) {
            return@withContext KeyValidationResult(clean, KeyCheckStatus.INVALID, "Слишком короткий ключ")
        }
        if (provider == AiProvider.NVIDIA) {
            return@withContext validateNvidiaKey(clean)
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
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val code = resp.code
                val body = resp.body?.string().orEmpty()
                val low = body.lowercase()
                when {
                    resp.isSuccessful -> {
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
                    code == 429 -> KeyValidationResult(
                        clean,
                        KeyCheckStatus.RATE_LIMITED,
                        "Ключ живой, но достигнут лимит (429)"
                    )
                    code == 403 && (low.contains("<html") || low.contains("unsupported_country") || low.contains("region") || low.contains("country")) -> KeyValidationResult(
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
            KeyValidationResult(
                clean,
                KeyCheckStatus.NETWORK_ERROR,
                e.message?.take(65) ?: "Ошибка соединения"
            )
        }
    }

    private fun validateNvidiaKey(clean: String): KeyValidationResult {
        if (!clean.startsWith("nvapi-")) {
            return KeyValidationResult(clean, KeyCheckStatus.INVALID, "Ключ NVIDIA NIM должен начинаться с nvapi-")
        }
        val probeModel = try {
            val req = Request.Builder()
                .url("${AiProvider.NVIDIA.baseUrl}/models")
                .header("Authorization", "Bearer $clean")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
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
            client.newCall(req).execute().use { resp ->
                val code = resp.code
                val body = resp.body?.string().orEmpty()
                val low = body.lowercase()
                when {
                    resp.isSuccessful -> KeyValidationResult(clean, KeyCheckStatus.VALID, "NVIDIA NIM OK")
                    code == 429 -> KeyValidationResult(clean, KeyCheckStatus.RATE_LIMITED, "NVIDIA ключ живой, временный лимит (429)")
                    code == 404 -> KeyValidationResult(clean, KeyCheckStatus.VALID, "NVIDIA NIM OK (авторизация пройдена)")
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
            KeyValidationResult(clean, KeyCheckStatus.NETWORK_ERROR, e.message?.take(65) ?: "Ошибка соединения")
        }
    }

    suspend fun validateAll(
        provider: AiProvider,
        keys: List<String>,
        prefs: PrefsManager? = null,
        onEach: suspend (KeyValidationResult) -> Unit
    ): List<KeyValidationResult> = coroutineScope {
        keys.map { key ->
            async {
                val res = validateKey(provider, key, prefs)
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
