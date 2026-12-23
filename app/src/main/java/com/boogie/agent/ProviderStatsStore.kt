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
    val lastUsedAtMs: Long = 0L
) {
    val totalCalls: Int get() = successCount + errorCount
    val avgLatencyMs: Long get() = if (latencySamples > 0) totalLatencyMs / latencySamples else lastLatencyMs
}

object ProviderStatsStore {
    private const val PREFS_NAME = "niobi_provider_stats"
    private const val KEY_JSON = "stats_v1"
    private const val MAX_ENTRIES = 24

    private val lock = Any()
    private val map = ConcurrentHashMap<String, ProviderStatEntry>()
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

    fun recordSuccess(
        providerName: String,
        model: String,
        latencyMs: Long,
        isFallback: Boolean = false
    ) {
        val name = providerName.trim().ifEmpty { return }
        val cleanModel = model.trim().substringAfter('/')
        val lat = latencyMs.coerceIn(0L, 120_000L)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val prev = map[name] ?: ProviderStatEntry(providerName = name)
            val addSample = lat > 0L
            map[name] = prev.copy(
                successCount = prev.successCount + 1,
                fallbackCount = prev.fallbackCount + (if (isFallback) 1 else 0),
                totalLatencyMs = prev.totalLatencyMs + (if (addSample) lat else 0L),
                latencySamples = prev.latencySamples + (if (addSample) 1 else 0),
                lastLatencyMs = if (addSample) lat else prev.lastLatencyMs,
                lastModel = cleanModel.ifEmpty { prev.lastModel },
                lastUsedAtMs = now
            )
            pruneLocked()
            persistLocked()
        }
    }

    fun recordError(providerName: String, errorSnippet: String) {
        val name = providerName.trim().ifEmpty { return }
        val err = errorSnippet.replace("\n", " ").trim().take(120)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val prev = map[name] ?: ProviderStatEntry(providerName = name)
            map[name] = prev.copy(
                errorCount = prev.errorCount + 1,
                lastError = err.ifEmpty { prev.lastError },
                lastUsedAtMs = now
            )
            pruneLocked()
            persistLocked()
        }
    }

    fun getSnapshot(): List<ProviderStatEntry> {
        return synchronized(lock) {
            map.values.sortedWith(
                compareByDescending<ProviderStatEntry> { it.successCount }
                    .thenBy { if (it.avgLatencyMs > 0L) it.avgLatencyMs else Long.MAX_VALUE }
                    .thenByDescending { it.lastUsedAtMs }
            )
        }
    }

    fun clear() {
        synchronized(lock) {
            map.clear()
            try {
                appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    ?.edit()?.remove(KEY_JSON)?.apply()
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
        if (map.size <= MAX_ENTRIES) return
        val dropKeys = map.values
            .sortedBy { it.lastUsedAtMs }
            .take(map.size - MAX_ENTRIES)
            .map { it.providerName }
        for (k in dropKeys) map.remove(k)
    }

    private fun loadFromPrefsLocked(ctx: Context) {
        try {
            val raw = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_JSON, "") ?: ""
            if (raw.isBlank()) return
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
                    lastUsedAtMs = o.optLong("lu", 0L)
                )
                val cur = map[name]
                if (cur == null) {
                    map[name] = loadedEntry
                } else {
                    map[name] = cur.copy(
                        successCount = cur.successCount + loadedEntry.successCount,
                        errorCount = cur.errorCount + loadedEntry.errorCount,
                        fallbackCount = cur.fallbackCount + loadedEntry.fallbackCount,
                        totalLatencyMs = cur.totalLatencyMs + loadedEntry.totalLatencyMs,
                        latencySamples = cur.latencySamples + loadedEntry.latencySamples,
                        lastLatencyMs = if (cur.lastLatencyMs > 0L) cur.lastLatencyMs else loadedEntry.lastLatencyMs,
                        lastModel = cur.lastModel.ifEmpty { loadedEntry.lastModel },
                        lastError = cur.lastError.ifEmpty { loadedEntry.lastError },
                        lastUsedAtMs = maxOf(cur.lastUsedAtMs, loadedEntry.lastUsedAtMs)
                    )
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
                })
            }
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY_JSON, arr.toString()).apply()
        } catch (_: Exception) {}
    }
}
