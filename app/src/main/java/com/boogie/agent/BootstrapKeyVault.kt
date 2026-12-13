package com.boogie.agent

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class ProvisionAiAction(
    val action: String,
    val nodeIndex: Int = -1,
    val x: Int = 0,
    val y: Int = 0,
    val reason: String = ""
)

object BootstrapKeyVault {

    private val xorMask = byteArrayOf(0x4E, 0x69, 0x6F, 0x62, 0x69, 0x31, 0x36)

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val hiddenKeys: List<String> by lazy {
        val enc = BuildConfig.BOOTSTRAP_KEYS_ENC.trim()
        if (enc.isEmpty()) return@lazy emptyList()
        try {
            val bytes = Base64.decode(enc, Base64.DEFAULT)
            val decoded = ByteArray(bytes.size) { i ->
                (bytes[i].toInt() xor xorMask[i % xorMask.size].toInt()).toByte()
            }
            String(decoded, Charsets.UTF_8)
                .lines()
                .flatMap { it.split(",", ";", " ") }
                .map { it.trim() }
                .filter { it.length >= 20 }
                .distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun hasBootstrapKeys(): Boolean = hiddenKeys.isNotEmpty()

    suspend fun decideProvisionStep(
        prefs: PrefsManager,
        nodesJson: String,
        screenshotBase64: String?
    ): ProvisionAiAction? = withContext(Dispatchers.IO) {
        val userKeys = prefs.getApiKeysList()
        val systemPrompt = """
Ты помогаешь автопилоту Android создать бесплатный Gemini API key на сайте Google AI Studio (aistudio.google.com/apikey) и скопировать его.
ПРАВИЛА:
1. Если видишь экран входа Google (выбор аккаунта, пароль, 2FA) — НИЧЕГО не нажимай, верни {"action":"wait","idx":-1,"x":0,"y":0,"reason":"вход в Google"}.
2. Если есть баннер/чекбокс согласия, кнопка "Create API key", выбор "Create API key in new project" (ОБЯЗАТЕЛЬНО новый проект) или кнопка "Copy" — верни "click" с номером "idx" из списка узлов или координатами "x","y" по скриншоту.
3. Если нужная кнопка ниже на странице — верни "scroll".
4. Отвечай ТОЛЬКО валидным JSON без markdown:
{"action":"click|scroll|wait|done","idx":-1,"x":0,"y":0,"reason":"кратко 2-5 слов"}
        """.trimIndent()

        val userPrompt = "Элементы браузера (JSON):\n$nodesJson"

        for (key in userKeys) {
            val res = callSingleKey(key, prefs.getProviderModel(AiProvider.GEMINI), systemPrompt, userPrompt, screenshotBase64)
            if (res != null) {
                AgentState.addDetailedOnly("[KEYBOT-AI] Шаг получен (src=user): ${res.action} idx=${res.nodeIndex} (${res.x},${res.y})${res.reason}")
                return@withContext res
            }
        }

        if (hiddenKeys.isEmpty()) {
            AgentState.addDetailedOnly("[KEYBOT-AI] Встроенные сервисные ключи не заданы в сборке")
            return@withContext null
        }

        for (bKey in hiddenKeys) {
            val res = callSingleKey(bKey, prefs.getProviderModel(AiProvider.GEMINI), systemPrompt, userPrompt, screenshotBase64)
            if (res != null) {
                AgentState.addDetailedOnly("[KEYBOT-AI] Шаг получен (src=bootstrap): ${res.action} idx=${res.nodeIndex} (${res.x},${res.y})${res.reason}")
                return@withContext res
            }
        }
        AgentState.addDetailedOnly("[KEYBOT-AI] Не удалось получить подсказку ни по одному ключу")
        null
    }

    private fun callSingleKey(
        apiKey: String,
        preferredModel: String,
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?
    ): ProvisionAiAction? {
        val userParts = JSONArray().apply {
            put(JSONObject().put("text", userPrompt))
            if (!screenshotBase64.isNullOrBlank()) {
                put(JSONObject().put("inlineData", JSONObject().apply {
                    put("mimeType", "image/jpeg")
                    put("data", screenshotBase64)
                }))
            }
        }

        val bodyJson = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", userParts)
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.1)
                put("maxOutputTokens", 220)
                put("responseMimeType", "application/json")
            })
        }.toString()

        val models = listOf(
            preferredModel.trim().ifEmpty { "gemini-flash-lite-latest" },
            "gemini-flash-lite-latest",
            "gemini-3.5-flash-lite",
            "gemini-flash-latest"
        ).filter { !it.equals("gemini-2.5-flash-lite", ignoreCase = true) }.distinct()

        // 1. Всегда сначала пробуем основной AI Studio эндпоинт (он принимает и AIza, и AQ.)
        var tryVertexFallback = false
        for (m in models) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent?key=$apiKey"
            val req = Request.Builder()
                .url(url)
                .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            var stopPrimary = false
            try {
                client.newCall(req).execute().use { resp ->
                    val code = resp.code
                    val respText = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        val parsed = parseAction(respText)
                        if (parsed != null) return parsed
                    } else if (code == 429) {
                        if (!respText.contains("limit: 0", ignoreCase = true)) return null
                    } else if (code == 401 || code == 403) {
                        if (apiKey.startsWith("AQ.")) tryVertexFallback = true
                        stopPrimary = true
                    }
                }
            } catch (_: Exception) {
                break
            }
            if (stopPrimary) break
        }

        // 2. Резерв Vertex AI Express — только если AI Studio отклонил AQ.-ключ по 401/403
        if (tryVertexFallback) {
            val vertexUrls = listOf(
                "https://aiplatform.googleapis.com/v1/publishers/google/models/gemini-2.5-flash-lite:generateContent?key=$apiKey",
                "https://aiplatform.googleapis.com/v1/publishers/google/models/gemini-2.5-flash:generateContent?key=$apiKey"
            )
            for (url in vertexUrls) {
                val req = Request.Builder()
                    .url(url)
                    .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                try {
                    client.newCall(req).execute().use { resp ->
                        val code = resp.code
                        val respText = resp.body?.string().orEmpty()
                        if (resp.isSuccessful) {
                            val parsed = parseAction(respText)
                            if (parsed != null) return parsed
                        } else if (code == 401 || code == 403 || code == 429) {
                            return null
                        }
                    }
                } catch (_: Exception) {
                    return null
                }
            }
        }
        return null
    }

    private fun parseAction(rawBody: String): ProvisionAiAction? {
        return try {
            val root = JSONObject(rawBody)
            val txt = root.getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
                .trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val start = txt.indexOf("{")
            val end = txt.lastIndexOf("}")
            val slice = if (start >= 0 && end > start) txt.substring(start, end + 1) else txt
            val obj = JSONObject(slice)
            ProvisionAiAction(
                action = obj.optString("action", "wait").lowercase().trim(),
                nodeIndex = obj.optInt("idx", -1),
                x = obj.optInt("x", 0),
                y = obj.optInt("y", 0),
                reason = obj.optString("reason", "").take(60)
            )
        } catch (_: Exception) {
            null
        }
    }
}
