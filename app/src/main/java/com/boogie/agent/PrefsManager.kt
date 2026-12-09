package com.boogie.agent

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class PrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("boogie_agent_prefs", Context.MODE_PRIVATE)
    private val keyIndex = AtomicInteger(0)

    companion object {
        private val providerKeyCursors = ConcurrentHashMap<String, AtomicInteger>()
    }

    var apiKeysRaw: String
        get() = prefs.getString("api_keys", "") ?: ""
        set(value) = prefs.edit().putString("api_keys", value).apply()

    var activeProviderId: String
        get() = prefs.getString("active_provider_id", AiProvider.GEMINI.id) ?: AiProvider.GEMINI.id
        set(value) = prefs.edit().putString("active_provider_id", AiProvider.fromId(value).id).apply()

    var customProviderBaseUrl: String
        get() = prefs.getString("custom_provider_base_url", "") ?: ""
        set(value) = prefs.edit().putString("custom_provider_base_url", value.trim()).apply()

    var activeProvider: AiProvider
        get() = AiProvider.fromId(activeProviderId)
        set(value) {
            activeProviderId = value.id
        }

    var autoSwitchProvider: Boolean
        get() = prefs.getBoolean("auto_switch_provider", true)
        set(value) = prefs.edit().putBoolean("auto_switch_provider", value).apply()

    var excludedAutoProvidersRaw: String
        get() = prefs.getString("excluded_auto_providers", "") ?: ""
        set(value) = prefs.edit().putString("excluded_auto_providers", value).apply()

    fun getExcludedAutoProviders(): Set<AiProvider> {
        return excludedAutoProvidersRaw
            .split(",", "\n")
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .mapNotNull { id -> AiProvider.values().firstOrNull { it.id == id } }
            .toSet()
    }

    fun isProviderExcludedFromAuto(provider: AiProvider): Boolean {
        return provider in getExcludedAutoProviders()
    }

    fun setProviderExcludedFromAuto(provider: AiProvider, excluded: Boolean) {
        val set = getExcludedAutoProviders().toMutableSet()
        if (excluded) set.add(provider) else set.remove(provider)
        excludedAutoProvidersRaw = set.joinToString(",") { it.id }
    }

    fun getProviderKeysRaw(provider: AiProvider): String {
        return if (provider == AiProvider.GEMINI) {
            apiKeysRaw
        } else {
            prefs.getString("api_keys_${provider.id}", "") ?: ""
        }
    }

    fun setProviderKeysRaw(provider: AiProvider, raw: String) {
        if (provider == AiProvider.GEMINI) {
            apiKeysRaw = raw
        } else {
            prefs.edit().putString("api_keys_${provider.id}", raw).apply()
        }
    }

    fun getProviderKeysList(provider: AiProvider): List<String> {
        return getProviderKeysRaw(provider)
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    fun getNextProviderApiKey(provider: AiProvider): String? {
        val keys = getProviderKeysList(provider)
        if (keys.isEmpty()) return null
        val cursor = providerKeyCursors.getOrPut(provider.id) { AtomicInteger(0) }
        val idx = Math.floorMod(cursor.getAndIncrement(), keys.size)
        return keys[idx]
    }

    fun getConfiguredProviders(): List<AiProvider> {
        return AiProvider.values().filter { getProviderKeysList(it).isNotEmpty() }
    }

    fun getTotalConfiguredKeysCount(): Int {
        return AiProvider.values().sumOf { getProviderKeysList(it).size }
    }

    fun getProviderModel(provider: AiProvider): String {
        return if (provider == AiProvider.GEMINI) {
            modelName.trim().ifEmpty { provider.defaultModel }
        } else {
            (prefs.getString("model_name_${provider.id}", provider.defaultModel) ?: provider.defaultModel)
                .trim()
                .ifEmpty { provider.defaultModel }
        }
    }

    fun setProviderModel(provider: AiProvider, model: String) {
        val clean = model.trim().ifEmpty { provider.defaultModel }
        if (provider == AiProvider.GEMINI) {
            modelName = clean
        } else {
            prefs.edit().putString("model_name_${provider.id}", clean).apply()
        }
    }

    fun getProviderCandidateOrder(): List<AiProvider> {
        val active = activeProvider
        val result = mutableListOf<AiProvider>()
        if (getProviderKeysList(active).isNotEmpty()) {
            result.add(active)
        }
        if (autoSwitchProvider) {
            val excluded = getExcludedAutoProviders()
            for (p in AiProvider.values()) {
                if (p != active && p !in excluded && getProviderKeysList(p).isNotEmpty()) {
                    result.add(p)
                }
            }
        }
        return result
    }

    var userMemory: String
        get() = prefs.getString("user_memory", "") ?: ""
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

    fun getScannedModelsList(): List<String> = getScannedModelsList(AiProvider.GEMINI)

    fun setScannedModelsList(models: List<String>) = setScannedModelsList(AiProvider.GEMINI, models)

    fun getScannedModelsList(provider: AiProvider): List<String> {
        val raw = if (provider == AiProvider.GEMINI) {
            scannedModelsRaw
        } else {
            prefs.getString("scanned_models_${provider.id}", "") ?: ""
        }
        return raw
            .split(",", "\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    fun setScannedModelsList(provider: AiProvider, models: List<String>) {
        val joined = models.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(",")
        if (provider == AiProvider.GEMINI) {
            scannedModelsRaw = joined
        } else {
            prefs.edit().putString("scanned_models_${provider.id}", joined).apply()
        }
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
