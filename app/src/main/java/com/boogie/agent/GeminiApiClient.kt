package com.boogie.agent

import kotlinx.coroutines.Dispatchers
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
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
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
Ты - автономный UI-агент на смартфоне Android (iQOO Z10 5G, OriginOS 6). Твоя задача - выполнять поручения пользователя в любых приложениях, управляя экраном.
Контекст о пользователе: ${prefs.userMemory}

Доступные пакеты приложений для open_app:
- ВКонтакте: com.vkontakte.android
- Telegram: org.telegram.messenger
- ExteraGram: com.exteragram.messenger
- Часы / Будильник: com.android.deskclock
- Chrome (браузер): com.android.chrome
- Яндекс Браузер: com.yandex.browser

ПРАВИЛА РАБОТЫ:
1. Анализируй текущее состояние экрана (список UI-элементов с текстом, описанием и координатами центра x, y).
2. Возвращай ТОЛЬКО валидный JSON строго по схеме без Markdown-обёрток.
3. Доступные значения поля "action":
   - "open_app": открыть приложение по packageName.
   - "click": нажать по координатам x, y.
   - "type": ввести текст "text" в поле ввода по координатам x, y. ВАЖНО: в браузере/поиске действие "type" сразу нажимает Enter и запускает поиск (не нужно нажимать на подсказки выпадающего списка!), а в мессенджерах ТОЛЬКО набирает текст в поле, НЕ отправляя сообщение!
   - После действия "type" ты ОБЯЗАН следующим шагом выполнить "click" по кнопке отправки (стрелочка / самолётик справа от поля ввода). НИКОГДА не вызывай "done" сразу после "type" или "click" по отправке! Сначала убедись на следующем экране, что поле ввода опустело и сообщение появилось в чате.
   - "swipe": свайп от (x, y) к (x2, y2).
   - "back": системная кнопка Назад.
   - "home": свернуть на рабочий стол.
   - "wait_reply": ждать ответа в фоне. Укажи "contactName" и "targetApp".
   - "done": задача выполнена. В "report" напиши подробный отчёт.

Формат ответа (строго JSON):
{
  "thought": "3-5 слов о шаге",
  "action": "open_app|click|type|swipe|back|home|wait_reply|done",
  "packageName": "",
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
                    put("maxOutputTokens", 220); if (!model.contains("lite")) put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                    put("responseMimeType", "application/json")
                })
            }

            try {
                val request = Request.Builder()
                    .url(url)
                    .post(requestJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()

                client.newCall(request).execute().use { response ->
                    val bodyStr = response.body?.string() ?: ""
                    if (response.code == 429 || response.code == 503 || response.code == 500) {
                        Thread.sleep(1500)
                        lastError = Exception("Лимит запросов (429) на ключе #${attempt + 1}")
                        return@use
                    }
                    if (!response.isSuccessful) {
                        lastError = Exception("HTTP ${response.code}:$bodyStr")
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
            }
        }
        Result.failure(lastError)
    }
}
