package com.boogie.agent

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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class DirectChatResult(
    val reply: String,
    val detailedLogs: String,
    val isError: Boolean = false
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

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .build()

    private fun ts(): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())

    suspend fun streamReply(
        prefs: PrefsManager,
        history: List<ChatMessage>,
        userPrompt: String,
        onDelta: (String) -> Unit
    ): DirectChatResult = withContext(Dispatchers.IO) {
        val logBuf = StringBuilder()
        liveLogSnapshot = "[${ts()}] [CHAT] старт запроса"
        fun log(msg: String) {
            logBuf.appendLine("[${ts()}] $msg")
            liveLogSnapshot = logBuf.toString()
        }

        val keys = prefs.getApiKeysList()
        if (keys.isEmpty()) {
            val err = "Не заданы API-ключи Gemini. Открой Настройки (или импортируй бэкап) и добавь хотя бы один ключ."
            log("[CHAT-ERR] Список API-ключей пуст")
            return@withContext DirectChatResult(err, logBuf.toString(), isError = true)
        }

        val nowStr = SimpleDateFormat("dd.MM.yyyy HH:mm (EEEE)", Locale("ru")).format(Date())
        val mem = prefs.userMemory.trim()
        val sysPrompt = buildString {
            appendLine("Ты — Niobi, персональный ИИ-ассистент на смартфоне Android. Сейчас включён режим прямого диалога (без управления экраном).")
            appendLine("Текущие дата и время: $nowStr.")
            if (mem.isNotEmpty()) {
                appendLine("Контекст и память о пользователе:")
                appendLine(mem)
            }
            append("Отвечай по делу, ясно и на языке пользователя (обычно по-русски). Не выводи служебный JSON действий.")
        }

        val contents = JSONArray()
        val recent = history.filter { it.body.isNotBlank() }.takeLast(16)
        for (m in recent) {
            val role = if (m.role == "user") "user" else "model"
            contents.put(JSONObject().apply {
                put("role", role)
                put("parts", JSONArray().put(JSONObject().put("text", m.body)))
            })
        }
        val lastIsSameUser = recent.lastOrNull()?.let { it.role == "user" && it.body.trim() == userPrompt.trim() } == true
        if (!lastIsSameUser) {
            contents.put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
            })
        }

        val payload = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))
            })
            put("contents", contents)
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
            })
        }.toString()

        val primaryModel = prefs.modelName.trim().ifEmpty { "gemini-flash-lite-latest" }
        val nowMs = System.currentTimeMillis()
        val allVertexKeys = keys.all { GeminiKeyValidator.isVertexOnlyKey(it) }
        val rawModels = listOf(
            primaryModel,
            "gemini-flash-latest",
            "gemini-3.8-flash",
            "gemini-3.7-flash",
            "gemini-3.6-flash",
            "gemini-3.5-flash-lite",
            "gemini-flash-lite-latest",
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash"
        ).filter { it.isNotEmpty() }.distinct()
        val healthyModels = rawModels.filter { (modelOverloadedUntilMs[it] ?: 0L) <= nowMs }
        val coolingModels = rawModels.filter { (modelOverloadedUntilMs[it] ?: 0L) > nowMs }
        val modelsToTry = healthyModels + coolingModels

        var lastError = "Неизвестная ошибка сети"

        for (model in modelsToTry) {
            var rateLimitErrors = 0
            var overloadErrors = 0
            var notFoundErrors = 0
            var modelNotFound = false
            var timedOut = false
            var gotReply: DirectChatResult? = null

            for (attempt in keys.indices) {
                val keyIdx = Math.floorMod(keyCursor.getAndIncrement(), keys.size)
                val apiKey = keys[keyIdx]
                val keySlot = "$model|$apiKey"
                if ((keyRateLimitedUntilMs[keySlot] ?: 0L) > System.currentTimeMillis()) {
                    lastError = "HTTP 429 ($model, ключ #${keyIdx + 1} на кулдауне)"
                    continue
                }

                val isVertex = GeminiKeyValidator.isVertexOnlyKey(apiKey)
                val effModel = if (isVertex) GeminiKeyValidator.mapModelForVertex(model) else model
                val url = GeminiKeyValidator.buildGenerateUrl(model, apiKey, stream = true)
                val tag = if (isVertex) " [vertex]" else ""
                log("[CHAT-API] -> $effModel$tag ; key=${keyIdx + 1}/${keys.size} ; history=${recent.size}")

                val req = Request.Builder()
                    .url(url)
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()

                var shouldDelay = false
                try {
                    val startMs = System.currentTimeMillis()
                    client.newCall(req).execute().use { resp ->
                        val code = resp.code
                        val body = resp.body
                        if (!resp.isSuccessful || body == null) {
                            val errBody = body?.string().orEmpty()
                            val errSnippet = errBody.take(260).replace("\n", " ")
                            log("[CHAT-API] <- HTTP $code (${System.currentTimeMillis() - startMs}ms) ; $effModel ; $errSnippet")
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

                        modelOverloadedUntilMs.remove(model)
                        if (model != primaryModel) {
                            log("[CHAT-FALLBACK] Ответ от $effModel (основная $primaryModel сохранена)")
                        }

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
                                val chunkText = extractTextFromChunk(dataStr)
                                if (chunkText.isNotEmpty()) {
                                    acc.append(chunkText)
                                    val snapshot = acc.toString()
                                    withContext(Dispatchers.Main) { onDelta(snapshot) }
                                }
                            } else if (!gotSse) {
                                rawFallback.append(line)
                            }
                        }

                        if (!gotSse && rawFallback.isNotEmpty()) {
                            val singleText = extractTextFromChunk(rawFallback.toString())
                            if (singleText.isNotEmpty()) {
                                acc.append(singleText)
                                val snapshot = acc.toString()
                                withContext(Dispatchers.Main) { onDelta(snapshot) }
                            }
                        }

                        val finalReply = acc.toString().trim()
                        if (finalReply.isNotEmpty()) {
                            log("[CHAT-API] <- HTTP 200 (${System.currentTimeMillis() - startMs}ms) ; $effModel ; chars=${finalReply.length}")
                            gotReply = DirectChatResult(finalReply, logBuf.toString(), isError = false)
                            return@use
                        } else {
                            lastError = "Пустой ответ от модели ($effModel)"
                            log("[CHAT-WARN] HTTP 200, но текст ответа пуст")
                        }
                    }
                } catch (e: Exception) {
                    lastError = e.message ?: "Ошибка соединения"
                    log("[CHAT-EXC] $effModel ; ${e.javaClass.simpleName}: $lastError")
                    if (e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException) {
                        overloadErrors++
                        timedOut = true
                    } else {
                        shouldDelay = true
                    }
                }

                gotReply?.let { return@withContext it }

                val overloadLimit = 1
                if (timedOut || overloadErrors >= overloadLimit) {
                    modelOverloadedUntilMs[model] = System.currentTimeMillis() + MODEL_503_COOLDOWN_MS
                    log("[CHAT-FALLBACK] Переключаю с $model (перегруз/таймаут)")
                    break
                }
                if (modelNotFound) {
                    log("[CHAT-FALLBACK] Модель $model недоступна (404), пробую следующую")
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
        }

        val failMsg = "Не удалось получить ответ от Gemini ($lastError)"
        return@withContext DirectChatResult(failMsg, logBuf.toString(), isError = true)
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
