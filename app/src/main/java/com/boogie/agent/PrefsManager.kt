package com.boogie.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class AgentScenario(
    val label: String,
    val prompt: String
)

class PrefsManager(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("boogie_agent_prefs", Context.MODE_PRIVATE)

    companion object {
        private val providerKeyCursors = ConcurrentHashMap<String, AtomicInteger>()
        private const val KEY_CUSTOM_ENDPOINTS_JSON = "custom_endpoints_json"
        private const val KEY_ACTIVE_CUSTOM_ID = "active_custom_endpoint_id"
        private const val KEY_AGENT_SCENARIOS_JSON = "agent_scenarios_json"
        private const val KEY_SHOW_AGENT_SCENARIOS = "show_agent_scenarios"
        val DEFAULT_AGENT_SCENARIOS = listOf(
            AgentScenario("Погода в ExteraGram", "Зайди в Chrome, найди погоду на завтра, потом открой ExteraGram и напиши "),
            AgentScenario("Написать в ВК", "Открой ВКонтакте, найди диалог с  и напиши "),
            AgentScenario("Написать в Telegram", "Открой Telegram, найди чат  и отправь "),
            AgentScenario("Поставить будильник", "Поставь будильник на 07:30")
        )
        private val memoryLock = Any()
        private val customEpLock = Any()
        @Volatile private var cachedCustomRaw: String? = null
        @Volatile private var cachedCustomList: List<CustomEndpoint> = emptyList()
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

    var activeCustomEndpointId: String
        get() = prefs.getString(KEY_ACTIVE_CUSTOM_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_CUSTOM_ID, value.trim()).apply()

    var activeProvider: AiProvider
        get() = AiProvider.fromId(activeProviderId)
        set(value) {
            activeProviderId = value.id
        }

    var autoSwitchProvider: Boolean
        get() = prefs.getBoolean("auto_switch_provider", true)
        set(value) = prefs.edit().putBoolean("auto_switch_provider", value).apply()

    var smartRouterEnabled: Boolean
        get() = prefs.getBoolean("smart_router_enabled", true)
        set(value) = prefs.edit().putBoolean("smart_router_enabled", value).apply()

    var routerSelectionMode: String
        get() = prefs.getString("router_selection_mode", "auto")?.takeIf { it == "auto" || it == "manual" } ?: "auto"
        set(value) = prefs.edit().putString("router_selection_mode", if (value == "manual") "manual" else "auto").apply()

    var routerProviderId: String
        get() = prefs.getString("router_provider_id", "") ?: ""
        set(value) = prefs.edit().putString("router_provider_id", value.trim()).apply()

    var routerCustomEndpointId: String
        get() = prefs.getString("router_custom_endpoint_id", "") ?: ""
        set(value) = prefs.edit().putString("router_custom_endpoint_id", value.trim()).apply()

    var routerModel: String
        get() = prefs.getString("router_model", "") ?: ""
        set(value) = prefs.edit().putString("router_model", value.trim()).apply()

    var excludedAutoProvidersRaw: String
        get() = prefs.getString("excluded_auto_providers", "") ?: ""
        set(value) = prefs.edit().putString("excluded_auto_providers", value).apply()

    fun getCustomEndpoints(): List<CustomEndpoint> {
        val raw = prefs.getString(KEY_CUSTOM_ENDPOINTS_JSON, "") ?: ""
        if (raw.isNotBlank()) {
            if (raw == cachedCustomRaw) return cachedCustomList
            val parsed = try {
                val arr = JSONArray(raw)
                val out = mutableListOf<CustomEndpoint>()
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { CustomEndpoint.fromJson(it) }?.let { out.add(it) }
                }
                out
            } catch (_: Exception) {
                emptyList()
            }
            cachedCustomRaw = raw
            cachedCustomList = parsed
            return parsed
        }
        // Автомиграция со старого одиночного слота Свой API
        val legacyUrl = customProviderBaseUrl.trim()
        val legacyKeys = (prefs.getString("api_keys_custom", "") ?: "")
            .lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (legacyUrl.isNotEmpty() || legacyKeys.isNotEmpty()) {
            val legacyModel = (prefs.getString("model_name_custom", AiProvider.CUSTOM.defaultModel) ?: AiProvider.CUSTOM.defaultModel)
                .trim().ifEmpty { AiProvider.CUSTOM.defaultModel }
            val legacyScanned = (prefs.getString("scanned_models_custom", "") ?: "")
                .split(",", "\n").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val migrated = CustomEndpoint(
                id = "custom_migrated_1",
                name = CustomEndpoint.deriveNameFromUrl(legacyUrl),
                baseUrl = legacyUrl,
                apiKey = legacyKeys.firstOrNull().orEmpty(),
                defaultModel = legacyModel,
                scannedModels = legacyScanned,
                enabledInAuto = !isProviderExcludedFromAuto(AiProvider.CUSTOM)
            )
            saveCustomEndpoints(listOf(migrated))
            activeCustomEndpointId = migrated.id
            return listOf(migrated)
        }
        return emptyList()
    }

    fun saveCustomEndpoints(list: List<CustomEndpoint>) = synchronized(customEpLock) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson(includeApiKey = true)) }
        val json = arr.toString()
        prefs.edit().putString(KEY_CUSTOM_ENDPOINTS_JSON, json).apply()
        cachedCustomRaw = json
        cachedCustomList = list.toList()
        val curId = activeCustomEndpointId
        val active = list.firstOrNull { it.id == curId } ?: list.firstOrNull()
        activeCustomEndpointId = active?.id.orEmpty()
        syncLegacyCustomFields(active)
    }

    fun upsertCustomEndpoint(ep: CustomEndpoint, makeActive: Boolean = false) = synchronized(customEpLock) {
        val list = getCustomEndpoints().toMutableList()
        val idx = list.indexOfFirst { it.id == ep.id }
        if (idx >= 0) list[idx] = ep else list.add(ep)
        if (makeActive || activeCustomEndpointId.isBlank() || list.size == 1) {
            activeCustomEndpointId = ep.id
        }
        saveCustomEndpoints(list)
    }

    fun deleteCustomEndpoint(id: String) = synchronized(customEpLock) {
        val updated = getCustomEndpoints().filter { it.id != id }
        if (activeCustomEndpointId == id) {
            activeCustomEndpointId = updated.firstOrNull()?.id.orEmpty()
        }
        saveCustomEndpoints(updated)
    }

    fun getActiveCustomEndpoint(): CustomEndpoint? {
        val list = getCustomEndpoints()
        if (list.isEmpty()) return null
        val id = activeCustomEndpointId
        return list.firstOrNull { it.id == id } ?: list.first()
    }

    fun setActiveCustomEndpoint(id: String) {
        val list = getCustomEndpoints()
        val target = list.firstOrNull { it.id == id } ?: return
        activeCustomEndpointId = target.id
        syncLegacyCustomFields(target)
    }

    private fun syncLegacyCustomFields(active: CustomEndpoint?) {
        val ed = prefs.edit()
        if (active == null) {
            ed.putString("custom_provider_base_url", "")
            ed.putString("api_keys_custom", "")
            ed.putString("scanned_models_custom", "")
        } else {
            ed.putString("custom_provider_base_url", active.baseUrl.trim())
            ed.putString("api_keys_custom", active.apiKey.trim())
            ed.putString("model_name_custom", active.defaultModel.trim().ifEmpty { AiProvider.CUSTOM.defaultModel })
            ed.putString("scanned_models_custom", active.scannedModels.joinToString(","))
        }
        ed.apply()
    }

    fun getCustomEndpointsForRouting(isPrimaryProvider: Boolean): List<CustomEndpoint> {
        val allReady = getCustomEndpoints().filter { it.isReady() }
        if (allReady.isEmpty()) return emptyList()
        val active = getActiveCustomEndpoint()?.takeIf { it.isReady() }
        val result = mutableListOf<CustomEndpoint>()
        if (isPrimaryProvider && active != null) {
            result.add(active)
        }
        if (autoSwitchProvider) {
            for (ep in allReady) {
                if (ep.enabledInAuto && result.none { it.id == ep.id }) {
                    result.add(ep)
                }
            }
        }
        return result
    }

    fun getActiveProviderDisplayLabel(): String {
        val prov = activeProvider
        return if (prov == AiProvider.CUSTOM) {
            getActiveCustomEndpoint()?.name?.takeIf { it.isNotBlank() } ?: prov.shortName
        } else {
            prov.shortName
        }
    }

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
        if (provider == AiProvider.CUSTOM) {
            return getCustomEndpoints().filter { it.isReady() }.map { it.apiKey.trim() }.distinct()
        }
        return getProviderKeysRaw(provider)
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    fun isProviderReady(provider: AiProvider): Boolean {
        if (provider == AiProvider.CUSTOM) {
            return getCustomEndpoints().any { it.isReady() }
        }
        return getProviderKeysList(provider).isNotEmpty()
    }

    fun getNextProviderApiKey(provider: AiProvider): String? {
        val keys = getProviderKeysList(provider)
        if (keys.isEmpty()) return null
        val cursor = providerKeyCursors.getOrPut(provider.id) { AtomicInteger(0) }
        val idx = Math.floorMod(cursor.getAndIncrement(), keys.size)
        return keys[idx]
    }

    fun getConfiguredProviders(): List<AiProvider> {
        return AiProvider.values().filter { isProviderReady(it) }
    }

    fun getTotalConfiguredKeysCount(): Int {
        return AiProvider.values().sumOf { prov ->
            if (prov == AiProvider.CUSTOM) getCustomEndpoints().count { it.isReady() }
            else getProviderKeysList(prov).size
        }
    }

    fun getProviderModel(provider: AiProvider): String {
        if (provider == AiProvider.CUSTOM) {
            return getActiveCustomEndpoint()?.defaultModel?.trim()?.ifEmpty { provider.defaultModel }
                ?: (prefs.getString("model_name_custom", provider.defaultModel) ?: provider.defaultModel).trim().ifEmpty { provider.defaultModel }
        }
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
        if (provider == AiProvider.CUSTOM) {
            val act = getActiveCustomEndpoint()
            if (act != null) {
                upsertCustomEndpoint(act.copy(defaultModel = clean))
            } else {
                prefs.edit().putString("model_name_custom", clean).apply()
            }
            return
        }
        if (provider == AiProvider.GEMINI) {
            modelName = clean
        } else {
            prefs.edit().putString("model_name_${provider.id}", clean).apply()
        }
    }

    fun getProviderCandidateOrder(): List<AiProvider> {
        val active = activeProvider
        val result = mutableListOf<AiProvider>()
        if (isProviderReady(active)) {
            result.add(active)
        }
        if (autoSwitchProvider) {
            val excluded = getExcludedAutoProviders()
            for (p in AiProvider.values()) {
                if (p != active && p !in excluded && isProviderReady(p)) {
                    if (p == AiProvider.CUSTOM && getCustomEndpoints().none { it.isReady() && it.enabledInAuto }) {
                        continue
                    }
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
        if (provider == AiProvider.CUSTOM) {
            return getActiveCustomEndpoint()?.scannedModels.orEmpty()
        }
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
        val cleaned = models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (provider == AiProvider.CUSTOM) {
            val act = getActiveCustomEndpoint()
            if (act != null) {
                upsertCustomEndpoint(act.copy(scannedModels = cleaned))
            } else {
                prefs.edit().putString("scanned_models_custom", cleaned.joinToString(",")).apply()
            }
            return
        }
        val joined = cleaned.joinToString(",")
        if (provider == AiProvider.GEMINI) {
            scannedModelsRaw = joined
        } else {
            prefs.edit().putString("scanned_models_${provider.id}", joined).apply()
        }
    }

    private fun pinnedKey(provider: AiProvider, customEndpointId: String): String {
        val scope = if (provider == AiProvider.CUSTOM) {
            val cid = customEndpointId.ifBlank { getActiveCustomEndpoint()?.id.orEmpty() }
            "custom_$cid"
        } else {
            provider.id
        }
        return "pinned_models_$scope"
    }

    fun getPinnedModels(provider: AiProvider, customEndpointId: String = ""): Set<String> {
        val raw = prefs.getString(pinnedKey(provider, customEndpointId), "") ?: ""
        return raw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    fun togglePinnedModel(provider: AiProvider, model: String, customEndpointId: String = ""): Boolean {
        val key = pinnedKey(provider, customEndpointId)
        val clean = model.trim()
        if (clean.isEmpty()) return false
        val current = (prefs.getString(key, "") ?: "").split("\n").map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        val nowPinned = if (clean in current) {
            current.removeAll { it == clean }
            false
        } else {
            current.add(clean)
            true
        }
        prefs.edit().putString(key, current.joinToString("\n")).apply()
        return nowPinned
    }

    fun setPinnedModels(provider: AiProvider, models: Collection<String>, customEndpointId: String = "") {
        val key = pinnedKey(provider, customEndpointId)
        val cleaned = models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleaned.isEmpty()) {
            prefs.edit().remove(key).apply()
        } else {
            prefs.edit().putString(key, cleaned.joinToString("\n")).apply()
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

    var agentVisualEffectsEnabled: Boolean
        get() = prefs.getBoolean("agent_visual_effects_enabled", true)
        set(value) = prefs.edit().putBoolean("agent_visual_effects_enabled", value).apply()

    var themePresetId: String
        get() = ThemePreset.fromId(prefs.getString("theme_preset_id", ThemePreset.SYSTEM.id)).id
        set(value) = prefs.edit().putString("theme_preset_id", ThemePreset.fromId(value).id).apply()

    var amoledBlackBg: Boolean
        get() = prefs.getBoolean("amoled_black_bg", false)
        set(value) = prefs.edit().putBoolean("amoled_black_bg", value).apply()

    var assistCometEnabled: Boolean
        get() = prefs.getBoolean("assist_comet_enabled", true)
        set(value) = prefs.edit().putBoolean("assist_comet_enabled", value).apply()

    var assistCometClockwise: Boolean
        get() = prefs.getBoolean("assist_comet_clockwise", true)
        set(value) = prefs.edit().putBoolean("assist_comet_clockwise", value).apply()

    var assistCometSpeedMode: String
        get() = prefs.getString("assist_comet_speed_mode", "angular")
            ?.takeIf { it == "angular" || it == "linear" } ?: "angular"
        set(value) {
            val clean = if (value == "linear") "linear" else "angular"
            prefs.edit().putString("assist_comet_speed_mode", clean).apply()
        }

    var assistCometSpeed: Float
        get() = prefs.getFloat("assist_comet_speed", 0.30f).coerceIn(0.12f, 0.90f)
        set(value) = prefs.edit().putFloat("assist_comet_speed", value.coerceIn(0.12f, 0.90f)).apply()

    var assistCometThicknessDp: Float
        get() = prefs.getFloat("assist_comet_thickness_dp", 3.0f).coerceIn(1.5f, 6.5f)
        set(value) = prefs.edit().putFloat("assist_comet_thickness_dp", value.coerceIn(1.5f, 6.5f)).apply()

    var assistCometTailFraction: Float
        get() = prefs.getFloat("assist_comet_tail_fraction", 0.26f).coerceIn(0.10f, 0.60f)
        set(value) = prefs.edit().putFloat("assist_comet_tail_fraction", value.coerceIn(0.10f, 0.60f)).apply()

    var assistCometFlashSpeed: Float
        get() = prefs.getFloat("assist_comet_flash_speed", 1.0f).coerceIn(0.40f, 2.20f)
        set(value) = prefs.edit().putFloat("assist_comet_flash_speed", value.coerceIn(0.40f, 2.20f)).apply()

    var assistCometGlowEnabled: Boolean
        get() = prefs.getBoolean("assist_comet_glow_enabled", true)
        set(value) = prefs.edit().putBoolean("assist_comet_glow_enabled", value).apply()

    var assistCometPulseEnabled: Boolean
        get() = prefs.getBoolean("assist_comet_pulse_enabled", true)
        set(value) = prefs.edit().putBoolean("assist_comet_pulse_enabled", value).apply()

    var devModeEnabled: Boolean
        get() = prefs.getBoolean("dev_mode_enabled", false)
        set(value) = prefs.edit().putBoolean("dev_mode_enabled", value).apply()

    var updateChannel: String
        get() = prefs.getString("update_channel", "stable")
            ?.takeIf { it == "stable" || it == "dev" } ?: "stable"
        set(value) {
            val clean = if (value == "dev") "dev" else "stable"
            prefs.edit().putString("update_channel", clean).apply()
        }

    var devVerboseHttpLogs: Boolean
        get() = prefs.getBoolean("dev_verbose_http_logs", false)
        set(value) = prefs.edit().putBoolean("dev_verbose_http_logs", value).apply()

    var devStrictModelMode: Boolean
        get() = prefs.getBoolean("dev_strict_model_mode", false)
        set(value) = prefs.edit().putBoolean("dev_strict_model_mode", value).apply()

    var devTimeoutMultiplier: Float
        get() = prefs.getFloat("dev_timeout_multiplier", 1.0f).coerceIn(0.50f, 3.00f)
        set(value) = prefs.edit().putFloat("dev_timeout_multiplier", value.coerceIn(0.50f, 3.00f)).apply()

    var devApkSecretKey: String
        get() = prefs.getString("dev_apk_secret_key", "") ?: ""
        set(value) = prefs.edit().putString("dev_apk_secret_key", value.trim()).apply()

    val isDevVerboseHttpActive: Boolean
        get() = devModeEnabled && devVerboseHttpLogs

    val isDevStrictModelActive: Boolean
        get() = devModeEnabled && devStrictModelMode

    val effectiveTimeoutMultiplier: Float
        get() = if (devModeEnabled) devTimeoutMultiplier else 1.0f

    fun resetAssistCometSettings() {
        prefs.edit()
            .putBoolean("assist_comet_clockwise", true)
            .putString("assist_comet_speed_mode", "angular")
            .putFloat("assist_comet_speed", 0.30f)
            .putFloat("assist_comet_thickness_dp", 3.0f)
            .putFloat("assist_comet_tail_fraction", 0.26f)
            .putFloat("assist_comet_flash_speed", 1.0f)
            .putBoolean("assist_comet_glow_enabled", true)
            .putBoolean("assist_comet_pulse_enabled", true)
            .apply()
    }

    var showAgentScenarios: Boolean
        get() = prefs.getBoolean(KEY_SHOW_AGENT_SCENARIOS, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_AGENT_SCENARIOS, value).apply()

    fun getAgentScenarios(): List<AgentScenario> {
        if (!prefs.contains(KEY_AGENT_SCENARIOS_JSON)) return DEFAULT_AGENT_SCENARIOS
        val raw = prefs.getString(KEY_AGENT_SCENARIOS_JSON, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<AgentScenario>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val lbl = o.optString("l", "").trim()
                val pr = o.optString("p", "")
                if (lbl.isNotEmpty() && pr.isNotBlank()) {
                    out.add(AgentScenario(lbl, pr))
                }
            }
            out
        } catch (_: Exception) {
            DEFAULT_AGENT_SCENARIOS
        }
    }

    fun saveAgentScenarios(list: List<AgentScenario>) {
        val arr = JSONArray()
        list.forEach { item ->
            val lbl = item.label.trim().take(40)
            val pr = item.prompt.trimStart()
            if (lbl.isNotEmpty() && pr.isNotBlank()) {
                arr.put(JSONObject().apply {
                    put("l", lbl)
                    put("p", pr)
                })
            }
        }
        prefs.edit().putString(KEY_AGENT_SCENARIOS_JSON, arr.toString()).apply()
    }

    fun resetAgentScenariosToDefault() {
        prefs.edit().remove(KEY_AGENT_SCENARIOS_JSON).apply()
    }

    var hasSeenOnboarding: Boolean
        get() = prefs.getBoolean("has_seen_onboarding", false)
        set(value) = prefs.edit().putBoolean("has_seen_onboarding", value).apply()

    init {
        AgentState.hideWaitsInReport = hideWaitsInReport
        GeminiKeyValidator.attachPrefs(prefs)
    }

    fun applyMemoryUpdate(rawUpdate: String): String = synchronized(memoryLock) {
        val clean = rawUpdate.trim()
        if (clean.isEmpty()) return ""
        val lines = userMemory.lines().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        if (clean.startsWith("-")) {
            val rawTarget = clean.removePrefix("-").trim()
            val target = rawTarget.lowercase()
            if (target.length >= 3) {
                val removed = lines.removeAll { it.lowercase().contains(target) }
                if (!removed) return ""
                userMemory = lines.joinToString("\n")
                return "Удалено из памяти: $rawTarget"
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

    @Volatile private var legacySearchMigrated: Boolean = false

    private fun migrateLegacySearchKeysIfNeeded() {
        if (legacySearchMigrated) return
        synchronized(memoryLock) {
            if (legacySearchMigrated) return
            val legacy = prefs.getString("search_api_keys", "").orEmpty().trim()
            if (legacy.isNotEmpty()) {
                val tvly = legacy.lines()
                    .map { it.trim() }
                    .filter { it.startsWith("tvly-", ignoreCase = true) }
                if (tvly.isNotEmpty()) {
                    val existing = prefs.getString("search_keys_tavily", "").orEmpty()
                        .lines().map { it.trim() }.filter { it.isNotEmpty() }
                    val merged = (existing + tvly).distinct()
                    prefs.edit().putString("search_keys_tavily", merged.joinToString("\n")).apply()
                }
                // Очищаем старое общее поле (включая убранный Brave)
                prefs.edit().remove("search_api_keys").apply()
            }
            legacySearchMigrated = true
        }
    }

    var activeSearchProviderId: String
        get() = prefs.getString("active_search_provider", SearchProvider.TAVILY.id) ?: SearchProvider.TAVILY.id
        set(value) = prefs.edit().putString("active_search_provider", SearchProvider.fromId(value).id).apply()

    var activeSearchProvider: SearchProvider
        get() = SearchProvider.fromId(activeSearchProviderId)
        set(value) { activeSearchProviderId = value.id }

    fun getSearchProviderKeysRaw(provider: SearchProvider): String {
        migrateLegacySearchKeysIfNeeded()
        return prefs.getString("search_keys_${provider.id}", "") ?: ""
    }

    fun setSearchProviderKeysRaw(provider: SearchProvider, raw: String) {
        migrateLegacySearchKeysIfNeeded()
        val cleaned = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")
        prefs.edit().putString("search_keys_${provider.id}", cleaned).apply()
    }

    fun getSearchProviderKeysList(provider: SearchProvider): List<String> {
        return getSearchProviderKeysRaw(provider).lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    fun getAllSearchKeysCount(): Int {
        migrateLegacySearchKeysIfNeeded()
        return SearchProvider.values().sumOf { getSearchProviderKeysList(it).size }
    }

    fun getSearchProviderCandidateOrder(): List<SearchProvider> {
        migrateLegacySearchKeysIfNeeded()
        val act = activeSearchProvider
        val ordered = listOf(act) + SearchProvider.values().filter { it != act }
        return ordered.filter { getSearchProviderKeysList(it).isNotEmpty() }
    }

    fun getSearchKeyCandidates(): List<Pair<SearchProvider, String>> {
        val out = mutableListOf<Pair<SearchProvider, String>>()
        for (prov in getSearchProviderCandidateOrder()) {
            for (k in getSearchProviderKeysList(prov)) {
                out.add(prov to k)
            }
        }
        return out
    }

    var searchApiKeysRaw: String
        get() = getSearchProviderKeysRaw(SearchProvider.TAVILY)
        set(value) = setSearchProviderKeysRaw(SearchProvider.TAVILY, value)

    fun getSearchApiKeysList(): List<String> = getSearchKeyCandidates().map { it.second }

    fun getApiKeysList(): List<String> {
        return apiKeysRaw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    fun getNextApiKey(): String? = getNextProviderApiKey(AiProvider.GEMINI)
}
