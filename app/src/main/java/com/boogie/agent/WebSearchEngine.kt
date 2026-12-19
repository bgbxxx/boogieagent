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

    private val client = GeminiKeyValidator.sharedHttpClient.newBuilder()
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
    private val WEATHER_QUERY_REGEX = Regex("""(погод|weather|температур|прогноз\s+погод)""", RegexOption.IGNORE_CASE)
    private val WEATHER_CITY_IN_REGEX = Regex("""(?:^|\s)(?:в|во|по|in)\s+([А-Яа-яЁёA-Za-z][А-Яа-яЁёA-Za-z\-]{2,30})""", RegexOption.IGNORE_CASE)
    private val CITY_SPLIT_REGEX = Regex("""[\s,?!.;:]+""")
    private val DEDUP_NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}]+""")
    private val SHORT_DATE_REGEX = Regex("""(\d{1,2}\s+[A-Za-z]{3}\s+\d{4})""")
    private val SCRIPT_STYLE_REGEX = Regex("""<(?:script|style|noscript|svg)\b[^>]*>.*?</(?:script|style|noscript|svg)>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val PRICE_QUERY_REGEX = Regex("""(цен[аыу]|стоим|тариф|подписк|курс|рубл|price|cost|plan)""", RegexOption.IGNORE_CASE)
    private val NOISE_HOSTS = setOf("ya.ru", "www.ya.ru", "yandex.ru", "www.yandex.ru", "google.com", "www.google.com")

    private val pageClient = GeminiKeyValidator.sharedHttpClient.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(3, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private fun isNoiseUrl(url: String): Boolean {
        val low = url.lowercase()
        if (low.isBlank()) return true
        val host = low.substringAfter("://", "").substringBefore("/").substringBefore(":")
        if (host in NOISE_HOSTS) return true
        val path = low.substringAfter("://", "").substringAfter("/", "")
        return host.endsWith(".ru") && path.isEmpty() && host.count { it == '.' } == 1
    }

    private suspend fun fetchPageExcerpt(url: String, query: String): String {
        if (url.isBlank() || url.contains("news.google.com/rss") || isNoiseUrl(url)) return ""
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.7")
                .get()
                .build()
            GeminiKeyValidator.executeCancellable(pageClient, req) { resp ->
                if (!resp.isSuccessful) return@executeCancellable ""
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.isNotEmpty() && !ct.contains("text/html") && !ct.contains("text/plain")) return@executeCancellable ""
                val raw = resp.body?.string()?.take(180_000).orEmpty()
                if (raw.isBlank()) return@executeCancellable ""
                val noScript = SCRIPT_STYLE_REGEX.replace(raw, " ")
                val text = cleanText(noScript)
                if (text.length < 80) return@executeCancellable ""
                val terms = query.lowercase().split(CITY_SPLIT_REGEX).filter { it.length >= 3 }
                val sentences = text.split(Regex("""(?<=[.!?…])\s+|\s+\|\s+"""))
                val scored = sentences.filter { it.length in 25..420 }.sortedByDescending { seg ->
                    val l = seg.lowercase()
                    var score = 0
                    for (t in terms) if (l.contains(t)) score += 2
                    if (l.contains("руб") || l.contains("₽") || l.contains("мес") || l.contains("год") || l.contains("тариф") || l.contains("бесплат")) score += 3
                    score
                }
                val pick = (if (scored.isNotEmpty()) scored.take(4) else sentences.take(3))
                    .joinToString(" ")
                    .replace(MULTI_WS_REGEX, " ")
                    .trim()
                pick.take(700)
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            ""
        }
    }
    private val xmlTagRegexCache = java.util.concurrent.ConcurrentHashMap<String, Regex>()

    private fun extractWeatherCity(query: String): String {
        val afterIn = WEATHER_CITY_IN_REGEX.find(query)?.groupValues?.getOrNull(1)?.trim()
        if (!afterIn.isNullOrBlank()) return afterIn
        val stop = setOf("погода", "погоду", "погоде", "сейчас", "сегодня", "завтра", "прогноз", "температура", "ощущается", "осадки", "ветер", "weather", "now", "today", "forecast", "декабря", "января", "февраля", "марта", "апреля", "мая", "июня", "июля", "августа", "сентября", "октября", "ноября")
        return query.split(CITY_SPLIT_REGEX)
            .firstOrNull { w -> w.length >= 4 && w.none { it.isDigit() } && w.lowercase() !in stop }
            .orEmpty()
    }

    private suspend fun fetchLiveWeatherHit(query: String): WebSearchHit? {
        val rawCity = extractWeatherCity(query)
        if (rawCity.isBlank()) return null
        val candidates = LinkedHashSet<String>().apply {
            add(rawCity)
            val low = rawCity.lowercase()
            if (rawCity.length > 4 && (low.endsWith("е") || low.endsWith("у") || low.endsWith("а") || low.endsWith("и"))) {
                val stem = rawCity.dropLast(1)
                add(stem); add(stem + "а"); add(stem + "ь")
            }
            if (rawCity.length > 5 && (low.endsWith("ой") || low.endsWith("ом") || low.endsWith("ам"))) {
                add(rawCity.dropLast(2) + "а"); add(rawCity.dropLast(2))
            }
        }
        var place: JSONObject? = null
        for (cand in candidates) {
            try {
                val geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name=${URLEncoder.encode(cand, "UTF-8")}&count=1&language=ru&format=json"
                GeminiKeyValidator.executeCancellable(client, Request.Builder().url(geoUrl).header("User-Agent", UA).build()) { resp ->
                    if (!resp.isSuccessful) return@executeCancellable
                    val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results")
                    if (arr != null && arr.length() > 0) place = arr.getJSONObject(0)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
            }
            if (place != null) break
        }
        val pObj = place ?: return null
        val lat = pObj.optDouble("latitude", Double.NaN)
        val lon = pObj.optDouble("longitude", Double.NaN)
        if (lat.isNaN() || lon.isNaN()) return null
        val cityName = pObj.optString("name", rawCity)
        val admin = pObj.optString("admin1", "")
        return try {
            val fUrl = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,apparent_temperature,relative_humidity_2m,precipitation,weather_code,wind_speed_10m,surface_pressure&daily=temperature_2m_max,temperature_2m_min,precipitation_sum&timezone=auto&forecast_days=2"
            GeminiKeyValidator.executeCancellable(client, Request.Builder().url(fUrl).header("User-Agent", UA).build()) { resp ->
                if (!resp.isSuccessful) return@executeCancellable null
                val root = JSONObject(resp.body?.string().orEmpty())
                val cur = root.optJSONObject("current") ?: return@executeCancellable null
                val daily = root.optJSONObject("daily")
                val temp = cur.optDouble("temperature_2m", Double.NaN)
                if (temp.isNaN()) return@executeCancellable null
                val feels = cur.optDouble("apparent_temperature", temp).let { if (it.isNaN()) temp else it }
                val hum = cur.optInt("relative_humidity_2m", 0)
                val windMs = cur.optDouble("wind_speed_10m", 0.0).let { if (it.isNaN()) 0.0 else it } / 3.6
                val precip = cur.optDouble("precipitation", 0.0).let { if (it.isNaN()) 0.0 else it }
                val pressHpa = cur.optDouble("surface_pressure", Double.NaN)
                val pressStr = if (!pressHpa.isNaN() && pressHpa > 0.0) ", давление ${(pressHpa * 0.750062).toInt()} мм рт. ст." else ""
                val wDesc = when (cur.optInt("weather_code", -1)) {
                    0 -> "ясно"
                    1, 2 -> "переменная облачность"
                    3 -> "пасмурно"
                    45, 48 -> "туман"
                    51, 53, 55, 56, 57 -> "морось"
                    61, 63, 65, 66, 67, 80, 81, 82 -> "дождь"
                    71, 73, 75, 77, 85, 86 -> "снег"
                    95, 96, 99 -> "гроза"
                    else -> "переменные условия"
                }
                val tMin = daily?.optJSONArray("temperature_2m_min")?.optDouble(0)
                val tMax = daily?.optJSONArray("temperature_2m_max")?.optDouble(0)
                val rangeStr = if (tMin != null && tMax != null && !tMin.isNaN() && !tMax.isNaN()) {
                    " | Сегодня: от %.1f°C до %.1f°C".format(java.util.Locale.US, tMin, tMax)
                } else ""
                val locLabel = if (admin.isNotBlank() && !admin.equals(cityName, true)) "$cityName ($admin)" else cityName
                val snippet = "Сейчас в $locLabel: %.1f°C (ощущается как %.1f°C), $wDesc, ветер %.1f м/с, влажность $hum%%, осадки %.1f мм$pressStr$rangeStr"
                    .format(java.util.Locale.US, temp, feels, windMs, precip)
                WebSearchHit(
                    title = "Актуальная погода в $locLabel (Open-Meteo)",
                    snippet = snippet,
                    url = "https://open-meteo.com/",
                    engine = "OpenMeteo",
                    date = cur.optString("time", "")
                )
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
    }

    suspend fun search(
        query: String,
        maxResults: Int = 8,
        log: ((String) -> Unit)? = null
    ): WebSearchResponse = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim().replace(MULTI_WS_REGEX, " ").take(180)
        if (cleanQuery.isEmpty()) {
            return@withContext WebSearchResponse(cleanQuery, emptyList(), emptyList())
        }

        val startMs = android.os.SystemClock.uptimeMillis()
        val combined = mutableListOf<WebSearchHit>()
        val engines = LinkedHashSet<String>()
        val isWeatherQuery = WEATHER_QUERY_REGEX.containsMatchIn(cleanQuery)

        coroutineScope {
            val weatherDef = if (isWeatherQuery) {
                async { withTimeoutOrNull(3200L) { fetchLiveWeatherHit(cleanQuery) } }
            } else null
            val bingWebDef = async { withTimeoutOrNull(4500L) { fetchRss(buildBingWebRssUrl(cleanQuery), "Bing") } ?: emptyList() }
            val bingNewsDef = async { withTimeoutOrNull(4500L) { fetchRss(buildBingNewsRssUrl(cleanQuery), "BingNews") } ?: emptyList() }
            val gNewsDef = async { withTimeoutOrNull(4500L) { fetchRss(buildGoogleNewsRssUrl(cleanQuery), "GNews") } ?: emptyList() }
            val ddgDef = async { withTimeoutOrNull(4500L) { fetchDuckDuckGoLite(cleanQuery) } ?: emptyList() }

            val liveWeather = weatherDef?.await()
            if (liveWeather != null) {
                combined.add(liveWeather)
                engines.add("OpenMeteo")
            }

            val isPriceQuery = PRICE_QUERY_REGEX.containsMatchIn(cleanQuery)
            val buckets = if (isPriceQuery) {
                listOf(ddgDef.await(), bingWebDef.await(), bingNewsDef.await(), gNewsDef.await())
            } else {
                listOf(bingNewsDef.await(), gNewsDef.await(), bingWebDef.await(), ddgDef.await())
            }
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
            if (h.engine != "OpenMeteo" && isNoiseUrl(h.url)) continue
            val titleKey = h.title.lowercase().replace(DEDUP_NON_ALNUM_REGEX, "").take(48)
            val urlKey = h.url.substringBefore("?").lowercase().trimEnd('/')
            val key = if (titleKey.length >= 8) titleKey else urlKey
            if (key.isEmpty() || !seenKeys.add(key)) continue
            deduped.add(h)
            if (deduped.size >= maxResults) break
        }

        val needEnrich = deduped.withIndex()
            .filter { (_, h) -> h.engine != "OpenMeteo" && !h.url.contains("news.google.com/rss") && !isNoiseUrl(h.url) }
            .take(2)
        if (needEnrich.isNotEmpty()) {
            coroutineScope {
                val jobs = needEnrich.map { (idx, h) ->
                    idx to async { withTimeoutOrNull(2200L) { fetchPageExcerpt(h.url, cleanQuery) } }
                }
                for ((idx, def) in jobs) {
                    val ex = def.await().orEmpty()
                    if (ex.isNotBlank()) {
                        val cur = deduped[idx]
                        val merged = if (cur.snippet.isBlank()) ex else "${cur.snippet} | $ex"
                        deduped[idx] = cur.copy(snippet = merged.take(900))
                    }
                }
            }
        }

        val durMs = android.os.SystemClock.uptimeMillis() - startMs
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

    private suspend fun fetchRss(url: String, engine: String): List<WebSearchHit> {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Accept", "application/rss+xml, application/xml, text/xml, */*")
                .header("Accept-Language", "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
                .get()
                .build()
            GeminiKeyValidator.executeCancellable(client, req) { resp ->
                if (!resp.isSuccessful) return@executeCancellable emptyList()
                val xml = resp.body?.string().orEmpty()
                if (xml.isBlank()) return@executeCancellable emptyList()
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
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            emptyList()
        }
    }

    private suspend fun fetchDuckDuckGoLite(query: String): List<WebSearchHit> {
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
            GeminiKeyValidator.executeCancellable(client, req) { resp ->
                if (!resp.isSuccessful) return@executeCancellable emptyList()
                val html = resp.body?.string().orEmpty()
                if (html.isBlank()) return@executeCancellable emptyList()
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
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            emptyList()
        }
    }

    private suspend fun fetchWikipedia(query: String): List<WebSearchHit> {
        return try {
            val q = URLEncoder.encode(query, "UTF-8")
            val url = "https://ru.wikipedia.org/w/api.php?action=query&list=search&srsearch=$q&format=json&utf8=1&srlimit=3"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Niobi-Android/1.0")
                .get()
                .build()
            GeminiKeyValidator.executeCancellable(client, req) { resp ->
                if (!resp.isSuccessful) return@executeCancellable emptyList()
                val body = resp.body?.string().orEmpty()
                val arr = JSONObject(body).optJSONObject("query")?.optJSONArray("search") ?: return@executeCancellable emptyList()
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
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            emptyList()
        }
    }

    private fun extractXmlTag(block: String, tag: String): String {
        val r = xmlTagRegexCache.getOrPut(tag.lowercase()) {
            Regex("""<$tag\b[^>]*>(.*?)</$tag>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        }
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
        val m = SHORT_DATE_REGEX.find(raw)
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
