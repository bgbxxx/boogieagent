package com.boogie.agent

import android.annotation.SuppressLint
import android.view.View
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

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun extractShareUrl(raw: String): String? {
        val m = SHARE_URL_REGEX.find(raw.trim()) ?: return null
        val matched = m.value.trim().trimEnd('.', ',', ')', ']', '>', '"', '\'')
        return if (matched.startsWith("http://", ignoreCase = true) || matched.startsWith("https://", ignoreCase = true)) {
            matched
        } else {
            "https://$matched"
        }
    }

    suspend fun importFromLink(
        activity: AppCompatActivity,
        rawInput: String,
        onProgress: (String) -> Unit = {}
    ): Result<ImportedGeminiChat> {
        val startUrl = extractShareUrl(rawInput)
            ?: return Result.failure(IllegalArgumentException("Вставь ссылку вида g.co/gemini/share/... или gemini.google.com/share/..."))

        onProgress("Загружаю ссылку Gemini...")
        val httpOutcome = fetchViaHttp(startUrl)
        if (httpOutcome.chat != null) {
            return Result.success(httpOutcome.chat)
        }
        if (httpOutcome.fatalError != null) {
            return Result.failure(Exception(httpOutcome.fatalError))
        }

        val targetUrl = httpOutcome.resolvedUrl.ifBlank { startUrl }
        onProgress("Загружаю переписку через WebView...")
        return fetchViaWebView(activity, targetUrl, onProgress)
    }

    private data class HttpOutcome(
        val chat: ImportedGeminiChat? = null,
        val resolvedUrl: String = "",
        val fatalError: String? = null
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

            httpClient.newCall(req).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                val code = resp.code
                val html = resp.body?.string().orEmpty()
                val low = html.lowercase()

                if (code == 404) {
                    return@withContext HttpOutcome(fatalError = "Чат по ссылке не найден (HTTP 404) — возможно, доступ закрыт")
                }
                if (code == 403 && (low.contains("not available in your country") || low.contains("isn't available in your country") || low.contains("unsupported region"))) {
                    return@withContext HttpOutcome(fatalError = "Gemini недоступен в этом регионе — включи VPN/прокси")
                }
                if (finalUrl.contains("accounts.google.com", ignoreCase = true)) {
                    return@withContext HttpOutcome(fatalError = "Ссылка требует входа в Google — убедись, что чат опубликован как публичная ссылка")
                }
                if (low.contains("not available in your country") || low.contains("isn't available in your country") || low.contains("недоступно в вашей стране")) {
                    return@withContext HttpOutcome(fatalError = "Gemini недоступен в этом регионе — включи VPN/прокси")
                }
                if (!resp.isSuccessful || html.isBlank()) {
                    return@withContext HttpOutcome(resolvedUrl = finalUrl)
                }

                val title = extractHtmlTitle(html)
                val parsed = parseAfInitDataCallbacks(html)
                if (parsed.isNotEmpty()) {
                    val chat = buildImportedChat(title, parsed, finalUrl, method = "HTTP/SSR")
                    return@withContext HttpOutcome(chat = chat, resolvedUrl = finalUrl)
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
        val og = Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)
            ?: Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)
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

    // -----------------------------------------------------------------
    // STAGE 2: Offscreen WebView DOM Extractor (универсальный фоллбэк)
    // -----------------------------------------------------------------
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetchViaWebView(
        activity: AppCompatActivity,
        url: String,
        onProgress: (String) -> Unit
    ): Result<ImportedGeminiChat> {
        val pageFinished = AtomicBoolean(false)
        val mainFrameErr = AtomicReference<String?>(null)
        val webViewRef = AtomicReference<WebView?>(null)
        val parentRef = AtomicReference<ViewGroup?>(null)

        try {
            withContext(Dispatchers.Main) {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setCookie("https://google.com", "$CONSENT_COOKIE; path=/; domain=.google.com")
                cm.setCookie("https://gemini.google.com", "$CONSENT_COOKIE; path=/; domain=.google.com")
                cm.setCookie("https://share.gemini.google", "$CONSENT_COOKIE; path=/; domain=.gemini.google")
                cm.flush()

                val wv = WebView(activity).apply {
                    alpha = 0f
                    visibility = View.INVISIBLE
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.loadsImagesAutomatically = false
                    settings.blockNetworkImage = true
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    settings.userAgentString = DESKTOP_UA
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                            pageFinished.set(true)
                        }
                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) {
                            if (request?.isForMainFrame == true) {
                                mainFrameErr.set(error?.description?.toString() ?: "Ошибка загрузки страницы")
                            }
                        }
                    }
                }
                val decor = activity.window?.decorView as? ViewGroup
                if (decor != null) {
                    decor.addView(wv, ViewGroup.LayoutParams(1, 1))
                    parentRef.set(decor)
                } else {
                    wv.layout(0, 0, 1080, 1920)
                }
                webViewRef.set(wv)
                wv.loadUrl(url)
            }

            var bestTitle = ""
            var bestMessages = emptyList<Pair<String, String>>()
            var lastTotalChars = -1
            var stableTicks = 0
            val deadlineMs = System.currentTimeMillis() + 20_000L

            while (kotlinx.coroutines.currentCoroutineContext().isActive && System.currentTimeMillis() < deadlineMs) {
                delay(650L)
                val wv = webViewRef.get() ?: break
                val err = mainFrameErr.get()
                if (err != null && bestMessages.isEmpty()) {
                    val friendly = if (err.contains("NAME_NOT_RESOLVED", ignoreCase = true) || err.contains("INTERNET_DISCONNECTED", ignoreCase = true)) {
                        "Нет связи с Gemini (проверь интернет или VPN/прокси)"
                    } else {
                        "Ошибка загрузки страницы: $err"
                    }
                    return Result.failure(Exception(friendly))
                }

                val rawJson = evalJs(wv, DOM_EXTRACTOR_JS) ?: continue
                val obj = try {
                    val unquoted = JSONTokener(rawJson).nextValue() as? String ?: continue
                    JSONObject(unquoted)
                } catch (_: Exception) {
                    continue
                }

                when (obj.optString("status", "")) {
                    "geo" -> return Result.failure(Exception("Gemini недоступен в этом регионе — включи VPN/прокси"))
                    "not_found" -> return Result.failure(Exception("Чат по этой ссылке не найден или доступ закрыт"))
                    "login" -> return Result.failure(Exception("Ссылка требует входа в аккаунт — сделай ссылку публичной в Gemini"))
                    "consent" -> {
                        onProgress("Прохожу экран согласия Google...")
                        continue
                    }
                }

                val t = cleanTitle(obj.optString("title", ""))
                if (t.isNotEmpty()) bestTitle = t

                val turnsArr = obj.optJSONArray("turns")
                if (turnsArr != null && turnsArr.length() > 0) {
                    val parsed = mutableListOf<Pair<String, String>>()
                    var totalChars = 0
                    for (i in 0 until turnsArr.length()) {
                        val item = turnsArr.optJSONObject(i) ?: continue
                        val role = item.optString("role", "")
                        val txt = item.optString("text", "").trim()
                        if ((role == "user" || role == "agent") && txt.isNotEmpty()) {
                            parsed.add(role to txt)
                            totalChars += txt.length
                        }
                    }
                    if (parsed.isNotEmpty()) {
                        if (totalChars == lastTotalChars && parsed.size == bestMessages.size) {
                            stableTicks++
                        } else {
                            stableTicks = 0
                            lastTotalChars = totalChars
                            bestMessages = parsed
                            onProgress("Найдено сообщений: ${parsed.size}...")
                        }
                        if ((pageFinished.get() && stableTicks >= 2) || stableTicks >= 3) {
                            break
                        }
                    }
                }
            }

            if (bestMessages.isEmpty()) {
                return Result.failure(Exception("Не удалось извлечь сообщения по ссылке. Проверь VPN и что ссылка открывается публично в браузере."))
            }
            val finalUrl = withContext(Dispatchers.Main) { webViewRef.get()?.url ?: url }
            return Result.success(buildImportedChat(bestTitle, bestMessages, finalUrl, method = "WebView"))
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                val wv = webViewRef.getAndSet(null)
                val parent = parentRef.getAndSet(null)
                if (wv != null) {
                    try { wv.stopLoading() } catch (_: Exception) {}
                    try { parent?.removeView(wv) } catch (_: Exception) {}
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
                ?.replace("\n", " ")?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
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

            if (href.indexOf('consent.google.com') >= 0) {
              var btns = document.querySelectorAll('button, input[type="submit"]');
              for (var i = 0; i < btns.length; i++) {
                var t = String(btns[i].innerText || btns[i].value || '').toLowerCase();
                if (t.indexOf('accept') >= 0 || t.indexOf('agree') >= 0 || t.indexOf('принять') >= 0) {
                  btns[i].click();
                  break;
                }
              }
              return JSON.stringify({ status: 'consent', title: '', turns: [] });
            }

            if (href.indexOf('accounts.google.com') >= 0) {
              return JSON.stringify({ status: 'login', title: '', turns: [] });
            }
            if (low.indexOf('not available in your country') >= 0 || low.indexOf('isn\'t available in your country') >= 0 || low.indexOf('недоступно в вашей стране') >= 0) {
              return JSON.stringify({ status: 'geo', title: '', turns: [] });
            }
            if (low.indexOf('conversation not found') >= 0 || low.indexOf('can\'t find that page') >= 0 || low.indexOf('не удалось найти') >= 0) {
              return JSON.stringify({ status: 'not_found', title: '', turns: [] });
            }

            function collectDeep(root, selector, acc) {
              if (!root) return;
              try {
                var list = root.querySelectorAll(selector);
                for (var i = 0; i < list.length; i++) acc.push(list[i]);
              } catch (e) {}
              var all = root.querySelectorAll ? root.querySelectorAll('*') : [];
              for (var j = 0; j < all.length; j++) {
                if (all[j].shadowRoot) collectDeep(all[j].shadowRoot, selector, acc);
              }
            }

            function nodeToText(el) {
              if (!el) return '';
              var clone = el.cloneNode(true);
              var junk = clone.querySelectorAll('button, svg, mat-icon, style, script, .response-footer, .buttons-container, .code-block-decoration, .header-formatted, [aria-hidden="true"]');
              for (var i = 0; i < junk.length; i++) {
                if (junk[i].parentNode) junk[i].parentNode.removeChild(junk[i]);
              }
              var pres = clone.querySelectorAll('pre');
              for (var p = 0; p < pres.length; p++) {
                var codeTxt = String(pres[p].textContent || '').trim();
                if (codeTxt) {
                  var marker = document.createTextNode('\n```\n' + codeTxt + '\n```\n');
                  pres[p].parentNode.replaceChild(marker, pres[p]);
                }
              }
              var raw = String(clone.innerText || clone.textContent || '');
              return raw.replace(/\r/g, '').replace(/\n{3,}/g, '\n\n').trim();
            }

            var turns = [];
            var seen = {};
            function pushTurn(role, text) {
              var clean = String(text || '').trim();
              if (!clean) return;
              var key = role + '|' + clean.slice(0, 120) + '|' + clean.length;
              if (seen[key]) return;
              seen[key] = true;
              turns.push({ role: role, text: clean });
            }

            var containers = [];
            collectDeep(document, 'share-turn-viewer, .conversation-container, conversation-container', containers);
            for (var c = 0; c < containers.length; c++) {
              var box = containers[c];
              var uEl = box.querySelector('user-query-content, .query-text, user-query');
              var mEl = box.querySelector('message-content, .markdown, model-response');
              if (uEl) pushTurn('user', nodeToText(uEl));
              if (mEl) pushTurn('agent', nodeToText(mEl));
            }

            if (turns.length === 0) {
              var flat = [];
              collectDeep(document, 'user-query, model-response, user-query-content, message-content', flat);
              for (var f = 0; f < flat.length; f++) {
                var tag = String(flat[f].tagName || '').toLowerCase();
                if (tag === 'user-query' || tag === 'user-query-content') {
                  var qInner = flat[f].querySelector ? (flat[f].querySelector('.query-text, .query-content') || flat[f]) : flat[f];
                  pushTurn('user', nodeToText(qInner));
                } else if (tag === 'model-response' || tag === 'message-content') {
                  var mInner = flat[f].querySelector ? (flat[f].querySelector('.markdown, .model-response-text') || flat[f]) : flat[f];
                  pushTurn('agent', nodeToText(mInner));
                }
              }
            }

            var h1 = document.querySelector('h1, .conversation-title');
            var pageTitle = String((h1 && h1.innerText) || document.title || '').trim();
            return JSON.stringify({
              status: turns.length > 0 ? 'ok' : 'loading',
              title: pageTitle,
              turns: turns
            });
          } catch (err) {
            return JSON.stringify({ status: 'loading', title: '', turns: [] });
          }
        })();
    """.trimIndent()
}
