package com.boogie.agent

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.ln
import kotlin.math.roundToInt

object ModelScanner {
    private val client = GeminiKeyValidator.sharedHttpClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(14, TimeUnit.SECONDS)
        .callTimeout(22, TimeUnit.SECONDS)
        .build()

    private val TINY_MODEL_REGEX = Regex("""(?:^|[-_/:])(?:0\.\d+b|[1-4](?:\.\d+)?b)(?:$|[-_/:])""")
    private val DATE_SUFFIX_REGEX = Regex("""-\d{4}-\d{2}-\d{2}(?=$|[-_/:])""")
    private val DATE_8_REGEX = Regex("""-\d{8}(?=$|[-_/:])""")
    private val PARAM_B_REGEX = Regex("""(?:^|[-_/:])(\d+(?:\.\d+)?)b(?:$|[-_/:])""")

    private val TOK_PRO = Regex("""(?:^|[-_/.:\s])pro(?:$|[-_/.:\s])""")
    private val TOK_MINI = Regex("""(?:^|[-_/.:\s])mini(?:$|[-_/.:\s])""")
    private val TOK_LITE = Regex("""(?:^|[-_/.:\s])lite(?:$|[-_/.:\s])""")
    private val TOK_NANO = Regex("""(?:^|[-_/.:\s])nano(?:$|[-_/.:\s])""")
    private val TOK_FLASH = Regex("""(?:^|[-_/.:\s])flash(?:$|[-_/.:\s])""")
    private val TOK_SOL = Regex("""(?:^|[-_/.:\s])sol(?:$|[-_/.:\s])""")
    private val TOK_LUNA = Regex("""(?:^|[-_/.:\s])luna(?:$|[-_/.:\s])""")
    private val TOK_ASTRA = Regex("""(?:^|[-_/.:\s])astra(?:$|[-_/.:\s])""")
    private val TOK_MAX = Regex("""(?:^|[-_/.:\s])max(?:$|[-_/.:\s])""")
    private val TOK_PLUS = Regex("""(?:^|[-_/.:\s])plus(?:$|[-_/.:\s])""")
    private val TOK_LARGE = Regex("""(?:^|[-_/.:\s])large(?:$|[-_/.:\s])""")
    private val TOK_MEDIUM = Regex("""(?:^|[-_/.:\s])medium(?:$|[-_/.:\s])""")
    private val TOK_SMALL = Regex("""(?:^|[-_/.:\s])small(?:$|[-_/.:\s])""")
    private val TOK_SUPER = Regex("""(?:^|[-_/.:\s])super(?:$|[-_/.:\s])""")
    private val TOK_ULTRA = Regex("""(?:^|[-_/.:\s])ultra(?:$|[-_/.:\s])""")
    private val TOK_INSTANT = Regex("""(?:^|[-_/.:\s])instant(?:$|[-_/.:\s])""")
    private val TOK_TURBO = Regex("""(?:^|[-_/.:\s])turbo(?:$|[-_/.:\s])""")
    private val TOK_O_SERIES = Regex("""(?:^|[-_/.])o[134](?:$|[-_/.:])""")
    private val TOK_R1 = Regex("""(?:^|[-_/.])r1(?:$|[-_/.:])""")
    private val TOK_EXP = Regex("""(?:^|[-_/.])exp(?:$|[-_/.])""")
    private val FREE_SUFFIX_REGEX = Regex(""":free$""")

    private val CLAUDE_VER_REGEX = Regex("""(?:opus|sonnet|haiku)[-_](\d+)(?:[-.](\d{1,2}))?(?!\d|b)""")
    private val VERSION_PATTERNS = listOf(
        Regex("""(?:gpt|chatgpt)[-_]?(\d+)(?:\.(\d{1,2}))?(?!\d|b)"""),
        Regex("""(?:claude|sonnet|opus|haiku)[-_](\d+)(?:[-.](\d{1,2}))?(?!\d|b)"""),
        Regex("""gemini[-_](\d+)(?:\.(\d{1,2}))?(?!\d|b)"""),
        Regex("""nemotron[-_](\d+)(?:\.(\d{1,2}))?(?!\d|b)"""),
        Regex("""deepseek[-_]v?(\d+)(?:\.(\d{1,2}))?(?!\d|b)"""),
        Regex("""llama[-_](\d+)(?:\.(\d{1,2}))?(?!\d|b)"""),
        Regex("""qwen[-_]?(\d+)(?:\.(\d{1,2}))?(?!\d|b)"""),
        Regex("""glm[-_](\d+)(?:\.(\d{1,2}))?(?!\d|b)"""),
        Regex("""kimi[-_]k?(\d+)(?:\.(\d{1,2}))?(?!\d|b)"""),
        Regex("""gemma[-_](\d+)(?:\.(\d{1,2}))?(?!\d|b)"""),
        Regex("""(?:^|[-_/.])o([134])(?=$|[-_/.:])""")
    )

    private fun sortModels(provider: AiProvider, found: List<String>): List<String> {
        return found.distinct()
            .map { it to routingScore(provider, it) }
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase() })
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

    fun isNonChatModel(name: String): Boolean {
        val low = name.lowercase()
        return excludedCommon.any { low.contains(it) } || isImageOnlyOpenAiModel(low)
    }

    private fun isTinyModel(low: String): Boolean {
        return TINY_MODEL_REGEX.containsMatchIn(low) ||
            low.contains("lfm-") ||
            low.contains("smollm") ||
            low.contains("tinyllama")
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

    private fun extractVersion(base: String): Double {
        val cleaned = DATE_SUFFIX_REGEX.replace(DATE_8_REGEX.replace(base, ""), "")
        val cm = CLAUDE_VER_REGEX.find(cleaned)
        if (cm != null) {
            val maj = cm.groupValues[1].toIntOrNull() ?: 0
            val mn = cm.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
            if (maj in 1..10 && mn in 0..20) return maj + mn / 10.0
        }
        for ((idx, pat) in VERSION_PATTERNS.withIndex()) {
            val m = pat.find(cleaned) ?: continue
            if (idx == VERSION_PATTERNS.lastIndex) {
                return (m.groupValues[1].toIntOrNull() ?: 0).toDouble()
            }
            val maj = m.groupValues[1].toIntOrNull() ?: 0
            val mn = m.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
            if (maj in 1..10 && mn in 0..20) return maj + mn / 10.0
        }
        return 0.0
    }

    /**
     * Эвристическая оценка «ума» модели (выше = умнее/мощнее).
     * Используется для сортировки внутри групп доступности в ModelPickerDialog и внутри тиров маршрутизации.
     */
    fun intelligenceScore(provider: AiProvider, name: String): Int {
        val low = name.trim().lowercase()
        if (low.isEmpty() || isNonChatModel(low)) return -1000
        if (low == "openrouter/auto") return 420
        if (low == "openrouter/free") return 290

        val short = low.substringAfterLast('/')
        val base = FREE_SUFFIX_REGEX.replace(short, "")
        var score = 0

        val hasLite = TOK_LITE.containsMatchIn(base)
        val hasNano = TOK_NANO.containsMatchIn(base) || TOK_INSTANT.containsMatchIn(base) || base.contains("tiny")
        val hasMini = TOK_MINI.containsMatchIn(base)
        val hasFlash = TOK_FLASH.containsMatchIn(base)
        val hasHaiku = base.contains("haiku")
        val hasOpus = base.contains("opus")
        val hasSonnet = base.contains("sonnet")
        val hasUltra = TOK_ULTRA.containsMatchIn(base)
        val hasAstra = TOK_ASTRA.containsMatchIn(base)
        val hasPro = TOK_PRO.containsMatchIn(base)
        val hasMax = TOK_MAX.containsMatchIn(base)
        val hasPlus = TOK_PLUS.containsMatchIn(base)
        val hasHydrogen = base.contains("hydrogen")
        val hasSuper = TOK_SUPER.containsMatchIn(base)
        val hasLarge = TOK_LARGE.containsMatchIn(base)
        val hasMedium = TOK_MEDIUM.containsMatchIn(base)
        val hasSmall = TOK_SMALL.containsMatchIn(base)
        val hasSol = TOK_SOL.containsMatchIn(base)
        val hasLuna = TOK_LUNA.containsMatchIn(base)
        val isOSeries = TOK_O_SERIES.containsMatchIn(base)
        val isR1OrReasoner = base.contains("reasoner") || TOK_R1.containsMatchIn(base)
        val isReasoning = isR1OrReasoner || base.contains("reasoning") || base.contains("thinking")
        val isMinistral = base.contains("ministral")

        // 1. Базовый тир класса модели
        score += when {
            hasUltra || hasAstra || hasOpus -> 340
            hasPro || hasMax -> 290
            isOSeries && !hasMini && !hasNano -> 300
            isR1OrReasoner -> 285
            hasLarge || hasSonnet || hasPlus -> 265
            hasHydrogen -> 268
            hasSuper || hasMedium || base.contains("maverick") -> 240
            hasSol -> 230
            base.contains("codestral") -> 210
            hasLite -> 105
            hasNano -> 80
            hasMini -> 145
            hasFlash -> 185
            isMinistral -> 130
            hasSmall -> 175
            hasHaiku -> 155
            base.contains("lightning") -> 150
            hasLuna || base.contains("scout") || base.contains("versatile") -> 180
            TOK_TURBO.containsMatchIn(base) -> 140
            else -> 225
        }

        // Бонус за reasoning-версии (например, o4-mini, nemotron-...-reasoning)
        if (isReasoning && !(isOSeries && !hasMini && !hasNano) && !isR1OrReasoner) {
            score += 30
        }

        // 2. Версия поколения (6.3 > 6.2 > 6 > 5.6 > 4.5 > 4 > 3.8 > 2.5)
        val ver = extractVersion(base)
        score += when {
            ver > 0.0 -> (ver * 22.0).roundToInt()
            base == "gemini-flash-latest" -> (3.8 * 22.0).roundToInt() + 2
            base == "gemini-flash-lite-latest" -> (3.5 * 22.0).roundToInt() + 2
            base == "deepseek-reasoner" -> (3.2 * 22.0).roundToInt() + 10
            base == "deepseek-chat" -> (3.2 * 22.0).roundToInt()
            base == "mistral-large-latest" -> 70
            base == "mistral-medium-latest" -> 70
            base == "mistral-small-latest" -> 70
            base.endsWith("-latest") -> 65
            else -> 0
        }

        // Поправка на флагманские семейства
        if (base.contains("claude-") || base.contains("gpt-6") || base.contains("gpt-5")) {
            score += 15
        } else if (base.contains("deepseek") && (base.contains("v3") || base.contains("v4") || base.contains("r1") || base.contains("chat") || base.contains("reasoner"))) {
            score += 10
        }

        // 3. Размер параметров (пропуская активные параметры MoE вроде -a12b, -a55b)
        val pm = PARAM_B_REGEX.find(base)
        if (pm != null) {
            val params = pm.groupValues[1].toDoubleOrNull() ?: 0.0
            if (params <= 4.5) {
                score -= 140
            } else if (!isMinistral) {
                score += (ln(params + 1.0) * 14.0).roundToInt()
            } else {
                score += (ln(params + 1.0) * 6.0).roundToInt()
            }
        }
        if (isTinyModel(base) && pm == null) {
            score -= 180
        }

        // 4. Небольшие штрафы / тай-брейкеры
        if (base.endsWith("-cli") || base.contains("-cli-")) score -= 300
        if (base.contains("preview") || TOK_EXP.containsMatchIn(base)) score -= 3
        if (DATE_8_REGEX.containsMatchIn(base) || DATE_SUFFIX_REGEX.containsMatchIn(base)) score -= 4
        if (base.contains("vision") || base.contains("-vl") || base.contains("omni")) score += 4

        return score
    }

    /**
     * Сортировка для сохранения в scannedModels (используется в авто-маршрутизации).
     * На OpenRouter/Custom сохраняет приоритет :free моделей, чтобы $0-ключи не ловили 402 на платных,
     * а внутри каждой группы сортирует от самой умной к простой.
     */
    private fun routingScore(provider: AiProvider, name: String): Int {
        val low = name.trim().lowercase()
        val intel = intelligenceScore(provider, name)
        if (intel <= -1000) return intel
        return when (provider) {
            AiProvider.OPENROUTER -> when {
                low == "openrouter/free" -> 10_000
                low.endsWith(":free") -> 5_000 + intel
                low == "openrouter/auto" -> 2_500
                else -> intel
            }
            AiProvider.CUSTOM -> when {
                low == "openrouter/free" -> 10_000
                low.endsWith(":free") -> 5_000 + intel
                else -> intel
            }
            AiProvider.GEMINI -> {
                var r = intel
                if (low.contains("preview") || TOK_EXP.containsMatchIn(low)) r -= 20
                if (low.contains("lite")) r -= 40
                r
            }
            else -> intel
        }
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
                        if (isNonChatModel(id)) continue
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
                        if (isNonChatModel(id)) continue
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
}
