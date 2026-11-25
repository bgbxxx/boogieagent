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
        incomingReply: String? = null,
        screenshotBase64: String? = null,
        screenWidth: Int = 1080,
        screenHeight: Int = 2400
    ): Result<List<AgentAction>> = withContext(Dispatchers.IO) {
        val keys = prefs.getApiKeysList()
        if (keys.isEmpty()) {
            return@withContext Result.failure(Exception("Не добавлен ни один API-ключ Gemini!"))
        }

        val systemPrompt = """
Ты - автономный UI-агент на смартфоне Android (iQOO Z10 5G, OriginOS 6, экран ${screenWidth}x${screenHeight}). Твоя задача - выполнять поручения пользователя максимально быстро и точно.
Контекст о пользователе: ${prefs.userMemory}

ПРОФИЛЬ СИСТЕМЫ И УСТАНОВЛЕННЫЕ ПРИЛОЖЕНИЯ:
${prefs.systemProfileSummary}

ПРАВИЛА РАБОТЫ:
1. Элементы экрана передаются в сжатом JSON: "i"=nodeId ("n1","n2"...), "t"=текст, "d"=описание, "c":1=кликабельно, "e":1=поле ввода, "k"=статус переключателя, "x","y"=центр. Для "click" и "type" ВСЕГДА указывай "nodeId" из поля "i" (например "n12") И координаты "x", "y"!
2. Если дерево элементов пустое и приложен скриншот экрана (Vision-режим), определяй координаты нужной кнопки по картинке в масштабе ${screenWidth}x${screenHeight} и передавай "x" и "y" (оставив "nodeId": "").
3. ПРОВЕРКА ЧАТА И ДИПЛИНКОВ: Если известен @username — открывай его напрямую через web_search с "text": "tg://resolve?domain=username" (без символа @). АБСОЛЮТНЫЙ ЗАПРЕТ: если в истории уже есть "Открыл диалог по ссылке: tg://resolve?domain=...", ты УЖЕ внутри нужного чата (даже если в шапке написано совсем другое имя/никнейм, например "лён броуу")! КАТЕГОРИЧЕСКИ ЗАПРЕЩЕНО нажимать "back" или выходить в поиск — сразу вводи сообщение через "type"! Если же ты открыл мессенджер без диплинка и в шапке открыт чужой чат или "Избранное", сначала нажми "back". После ввода имени в поиск кликай по строке найденного чата ниже в списке (без "e": 1).
4. ПРАВИЛО ОЖИДАНИЯ ОТВЕТА (wait_reply): Если пользователь просит написать сообщение и дождаться ответа собеседника ("жди ответа", "как ответит", "когда ответит"), НИКОГДА не считай старые сообщения, уже видимые на экране чата, новым ответом! Сначала отправь первое сообщение ("type"), затем ОБЯЗАТЕЛЬНО вызови действие {"action": "wait_reply", "contactName": "...", "targetApp": "..."}. Переходи ко второй части задачи ТОЛЬКО после того, как в промпте появится реальный перехваченный пуш (incomingReply)!
5. Возвращай ТОЛЬКО валидный JSON строго по схеме без Markdown-обёрток.
4. ПАКЕТНОЕ ВЫПОЛНЕНИЕ (steps): Ты можешь вернуть от 1 до 4 последовательных действий в массиве "steps", если все нужные элементы УЖЕ есть на экране (например, несколько кнопок подряд). ВАЖНО: действие "type" ВСЕГДА ставь ПОСЛЕДНИМ в массиве "steps" (не объединяй "type" и клик по кнопке отправки в один пакет!), потому что во многих приложениях (Gemini, Telegram, ВК) кнопка отправки появляется или меняет координаты только ПОСЛЕ ввода текста!
5. НИКОГДА не нажимай одну и ту же кнопку (например "=" в калькуляторе или кнопку отправки) повторно, если уже нажал её!
6. ВСЕГДА используй быстрые системные интенты (set_alarm, set_timer, web_search, dial) вместо ручных кликов по меню:
   - "set_alarm": МГНОВЕННО поставить и включить будильник ("hour": 0..23, "minute": 0..59, "text": "подпись"). НЕ открывай Часы вручную!
   - "set_timer": МГНОВЕННО запустить таймер ("seconds": число секунд, "text": "подпись").
   - "web_search": МГНОВЕННО открыть поиск в Google, URL или диплинк в чат ("text": "запрос", "https://..." или "tg://resolve?domain=username").
   - "dial": открыть набор номера ("text": "+7...").
   - "open_app": открыть приложение по названию или пакету ("packageName": "ExteraGram", "ВКонтакте", "Telegram" и т.д.).
   - "click": нажать по элементу ("nodeId": "n...", "x": 0, "y": 0).
   - "type": ввести текст "text" в поле ("nodeId": "n...", "x": 0, "y": 0, "text": "..."). В мессенджерах ТОЛЬКО набирает текст, НЕ отправляя его! После "type" в чате сделай "click" по кнопке отправки и убедись на следующем экране, что сообщение ушло.
   - "swipe": свайп от (x, y) к (x2, y2).
   - "back" / "home": системные кнопки.
   - "wait_reply": ждать ответа в фоне ("contactName" и "targetApp").
   - "done": задача выполнена (итог в "report").

Формат ответа (строго JSON):
{
  "thought": "3-6 слов о пакете шагов",
  "memory_update": "необязательно: '+ новый постоянный факт о пользователе/контакте' или '- устаревший факт', иначе пустая строка",
  "steps": [
    {
      "action": "set_alarm|set_timer|web_search|dial|open_app|click|type|swipe|back|home|wait_reply|done",
      "nodeId": "",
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
  ]
}
        """.trimIndent()

        val userMessage = buildString {
            appendLine("ГЛАВНАЯ ЦЕЛЬ: $goal")
            if (!incomingReply.isNullOrBlank()) {
                appendLine("ТОЛЬКО ЧТО ПРИШЁЛ ОТВЕТ ОТ СОБЕСЕДНИКА: $incomingReply")
            }
            appendLine("ИСТОРИЯ ПРОШЛЫХ ШАГОВ:\n$historySummary")
            if (screenshotBase64 != null) {
                appendLine("ГИБРИДНЫЙ РЕЖИМ VISION + UI: На экране есть кастомные Canvas-строки без текста (помечены 'list_row'). Посмотри на прикреплённый скриншот (${screenWidth}x${screenHeight}), найди нужный чат/кнопку визуально и нажми по соответствующему 'list_row' (nodeId + точные x, y)!")
            }
            appendLine("ТЕКУЩИЕ ЭЛЕМЕНТЫ НА ЭКРАНЕ:\n$uiDumpJson")
        }

        var lastError: Exception = Exception("Неизвестная ошибка API")
        val modelsToTry = listOf(prefs.modelName, "gemini-2.5-flash", "gemini-3.5-flash-lite").distinct()

        for (model in modelsToTry) {
            for (attempt in keys.indices) {
                val apiKey = prefs.getNextApiKey() ?: break
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"

                val userParts = JSONArray().apply {
                    put(JSONObject().put("text", userMessage))
                    if (screenshotBase64 != null) {
                        put(JSONObject().put("inlineData", JSONObject().apply {
                            put("mimeType", "image/jpeg")
                            put("data", screenshotBase64)
                        }))
                    }
                }

                val requestJson = JSONObject().apply {
                    put("systemInstruction", JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                    })
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", userParts)
                    }))
                    put("generationConfig", JSONObject().apply {
                        put("temperature", 0.1)
                        put("maxOutputTokens", 480)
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
                        val batchThought = parsed.optString("thought", "")
                        val memOp = parsed.optString("memory_update", "").trim()
                        if (memOp.isNotEmpty()) {
                            val applied = prefs.applyMemoryUpdate(memOp)
                            if (applied.isNotEmpty()) {
                                AgentState.addLog("Память: $applied")
                            }
                        }
                        val stepsArr = parsed.optJSONArray("steps")
                        val actionsList = mutableListOf<AgentAction>()

                        if (stepsArr != null && stepsArr.length() > 0) {
                            for (i in 0 until stepsArr.length()) {
                                val item = stepsArr.getJSONObject(i)
                                actionsList.add(
                                    AgentAction(
                                        action = item.optString("action", "done"),
                                        nodeId = item.optString("nodeId", ""),
                                        packageName = item.optString("packageName", ""),
                                        hour = item.optInt("hour", -1),
                                        minute = item.optInt("minute", -1),
                                        seconds = item.optInt("seconds", 0),
                                        x = item.optInt("x", 0),
                                        y = item.optInt("y", 0),
                                        x2 = item.optInt("x2", 0),
                                        y2 = item.optInt("y2", 0),
                                        text = item.optString("text", ""),
                                        contactName = item.optString("contactName", ""),
                                        targetApp = item.optString("targetApp", ""),
                                        thought = if (i == 0) batchThought else item.optString("thought", ""),
                                        report = item.optString("report", "")
                                    )
                                )
                            }
                        } else {
                            actionsList.add(
                                AgentAction(
                                    action = parsed.optString("action", "done"),
                                    nodeId = parsed.optString("nodeId", ""),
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
                                    thought = batchThought,
                                    report = parsed.optString("report", "")
                                )
                            )
                        }
                        return@withContext Result.success(actionsList)
                    }
                } catch (e: Exception) {
                    lastError = e
                }
                if (shouldDelay) {
                    delay(400)
                }
            }
        }
        Result.failure(lastError)
    }
}
