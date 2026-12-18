package com.boogie.agent

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object ModelScanner {
    private val client = GeminiKeyValidator.sharedHttpClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(14, TimeUnit.SECONDS)
        .callTimeout(22, TimeUnit.SECONDS)
        .build()

    private val TINY_MODEL_REGEX = Regex("""(?:^|[-_/:])(?:0\.\d+b|[1-4](?:\.\d+)?b)(?:$|[-_/:])""")
    private val LARGE_MODEL_REGEX = Regex("""(?:^|[-_/:])(?:[2-9]\d|\d{3,})b(?:$|[-_/:])""")
    private val DATE_SUFFIX_REGEX = Regex("""-\d{4}-\d{2}-\d{2}$""")

    private fun sortModels(provider: AiProvider, found: List<String>): List<String> {
        return found.distinct()
            .map { it to scoreModel(provider, it) }
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
            .map { it.first }
    }

    private val scanExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "NiobiModelScanner").apply { isDaemon = true }
    }

    private val excludedCommon = listOf(
        "embedding", "embed", "aqa", "tts", "audio", "imagen", "veo",
        "robotics", "computer-use", "deep-research", "vision-only", "learnlm",
        "transcribe", "nano-banana", "whisper", "moderation", "dall-e",
        "sora", "realtime", "babbage", "davinci", "guard", "playai",
        "rerank", "reward", "shield", "ocr", "voxtral", "canary", "parakeet",
        "riva", "flux", "sdxl", "stable-diffusion", "cosmos", "trellis", "clip", "deplot"
    )

    private fun isTinyModel(low: String): Boolean {
        return TINY_MODEL_REGEX.containsMatchIn(low) ||
            low.contains("lfm-") ||
            low.contains("smollm") ||
            low.contains("tinyllama")
    }

    private fun isLargeModel(low: String): Boolean {
        return LARGE_MODEL_REGEX.containsMatchIn(low)
    }

    private fun isImageOnlyOpenAiModel(low: String): Boolean {
        return low.contains("gpt-image") ||
            low.contains("-image") ||
            low.contains("/image") ||
            low.endsWith("image") ||
            low.contains("midjourney") ||
            low.contains("ideogram") ||
            low.contains("recraft")
    }

    fun scanCustomEndpointAsync(
        prefs: PrefsManager,
        endpoint: CustomEndpoint,
        onResult: (models: List<String>, error: String?) -> Unit
    ) {
        scanExecutor.execute { scanCustomEndpointSync(prefs, endpoint, onResult) }
    }

    private fun scanCustomEndpointSync(
        prefs: PrefsManager,
        endpoint: CustomEndpoint,
        onResult: (models: List<String>, error: String?) -> Unit
    ) {
        run {
            val base = endpoint.normalizedBaseUrl()
            val apiKey = endpoint.apiKey.trim()
            if (base.isEmpty()) {
                onResult(emptyList(), "Укажи Base URL для «${endpoint.name}»")
                return@run
            }
            if (apiKey.length < 4) {
                onResult(emptyList(), "Нет ключа для «${endpoint.name}»")
                return@run
            }
            try {
                val req = Request.Builder()
                    .url("$base/models")
                    .header("Authorization", "Bearer $apiKey")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful || body.isBlank()) {
                        val err = if (resp.code == 403 && body.contains("<html", ignoreCase = true)) {
                            "Ограничение региона (HTTP 403 — проверь VPN)"
                        } else {
                            "HTTP ${resp.code}"
                        }
                        onResult(emptyList(), err)
                        return@use
                    }
                    val rootObj = JSONObject(body)
                    val arr = rootObj.optJSONArray("data") ?: rootObj.optJSONArray("models")
                    if (arr == null) {
                        onResult(emptyList(), "Пустой ответ API")
                        return@use
                    }
                    val found = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val id = arr.optJSONObject(i)?.optString("id", "")?.trim().orEmpty()
                        if (id.isEmpty()) continue
                        val low = id.lowercase()
                        if (excludedCommon.any { low.contains(it) }) continue
                        if (isImageOnlyOpenAiModel(low)) continue
                        found.add(id)
                    }
                    val sorted = sortModels(AiProvider.CUSTOM, found).take(60)
                    if (sorted.isNotEmpty()) {
                        val latest = prefs.getCustomEndpoints().firstOrNull { it.id == endpoint.id } ?: endpoint
                        prefs.upsertCustomEndpoint(latest.copy(scannedModels = sorted))
                        onResult(sorted, null)
                    } else {
                        onResult(emptyList(), "Подходящие модели не найдены")
                    }
                }
            } catch (e: Exception) {
                onResult(emptyList(), e.message ?: "Ошибка сети")
            }
        }
    }

    fun scanAsync(
        prefs: PrefsManager,
        provider: AiProvider = prefs.activeProvider,
        onResult: (models: List<String>, error: String?) -> Unit
    ) {
        scanExecutor.execute {
            when (provider.protocol) {
                ApiProtocol.GEMINI -> scanGemini(prefs, onResult)
                ApiProtocol.OPENAI -> {
                    if (provider == AiProvider.CUSTOM) {
                        val ep = prefs.getActiveCustomEndpoint()
                        if (ep != null) {
                            scanCustomEndpointSync(prefs, ep, onResult)
                        } else {
                            onResult(emptyList(), "Сначала добавь слот в «Свой API»")
                        }
                    } else {
                        scanOpenAiCompatible(prefs, provider, onResult)
                    }
                }
                ApiProtocol.ANTHROPIC -> scanAnthropic(prefs, provider, onResult)
            }
        }
    }

    private fun scanGemini(
        prefs: PrefsManager,
        onResult: (List<String>, String?) -> Unit
    ) {
        val keys = prefs.getProviderKeysList(AiProvider.GEMINI).filter { !GeminiKeyValidator.isVertexOnlyKey(it) }
        if (keys.isEmpty()) {
            onResult(emptyList(), "Нет ключей Google AI Studio для сканирования")
            return
        }
        var lastErr = "Не удалось получить список моделей"
        for (apiKey in keys.take(3)) {
            try {
                val url = "https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey&pageSize=100"
                val req = Request.Builder().url(url).get().build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful || body.isBlank()) {
                        lastErr = if (resp.code == 403 && body.contains("<html", ignoreCase = true)) {
                            "Геоблок Google (HTTP 403 — проверь VPN)"
                        } else {
                            "HTTP ${resp.code}"
                        }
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
                        if (excludedCommon.any { low.contains(it) }) continue
                        found.add(name)
                    }
                    val sorted = sortModels(AiProvider.GEMINI, found)
                    if (sorted.isNotEmpty()) {
                        prefs.setScannedModelsList(AiProvider.GEMINI, sorted)
                        onResult(sorted, null)
                        return
                    } else {
                        lastErr = "Подходящие модели не найдены"
                    }
                }
            } catch (e: Exception) {
                lastErr = e.message ?: "Ошибка сети"
            }
        }
        onResult(emptyList(), lastErr)
    }

    private fun scanOpenAiCompatible(
        prefs: PrefsManager,
        provider: AiProvider,
        onResult: (List<String>, String?) -> Unit
    ) {
        val keys = prefs.getProviderKeysList(provider)
        if (keys.isEmpty()) {
            onResult(emptyList(), "Нет ключей ${provider.shortName} для сканирования")
            return
        }
        val base = provider.effectiveBaseUrl(prefs)
        if (base.isEmpty()) {
            onResult(emptyList(), "Укажи Base URL для Своего API")
            return
        }
        var lastErr = "Не удалось получить список моделей"
        for (apiKey in keys.take(3)) {
            try {
                val req = Request.Builder()
                    .url("$base/models")
                    .header("Authorization", "Bearer $apiKey")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful || body.isBlank()) {
                        lastErr = if (resp.code == 403 && body.contains("<html", ignoreCase = true)) {
                            "Ограничение региона (HTTP 403 — проверь VPN)"
                        } else {
                            "HTTP ${resp.code}"
                        }
                        return@use
                    }
                    val rootObj = JSONObject(body)
                    val arr = rootObj.optJSONArray("data") ?: rootObj.optJSONArray("models")
                    if (arr == null) {
                        lastErr = "Пустой ответ API"
                        return@use
                    }
                    val found = mutableListOf<String>()
                    if (provider == AiProvider.OPENROUTER) {
                        found.add("openrouter/free")
                        found.add("openrouter/auto")
                    }
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        val id = m.optString("id", "").trim()
                        if (id.isEmpty()) continue
                        val low = id.lowercase()
                        if (excludedCommon.any { low.contains(it) }) continue
                        if (isImageOnlyOpenAiModel(low)) continue
                        if (provider == AiProvider.OPENAI) {
                            val okPrefix = low.startsWith("gpt-") || low.startsWith("o1") ||
                                low.startsWith("o3") || low.startsWith("o4") || low.startsWith("chatgpt-")
                            if (!okPrefix || low.contains("instruct") || low.contains("search-preview")) continue
                        }
                        if (provider == AiProvider.OPENROUTER) {
                            val pricing = m.optJSONObject("pricing")
                            val isZeroPrice = pricing != null &&
                                pricing.optString("prompt", "") == "0" &&
                                pricing.optString("completion", "") == "0"
                            val isFree = low.endsWith(":free") || isZeroPrice
                            val isTopVendor = low.startsWith("anthropic/claude") ||
                                low.startsWith("openai/gpt-") ||
                                low.startsWith("google/gemini") ||
                                low.startsWith("deepseek/")
                            if (!isFree && !isTopVendor) continue
                        }
                        if (provider == AiProvider.NVIDIA) {
                            if (low.contains("parse") || low.contains("translate") || low.contains("paligemma")) continue
                        }
                        found.add(id)
                    }
                    val sortedAll = sortModels(provider, found)
                    val sorted = if (provider == AiProvider.OPENROUTER || provider == AiProvider.NVIDIA || provider == AiProvider.CUSTOM) {
                        sortedAll.take(60)
                    } else {
                        sortedAll
                    }
                    if (sorted.isNotEmpty()) {
                        prefs.setScannedModelsList(provider, sorted)
                        onResult(sorted, null)
                        return
                    } else {
                        lastErr = "Подходящие модели не найдены"
                    }
                }
            } catch (e: Exception) {
                lastErr = e.message ?: "Ошибка сети"
            }
        }
        onResult(emptyList(), lastErr)
    }

    private fun scanAnthropic(
        prefs: PrefsManager,
        provider: AiProvider,
        onResult: (List<String>, String?) -> Unit
    ) {
        val keys = prefs.getProviderKeysList(provider)
        if (keys.isEmpty()) {
            onResult(emptyList(), "Нет ключей Claude для сканирования")
            return
        }
        var lastErr = "Не удалось получить список моделей"
        for (apiKey in keys.take(3)) {
            try {
                val req = Request.Builder()
                    .url("${provider.effectiveBaseUrl(prefs)}/models?limit=100")
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", "2023-06-01")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful || body.isBlank()) {
                        lastErr = "HTTP ${resp.code}"
                        return@use
                    }
                    val arr = JSONObject(body).optJSONArray("data")
                    if (arr == null) {
                        lastErr = "Пустой ответ API"
                        return@use
                    }
                    val found = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val id = arr.optJSONObject(i)?.optString("id", "")?.trim().orEmpty()
                        if (id.lowercase().startsWith("claude-")) {
                            found.add(id)
                        }
                    }
                    val sorted = sortModels(provider, found)
                    if (sorted.isNotEmpty()) {
                        prefs.setScannedModelsList(provider, sorted)
                        onResult(sorted, null)
                        return
                    } else {
                        lastErr = "Подходящие модели не найдены"
                    }
                }
            } catch (e: Exception) {
                lastErr = e.message ?: "Ошибка сети"
            }
        }
        onResult(emptyList(), lastErr)
    }

    private fun scoreModel(provider: AiProvider, name: String): Int {
        val low = name.lowercase()
        var score = 0
        when (provider) {
            AiProvider.GEMINI -> {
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
            }
            AiProvider.GROQ -> {
                if (low.contains("llama-4")) score += 100
                else if (low.contains("gpt-oss")) score += 95
                else if (low.contains("llama-3.3")) score += 90
                else if (low.contains("qwen3") || low.contains("qwen-3")) score += 85
                else if (low.contains("llama-3.1")) score += 70
                if (low.contains("70b") || low.contains("120b") || low.contains("scout") || low.contains("maverick")) score += 20
                if (low.contains("versatile") || low.contains("instant")) score += 10
            }
            AiProvider.MISTRAL -> {
                if (low == "mistral-small-latest") score += 120
                else if (low == "mistral-medium-latest") score += 115
                else if (low == "mistral-large-latest") score += 110
                else if (low == "ministral-8b-latest") score += 100
                else if (low == "ministral-14b-latest") score += 98
                else if (low == "codestral-latest") score += 90
                if (low.endsWith("-latest")) score += 30
                if (low.contains("mistral-large") || low.contains("mistral-medium") || low.contains("mistral-small")) score += 20
            }
            AiProvider.NVIDIA -> {
                if (low.contains("nemotron-3.5")) score += 130
                else if (low.contains("nemotron-3")) score += 115
                else if (low.contains("deepseek")) score += 110
                else if (low.contains("kimi") || low.contains("glm")) score += 105
                else if (low.contains("qwen3") || low.contains("qwen-3") || low.contains("qwen2.5")) score += 100
                else if (low.contains("llama-4")) score += 95
                else if (low.contains("llama-3.3")) score += 90
                else if (low.contains("gemma")) score += 85
                if (low.contains("-vl") || low.contains("vision") || low.contains("omni")) score += 20
                if (low.contains("super") || low.contains("lightning") || low.contains("instruct")) score += 10
            }
            AiProvider.OPENROUTER -> {
                if (low == "openrouter/free") score += 1000
                else if (low.endsWith(":free")) {
                    score += 500
                    if (low.contains("nemotron") || low.contains("gemma") || low.contains("deepseek")) score += 40
                    if (low.contains("vl") || low.contains("vision") || low.contains("flash")) score += 25
                    if (low.contains("qwen") || low.contains("llama-4")) score += 20
                    if (isLargeModel(low)) score += 25
                    if (isTinyModel(low)) score -= 300
                } else if (low == "openrouter/auto") {
                    score += 220
                } else {
                    if (low.startsWith("anthropic/claude")) score += 150
                    else if (low.startsWith("openai/gpt-")) score += 140
                    else if (low.startsWith("google/gemini")) score += 135
                    else if (low.startsWith("deepseek/")) score += 130
                    if (low.contains("flash") || low.contains("mini") || low.contains("sonnet")) score += 15
                }
            }
            AiProvider.CUSTOM -> {
                if (low == "openrouter/free") score += 1000
                else if (low.endsWith(":free")) score += 500
                if (low.contains("deepseek") || low.contains("qwen") || low.contains("gemma") || low.contains("nemotron") || low.contains("llama-4") || low.contains("llama-3.3") || low.contains("glm")) score += 60
                if (low.contains("gemini") || low.contains("claude") || low.contains("gpt-")) score += 40
                if (isLargeModel(low)) score += 35
                if (low.contains("flash") || low.contains("mini") || low.contains("chat") || low.contains("instruct")) score += 20
                if (isTinyModel(low)) score -= 300
                if (low.endsWith("-cli") || low.contains("-cli-")) score -= 200
            }
            AiProvider.DEEPSEEK -> {
                if (low == "deepseek-chat") score += 100
                if (low == "deepseek-reasoner") score += 90
            }
            AiProvider.OPENAI -> {
                if (low.startsWith("gpt-5")) score += 110
                else if (low.startsWith("gpt-4.1")) score += 100
                else if (low.startsWith("gpt-4o")) score += 90
                else if (low.startsWith("o4") || low.startsWith("o3")) score += 80
                if (low.contains("mini")) score += 15
                if (low.contains("nano")) score += 5
                if (DATE_SUFFIX_REGEX.containsMatchIn(low)) score -= 10
            }
            AiProvider.CLAUDE -> {
                if (low.contains("4-5") || low.contains("4.5")) score += 110
                else if (low.contains("claude-4") || low.contains("sonnet-4") || low.contains("opus-4")) score += 100
                else if (low.contains("3-7")) score += 90
                else if (low.contains("3-5")) score += 80
                if (low.contains("sonnet")) score += 20
                if (low.contains("haiku")) score += 12
                if (low.contains("opus")) score += 8
            }
        }
        return score
    }
}
