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
        .readTimeout(45, TimeUnit.SECONDS)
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

ПРАВИЛА РАБОТЫ:
1. Анализируй текущее состояние экрана (список UI-элементов с текстом, описанием и координатами центра x, y).
2. Возвращай ТОЛЬКО валидный JSON строго по схеме без Markdown-обёрток.
3. Доступные значения поля "action":\n   - "open_app": открыть приложение по packageName.\n   - "click": нажать по координатам x, y.\n   - "type": ввести текст "text" в поле ввода по координатам x, y (агент сам тапнет по полю и вставит текст). ВАЖНО: действие "type" НЕ нажимает кнопку отправки, оно только вводит текст! После "type" следующим шагом нажми кнопку "Отправить" ("click") - именно перед нажатием на кнопку отправки сообщения сработает полуавтомат и спросит разрешение у пользователя.\n   - "swipe": свайп от (x, y) к (x2, y2) для прокрутки списков.\n   - "back": системная кнопка Назад.\n   - "home": свернуть на рабочий стол.\n   - "wait_reply": если ты уже отправил сообщение собеседнику в мессенджере и теперь нужно ждать его ответа в фоне. Обязательно укажи "contactName" (имя чата/собеседника как в уведомлении) и "targetApp" (packageName мессенджера).\n   - "done": задача полностью выполнена (например, ответ получен, вежливое прощание отправлено). В поле "report" напиши подробный пошаговый отчёт на русском языке о том, что ты сделал и какой результат узнал.\n\nФормат ответа (строго JSON):\n{\n  "thought": "краткое объяснение текущего шага на русском",\n  "action": "open_app|click|type|swipe|back|home|wait_reply|done",\n  "packageName": "",
  "x": 0,\n  "y": 0,\n  "x2": 0,\n  "y2": 0,\n  "text": "",
  "contactName": "",
  "targetApp": "",
  "report": ""
}
        """.trimIndent()

        val userMessage = buildString {
            appendLine("ГЛАВНАЯ ЦЕЛЬ: $goal")\n            if (!incomingReply.isNullOrBlank()) {\n                appendLine("ТОЛЬКО ЧТО ПРИШЁЛ ОТВЕТ ОТ СОБЕСЕДНИКА (из уведомления): $incomingReply")\n            }\n            appendLine("ИСТОРИЯ ПРОШЛЫХ ШАГОВ:
$historySummary")\n            appendLine("ТЕКУЩИЕ ЭЛЕМЕНТЫ НА ЭКРАНЕ:
$uiDumpJson")\n        }\n\n        var lastError: Exception = Exception("Неизвестная ошибка API")\n\n        for (attempt in keys.indices) {\n            val apiKey = prefs.getNextApiKey() ?: break\n            val url = "https://generativelanguage.googleapis.com/v1beta/models/${prefs.modelName}:generateContent?key=$apiKey"\n\n            val requestJson = JSONObject().apply {\n                put("systemInstruction", JSONObject().apply {\n                    put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))\n                })\n                put("contents", JSONArray().put(JSONObject().apply {\n                    put("role", "user")\n                    put("parts", JSONArray().put(JSONObject().put("text", userMessage)))\n                }))\n                put("generationConfig", JSONObject().apply {\n                    put("temperature", 0.2)\n                    put("responseMimeType", "application/json")\n                })\n            }\n\n            try {\n                val request = Request.Builder()\n                    .url(url)\n                    .post(requestJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()

                client.newCall(request).execute().use { response ->
                    val bodyStr = response.body?.string() ?: ""
                    if (response.code == 429) {
                        lastError = Exception("Лимит запросов (429) на ключе #${attempt + 1}, переключаюсь...")\n                        return@use\n                    }\n                    if (!response.isSuccessful) {\n                        lastError = Exception("HTTP ${response.code}: $bodyStr")\n                        return@use\n                    }\n\n                    val root = JSONObject(bodyStr)\n                    val textResponse = root.getJSONArray("candidates")\n                        .getJSONObject(0)\n                        .getJSONObject("content")\n                        .getJSONArray("parts")\n                        .getJSONObject(0)\n                        .getString("text")\n                        .trim()\n                        .removePrefix("```json")\n                        .removePrefix("```")\n                        .removeSuffix("```")\n                        .trim()\n\n                    val parsed = JSONObject(textResponse)\n                    val action = AgentAction(\n                        action = parsed.optString("action", "done"),\n                        packageName = parsed.optString("packageName", ""),
                        x = parsed.optInt("x", 0),\n                        y = parsed.optInt("y", 0),\n                        x2 = parsed.optInt("x2", 0),\n                        y2 = parsed.optInt("y2", 0),\n                        text = parsed.optString("text", ""),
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
        Result.failure(lastError)
    }
}
