package com.boogie.agent

import android.graphics.BlurMaskFilter
import android.graphics.Color
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.MaskFilterSpan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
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

    private val keyRegex = Regex("""(AIza[0-9A-Za-z_\-]{30,50}|AQ\.[0-9A-Za-z_.\-]{30,85})""")

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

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

    suspend fun validateKey(apiKey: String): KeyValidationResult = withContext(Dispatchers.IO) {
        val clean = apiKey.trim()
        if (clean.length < 20) {
            return@withContext KeyValidationResult(clean, KeyCheckStatus.INVALID, "Слишком короткий ключ")
        }
        val req = Request.Builder()
            .url("$MODELS_URL?key=$clean")
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val code = resp.code
                val body = resp.body?.string().orEmpty()
                val lowBody = body.lowercase()
                when {
                    resp.isSuccessful -> {
                        val modelsCount = try {
                            JSONObject(body).optJSONArray("models")?.length() ?: 0
                        } catch (_: Exception) { 0 }
                        KeyValidationResult(
                            clean,
                            KeyCheckStatus.VALID,
                            if (modelsCount > 0) "Доступно моделей: $modelsCount" else "HTTP 200 OK"
                        )
                    }
                    code == 429 -> KeyValidationResult(
                        clean,
                        KeyCheckStatus.RATE_LIMITED,
                        "Ключ живой, но временно достигнут лимит (429)"
                    )
                    lowBody.contains("location is not supported") ||
                        lowBody.contains("not available in your country") ||
                        lowBody.contains("user location") -> KeyValidationResult(
                        clean,
                        KeyCheckStatus.GEO_BLOCKED,
                        "Геоблокировка региона — включи VPN/прокси"
                    )
                    code == 400 || code == 401 || code == 403 -> {
                        val msg = extractApiErrorMessage(body)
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
            KeyValidationResult(
                clean,
                KeyCheckStatus.NETWORK_ERROR,
                e.message?.take(60) ?: "Ошибка соединения"
            )
        }
    }

    suspend fun validateAll(
        keys: List<String>,
        onEach: suspend (KeyValidationResult) -> Unit
    ): List<KeyValidationResult> = coroutineScope {
        keys.map { key ->
            async {
                val res = validateKey(key)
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
