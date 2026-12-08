package com.boogie.agent

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object ModelScanner {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    private val excludedTokens = listOf(
        "embedding", "aqa", "tts", "audio", "imagen", "veo",
        "robotics", "computer-use", "deep-research", "vision-only", "learnlm",
        "transcribe", "nano-banana"
    )

    fun scanAsync(
        prefs: PrefsManager,
        onResult: (models: List<String>, error: String?) -> Unit
    ) {
        Thread {
            val keys = prefs.getApiKeysList().filter { !GeminiKeyValidator.isVertexOnlyKey(it) }
            if (keys.isEmpty()) {
                onResult(emptyList(), "Нет ключей Google AI Studio для сканирования")
                return@Thread
            }
            var lastErr = "Не удалось получить список моделей"
            for (apiKey in keys.take(3)) {
                try {
                    val url = "https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey&pageSize=100"
                    val req = Request.Builder().url(url).get().build()
                    client.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful || body.isBlank()) {
                            lastErr = "HTTP ${resp.code}"
                            return@use
                        }
                        val arr = JSONObject(body).optJSONArray("models")
                        if (arr == null) {
                            lastErr = "Пустой ответ API"
                            return@use
                        }
                        val found = mutableListOf<String>()
                        for (i in 0 until arr.length()) {
                            val m = arr.optJSONObject(i) ?: continue
                            val methods = m.optJSONArray("supportedGenerationMethods")
                            var supportsGen = false
                            if (methods != null) {
                                for (j in 0 until methods.length()) {
                                    if (methods.optString(j) == "generateContent") {
                                        supportsGen = true
                                        break
                                    }
                                }
                            }
                            if (!supportsGen) continue
                            val name = m.optString("name", "").removePrefix("models/").trim()
                            val low = name.lowercase()
                            if (!low.startsWith("gemini-")) continue
                            if (excludedTokens.any { low.contains(it) }) continue
                            found.add(name)
                        }
                        val sorted = found.distinct().sortedWith(
                            compareByDescending<String> { scoreModel(it) }.thenBy { it }
                        )
                        if (sorted.isNotEmpty()) {
                            prefs.setScannedModelsList(sorted)
                            onResult(sorted, null)
                            return@Thread
                        } else {
                            lastErr = "Подходящие модели не найдены"
                        }
                    }
                } catch (e: Exception) {
                    lastErr = e.message ?: "Ошибка сети"
                }
            }
            onResult(emptyList(), lastErr)
        }.start()
    }

    private fun scoreModel(name: String): Int {
        val low = name.lowercase()
        var score = 0
        if (low == "gemini-flash-latest") score += 120
        if (low == "gemini-flash-lite-latest") score += 115
        if (low.contains("3.8")) score += 100
        else if (low.contains("3.7")) score += 95
        else if (low.contains("3.6")) score += 90
        else if (low.contains("3.5")) score += 85
        else if (low.contains("3.1") || low.contains("3.0") || low.contains("3-")) score += 80
        else if (low.contains("2.5")) score += 60
        else if (low.contains("2.0")) score += 40
        if (low.contains("flash")) score += 20
        if (low.contains("lite")) score += 10
        if (low.contains("pro")) score += 5
        if (low.contains("preview") || low.contains("exp")) score -= 15
        if (low.contains("image")) score -= 40
        return score
    }
}
