package com.boogie.agent

import android.content.SharedPreferences
import android.graphics.BlurMaskFilter
import android.graphics.Color
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.MaskFilterSpan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

enum class KeyCheckStatus(val badgeText: String) {
    UNKNOWN("Не проверен"),
    CHECKING("Проверка..."),
    VALID("Рабочий"),
    RATE_LIMITED("Лимит 429"),
    GEO_BLOCKED("Нужен VPN"),
    INVALID("Невалидный"),
    NETWORK_ERROR("Нет сети")
}

data class KeyValidationResult(
    val key: String,
    val status: KeyCheckStatus,
    val detail: String
)

object GeminiKeyValidator {

    private const val MODELS_URL = "https://generativelanguage.googleapis.com/v1beta/models"
    private const val VERTEX_MODELS_URL = "https://aiplatform.googleapis.com/v1/publishers/google/models"
    private const val PREF_VERTEX_KEYS = "vertex_only_keys_set"

    private val keyRegex = Regex("""(AIza[0-9A-Za-z_\-]{30,50}|AQ\.[0-9A-Za-z_.\-]{30,85})""")
    private val vertexOnlyKeys = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var storagePrefs: SharedPreferences? = null
    @Volatile private var loadedFromPrefs = false

    internal val sharedHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .build()

    private val client = sharedHttpClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(22, TimeUnit.SECONDS)
        .build()

    internal suspend fun <T> executeCancellable(
        httpClient: OkHttpClient,
        req: Request,
        block: suspend (okhttp3.Response) -> T
    ): T {
        val call = httpClient.newCall(req)
        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        val handle = job?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        return try {
            call.execute().use { resp -> block(resp) }
        } catch (e: Exception) {
            if (e is CancellationException || job?.isActive == false) {
                throw CancellationException("HTTP call canceled")
            }
            throw e
        } finally {
            handle?.dispose()
        }
    }

    fun attachPrefs(sp: SharedPreferences) {
        storagePrefs = sp
        if (!loadedFromPrefs) {
            synchronized(this) {
                if (!loadedFromPrefs) {
                    val saved = sp.getStringSet(PREF_VERTEX_KEYS, emptySet()).orEmpty()
                    vertexOnlyKeys.addAll(saved)
                    loadedFromPrefs = true
                }
            }
        }
    }

    private fun saveVertexKeys() {
        storagePrefs?.edit()?.putStringSet(PREF_VERTEX_KEYS, HashSet(vertexOnlyKeys))?.apply()
    }

    private fun markVertexKey(key: String, isVertex: Boolean) {
        val changed = if (isVertex) vertexOnlyKeys.add(key) else vertexOnlyKeys.remove(key)
        if (changed) saveVertexKeys()
    }

    fun isVertexOnlyKey(apiKey: String): Boolean = apiKey.trim() in vertexOnlyKeys

    fun mapModelForVertex(model: String): String {
        val clean = model.trim().removePrefix("models/")
        return when (clean.lowercase()) {
            "gemini-flash-lite-latest" -> "gemini-2.5-flash-lite"
            "gemini-flash-latest" -> "gemini-2.5-flash"
            "gemini-pro-latest" -> "gemini-2.5-pro"
            else -> clean.ifEmpty { "gemini-2.5-flash-lite" }
        }
    }

    fun buildGenerateUrl(model: String, apiKey: String, stream: Boolean = false): String {
        val cleanKey = apiKey.trim()
        val method = if (stream) "streamGenerateContent?alt=sse&key=$cleanKey" else "generateContent?key=$cleanKey"
        return if (isVertexOnlyKey(cleanKey)) {
            val vModel = mapModelForVertex(model)
            "$VERTEX_MODELS_URL/$vModel:$method"
        } else {
            val m = model.trim().removePrefix("models/").ifEmpty { "gemini-2.5-flash-lite" }
            "$MODELS_URL/$m:$method"
        }
    }

    fun extractKeysFromText(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return keyRegex.findAll(raw)
            .map { it.value.trim() }
            .distinct()
            .toList()
    }

    fun extractFirstKey(raw: String): String? = extractKeysFromText(raw).firstOrNull()

    fun formatBlurredKey(
        key: String,
        textColor: Int,
        density: Float,
        visiblePrefix: Int = 6,
        visibleSuffix: Int = 4
    ): CharSequence {
        val clean = key.trim()
        if (clean.length <= 8) return clean
        val head = if (clean.length <= visiblePrefix + visibleSuffix + 2) 3 else visiblePrefix
        val tail = if (clean.length <= visiblePrefix + visibleSuffix + 2) 2 else visibleSuffix
        val blurStart = head.coerceAtMost(clean.length)
        val blurEnd = (clean.length - tail).coerceAtLeast(blurStart)

        val ssb = SpannableStringBuilder(clean)
        if (blurEnd > blurStart) {
            val blurRadius = (4.8f * density).coerceAtLeast(3f)
            ssb.setSpan(
                MaskFilterSpan(BlurMaskFilter(blurRadius, BlurMaskFilter.Blur.NORMAL)),
                blurStart,
                blurEnd,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            val mutedAlpha = (Color.alpha(textColor) * 0.72f).toInt().coerceIn(80, 255)
            val mutedColor = Color.argb(
                mutedAlpha,
                Color.red(textColor),
                Color.green(textColor),
                Color.blue(textColor)
            )
            ssb.setSpan(
                ForegroundColorSpan(mutedColor),
                blurStart,
                blurEnd,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return ssb
    }

    fun maskShort(key: String): String {
        val c = key.trim()
        if (c.length <= 12) return c
        return c.take(6) + "…" + c.takeLast(4)
    }

    private fun isHtmlGeoBlock(code: Int, lowBody: String): Boolean {
        return (code == 403 && (lowBody.contains("<html") || lowBody.contains("<!doctype html"))) ||
            lowBody.contains("location is not supported") ||
            lowBody.contains("not available in your country") ||
            lowBody.contains("user location")
    }

    suspend fun validateKey(apiKey: String): KeyValidationResult = withContext(Dispatchers.IO) {
        val clean = apiKey.trim()
        if (clean.length < 20) {
            return@withContext KeyValidationResult(clean, KeyCheckStatus.INVALID, "Слишком короткий ключ")
        }

        val req = Request.Builder()
            .url("$MODELS_URL?key=$clean")
            .get()
            .build()

        var fallbackToVertex = false
        val primaryResult: KeyValidationResult = try {
            executeCancellable(client, req) { resp ->
                val code = resp.code
                val body = resp.body?.string().orEmpty()
                val lowBody = body.lowercase()
                when {
                    resp.isSuccessful -> {
                        markVertexKey(clean, false)
                        val modelsCount = try {
                            JSONObject(body).optJSONArray("models")?.length() ?: 0
                        } catch (_: Exception) { 0 }
                        KeyValidationResult(
                            clean,
                            KeyCheckStatus.VALID,
                            if (modelsCount > 0) "AI Studio OK • моделей: $modelsCount" else "HTTP 200 OK"
                        )
                    }
                    code == 429 -> {
                        markVertexKey(clean, false)
                        KeyValidationResult(
                            clean,
                            KeyCheckStatus.RATE_LIMITED,
                            "Ключ живой, но временно достигнут лимит (429)"
                        )
                    }
                    isHtmlGeoBlock(code, lowBody) -> KeyValidationResult(
                        clean,
                        KeyCheckStatus.GEO_BLOCKED,
                        "Геоблокировка региона — включи VPN/прокси"
                    )
                    code == 400 || code == 401 || code == 403 -> {
                        val msg = extractApiErrorMessage(body)
                        if (clean.startsWith("AQ.") && (code == 401 || code == 403)) {
                            fallbackToVertex = true
                        }
                        KeyValidationResult(
                            clean,
                            KeyCheckStatus.INVALID,
                            msg.ifBlank { "Отклонён Google (HTTP $code)" }
                        )
                    }
                    else -> KeyValidationResult(
                        clean,
                        KeyCheckStatus.NETWORK_ERROR,
                        "HTTP $code"
                    )
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            KeyValidationResult(
                clean,
                KeyCheckStatus.NETWORK_ERROR,
                e.message?.take(60) ?: "Ошибка соединения"
            )
        }

        if (fallbackToVertex) {
            val vertexRes = validateVertexExpressKey(clean)
            if (vertexRes.status == KeyCheckStatus.VALID || vertexRes.status == KeyCheckStatus.RATE_LIMITED) {
                markVertexKey(clean, true)
                return@withContext vertexRes
            }
        }
        primaryResult
    }

    private suspend fun validateVertexExpressKey(clean: String): KeyValidationResult {
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        val countBody = """{"contents":[{"role":"user","parts":[{"text":"ping"}]}]}"""
        val genBody = """{"contents":[{"role":"user","parts":[{"text":"ok"}]}],"generationConfig":{"maxOutputTokens":1}}"""
        val probes = listOf(
            "$VERTEX_MODELS_URL/gemini-2.5-flash-lite:countTokens?key=$clean" to countBody,
            "$VERTEX_MODELS_URL/gemini-2.5-flash:countTokens?key=$clean" to countBody,
            "$VERTEX_MODELS_URL/gemini-2.5-flash-lite:generateContent?key=$clean" to genBody
        )
        var lastResult = KeyValidationResult(clean, KeyCheckStatus.NETWORK_ERROR, "Vertex Express: нет ответа")
        for ((url, payload) in probes) {
            val req = Request.Builder()
                .url(url)
                .post(payload.toRequestBody(jsonMedia))
                .build()
            try {
                val resolved = executeCancellable(client, req) { resp ->
                    val code = resp.code
                    val body = resp.body?.string().orEmpty()
                    val lowBody = body.lowercase()
                    when {
                        resp.isSuccessful -> {
                            val modelTag = url.substringAfter("/models/").substringBefore(":")
                            KeyValidationResult(clean, KeyCheckStatus.VALID, "Vertex Express OK ($modelTag)")
                        }
                        code == 429 -> KeyValidationResult(
                            clean,
                            KeyCheckStatus.RATE_LIMITED,
                            "Vertex Express живой, но временно лимит (429)"
                        )
                        isHtmlGeoBlock(code, lowBody) -> KeyValidationResult(
                            clean,
                            KeyCheckStatus.GEO_BLOCKED,
                            "Геоблокировка региона — включи VPN/прокси"
                        )
                        code == 400 || code == 401 || code == 403 -> {
                            val msg = extractApiErrorMessage(body)
                            KeyValidationResult(
                                clean,
                                KeyCheckStatus.INVALID,
                                msg.ifBlank { "Отклонён Vertex AI (HTTP $code)" }
                            )
                        }
                        else -> {
                            lastResult = KeyValidationResult(clean, KeyCheckStatus.NETWORK_ERROR, "Vertex HTTP $code")
                            null
                        }
                    }
                }
                if (resolved != null) return resolved
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                return KeyValidationResult(
                    clean,
                    KeyCheckStatus.NETWORK_ERROR,
                    e.message?.take(60) ?: "Ошибка соединения"
                )
            }
        }
        return lastResult
    }

    suspend fun validateAll(
        keys: List<String>,
        onEach: suspend (KeyValidationResult) -> Unit
    ): List<KeyValidationResult> = coroutineScope {
        val sem = kotlinx.coroutines.sync.Semaphore(4)
        keys.map { key ->
            async {
                sem.acquire()
                val res = try { validateKey(key) } finally { sem.release() }
                withContext(Dispatchers.Main) { onEach(res) }
                res
            }
        }.awaitAll()
    }

    private fun extractApiErrorMessage(body: String): String {
        return try {
            JSONObject(body).optJSONObject("error")?.optString("message", "")?.take(90) ?: ""
        } catch (_: Exception) {
            ""
        }
    }
}
