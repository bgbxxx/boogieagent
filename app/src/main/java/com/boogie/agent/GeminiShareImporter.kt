package com.boogie.agent

import android.annotation.SuppressLint
import android.net.Uri
import android.view.View
import android.widget.FrameLayout
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

data class ImportedGeminiChat(
    val title: String,
    val messages: List<ChatMessage>,
    val sourceUrl: String,
    val method: String
)

object GeminiShareImporter {

    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val CONSENT_COOKIE =
        "SOCS=CAESHAgBEhJnd3NfMjAyNDAxMDEtMF9SQzIaAmVuIAEaBgiA_LyaBg"

    private val SHARE_URL_REGEX = Regex(
        """(?:https?://)?(?:share\.gemini\.google/(?:[A-Za-z0-9_\-]+/)?[A-Za-z0-9_\-]+|g\.co/gemini/share/[A-Za-z0-9_\-]+|gemini\.google\.com/(?:u/\d+/)?share/[A-Za-z0-9_\-]+)""",
        RegexOption.IGNORE_CASE
    )

    private val httpClient = GeminiKeyValidator.sharedHttpClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val OG_TITLE_REGEX = Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val HTML_TITLE_REGEX = Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE)
    private val TITLE_WS_REGEX = Regex("\\s+")

    fun extractShareUrl(raw: String): String? {
        val m = SHARE_URL_REGEX.find(raw.trim()) ?: return null
        val matched = m.value.trim().trimEnd('.', ',', ')', ']', '>', '"', '\'')
        return if (matched.startsWith("http://", ignoreCase = true) || matched.startsWith("https://", ignoreCase = true)) {
            matched
        } else {
            "https://$matched"
        }
    }

    private fun unwrapTargetUrl(finalUrl: String, fallbackUrl: String): String {
        if (finalUrl.isBlank()) return fallbackUrl
        if (finalUrl.contains("/sorry", ignoreCase = true)) {
            val cont = try { Uri.parse(finalUrl).getQueryParameter("continue")?.trim().orEmpty() } catch (_: Exception) { "" }
            if (cont.contains("gemini.google.com/share/", ignoreCase = true)) return cont
            return fallbackUrl
        }
        return finalUrl
    }

    suspend fun importFromLink(
        activity: AppCompatActivity,
        rawInput: String,
        webViewHost: ViewGroup? = null,
        onCaptchaModeChanged: (Boolean) -> Unit = {},
        onProgress: (String) -> Unit = {}
    ): Result<ImportedGeminiChat> {
        val startUrl = extractShareUrl(rawInput)
            ?: return Result.failure(IllegalArgumentException("Вставь ссылку вида share.gemini.google/... или gemini.google.com/share/..."))
        onProgress("Загружаю ссылку Gemini...")
        val httpOutcome = fetchViaHttp(startUrl)
        if (httpOutcome.chat != null) return Result.success(httpOutcome.chat)
        if (httpOutcome.fatalError != null) return Result.failure(Exception(httpOutcome.fatalError))

        val targetUrl = unwrapTargetUrl(httpOutcome.resolvedUrl, startUrl)
        onProgress(if (httpOutcome.hitSorryPage) "Google запросил проверку (sorry/index) — открываю WebView..." else "Загружаю переписку через WebView...")
        return fetchViaWebView(activity, targetUrl, webViewHost, onCaptchaModeChanged, onProgress)
    }

    private data class HttpOutcome(
        val chat: ImportedGeminiChat? = null,
        val resolvedUrl: String = "",
        val fatalError: String? = null,
        val hitSorryPage: Boolean = false
    )

    private suspend fun fetchViaHttp(url: String): HttpOutcome = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", DESKTOP_UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
                .header("Cookie", CONSENT_COOKIE)
                .get()
                .build()

            GeminiKeyValidator.executeCancellable(httpClient, req) { resp ->
                val finalUrl = resp.request.url.toString()
                val code = resp.code
                val html = resp.body?.string().orEmpty()
                val low = html.lowercase()

                if (finalUrl.contains("/sorry", ignoreCase = true) || low.contains("unusual traffic") || low.contains("подозрительный трафик")) {
                    return@executeCancellable HttpOutcome(resolvedUrl = finalUrl, hitSorryPage = true)
                }
                if (code == 404) {
                    return@executeCancellable HttpOutcome(fatalError = "Чат по ссылке не найден (HTTP 404) — возможно, доступ закрыт")
                }
                if (code == 403 && (low.contains("not available in your country") || low.contains("isn't available in your country") || low.contains("unsupported region"))) {
                    return@executeCancellable HttpOutcome(fatalError = "Gemini недоступен в этом регионе — включи VPN/прокси")
                }
                if (finalUrl.contains("accounts.google.com", ignoreCase = true)) {
                    return@executeCancellable HttpOutcome(fatalError = "Ссылка требует входа в Google — убедись, что чат опубликован как публичная ссылка")
                }
                if (low.contains("not available in your country") || low.contains("isn't available in your country") || low.contains("недоступно в вашей стране")) {
                    return@executeCancellable HttpOutcome(fatalError = "Gemini недоступен в этом регионе — включи VPN/прокси")
                }
                if (!resp.isSuccessful || html.isBlank()) {
                    return@executeCancellable HttpOutcome(resolvedUrl = finalUrl)
                }

                val title = extractHtmlTitle(html)
                val parsed = parseAfInitDataCallbacks(html)
                if (parsed.isNotEmpty()) {
                    val chat = buildImportedChat(title, parsed, finalUrl, method = "HTTP/SSR")
                    return@executeCancellable HttpOutcome(chat = chat, resolvedUrl = finalUrl)
                }
                HttpOutcome(resolvedUrl = finalUrl)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e is java.net.UnknownHostException) {
                return@withContext HttpOutcome(fatalError = "Нет связи с Gemini (проверь интернет или VPN/прокси)")
            }
            HttpOutcome(resolvedUrl = url)
        }
    }

    private fun extractHtmlTitle(html: String): String {
        val og = OG_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?: HTML_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?: ""
        return cleanTitle(decodeHtmlEntities(og))
    }

    private fun cleanTitle(raw: String): String {
        val s = raw.replace("\u200E", "").replace("\u200F", "").trim()
            .removePrefix("Gemini - ")
            .removePrefix("Gemini — ")
            .removeSuffix(" - Gemini")
            .removeSuffix(" — Gemini")
            .trim()
        val low = s.lowercase()
        if (low.isEmpty() || low == "gemini" || low == "google gemini" || low == "shared conversation" || low == "общий чат") {
            return ""
        }
        return s
    }

    private fun decodeHtmlEntities(s: String): String {
        return s.replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&#x27;", "'")
            .replace("&nbsp;", " ")
    }

    private data class RawTurn(
        val id: String,
        val userText: String,
        val modelText: String,
        val timestampSec: Long = 0L
    )

    private fun parseAfInitDataCallbacks(html: String): List<Pair<String, String>> {
        val turns = mutableListOf<RawTurn>()
        val seenIds = HashSet<String>()
        var searchFrom = 0
        while (true) {
            val idx = html.indexOf("AF_initDataCallback(", searchFrom)
            if (idx < 0) break
            val dataKeyIdx = html.indexOf("data:", idx)
            if (dataKeyIdx < 0 || dataKeyIdx - idx > 500) {
                searchFrom = idx + 20
                continue
            }
            var jsonStart = dataKeyIdx + 5
            while (jsonStart < html.length && html[jsonStart].isWhitespace()) jsonStart++
            if (jsonStart >= html.length || html[jsonStart] != '[') {
                searchFrom = dataKeyIdx + 5
                continue
            }
            val jsonEnd = findBalancedBracketEnd(html, jsonStart)
            if (jsonEnd <= jsonStart) {
                searchFrom = jsonStart + 1
                continue
            }
            val slice = html.substring(jsonStart, jsonEnd + 1)
            searchFrom = jsonEnd + 1
            if (!slice.contains("\"rc_") && !slice.contains("\"r_")) continue
            try {
                val arr = JSONArray(slice)
                collectTurnsFromJson(arr, turns, seenIds, 0)
            } catch (_: Exception) {}
        }

        if (turns.isEmpty()) return emptyList()
        if (turns.size >= 2) {
            val firstTs = turns.first().timestampSec
            val lastTs = turns.last().timestampSec
            if (firstTs > 0L && lastTs > 0L && firstTs > lastTs) {
                turns.reverse()
            }
        }
        val out = mutableListOf<Pair<String, String>>()
        for (t in turns) {
            if (t.userText.isNotBlank()) out.add("user" to t.userText.trim())
            if (t.modelText.isNotBlank()) out.add("agent" to t.modelText.trim())
        }
        return out
    }

    private fun findBalancedBracketEnd(src: String, start: Int): Int {
        var depth = 0
        var inStr = false
        var escaped = false
        for (i in start until src.length) {
            val ch = src[i]
            if (inStr) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inStr = false
                }
            } else {
                when (ch) {
                    '"' -> inStr = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
        }
        return -1
    }

    private fun collectTurnsFromJson(
        node: Any?,
        out: MutableList<RawTurn>,
        seenIds: MutableSet<String>,
        depth: Int
    ) {
        if (node !is JSONArray || depth > 14) return
        val first = node.optJSONArray(0)
        if (first != null && first.length() >= 2) {
            val id0 = first.optString(0, "")
            val id1 = first.optString(1, "")
            if (id0.startsWith("c_") && id1.startsWith("r_")) {
                val modelText = findRcResponseText(node, 0).orEmpty().trim()
                val userText = findUserPromptText(node).orEmpty().trim()
                if ((userText.isNotEmpty() || modelText.isNotEmpty()) && seenIds.add(id1)) {
                    val ts = findUnixTimestampSec(node, 0)
                    out.add(RawTurn(id1, userText, modelText, ts))
                    return
                }
            }
        }
        for (i in 0 until node.length()) {
            val child = node.opt(i)
            if (child is JSONArray) {
                collectTurnsFromJson(child, out, seenIds, depth + 1)
            }
        }
    }

    private fun findRcResponseText(arr: JSONArray, depth: Int): String? {
        if (depth > 8) return null
        val s0 = arr.optString(0, "")
        if (s0.startsWith("rc_")) {
            val textArr = arr.optJSONArray(1)
            if (textArr != null) {
                val sb = StringBuilder()
                for (i in 0 until textArr.length()) {
                    val part = textArr.optString(i, "")
                    if (part.isNotEmpty() && !part.startsWith("rc_")) {
                        if (sb.isNotEmpty()) sb.append("\n")
                        sb.append(part)
                    }
                }
                if (sb.isNotEmpty()) return sb.toString()
            }
        }
        for (i in 0 until arr.length()) {
            val child = arr.optJSONArray(i) ?: continue
            val found = findRcResponseText(child, depth + 1)
            if (!found.isNullOrBlank()) return found
        }
        return null
    }

    private fun findUserPromptText(turn: JSONArray): String? {
        // Обычно user prompt лежит в turn[2][0][0] (массив строк запроса)
        for (idx in 1 until turn.length()) {
            val el = turn.opt(idx) ?: continue
            if (el is JSONArray && containsRcPrefix(el, 0)) continue
            val extracted = extractPromptFromBranch(el, 0)
            if (!extracted.isNullOrBlank()) return extracted
        }
        return null
    }

    private fun containsRcPrefix(arr: JSONArray, depth: Int): Boolean {
        if (depth > 6) return false
        if (arr.optString(0, "").startsWith("rc_")) return true
        for (i in 0 until arr.length()) {
            val child = arr.optJSONArray(i) ?: continue
            if (containsRcPrefix(child, depth + 1)) return true
        }
        return false
    }

    private fun extractPromptFromBranch(node: Any?, depth: Int): String? {
        if (node == null || depth > 5) return null
        if (node is String) {
            val s = node.trim()
            if (s.isNotEmpty() && !isInternalToken(s)) return s
            return null
        }
        if (node is JSONArray) {
            val strings = mutableListOf<String>()
            for (i in 0 until node.length()) {
                val v = node.opt(i)
                if (v is String) {
                    val s = v.trim()
                    if (s.isNotEmpty() && !isInternalToken(s)) strings.add(s)
                }
            }
            if (strings.isNotEmpty() && strings.size == node.length()) {
                return strings.joinToString("\n")
            }
            for (i in 0 until node.length()) {
                val found = extractPromptFromBranch(node.opt(i), depth + 1)
                if (!found.isNullOrBlank()) return found
            }
        }
        return null
    }

    private fun isInternalToken(s: String): Boolean {
        if (s.startsWith("c_") || s.startsWith("r_") || s.startsWith("rc_")) return true
        if (s.startsWith("http://googleusercontent.com") || s.startsWith("https://lh3.googleusercontent.com")) return true
        if (s.length <= 3 && s.all { it.isLetterOrDigit() || it == '_' || it == '-' }) {
            // Коды языков вроде "ru", "en" не являются промптом, но короткое "да"/"ок" допустимо — отсекаем только латиницу длиной 2 с дефисом
            if (s == "en" || s == "ru" || s == "uk" || s == "de" || s == "fr" || s == "es") return true
        }
        return false
    }

    private fun findUnixTimestampSec(arr: JSONArray, depth: Int): Long {
        if (depth > 5) return 0L
        for (i in 0 until arr.length()) {
            val v = arr.opt(i)
            if (v is Number) {
                val n = v.toLong()
                if (n in 1_650_000_000L..2_200_000_000L) return n
            } else if (v is JSONArray) {
                val sub = findUnixTimestampSec(v, depth + 1)
                if (sub > 0L) return sub
            }
        }
        return 0L
    }

    private fun mergeTurnLists(
        prev: List<Pair<String, String>>,
        cur: List<Pair<String, String>>
    ): List<Pair<String, String>> {
        if (prev.isEmpty()) return cur
        if (cur.isEmpty()) return prev
        if (cur.size >= prev.size && (prev.first() == cur.first() ||
            (prev.first().first == cur.first().first && cur.first().second.startsWith(prev.first().second.take(40))))
        ) return cur
        val anchor = cur.first()
        val matchIdx = prev.indexOfLast { it.first == anchor.first && it.second.take(80) == anchor.second.take(80) }
        if (matchIdx >= 0) return prev.subList(0, matchIdx) + cur
        return if (cur.size > prev.size) cur else prev
    }

    // -----------------------------------------------------------------
    // STAGE 2: WebView DOM Extractor + интерактивная капча + автоскролл
    // -----------------------------------------------------------------
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetchViaWebView(
        activity: AppCompatActivity,
        url: String,
        webViewHost: ViewGroup?,
        onCaptchaModeChanged: (Boolean) -> Unit,
        onProgress: (String) -> Unit
    ): Result<ImportedGeminiChat> {
        val pageFinished = AtomicBoolean(false)
        val mainFrameErr = AtomicReference<String?>(null)
        val webViewRef = AtomicReference<WebView?>(null)
        var captchaVisible = false

        suspend fun setInteractiveMode(visible: Boolean) {
            if (visible == captchaVisible || (visible && webViewHost == null)) return
            captchaVisible = visible
            withContext(Dispatchers.Main) {
                if (activity.isFinishing || activity.isDestroyed) return@withContext
                val wv = webViewRef.get() ?: return@withContext
                (wv.parent as? ViewGroup)?.removeView(wv)
                if (visible && webViewHost != null) {
                    val d = activity.resources.displayMetrics.density
                    val hPx = (activity.resources.displayMetrics.heightPixels * 0.48f).toInt().coerceIn((280 * d).toInt(), (440 * d).toInt())
                    wv.visibility = View.VISIBLE; wv.alpha = 1f; wv.isFocusable = true; wv.isFocusableInTouchMode = true
                    webViewHost.addView(wv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, hPx))
                    onCaptchaModeChanged(true)
                    wv.requestFocus()
                } else {
                    onCaptchaModeChanged(false)
                    val decor = activity.window?.decorView as? ViewGroup
                    val sw = activity.resources.displayMetrics.widthPixels.coerceAtLeast(720)
                    val sh = activity.resources.displayMetrics.heightPixels.coerceAtLeast(1280)
                    wv.alpha = 0f; wv.visibility = View.INVISIBLE; wv.isFocusable = false
                    decor?.addView(wv, FrameLayout.LayoutParams(sw, sh))
                }
            }
        }

        try {
            withContext(Dispatchers.Main) {
                if (activity.isFinishing || activity.isDestroyed) return@withContext
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setCookie("https://google.com", "$CONSENT_COOKIE; path=/; domain=.google.com")
                cm.setCookie("https://gemini.google.com", "$CONSENT_COOKIE; path=/; domain=.google.com")
                cm.setCookie("https://share.gemini.google", "$CONSENT_COOKIE; path=/; domain=.gemini.google")
                cm.flush()

                val wv = WebView(activity).apply {
                    alpha = 0f; visibility = View.INVISIBLE; isFocusable = false
                    settings.javaScriptEnabled = true; settings.domStorageEnabled = true
                    settings.loadsImagesAutomatically = true; settings.blockNetworkImage = false
                    settings.cacheMode = WebSettings.LOAD_DEFAULT; settings.userAgentString = DESKTOP_UA
                    cm.setAcceptThirdPartyCookies(this, true)
                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, startUrl: String?, favicon: android.graphics.Bitmap?) {
                            mainFrameErr.set(null)
                        }
                        override fun onPageFinished(view: WebView?, loadedUrl: String?) { pageFinished.set(true) }
                        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                            if (request?.isForMainFrame == true) mainFrameErr.set(error?.description?.toString() ?: "Ошибка загрузки страницы")
                        }
                    }
                }
                val sw = activity.resources.displayMetrics.widthPixels.coerceAtLeast(720)
                val sh = activity.resources.displayMetrics.heightPixels.coerceAtLeast(1280)
                val decor = activity.window?.decorView as? ViewGroup
                if (decor != null) decor.addView(wv, FrameLayout.LayoutParams(sw, sh)) else wv.layout(0, 0, sw, sh)
                webViewRef.set(wv)
                wv.loadUrl(url)
            }

            var bestTitle = ""; var bestMessages = emptyList<Pair<String, String>>()
            var lastTotalChars = -1; var stableTicks = 0; var consentTicks = 0; var scrollSteps = 0
            if (webViewRef.get() == null) return Result.failure(Exception("Экран импорта закрыт"))
            var everHitCaptcha = false
            var deadlineMs = android.os.SystemClock.uptimeMillis() + 45_000L

            while (currentCoroutineContext().isActive && android.os.SystemClock.uptimeMillis() < deadlineMs) {
                if (activity.isFinishing || activity.isDestroyed) break
                delay(if (captchaVisible) 900L else 700L)
                if (activity.isFinishing || activity.isDestroyed) break
                val wv = webViewRef.get() ?: break
                val err = mainFrameErr.get()
                if (err != null && bestMessages.isEmpty() && !captchaVisible) {
                    val friendly = if (err.contains("NAME_NOT_RESOLVED", true) || err.contains("INTERNET_DISCONNECTED", true)) {
                        "Нет связи с Gemini (проверь интернет или VPN/прокси)"
                    } else "Ошибка загрузки страницы: $err"
                    return Result.failure(Exception(friendly))
                }
                val rawJson = evalJs(wv, DOM_EXTRACTOR_JS) ?: continue
                val obj = try {
                    val unquoted = JSONTokener(rawJson).nextValue() as? String ?: continue
                    JSONObject(unquoted)
                } catch (_: Exception) { continue }

                when (obj.optString("status", "")) {
                    "geo" -> return Result.failure(Exception("Gemini недоступен в этом регионе — включи VPN/прокси"))
                    "not_found" -> return Result.failure(Exception("Чат по этой ссылке не найден или доступ закрыт"))
                    "login" -> return Result.failure(Exception("Ссылка требует входа в аккаунт — сделай ссылку публичной в Gemini"))
                    "captcha" -> {
                        val hasWidget = obj.optBoolean("hasCaptcha", false)
                        if (!everHitCaptcha) { everHitCaptcha = true; deadlineMs = android.os.SystemClock.uptimeMillis() + 120_000L }
                        if (webViewHost != null) {
                            setInteractiveMode(true)
                            onProgress(if (hasWidget) "Пройди капчу Google ниже — импорт продолжится сам" else "Google заблокировал IP (sorry/index). Смени узел VPN/прокси или пройди проверку ниже")
                            continue
                        } else {
                            return Result.failure(Exception("Google заблокировал запрос (google.com/sorry) — смени узел VPN/прокси"))
                        }
                    }
                    "consent" -> {
                        consentTicks++
                        if (consentTicks >= 3 && webViewHost != null) {
                            setInteractiveMode(true)
                            onProgress("Нажми «Принять» на экране Google ниже...")
                        } else onProgress("Прохожу экран согласия Google...")
                        continue
                    }
                }

                if (captchaVisible) {
                    setInteractiveMode(false)
                    deadlineMs = android.os.SystemClock.uptimeMillis() + 45_000L
                    onProgress("Проверка пройдена! Загружаю сообщения...")
                }

                val t = cleanTitle(obj.optString("title", ""))
                if (t.isNotEmpty()) bestTitle = t

                val turnsArr = obj.optJSONArray("turns")
                val scrolledMore = obj.optBoolean("scrolledMore", false)
                if (scrolledMore) scrollSteps++
                if (turnsArr != null && turnsArr.length() > 0) {
                    val parsed = mutableListOf<Pair<String, String>>()
                    for (i in 0 until turnsArr.length()) {
                        val item = turnsArr.optJSONObject(i) ?: continue
                        val role = item.optString("role", "")
                        val txt = item.optString("text", "").trim()
                        if ((role == "user" || role == "agent") && txt.isNotEmpty()) parsed.add(role to txt)
                    }
                    if (parsed.isNotEmpty()) {
                        val merged = mergeTurnLists(bestMessages, parsed)
                        val totalChars = merged.sumOf { it.second.length }
                        if (totalChars == lastTotalChars && merged.size == bestMessages.size) {
                            if (!scrolledMore) stableTicks++
                        } else {
                            stableTicks = 0; lastTotalChars = totalChars; bestMessages = merged
                            onProgress("Найдено сообщений: ${merged.size}" + if (scrolledMore) " (прокручиваю...)" else "")
                            if (deadlineMs - android.os.SystemClock.uptimeMillis() < 12_000L && scrollSteps < 60) {
                                deadlineMs = android.os.SystemClock.uptimeMillis() + 12_000L
                            }
                        }
                        if (!scrolledMore && ((pageFinished.get() && stableTicks >= 2) || stableTicks >= 3)) break
                    }
                }
            }

            if (bestMessages.isEmpty()) {
                val msg = if (everHitCaptcha) "Проверка Google (sorry/index) не пройдена — смени узел VPN/прокси." else "Не удалось извлечь сообщения по ссылке. Проверь VPN и публичность ссылки."
                return Result.failure(Exception(msg))
            }
            val finalUrl = withContext(Dispatchers.Main) { webViewRef.get()?.url ?: url }
            return Result.success(buildImportedChat(bestTitle, bestMessages, finalUrl, method = if (everHitCaptcha) "WebView+Captcha" else "WebView"))
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                if (captchaVisible) onCaptchaModeChanged(false)
                webViewRef.getAndSet(null)?.let { wv ->
                    try { wv.stopLoading() } catch (_: Exception) {}
                    try { wv.loadUrl("about:blank") } catch (_: Exception) {}
                    try { wv.clearHistory() } catch (_: Exception) {}
                    try { wv.removeAllViews() } catch (_: Exception) {}
                    try { (wv.parent as? ViewGroup)?.removeView(wv) } catch (_: Exception) {}
                    try { wv.destroy() } catch (_: Exception) {}
                }
            }
        }
    }

    private suspend fun evalJs(webView: WebView, script: String): String? = withContext(Dispatchers.Main) {
        withTimeoutOrNull(3500L) {
            suspendCancellableCoroutine { cont ->
                try {
                    webView.evaluateJavascript(script) { value ->
                        if (cont.isActive) cont.resume(value)
                    }
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    private fun buildImportedChat(
        rawTitle: String,
        pairs: List<Pair<String, String>>,
        sourceUrl: String,
        method: String
    ): ImportedGeminiChat {
        val baseTs = System.currentTimeMillis() - (pairs.size * 1000L)
        val msgs = pairs.mapIndexed { idx, (role, body) ->
            val isUser = role == "user"
            ChatMessage(
                role = if (isUser) "user" else "agent",
                header = if (isUser) "" else "Gemini",
                body = body,
                detailedLogs = if (!isUser && idx <= 1) "[IMPORT] Импортировано из Gemini ($method): $sourceUrl" else "",
                timestamp = baseTs + idx * 1000L
            )
        }
        val title = rawTitle.ifBlank {
            val firstUser = msgs.firstOrNull { it.role == "user" }?.body
                ?.replace("\n", " ")?.replace(TITLE_WS_REGEX, " ")?.trim().orEmpty()
            if (firstUser.length > 38) firstUser.take(38) + "…" else firstUser.ifEmpty { "Импорт из Gemini" }
        }
        return ImportedGeminiChat(
            title = title,
            messages = msgs,
            sourceUrl = sourceUrl,
            method = method
        )
    }

    // Без символа доллара, чтобы не конфликтовать с интерполяцией Kotlin
    private val DOM_EXTRACTOR_JS = """
        (function() {
          try {
            var href = String(location.href || '');
            var bodyTxt = String((document.body && document.body.innerText) || '');
            var low = bodyTxt.toLowerCase();

            if (href.indexOf('/sorry') >= 0 || low.indexOf('unusual traffic') >= 0 || low.indexOf('подозрительный трафик') >= 0) {
              var hasCaptcha = !!document.querySelector('iframe[src*="recaptcha"], .g-recaptcha, #captcha-form, input[name="captcha"], #recaptcha');
              return JSON.stringify({ status: 'captcha', hasCaptcha: hasCaptcha, title: '', turns: [], scrolledMore: false });
            }
            if (href.indexOf('consent.google.com') >= 0) {
              var btns = document.querySelectorAll('button, input[type="submit"]');
              for (var i = 0; i < btns.length; i++) {
                var t = String(btns[i].innerText || btns[i].value || '').toLowerCase();
                if (t.indexOf('accept') >= 0 || t.indexOf('agree') >= 0 || t.indexOf('принять') >= 0) { btns[i].click(); break; }
              }
              return JSON.stringify({ status: 'consent', hasCaptcha: false, title: '', turns: [], scrolledMore: false });
            }
            if (href.indexOf('accounts.google.com') >= 0) return JSON.stringify({ status: 'login', hasCaptcha: false, title: '', turns: [], scrolledMore: false });
            if (low.indexOf('not available in your country') >= 0 || low.indexOf('isn\'t available in your country') >= 0 || low.indexOf('недоступно в вашей стране') >= 0)
              return JSON.stringify({ status: 'geo', hasCaptcha: false, title: '', turns: [], scrolledMore: false });
            if (low.indexOf('conversation not found') >= 0 || low.indexOf('can\'t find that page') >= 0 || low.indexOf('не удалось найти') >= 0)
              return JSON.stringify({ status: 'not_found', hasCaptcha: false, title: '', turns: [], scrolledMore: false });

            function collectDeep(root, sel, acc) {
              if (!root) return;
              try { var l = root.querySelectorAll(sel); for (var i = 0; i < l.length; i++) acc.push(l[i]); } catch (e) {}
              var all = root.querySelectorAll ? root.querySelectorAll('*') : [];
              for (var j = 0; j < all.length; j++) if (all[j].shadowRoot) collectDeep(all[j].shadowRoot, sel, acc);
            }
            function pick(root, sels) {
              for (var i = 0; i < sels.length; i++) {
                var f = root.querySelector && root.querySelector(sels[i]);
                if (f) return f;
              }
              return null;
            }
            function nodeToMd(el, isUser) {
              if (!el) return '';
              var cl = el.cloneNode(true);
              var pres = cl.querySelectorAll('pre');
              for (var p = 0; p < pres.length; p++) {
                var box = pres[p].closest && pres[p].closest('code-block, .code-block');
                var lg = '';
                if (box) {
                  var sp = box.querySelector('.code-block-decoration span, .header-formatted span');
                  if (sp) lg = String(sp.textContent || '').trim().split(/\s+/)[0].replace(/[^a-zA-Z0-9_+-]/g, '');
                }
                var cd = pres[p].querySelector('code');
                if (!lg && cd && cd.className) {
                  var m = String(cd.className).match(/language-([a-zA-Z0-9_+-]+)/);
                  if (m) lg = m[1];
                }
                if (lg) pres[p].setAttribute('data-lang', lg);
              }
              var junk = cl.querySelectorAll('button, svg, mat-icon, style, script, noscript, .response-footer, .buttons-container, .code-block-decoration, .header-formatted, .cdk-visually-hidden, .sr-only, .visually-hidden, [aria-hidden="true"], model-thoughts, .thoughts-container, .table-footer');
              for (var i = 0; i < junk.length; i++) if (junk[i].parentNode) junk[i].parentNode.removeChild(junk[i]);
              var cbs = [];
              function wrapIn(txt, mk) {
                if (!txt || !txt.trim()) return txt || '';
                var ld = txt.match(/^\s*/)[0], tr = txt.match(/\s*$/)[0];
                return ld + mk + txt.trim() + mk + tr;
              }
              function kids(n, d) {
                var r = '';
                for (var k = 0; k < n.childNodes.length; k++) r += walk(n.childNodes[k], d);
                return r;
              }
              function walk(n, d) {
                if (!n) return '';
                if (n.nodeType === 3) return String(n.nodeValue || '').replace(/[\t\r\n]+/g, ' ').replace(/ {2,}/g, ' ');
                if (n.nodeType !== 1) return '';
                var t = String(n.tagName || '').toLowerCase();
                if (t === 'br') return '\n';
                if (t === 'hr') return '\n\n---\n\n';
                if (t === 'pre') {
                  var c = String(n.textContent || '').replace(/\r/g, '').replace(/^\n+|\n+$/g, '');
                  if (!c) return '';
                  var idx = cbs.length;
                  cbs.push('```' + (n.getAttribute('data-lang') || '') + '\n' + c + '\n```');
                  return '\n\n@@CB' + idx + '@@\n\n';
                }
                if (t === 'code') {
                  var ct = String(n.textContent || '').replace(/\r?\n/g, ' ').trim();
                  if (!ct) return '';
                  var bt = ct.indexOf('`') >= 0 ? '``' : '`';
                  return bt + ct + bt;
                }
                if (t === 'strong' || t === 'b') return wrapIn(kids(n, d), '**');
                if (t === 'em' || t === 'i') return wrapIn(kids(n, d), '*');
                if (t === 'del' || t === 's') return wrapIn(kids(n, d), '~~');
                if (t === 'a') {
                  var at = kids(n, d).trim(), hr = n.getAttribute('href') || '';
                  return (hr && /^https?:\/\//i.test(hr) && at && at !== hr) ? ('[' + at + '](' + hr + ')') : (at || hr);
                }
                if (/^h[1-6]$/.test(t)) {
                  var ht = kids(n, d).trim();
                  return ht ? ('\n\n' + '######'.slice(0, Number(t[1])) + ' ' + ht + '\n\n') : '';
                }
                if (t === 'blockquote') {
                  var bq = kids(n, d).trim();
                  return bq ? ('\n\n' + bq.split('\n').map(function(l) { return '> ' + l; }).join('\n') + '\n\n') : '';
                }
                if (t === 'table') {
                  var rows = [], trs = n.querySelectorAll('tr');
                  for (var r = 0; r < trs.length; r++) {
                    var cs = trs[r].querySelectorAll('th, td'), row = [];
                    for (var c2 = 0; c2 < cs.length; c2++) {
                      var v = kids(cs[c2], 0).trim().replace(/\n+/g, '<br>').replace(/\|/g, '\\|');
                      row.push(v.replace(/^(?:<br>)+|(?:<br>)+$/g, ''));
                    }
                    if (row.length) rows.push(row);
                  }
                  if (!rows.length) return '';
                  var cols = 0;
                  for (var r2 = 0; r2 < rows.length; r2++) if (rows[r2].length > cols) cols = rows[r2].length;
                  var md = [];
                  for (var r3 = 0; r3 < rows.length; r3++) {
                    while (rows[r3].length < cols) rows[r3].push('');
                    md.push('| ' + rows[r3].join(' | ') + ' |');
                    if (r3 === 0) md.push('| ' + rows[0].map(function() { return '---'; }).join(' | ') + ' |');
                  }
                  return '\n\n' + md.join('\n') + '\n\n';
                }
                if (t === 'ul' || t === 'ol') {
                  var st = parseInt(n.getAttribute('start') || '1', 10) || 1;
                  var ind = new Array(d + 1).join('  '), out = [], ix = 0;
                  for (var li = 0; li < n.children.length; li++) {
                    if (String(n.children[li].tagName || '').toLowerCase() !== 'li') continue;
                    var it = kids(n.children[li], d + 1).trim().replace(/\n{3,}/g, '\n\n');
                    if (!it) continue;
                    var pr = (t === 'ol') ? ((st + ix) + '. ') : '- ';
                    ix++;
                    out.push(ind + pr + it.replace(/\n/g, '\n' + ind + '  '));
                  }
                  return out.length ? ((d ? '\n' : '\n\n') + out.join('\n') + (d ? '' : '\n\n')) : '';
                }
                if (t === 'li') return '\n- ' + kids(n, d + 1).trim();
                var bd = kids(n, d);
                if (t === 'p') return bd.trim() ? ('\n\n' + bd.trim() + '\n\n') : '';
                if (t === 'div' || t === 'section' || t === 'article') {
                  if (!bd.trim()) return '';
                  return (bd[0] === '\n' ? '' : '\n') + bd + (bd[bd.length - 1] === '\n' ? '' : '\n');
                }
                return bd;
              }
              var res = walk(cl, 0).replace(/\r/g, '').replace(/[ \t]+\n/g, '\n').replace(/\n[ \t]+(?![-*0-9> ])/g, '\n').replace(/\n{3,}/g, '\n\n').trim();
              for (var b = 0; b < cbs.length; b++) res = res.split('@@CB' + b + '@@').join(cbs[b]);
              if (isUser) {
                res = res.replace(/^(?:Ваш запрос|You said)\s*[:：]?\s*/i, '').trim();
                var ell = res.indexOf('…');
                if (ell >= 16) {
                  var pre = res.slice(0, ell).trim(), tail = res.slice(ell + 1).trim();
                  if (pre.length >= 16 && tail.indexOf(pre) === 0) res = tail;
                }
              }
              return res;
            }

            var turns = [];
            function pushTurn(role, text) {
              var c = String(text || '').trim();
              if (!c) return;
              if (turns.length > 0 && turns[turns.length - 1].role === role && turns[turns.length - 1].text === c) return;
              turns.push({ role: role, text: c });
            }

            var boxes = [];
            collectDeep(document, 'share-turn-viewer, .conversation-container, conversation-container', boxes);
            for (var c = 0; c < boxes.length; c++) {
              var uEl = pick(boxes[c], ['.query-text', 'user-query-content', 'user-query']);
              var mEl = pick(boxes[c], ['message-content', '.markdown', 'model-response']);
              if (uEl) pushTurn('user', nodeToMd(uEl, true));
              if (mEl) pushTurn('agent', nodeToMd(mEl, false));
            }
            if (turns.length === 0) {
              var flat = [];
              collectDeep(document, 'user-query, model-response, user-query-content, message-content', flat);
              for (var f = 0; f < flat.length; f++) {
                var tag = String(flat[f].tagName || '').toLowerCase();
                if (tag === 'user-query' || tag === 'user-query-content') pushTurn('user', nodeToMd(pick(flat[f], ['.query-text', '.query-content']) || flat[f], true));
                else if (tag === 'model-response' || tag === 'message-content') pushTurn('agent', nodeToMd(pick(flat[f], ['message-content', '.markdown', '.model-response-text']) || flat[f], false));
              }
            }

            var scrolledMore = false;
            if (turns.length > 0) {
              var scrollers = [];
              collectDeep(document, 'infinite-scroller, [class*="scroller"], main, [role="main"]', scrollers);
              if (document.scrollingElement) scrollers.push(document.scrollingElement);
              if (document.documentElement) scrollers.push(document.documentElement);
              if (document.body) scrollers.push(document.body);
              for (var s = 0; s < scrollers.length; s++) {
                var el = scrollers[s];
                if (!el) continue;
                var sh = el.scrollHeight || 0, ch = el.clientHeight || 0, st = el.scrollTop || 0;
                if (sh > ch + 100 && (st + ch) < (sh - 50)) {
                  el.scrollTop = Math.min(sh, st + Math.max(900, Math.floor(ch * 1.4)));
                  if (el.scrollTop > st + 10) { scrolledMore = true; break; }
                }
              }
            }

            var h1 = document.querySelector('h1, .conversation-title');
            return JSON.stringify({ status: turns.length > 0 ? 'ok' : 'loading', hasCaptcha: false, title: String((h1 && h1.innerText) || document.title || '').trim(), turns: turns, scrolledMore: scrolledMore });
          } catch (err) {
            return JSON.stringify({ status: 'loading', hasCaptcha: false, title: '', turns: [], scrolledMore: false });
          }
        })();
    """.trimIndent()
}
