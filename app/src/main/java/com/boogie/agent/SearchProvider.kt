package com.boogie.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

enum class SearchProvider(
    val id: String,
    val displayName: String,
    val shortName: String,
    val keysPageUrl: String,
    val keyHint: String,
    val limitBadge: String,
    val guideSteps: List<String>
) {
    TAVILY(
        id = "tavily",
        displayName = "Tavily",
        shortName = "Tavily",
        keysPageUrl = "https://app.tavily.com/home",
        keyHint = "tvly-...",
        limitBadge = "1 000/мес • без карты",
        guideSteps = listOf(
            "1. Открой app.tavily.com/home и войди через Google, GitHub или почту.",
            "2. На главном экране в блоке API Keys нажми «+» (Create Key) или скопируй готовый ключ.",
            "3. Ключ начинается с tvly-... — скопируй его и вернись в Niobi."
        )
    ),
    EXA(
        id = "exa",
        displayName = "Exa AI",
        shortName = "Exa",
        keysPageUrl = "https://dashboard.exa.ai/api-keys",
        keyHint = "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx",
        limitBadge = "$10/мес • без карты",
        guideSteps = listOf(
            "1. Открой dashboard.exa.ai/api-keys и войди через Google или почту (карта не нужна).",
            "2. Нажми «Create Key», задай любое имя и подтверди создание.",
            "3. Скопируй UUID-ключ и вернись в Niobi — он подхватится и проверится сам."
        )
    ),
    TINYSEARCH(
        id = "tinysearch",
        displayName = "TinySearch (TinyFish)",
        shortName = "TinySearch",
        keysPageUrl = "https://agent.tinyfish.ai/api-keys",
        keyHint = "ключ из agent.tinyfish.ai",
        limitBadge = "30/мин • 500/ч • без карты",
        guideSteps = listOf(
            "1. Открой agent.tinyfish.ai/api-keys и зарегистрируйся (бесплатно, без карты).",
            "2. Создай новый API-ключ для TinySearch и скопируй его целиком.",
            "3. Вернись в Niobi — ключ добавится и проверится тестовым запросом."
        )
    ),
    LANGSEARCH(
        id = "langsearch",
        displayName = "LangSearch",
        shortName = "LangSearch",
        keysPageUrl = "https://langsearch.com/api-keys",
        keyHint = "sk-...",
        limitBadge = "ежедневный лимит • без карты",
        guideSteps = listOf(
            "1. Открой langsearch.com/api-keys и войди в аккаунт (Google/GitHub/почта).",
            "2. Нажми «Create API Key» и скопируй выданный ключ (формат sk-...).",
            "3. Вернись в Niobi — ежедневный лимит обновляется каждый день в 00:00 UTC."
        )
    ),
    SERPER(
        id = "serper",
        displayName = "Serper (Google)",
        shortName = "Serper",
        keysPageUrl = "https://serper.dev/api-key",
        keyHint = "40-символьный hex-ключ",
        limitBadge = "2 500 разово • без карты",
        guideSteps = listOf(
            "1. Открой serper.dev/api-key и создай аккаунт (2 500 запросов выдают сразу без карты).",
            "2. В разделе API Key нажми кнопку копирования рядом с длинным hex-ключом.",
            "3. Вернись в Niobi — выдача Google SERP подключится автоматически."
        )
    );

    fun extractKeysFromText(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val regex = when (this) {
            TAVILY -> Regex("""tvly-[0-9A-Za-z_\-]{12,120}""")
            EXA -> Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")
            LANGSEARCH -> Regex("""sk-[0-9A-Za-z_\-]{16,140}""")
            SERPER -> Regex("""(?<![0-9a-fA-F])[0-9a-fA-F]{36,48}(?![0-9a-fA-F])""")
            TINYSEARCH -> Regex("""(?:tf_|tiny_)[0-9A-Za-z_\-]{12,140}""")
        }
        val matched = regex.findAll(raw).map { it.value.trim() }.distinct().toList()
        if (matched.isNotEmpty()) return matched
        return raw.lines()
            .map { it.trim() }
            .filter { line ->
                line.length >= 12 &&
                    !line.contains(' ') &&
                    !line.startsWith("http://", ignoreCase = true) &&
                    !line.startsWith("https://", ignoreCase = true)
            }
            .distinct()
    }

    companion object {
        fun fromId(id: String?): SearchProvider {
            val clean = id?.trim()?.lowercase().orEmpty()
            return values().firstOrNull { it.id == clean } ?: TAVILY
        }
    }
}

object SearchKeyValidator {

    private val client = GeminiKeyValidator.sharedHttpClient.newBuilder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(14, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun validateKey(provider: SearchProvider, rawKey: String): KeyValidationResult = withContext(Dispatchers.IO) {
        val clean = rawKey.trim()
        if (clean.length < 10) {
            return@withContext KeyValidationResult(clean, KeyCheckStatus.INVALID, "Слишком короткий ключ")
        }
        val req = try {
            when (provider) {
                SearchProvider.TAVILY -> {
                    val body = JSONObject().apply {
                        put("api_key", clean)
                        put("query", "ping")
                        put("search_depth", "basic")
                        put("max_results", 1)
                        put("include_answer", false)
                    }.toString()
                    Request.Builder()
                        .url("https://api.tavily.com/search")
                        .header("Authorization", "Bearer $clean")
                        .header("Content-Type", "application/json")
                        .post(body.toRequestBody(jsonMedia))
                        .build()
                }
                SearchProvider.EXA -> {
                    val body = JSONObject().apply {
                        put("query", "ping")
                        put("numResults", 1)
                    }.toString()
                    Request.Builder()
                        .url("https://api.exa.ai/search")
                        .header("x-api-key", clean)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .post(body.toRequestBody(jsonMedia))
                        .build()
                }
                SearchProvider.TINYSEARCH -> {
                    val q = URLEncoder.encode("test", "UTF-8")
                    Request.Builder()
                        .url("https://api.search.tinyfish.ai?query=$q")
                        .header("X-API-Key", clean)
                        .header("Accept", "application/json")
                        .get()
                        .build()
                }
                SearchProvider.LANGSEARCH -> {
                    val body = JSONObject().apply {
                        put("query", "test")
                        put("freshness", "noLimit")
                        put("summary", false)
                        put("count", 1)
                    }.toString()
                    Request.Builder()
                        .url("https://api.langsearch.com/v1/web-search")
                        .header("Authorization", "Bearer $clean")
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .post(body.toRequestBody(jsonMedia))
                        .build()
                }
                SearchProvider.SERPER -> {
                    val body = JSONObject().apply {
                        put("q", "test")
                        put("num", 1)
                    }.toString()
                    Request.Builder()
                        .url("https://google.serper.dev/search")
                        .header("X-API-KEY", clean)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .post(body.toRequestBody(jsonMedia))
                        .build()
                }
            }
        } catch (e: Exception) {
            return@withContext KeyValidationResult(clean, KeyCheckStatus.NETWORK_ERROR, e.message?.take(60) ?: "Ошибка запроса")
        }

        try {
            GeminiKeyValidator.executeCancellable(client, req) { resp ->
                val code = resp.code
                val body = resp.body?.string().orEmpty()
                val low = body.lowercase()

                // LangSearch иногда возвращает бизнес-ошибку в JSON при HTTP 200
                if (provider == SearchProvider.LANGSEARCH && resp.isSuccessful && body.trimStart().startsWith("{")) {
                    val jsonCode = try { JSONObject(body).optInt("code", 200) } catch (_: Exception) { 200 }
                    if (jsonCode == 401 || jsonCode == 403) {
                        val msg = extractErrMsg(body)
                        return@executeCancellable KeyValidationResult(clean, KeyCheckStatus.INVALID, msg.ifBlank { "Отклонён LangSearch ($jsonCode)" })
                    }
                    if (jsonCode == 429) {
                        return@executeCancellable KeyValidationResult(clean, KeyCheckStatus.RATE_LIMITED, "Дневной лимит LangSearch (429)")
                    }
                    if (jsonCode >= 400) {
                        val msg = extractErrMsg(body)
                        return@executeCancellable KeyValidationResult(clean, KeyCheckStatus.INVALID, msg.ifBlank { "LangSearch ошибка ($jsonCode)" })
                    }
                }

                when {
                    resp.isSuccessful -> {
                        WebSearchEngine.clearApiKeyCooldown(provider, clean)
                        KeyValidationResult(clean, KeyCheckStatus.VALID, "${provider.shortName} OK (HTTP $code)")
                    }
                    code == 429 || (provider == SearchProvider.TAVILY && (code == 432 || code == 433)) -> {
                        KeyValidationResult(clean, KeyCheckStatus.RATE_LIMITED, "Лимит запросов (HTTP $code)")
                    }
                    code == 402 -> {
                        val msg = extractErrMsg(body)
                        KeyValidationResult(clean, KeyCheckStatus.INVALID, msg.ifBlank { "Исчерпаны кредиты/баланс (HTTP 402)" })
                    }
                    code == 403 && (low.contains("<html") || low.contains("<!doctype html") || low.contains("country") || low.contains("region")) -> {
                        KeyValidationResult(clean, KeyCheckStatus.GEO_BLOCKED, "Ограничение региона — включи VPN/прокси")
                    }
                    code == 400 || code == 401 || code == 403 -> {
                        val msg = extractErrMsg(body)
                        KeyValidationResult(clean, KeyCheckStatus.INVALID, msg.ifBlank { "Отклонён ${provider.shortName} (HTTP $code)" })
                    }
                    code in 500..599 -> {
                        KeyValidationResult(clean, KeyCheckStatus.NETWORK_ERROR, "${provider.shortName} HTTP $code")
                    }
                    else -> {
                        val msg = extractErrMsg(body)
                        KeyValidationResult(clean, KeyCheckStatus.NETWORK_ERROR, msg.ifBlank { "HTTP $code" })
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            KeyValidationResult(clean, KeyCheckStatus.NETWORK_ERROR, e.message?.take(65) ?: "Ошибка соединения")
        }
    }

    suspend fun validateAll(
        provider: SearchProvider,
        keys: List<String>,
        onEach: suspend (KeyValidationResult) -> Unit
    ): List<KeyValidationResult> = coroutineScope {
        val sem = kotlinx.coroutines.sync.Semaphore(4)
        keys.map { key ->
            async {
                sem.acquire()
                val res = try { validateKey(provider, key) } finally { sem.release() }
                withContext(Dispatchers.Main) { onEach(res) }
                res
            }
        }.awaitAll()
    }

    private fun extractErrMsg(body: String): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return ""
        return try {
            val root = JSONObject(trimmed)
            val errObj = root.optJSONObject("error")
            val candidates = listOf(
                errObj?.optString("message", "").orEmpty(),
                root.optString("detail", ""),
                root.optString("message", ""),
                root.optString("msg", ""),
                root.optString("error", "").takeIf { !it.startsWith("{") }.orEmpty()
            )
            candidates.firstOrNull { it.isNotBlank() }?.replace("\n", " ")?.trim()?.take(110).orEmpty()
        } catch (_: Exception) {
            if (trimmed.startsWith("<")) "" else trimmed.replace("\n", " ").take(90)
        }
    }
}
