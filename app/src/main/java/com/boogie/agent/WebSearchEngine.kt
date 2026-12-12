package com.boogie.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class WebSearchHit(
    val title: String,
    val snippet: String,
    val url: String,
    val engine: String,
    val date: String = ""
)

data class WebSearchResponse(
    val query: String,
    val hits: List<WebSearchHit>,
    val enginesUsed: List<String>
)

object WebSearchEngine {

    private const val UA =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val ITEM_REGEX = Regex("""<item\b[^>]*>(.*?)</item>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val DDG_LINK_REGEX = Regex(
        """<a[^>]+class=['"][^'"]*result-link[^'"]*['"][^>]*href=['"]([^'"]+)['"][^>]*>(.*?)</a>|<a[^>]+href=['"]([^'"]+)['"][^>]*class=['"][^'"]*result-link[^'"]*['"][^>]*>(.*?)</a>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val DDG_SNIPPET_REGEX = Regex(
        """<td[^>]+class=['"][^'"]*result-snippet[^'"]*['"][^>]*>(.*?)</td>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
    private val NUM_ENTITY_REGEX = Regex("""&#(\d+);""")
    private val HEX_ENTITY_REGEX = Regex("""&#x([0-9a-fA-F]+);""")
    private val MULTI_WS_REGEX = Regex("""\s+""")

    suspend fun search(
        query: String,
        maxResults: Int = 8,
        log: ((String) -> Unit)? = null
    ): WebSearchResponse = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim().replace(MULTI_WS_REGEX, " ").take(180)
        if (cleanQuery.isEmpty()) {
            return@withContext WebSearchResponse(cleanQuery, emptyList(), emptyList())
        }

        val startMs = System.currentTimeMillis()
        val combined = mutableListOf<WebSearchHit>()
        val engines = LinkedHashSet<String>()

        coroutineScope {
            val bingWebDef = async { withTimeoutOrNull(4500L) { fetchRss(buildBingWebRssUrl(cleanQuery), "Bing") } ?: emptyList() }
            val bingNewsDef = async { withTimeoutOrNull(4500L) { fetchRss(buildBingNewsRssUrl(cleanQuery), "BingNews") } ?: emptyList() }
            val gNewsDef = async { withTimeoutOrNull(4500L) { fetchRss(buildGoogleNewsRssUrl(cleanQuery), "GNews") } ?: emptyList() }
            val ddgDef = async { withTimeoutOrNull(4500L) { fetchDuckDuckGoLite(cleanQuery) } ?: emptyList() }

            val buckets = listOf(
                bingNewsDef.await(),
                gNewsDef.await(),
                bingWebDef.await(),
                ddgDef.await()
            )
            // Собираем сбалансированно: сначала по 2 лучших с каждого движка, затем остаток
            for (round in 0 until 4) {
                for (b in buckets) {
                    val hit = b.getOrNull(round) ?: continue
                    combined.add(hit)
                    engines.add(hit.engine)
                }
            }
        }

        if (combined.size < 2) {
            val wikiHits = withTimeoutOrNull(3500L) { fetchWikipedia(cleanQuery) } ?: emptyList()
            for (h in wikiHits) {
                combined.add(h)
                engines.add(h.engine)
            }
        }

        val seenKeys = HashSet<String>()
        val deduped = mutableListOf<WebSearchHit>()
        for (h in combined) {
            val titleKey = h.title.lowercase().replace(Regex("""[^\p{L}\p{N}]+"""), "").take(48)
            val urlKey = h.url.substringBefore("?").lowercase().trimEnd('/')
            val key = if (titleKey.length >= 8) titleKey else urlKey
            if (key.isEmpty() || !seenKeys.add(key)) continue
            deduped.add(h)
            if (deduped.size >= maxResults) break
        }

        val durMs = System.currentTimeMillis() - startMs
        log?.invoke("[WEB-SEARCH] \"$cleanQuery\" -> ${deduped.size} рез. за ${durMs}ms (${engines.joinToString("+").ifEmpty { "none" }})")
        WebSearchResponse(cleanQuery, deduped, engines.toList())
    }

    fun formatForPrompt(resp: WebSearchResponse): String {
        if (resp.hits.isEmpty()) {
            return "Поиск в интернете по запросу «${resp.query}» не вернул результатов."
        }
        return buildString {
            appendLine("РЕЗУЛЬТАТЫ ПОИСКА В ИНТЕРНЕТЕ по запросу «${resp.query}»:")
            resp.hits.forEachIndexed { idx, h ->
                val datePart = if (h.date.isNotBlank()) " [${h.date}]" else ""
                appendLine("${idx + 1}. ${h.title}$datePart (${h.engine})")
                if (h.snippet.isNotBlank()) {
                    appendLine("   ${h.snippet}")
                }
                if (h.url.isNotBlank()) {
                    appendLine("   URL: ${h.url}")
                }
            }
        }.trim()
    }

    private fun buildBingWebRssUrl(query: String): String {
        val q = URLEncoder.encode(query, "UTF-8")
        return "https://www.bing.com/search?q=$q&format=rss&cc=RU&setlang=ru"
    }

    private fun buildBingNewsRssUrl(query: String): String {
        val q = URLEncoder.encode(query, "UTF-8")
        return "https://www.bing.com/news/search?q=$q&format=rss&cc=RU&setlang=ru"
    }

    private fun buildGoogleNewsRssUrl(query: String): String {
        val q = URLEncoder.encode(query, "UTF-8")
        return "https://news.google.com/rss/search?q=$q&hl=ru&gl=RU&ceid=RU:ru"
    }

    private fun fetchRss(url: String, engine: String): List<WebSearchHit> {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Accept", "application/rss+xml, application/xml, text/xml, */*")
                .header("Accept-Language", "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val xml = resp.body?.string().orEmpty()
                if (xml.isBlank()) return emptyList()
                val hits = mutableListOf<WebSearchHit>()
                for (m in ITEM_REGEX.findAll(xml)) {
                    val block = m.groupValues[1]
                    val title = cleanText(extractXmlTag(block, "title")).take(160)
                    if (title.isEmpty()) continue
                    val rawLink = extractXmlTag(block, "link").trim()
                    val link = unwrapRedirectUrl(cleanText(rawLink)).take(240)
                    val desc = cleanText(extractXmlTag(block, "description")).take(320)
                    val pubDate = formatShortDate(cleanText(extractXmlTag(block, "pubDate")))
                    hits.add(
                        WebSearchHit(
                            title = title,
                            snippet = if (desc.equals(title, ignoreCase = true)) "" else desc,
                            url = link,
                            engine = engine,
                            date = pubDate
                        )
                    )
                    if (hits.size >= 5) break
                }
                hits
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun fetchDuckDuckGoLite(query: String): List<WebSearchHit> {
        return try {
            val form = FormBody.Builder()
                .add("q", query)
                .add("kl", "ru-ru")
                .build()
            val req = Request.Builder()
                .url("https://lite.duckduckgo.com/lite/")
                .header("User-Agent", UA)
                .header("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.8")
                .header("Referer", "https://lite.duckduckgo.com/")
                .post(form)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val html = resp.body?.string().orEmpty()
                if (html.isBlank()) return emptyList()
                val links = DDG_LINK_REGEX.findAll(html).toList()
                val snippets = DDG_SNIPPET_REGEX.findAll(html).map { cleanText(it.groupValues[1]) }.toList()
                val hits = mutableListOf<WebSearchHit>()
                for (i in links.indices) {
                    val m = links[i]
                    val href = m.groupValues[1].ifEmpty { m.groupValues[3] }
                    val rawTitle = m.groupValues[2].ifEmpty { m.groupValues[4] }
                    val title = cleanText(rawTitle).take(160)
                    if (title.isEmpty()) continue
                    val url = unwrapRedirectUrl(cleanText(href)).take(240)
                    val snip = snippets.getOrNull(i).orEmpty().take(320)
                    hits.add(WebSearchHit(title = title, snippet = snip, url = url, engine = "DDG"))
                    if (hits.size >= 5) break
                }
                hits
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun fetchWikipedia(query: String): List<WebSearchHit> {
        return try {
            val q = URLEncoder.encode(query, "UTF-8")
            val url = "https://ru.wikipedia.org/w/api.php?action=query&list=search&srsearch=$q&format=json&utf8=1&srlimit=3"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Niobi-Android/1.0")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val body = resp.body?.string().orEmpty()
                val arr = JSONObject(body).optJSONObject("query")?.optJSONArray("search") ?: return emptyList()
                val hits = mutableListOf<WebSearchHit>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val title = cleanText(obj.optString("title", "")).take(140)
                    val snip = cleanText(obj.optString("snippet", "")).take(300)
                    if (title.isEmpty()) continue
                    val wikiUrl = "https://ru.wikipedia.org/wiki/" + URLEncoder.encode(title.replace(" ", "_"), "UTF-8")
                    hits.add(WebSearchHit(title = title, snippet = snip, url = wikiUrl, engine = "Wiki"))
                }
                hits
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun extractXmlTag(block: String, tag: String): String {
        val r = Regex("""<$tag\b[^>]*>(.*?)</$tag>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        return r.find(block)?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun unwrapRedirectUrl(rawUrl: String): String {
        val u = rawUrl.trim()
        if (u.contains("uddg=")) {
            val enc = u.substringAfter("uddg=").substringBefore("&")
            return try { URLDecoder.decode(enc, "UTF-8") } catch (_: Exception) { u }
        }
        if (u.contains("bing.com/news/apiclick") && u.contains("url=")) {
            val enc = u.substringAfter("url=").substringBefore("&")
            return try { URLDecoder.decode(enc, "UTF-8") } catch (_: Exception) { u }
        }
        return if (u.startsWith("//")) "https:$u" else u
    }

    private fun formatShortDate(raw: String): String {
        if (raw.isBlank()) return ""
        // Например: "Sat, 12 Dec 2026 14:20:00 GMT" -> "12 Dec 2026"
        val m = Regex("""(\d{1,2}\s+[A-Za-z]{3}\s+\d{4})""").find(raw)
        return m?.groupValues?.getOrNull(1) ?: raw.take(20)
    }

    private fun cleanText(raw: String): String {
        if (raw.isBlank()) return ""
        var s = raw.replace("<![CDATA[", "").replace("]]>", "")
        s = HTML_TAG_REGEX.replace(s, " ")
        s = decodeHtmlEntities(s)
        // После первого декодирования в RSS иногда всплывают экранированные теги (&lt;a ...&gt;)
        if (s.contains('<') && s.contains('>')) {
            s = HTML_TAG_REGEX.replace(s, " ")
        }
        return s.replace(MULTI_WS_REGEX, " ").trim()
    }

    private fun decodeHtmlEntities(input: String): String {
        var s = input
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
            .replace("&laquo;", "«")
            .replace("&raquo;", "»")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
        s = NUM_ENTITY_REGEX.replace(s) { m ->
            val cp = m.groupValues[1].toIntOrNull()
            if (cp != null && cp in 32..0x10FFFF) String(Character.toChars(cp)) else " "
        }
        s = HEX_ENTITY_REGEX.replace(s) { m ->
            val cp = m.groupValues[1].toIntOrNull(16)
            if (cp != null && cp in 32..0x10FFFF) String(Character.toChars(cp)) else " "
        }
        return s
    }
}
