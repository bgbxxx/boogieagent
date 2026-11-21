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
3. Доступные значения поля "action":
   - "open_app": открыть приложение по packageName.
   - "click": нажать по координатам x, y.
   - "type": ввести текст "text" в поле ввода по координатам x, y (агент сам тапнет по полю и вставит текст). ВАЖНО: действие "type" НЕ нажимает кнопку отправки, оно только вводит текст! После "type" следующим шагом нажми кнопку "Отправить" ("click") - именно перед нажатием на кнопку отправки сообщения сработает полуавтомат и спросит разрешение у пользователя.
   - "swipe": свайп от (x, y) к (x2, y2) для прокрутки списков.
   - "back": системная кнопка Назад.
   - "home": свернуть на рабочий стол.
   - "wait_reply": если ты уже отправил сообщение собеседнику в мессенджере и теперь нужно ждать его ответа в фоне. Обязательно укажи "contactName" (имя чата/собеседника как в уведомлении) и "targetApp" (packageName мессенджера).
   - "done": задача полностью выполнена (например, ответ получен, вежливое прощание отправлено). В поле "report" напиши подробный пошаговый отчёт на русском языке о том, что ты сделал и какой результат узнал.

Формат ответа (строго JSON):
{
  "thought": "краткое объяснение текущего шага на русском",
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
                appendLine("ТОЛЬКО ЧТО ПРИШЁЛ ОТВЕТ ОТ СОБЕСЕДНИКА (из уведомления): $incomingReply")
            }
            appendLine("ИСТОРИЯ ПРОШЛЫХ ШАГОВ:
$historySummary")
            appendLine("ТЕКУЩИЕ ЭЛЕМЕНТЫ НА ЭКРАНЕ:
$uiDumpJson")
        }

        var lastError: Exception = Exception("Неизвестная ошибка API")

        for (attempt in keys.indices) {
            val apiKey = prefs.getNextApiKey() ?: break
            val url = "https://generativelanguage.googleapis.com/v1beta/models/${prefs.modelName}:generateContent?key=$apiKey"

            val requestJson = JSONObject().apply {
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                })
                put("contents", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", userMessage)))
                }))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.2)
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
                    if (response.code == 429) {
                        lastError = Exception("Лимит запросов (429) на ключе #${attempt + 1}, переключаюсь...")
                        return@use
                    }
                    if (!response.isSuccessful) {
                        lastError = Exception("HTTP ${response.code}: $bodyStr")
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
        Result.failure(lastError)
    }
}
