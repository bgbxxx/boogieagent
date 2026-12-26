package com.boogie.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class ProviderStatEntry(
    val providerName: String,
    val successCount: Int = 0,
    val errorCount: Int = 0,
    val fallbackCount: Int = 0,
    val totalLatencyMs: Long = 0L,
    val latencySamples: Int = 0,
    val lastLatencyMs: Long = 0L,
    val lastModel: String = "",
    val lastError: String = "",
    val lastUsedAtMs: Long = 0L,
    val totalTtftMs: Long = 0L,
    val ttftSamples: Int = 0,
    val ewmaTtftMs: Long = 0L,
    val totalChars: Long = 0L,
    val totalGenMs: Long = 0L,
    val routerCalls: Int = 0,
    val fastestModel: String = "",
    val fastestTtftMs: Long = 0L
) {
    val totalCalls: Int get() = successCount + errorCount
    val avgLatencyMs: Long get() = if (latencySamples > 0) totalLatencyMs / latencySamples else lastLatencyMs
    val avgTtftMs: Long get() = when {
        ewmaTtftMs > 0L -> ewmaTtftMs
        ttftSamples > 0 -> totalTtftMs / ttftSamples
        else -> avgLatencyMs
    }
    val successRatePct: Int get() = if (totalCalls > 0) ((successCount * 100) / totalCalls).coerceIn(0, 100) else 0
    val charsPerSec: Int get() = if (totalGenMs >= 200L && totalChars > 0L) ((totalChars * 1000L) / totalGenMs).toInt() else 0
}

data class ModelStatEntry(
    val key: String,
    val providerId: String,
    val providerLabel: String,
    val customEndpointId: String = "",
    val model: String,
    val successCount: Int = 0,
    val errorCount: Int = 0,
    val routerCalls: Int = 0,
    val ewmaTtftMs: Long = 0L,
    val ewmaTotalMs: Long = 0L,
    val minTtftMs: Long = 0L,
    val totalChars: Long = 0L,
    val totalGenMs: Long = 0L,
    val lastUsedAtMs: Long = 0L,
    val lastError: String = ""
) {
    val totalCalls: Int get() = successCount + errorCount
    val successRatePct: Int get() = if (totalCalls > 0) ((successCount * 100) / totalCalls).coerceIn(0, 100) else 0
    val charsPerSec: Int get() = if (totalGenMs >= 200L && totalChars > 0L) ((totalChars * 1000L) / totalGenMs).toInt() else 0
}

object ProviderStatsStore {
    private const val PREFS_NAME = "niobi_provider_stats"
    private const val KEY_JSON = "stats_v1"
    private const val KEY_MODELS_JSON = "model_stats_v1"
    private const val MAX_ENTRIES = 24
    private const val MAX_MODEL_ENTRIES = 64

    private val lock = Any()
    private val map = ConcurrentHashMap<String, ProviderStatEntry>()
    private val modelMap = ConcurrentHashMap<String, ModelStatEntry>()
    @Volatile private var appContext: Context? = null
    @Volatile private var loaded = false

    fun attachContext(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (!loaded) {
            synchronized(lock) {
                if (!loaded) {
                    loaded = true
                    loadFromPrefsLocked(ctx)
                }
            }
        }
    }

    private fun resolveProviderId(providerName: String, explicitId: String): String {
        val cleanId = explicitId.trim().lowercase(Locale.ROOT)
        if (cleanId.isNotEmpty()) return cleanId
        val low = providerName.trim().lowercase(Locale.ROOT)
        return AiProvider.values().firstOrNull {
            it.id == low || it.shortName.lowercase(Locale.ROOT) == low || it.displayName.lowercase(Locale.ROOT) == low
        }?.id ?: AiProvider.CUSTOM.id
    }

    private fun ewma(prev: Long, sample: Long): Long {
        if (sample <= 0L) return prev
        if (prev <= 0L) return sample
        return ((prev * 65L + sample * 35L) / 100L).coerceAtLeast(1L)
    }

    fun recordSuccess(
        providerName: String,
        model: String,
        latencyMs: Long,
        isFallback: Boolean = false,
        ttftMs: Long = latencyMs,
        outputChars: Int = 0,
        providerId: String = "",
        customEndpointId: String = "",
        isRouterCall: Boolean = false
    ) {
        val name = providerName.trim().ifEmpty { return }
        val cleanModel = model.trim().substringAfter('/')
        val totalLat = latencyMs.coerceIn(0L, 120_000L)
        val effTtft = (if (ttftMs > 0L) ttftMs else totalLat).coerceIn(0L, 120_000L)
        val resolvedProvId = resolveProviderId(name, providerId)
        val cleanEpId = customEndpointId.trim()
        val now = System.currentTimeMillis()
        val genMs = if (outputChars > 0 && totalLat > 0L) {
            (totalLat - effTtft).takeIf { it >= 120L } ?: totalLat
        } else 0L

        synchronized(lock) {
            val prev = map[name] ?: ProviderStatEntry(providerName = name)
            val addTotal = totalLat > 0L
            val addTtft = effTtft > 0L
            val nextEwmaTtft = if (addTtft) ewma(prev.ewmaTtftMs, effTtft) else prev.ewmaTtftMs
            val isNewFastest = cleanModel.isNotEmpty() && addTtft &&
                (prev.fastestTtftMs <= 0L || effTtft < prev.fastestTtftMs || prev.fastestModel.isEmpty())

            map[name] = prev.copy(
                successCount = prev.successCount + (if (isRouterCall) 0 else 1),
                fallbackCount = prev.fallbackCount + (if (isFallback && !isRouterCall) 1 else 0),
                totalLatencyMs = prev.totalLatencyMs + (if (addTotal && !isRouterCall) totalLat else 0L),
                latencySamples = prev.latencySamples + (if (addTotal && !isRouterCall) 1 else 0),
                lastLatencyMs = if (addTotal) totalLat else prev.lastLatencyMs,
                lastModel = if (!isRouterCall && cleanModel.isNotEmpty()) cleanModel else prev.lastModel.ifEmpty { cleanModel },
                lastUsedAtMs = now,
                totalTtftMs = prev.totalTtftMs + (if (addTtft) effTtft else 0L),
                ttftSamples = prev.ttftSamples + (if (addTtft) 1 else 0),
                ewmaTtftMs = nextEwmaTtft,
                totalChars = prev.totalChars + (if (outputChars > 0 && !isRouterCall) outputChars.toLong() else 0L),
                totalGenMs = prev.totalGenMs + (if (genMs > 0L && !isRouterCall) genMs else 0L),
                routerCalls = prev.routerCalls + (if (isRouterCall) 1 else 0),
                fastestModel = if (isNewFastest) cleanModel else prev.fastestModel,
                fastestTtftMs = if (isNewFastest) effTtft else prev.fastestTtftMs
            )

            if (cleanModel.isNotEmpty()) {
                val mKey = "$resolvedProvId|$cleanEpId|$cleanModel"
                val prevM = modelMap[mKey] ?: ModelStatEntry(
                    key = mKey,
                    providerId = resolvedProvId,
                    providerLabel = name,
                    customEndpointId = cleanEpId,
                    model = cleanModel
                )
                val nextMin = when {
                    effTtft <= 0L -> prevM.minTtftMs
                    prevM.minTtftMs <= 0L -> effTtft
                    else -> minOf(prevM.minTtftMs, effTtft)
                }
                modelMap[mKey] = prevM.copy(
                    providerLabel = name,
                    successCount = prevM.successCount + 1,
                    routerCalls = prevM.routerCalls + (if (isRouterCall) 1 else 0),
                    ewmaTtftMs = if (addTtft) ewma(prevM.ewmaTtftMs, effTtft) else prevM.ewmaTtftMs,
                    ewmaTotalMs = if (addTotal) ewma(prevM.ewmaTotalMs, totalLat) else prevM.ewmaTotalMs,
                    minTtftMs = nextMin,
                    totalChars = prevM.totalChars + (if (outputChars > 0 && !isRouterCall) outputChars.toLong() else 0L),
                    totalGenMs = prevM.totalGenMs + (if (genMs > 0L && !isRouterCall) genMs else 0L),
                    lastUsedAtMs = now
                )
            }
            pruneLocked()
            persistLocked()
        }
    }

    fun recordError(
        providerName: String,
        errorSnippet: String,
        model: String = "",
        providerId: String = "",
        customEndpointId: String = "",
        isRouterCall: Boolean = false
    ) {
        val name = providerName.trim().ifEmpty { return }
        val err = errorSnippet.replace("\n", " ").trim().take(120)
        val cleanModel = model.trim().substringAfter('/')
        val resolvedProvId = resolveProviderId(name, providerId)
        val cleanEpId = customEndpointId.trim()
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val prev = map[name] ?: ProviderStatEntry(providerName = name)
            map[name] = prev.copy(
                errorCount = prev.errorCount + (if (isRouterCall) 0 else 1),
                lastError = if (!isRouterCall && err.isNotEmpty()) err else prev.lastError,
                lastUsedAtMs = now,
                routerCalls = prev.routerCalls + (if (isRouterCall) 1 else 0)
            )
            if (cleanModel.isNotEmpty()) {
                val mKey = "$resolvedProvId|$cleanEpId|$cleanModel"
                val prevM = modelMap[mKey] ?: ModelStatEntry(
                    key = mKey,
                    providerId = resolvedProvId,
                    providerLabel = name,
                    customEndpointId = cleanEpId,
                    model = cleanModel
                )
                modelMap[mKey] = prevM.copy(
                    providerLabel = name,
                    errorCount = prevM.errorCount + 1,
                    routerCalls = prevM.routerCalls + (if (isRouterCall) 1 else 0),
                    lastError = err.ifEmpty { prevM.lastError },
                    lastUsedAtMs = now
                )
            }
            pruneLocked()
            persistLocked()
        }
    }

    fun getSnapshot(): List<ProviderStatEntry> {
        return synchronized(lock) {
            map.values.sortedWith(
                compareByDescending<ProviderStatEntry> { it.successCount + it.routerCalls }
                    .thenBy { if (it.avgTtftMs > 0L) it.avgTtftMs else Long.MAX_VALUE }
                    .thenByDescending { it.lastUsedAtMs }
            )
        }
    }

    fun getModelSnapshot(): List<ModelStatEntry> {
        return synchronized(lock) {
            modelMap.values.sortedWith(
                compareByDescending<ModelStatEntry> { it.successCount > 0 }
                    .thenBy { if (it.ewmaTtftMs > 0L) it.ewmaTtftMs else Long.MAX_VALUE }
                    .thenByDescending { it.successCount }
                    .thenByDescending { it.lastUsedAtMs }
            )
        }
    }

    fun clear() {
        synchronized(lock) {
            map.clear()
            modelMap.clear()
            try {
                appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    ?.edit()
                    ?.remove(KEY_JSON)
                    ?.remove(KEY_MODELS_JSON)
                    ?.apply()
            } catch (_: Exception) {}
        }
    }

    fun formatLatency(ms: Long): String {
        if (ms <= 0L) return "—"
        return if (ms < 1000L) {
            "${ms} мс"
        } else {
            String.format(Locale.US, "%.1f с", ms / 1000.0)
        }
    }

    private fun pruneLocked() {
        if (map.size > MAX_ENTRIES) {
            val dropKeys = map.values
                .sortedBy { it.lastUsedAtMs }
                .take(map.size - MAX_ENTRIES)
                .map { it.providerName }
            for (k in dropKeys) map.remove(k)
        }
        if (modelMap.size > MAX_MODEL_ENTRIES) {
            val dropKeys = modelMap.values
                .sortedBy { it.lastUsedAtMs }
                .take(modelMap.size - MAX_MODEL_ENTRIES)
                .map { it.key }
            for (k in dropKeys) modelMap.remove(k)
        }
    }

    private fun loadFromPrefsLocked(ctx: Context) {
        val sp = try {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (_: Exception) {
            return
        }
        try {
            val raw = sp.getString(KEY_JSON, "") ?: ""
            if (raw.isNotBlank()) {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("n", "").trim()
                    if (name.isEmpty()) continue
                    val loadedEntry = ProviderStatEntry(
                        providerName = name,
                        successCount = o.optInt("ok", 0),
                        errorCount = o.optInt("err", 0),
                        fallbackCount = o.optInt("fb", 0),
                        totalLatencyMs = o.optLong("tlat", 0L),
                        latencySamples = o.optInt("ls", 0),
                        lastLatencyMs = o.optLong("llat", 0L),
                        lastModel = o.optString("lm", ""),
                        lastError = o.optString("le", ""),
                        lastUsedAtMs = o.optLong("lu", 0L),
                        totalTtftMs = o.optLong("tttft", 0L),
                        ttftSamples = o.optInt("ts", 0),
                        ewmaTtftMs = o.optLong("et", 0L),
                        totalChars = o.optLong("tc", 0L),
                        totalGenMs = o.optLong("tg", 0L),
                        routerCalls = o.optInt("rc", 0),
                        fastestModel = o.optString("fm", ""),
                        fastestTtftMs = o.optLong("ft", 0L)
                    )
                    val cur = map[name]
                    map[name] = if (cur == null) loadedEntry else cur.copy(
                        successCount = cur.successCount + loadedEntry.successCount,
                        errorCount = cur.errorCount + loadedEntry.errorCount,
                        fallbackCount = cur.fallbackCount + loadedEntry.fallbackCount,
                        totalLatencyMs = cur.totalLatencyMs + loadedEntry.totalLatencyMs,
                        latencySamples = cur.latencySamples + loadedEntry.latencySamples,
                        lastLatencyMs = if (cur.lastLatencyMs > 0L) cur.lastLatencyMs else loadedEntry.lastLatencyMs,
                        lastModel = cur.lastModel.ifEmpty { loadedEntry.lastModel },
                        lastError = cur.lastError.ifEmpty { loadedEntry.lastError },
                        lastUsedAtMs = maxOf(cur.lastUsedAtMs, loadedEntry.lastUsedAtMs),
                        totalTtftMs = cur.totalTtftMs + loadedEntry.totalTtftMs,
                        ttftSamples = cur.ttftSamples + loadedEntry.ttftSamples,
                        ewmaTtftMs = if (cur.ewmaTtftMs > 0L) cur.ewmaTtftMs else loadedEntry.ewmaTtftMs,
                        totalChars = cur.totalChars + loadedEntry.totalChars,
                        totalGenMs = cur.totalGenMs + loadedEntry.totalGenMs,
                        routerCalls = cur.routerCalls + loadedEntry.routerCalls,
                        fastestModel = cur.fastestModel.ifEmpty { loadedEntry.fastestModel },
                        fastestTtftMs = if (cur.fastestTtftMs > 0L) cur.fastestTtftMs else loadedEntry.fastestTtftMs
                    )
                }
            }
        } catch (_: Exception) {}

        try {
            val rawM = sp.getString(KEY_MODELS_JSON, "") ?: ""
            if (rawM.isNotBlank()) {
                val arr = JSONArray(rawM)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val key = o.optString("k", "").trim()
                    val model = o.optString("m", "").trim()
                    val pid = o.optString("p", "").trim()
                    if (key.isEmpty() || model.isEmpty() || pid.isEmpty()) continue
                    val entry = ModelStatEntry(
                        key = key,
                        providerId = pid,
                        providerLabel = o.optString("pl", pid),
                        customEndpointId = o.optString("ce", ""),
                        model = model,
                        successCount = o.optInt("ok", 0),
                        errorCount = o.optInt("err", 0),
                        routerCalls = o.optInt("rc", 0),
                        ewmaTtftMs = o.optLong("et", 0L),
                        ewmaTotalMs = o.optLong("etot", 0L),
                        minTtftMs = o.optLong("mt", 0L),
                        totalChars = o.optLong("tc", 0L),
                        totalGenMs = o.optLong("tg", 0L),
                        lastUsedAtMs = o.optLong("lu", 0L),
                        lastError = o.optString("le", "")
                    )
                    if (!modelMap.containsKey(key)) {
                        modelMap[key] = entry
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun persistLocked() {
        val ctx = appContext ?: return
        try {
            val arr = JSONArray()
            for (e in map.values) {
                arr.put(JSONObject().apply {
                    put("n", e.providerName)
                    put("ok", e.successCount)
                    put("err", e.errorCount)
                    put("fb", e.fallbackCount)
                    put("tlat", e.totalLatencyMs)
                    put("ls", e.latencySamples)
                    put("llat", e.lastLatencyMs)
                    put("lm", e.lastModel)
                    put("le", e.lastError)
                    put("lu", e.lastUsedAtMs)
                    if (e.totalTtftMs > 0L) put("tttft", e.totalTtftMs)
                    if (e.ttftSamples > 0) put("ts", e.ttftSamples)
                    if (e.ewmaTtftMs > 0L) put("et", e.ewmaTtftMs)
                    if (e.totalChars > 0L) put("tc", e.totalChars)
                    if (e.totalGenMs > 0L) put("tg", e.totalGenMs)
                    if (e.routerCalls > 0) put("rc", e.routerCalls)
                    if (e.fastestModel.isNotEmpty()) put("fm", e.fastestModel)
                    if (e.fastestTtftMs > 0L) put("ft", e.fastestTtftMs)
                })
            }
            val mArr = JSONArray()
            for (m in modelMap.values) {
                mArr.put(JSONObject().apply {
                    put("k", m.key)
                    put("p", m.providerId)
                    put("pl", m.providerLabel)
                    if (m.customEndpointId.isNotEmpty()) put("ce", m.customEndpointId)
                    put("m", m.model)
                    put("ok", m.successCount)
                    put("err", m.errorCount)
                    if (m.routerCalls > 0) put("rc", m.routerCalls)
                    if (m.ewmaTtftMs > 0L) put("et", m.ewmaTtftMs)
                    if (m.ewmaTotalMs > 0L) put("etot", m.ewmaTotalMs)
                    if (m.minTtftMs > 0L) put("mt", m.minTtftMs)
                    if (m.totalChars > 0L) put("tc", m.totalChars)
                    if (m.totalGenMs > 0L) put("tg", m.totalGenMs)
                    put("lu", m.lastUsedAtMs)
                    if (m.lastError.isNotEmpty()) put("le", m.lastError)
                })
            }
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_JSON, arr.toString())
                .putString(KEY_MODELS_JSON, mArr.toString())
                .apply()
        } catch (_: Exception) {}
    }
}
