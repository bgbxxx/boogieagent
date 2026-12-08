package com.boogie.agent

import android.content.Context
import java.util.concurrent.atomic.AtomicInteger

class PrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("boogie_agent_prefs", Context.MODE_PRIVATE)
    private val keyIndex = AtomicInteger(0)

    var apiKeysRaw: String
        get() = prefs.getString("api_keys", "") ?: ""
        set(value) = prefs.edit().putString("api_keys", value).apply()

    var userMemory: String
        get() = prefs.getString(
            "user_memory",
            ""
        ) ?: ""
        set(value) = prefs.edit().putString("user_memory", value).apply()

    var isSystemScanned: Boolean
        get() = prefs.getBoolean("is_system_scanned", false)
        set(value) = prefs.edit().putBoolean("is_system_scanned", value).apply()

    var cachedAppsJson: String
        get() = prefs.getString("cached_apps_json", "") ?: ""
        set(value) = prefs.edit().putString("cached_apps_json", value).apply()

    var systemProfileSummary: String
        get() = prefs.getString("system_profile_summary", "") ?: ""
        set(value) = prefs.edit().putString("system_profile_summary", value).apply()

    var autoSendMessages: Boolean
        get() = prefs.getBoolean("auto_send_messages", false)
        set(value) = prefs.edit().putBoolean("auto_send_messages", value).apply()

    var hideWaitsInReport: Boolean
        get() = prefs.getBoolean("hide_waits_in_report", false)
        set(value) {
            prefs.edit().putBoolean("hide_waits_in_report", value).apply()
            AgentState.hideWaitsInReport = value
        }

    var windowModeId: String
        get() {
            val def = RomAdapter.current.recommendedWindowMode.id
            return prefs.getString("window_mode", def) ?: def
        }
        set(value) = prefs.edit().putString("window_mode", value).apply()

    var modelName: String
        get() = prefs.getString("model_name", "gemini-3.8-flash") ?: "gemini-3.8-flash"
        set(value) = prefs.edit().putString("model_name", value).apply()

    var modelSelectionMode: String
        get() = prefs.getString("model_selection_mode", "auto") ?: "auto"
        set(value) = prefs.edit().putString("model_selection_mode", value).apply()

    var scannedModelsRaw: String
        get() = prefs.getString("scanned_models_raw", "") ?: ""
        set(value) = prefs.edit().putString("scanned_models_raw", value).apply()

    fun getScannedModelsList(): List<String> {
        return scannedModelsRaw
            .split(",", "\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    fun setScannedModelsList(models: List<String>) {
        scannedModelsRaw = models.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(",")
    }

    var thinkingMode: String
        get() = prefs.getString("thinking_mode", "auto") ?: "auto"
        set(value) = prefs.edit().putString("thinking_mode", value).apply()

    var backupIncludeApiKeys: Boolean
        get() = prefs.getBoolean("backup_include_api_keys", false)
        set(value) = prefs.edit().putBoolean("backup_include_api_keys", value).apply()

    var lastSessionId: String
        get() = prefs.getString("last_session_id", "") ?: ""
        set(value) = prefs.edit().putString("last_session_id", value).apply()

    var hasSeenOnboarding: Boolean
        get() = prefs.getBoolean("has_seen_onboarding", false)
        set(value) = prefs.edit().putBoolean("has_seen_onboarding", value).apply()

    init {
        AgentState.hideWaitsInReport = hideWaitsInReport
    }

    fun applyMemoryUpdate(rawUpdate: String): String {
        val clean = rawUpdate.trim()
        if (clean.isEmpty()) return ""
        val lines = userMemory.lines().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        if (clean.startsWith("-")) {
            val target = clean.removePrefix("-").trim().lowercase()
            if (target.length >= 3) {
                lines.removeAll { it.lowercase().contains(target) }
                userMemory = lines.joinToString("\n")
                return "Удалено из памяти: ${clean.removePrefix("-").trim()}"
            }
            return ""
        }
        val fact = clean.removePrefix("+").trim()
        if (fact.length < 4) return ""
        if (lines.none { it.equals(fact, ignoreCase = true) }) {
            lines.add(fact)
            if (lines.size > 45) {
                lines.removeAt(1)
            }
            userMemory = lines.joinToString("\n")
            return "Запомнил: $fact"
        }
        return ""
    }

    fun getApiKeysList(): List<String> {
        return apiKeysRaw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    fun getNextApiKey(): String? {
        val keys = getApiKeysList()
        if (keys.isEmpty()) return null
        val idx = Math.floorMod(keyIndex.getAndIncrement(), keys.size)
        return keys[idx]
    }
}
