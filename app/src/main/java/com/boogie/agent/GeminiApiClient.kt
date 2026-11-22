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
import java.util.concurrent.TimeUnit

class GeminiApiClient(private val prefs: PrefsManager) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun decideNextStep(
        goal: String,
        uiDumpJson: String,
        historySummary: String,
        incomingReply: String? = null
    ): Result<AgentAction> = withContext(Dispatchers.IO) {
        val keys = prefs.getApiKeysList()
        if (keys.isEmpty()) {
            return@withContext Result.failure(Exception("Не добавлен ни один API-ключ Gemini!"))
        }

        val systemPrompt = """
Ты - автономный UI-агент на смартфоне Android (iQOO Z10 5G, OriginOS 6). Твоя задача - выполнять поручения пользователя максимально быстро и точно.
Контекст о пользователе: ${prefs.userMemory}

ПРАВИЛА РАБОТЫ:
1. Анализируй элементы экрана (text, desc, checked, click, input, x, y).
2. Возвращай ТОЛЬКО валидный JSON без Markdown-обёрток.
3. ВСЕГДА используй быстрые системные интенты (set_alarm, set_timer, web_search, dial) вместо ручных кликов по меню:
   - "set_alarm": МГНОВЕННО поставить и включить будильник (укажи "hour": 0..23, "minute": 0..59, "text": "подпись"). НЕ открывай Часы вручную!
   - "set_timer": МГНОВЕННО запустить таймер (укажи "seconds": число секунд, "text": "подпись").
   - "web_search": МГНОВЕННО открыть поиск в Google или URL (укажи "text": "запрос или https://..."). НЕ открывай Chrome вручную для поиска!
   - "dial": открыть набор номера (укажи "text": "+7...").
   - "open_app": открыть приложение по названию или пакету (укажи "packageName": "ExteraGram", "ВКонтакте", "Telegram", "Настройки" или com.exteragram.messenger).
   - "click": нажать по координатам x, y.
   - "type": ввести текст "text" в поле по координатам x, y. В мессенджерах ТОЛЬКО набирает текст, НЕ отправляя его! После "type" в чате обязательно сделай "click" по кнопке отправки и убедись на следующем экране, что сообщение ушло.
   - "swipe": свайп от (x, y) к (x2, y2).
   - "back" / "home": системные кнопки.
   - "wait_reply": ждать ответа в фоне (укажи "contactName" и "targetApp").
   - "done": задача выполнена (напиши итог в "report").

Формат ответа (строго JSON):
{
  "thought": "3-5 слов о шаге",
  "action": "set_alarm|set_timer|web_search|dial|open_app|click|type|swipe|back|home|wait_reply|done",
  "packageName": "",
  "hour": -1,
  "minute": -1,
  "seconds": 0,
  "x": 0,
  "y": 0,
  "x2": 0,
  "y2": 0,
  "text": "",
  "contactName": "",
  "targetApp": "",
  "report": ""
}
        """.trimIndent()

        val userMessage = buildString {
            appendLine("ГЛАВНАЯ ЦЕЛЬ: $goal")
            if (!incomingReply.isNullOrBlank()) {
                appendLine("ТОЛЬКО ЧТО ПРИШЁЛ ОТВЕТ ОТ СОБЕСЕДНИКА: $incomingReply")
            }
            appendLine("ИСТОРИЯ ПРОШЛЫХ ШАГОВ:\n$historySummary")
            appendLine("ТЕКУЩИЕ ЭЛЕМЕНТЫ НА ЭКРАНЕ:\n$uiDumpJson")
        }

        var lastError: Exception = Exception("Неизвестная ошибка API")
        val modelsToTry = listOf(prefs.modelName, "gemini-3.5-flash-lite").distinct()

        for (model in modelsToTry) {
            for (attempt in keys.indices) {
                val apiKey = prefs.getNextApiKey() ?: break
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"

                val requestJson = JSONObject().apply {
                    put("systemInstruction", JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                    })
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", userMessage)))
                    }))
                    put("generationConfig", JSONObject().apply {
                        put("temperature", 0.1)
                        put("maxOutputTokens", 240)
                        if (!model.contains("lite")) {
                            put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                        }
                        put("responseMimeType", "application/json")
                    })
                }

                var shouldDelay = false
                try {
                    val request = Request.Builder()
                        .url(url)
                        .post(requestJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()

                    client.newCall(request).execute().use { response ->
                        val bodyStr = response.body?.string() ?: ""
                        if (response.code == 429 || response.code == 503 || response.code == 500) {
                            lastError = Exception("HTTP ${response.code} ($model, ключ #${attempt + 1})")
                            shouldDelay = true
                            return@use
                        }
                        if (!response.isSuccessful) {
                            if (response.code != 404) {
                                lastError = Exception("HTTP ${response.code}:$bodyStr")
                            }
                            return@use
                        }

                        val root = JSONObject(bodyStr)
                        val textResponse = root.getJSONArray("candidates")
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

                        val parsed = JSONObject(textResponse)
                        val action = AgentAction(
                            action = parsed.optString("action", "done"),
                            packageName = parsed.optString("packageName", ""),
                            hour = parsed.optInt("hour", -1),
                            minute = parsed.optInt("minute", -1),
                            seconds = parsed.optInt("seconds", 0),
                            x = parsed.optInt("x", 0),
                            y = parsed.optInt("y", 0),
                            x2 = parsed.optInt("x2", 0),
                            y2 = parsed.optInt("y2", 0),
                            text = parsed.optString("text", ""),
                            contactName = parsed.optString("contactName", ""),
                            targetApp = parsed.optString("targetApp", ""),
                            thought = parsed.optString("thought", ""),
                            report = parsed.optString("report", "")
                        )
                        return@withContext Result.success(action)
                    }
                } catch (e: Exception) {
                    lastError = e
                }
                if (shouldDelay) {
                    delay(1200)
                }
            }
        }
        Result.failure(lastError)
    }
}
