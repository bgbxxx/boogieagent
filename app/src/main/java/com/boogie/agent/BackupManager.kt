package com.boogie.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class BackupPreview(
    val hasSettings: Boolean,
    val hasMemory: Boolean,
    val apiKeysCount: Int,
    val sessionsCount: Int,
    val rawJson: String
)

object BackupManager {

    fun buildBackupJson(
        context: Context,
        modelName: String,
        windowModeId: String,
        autoSendMessages: Boolean,
        hideWaitsInReport: Boolean,
        userMemory: String,
        apiKeysRaw: String,
        includeApiKeys: Boolean,
        thinkingMode: String = "auto"
    ): String {
        val prefs = PrefsManager(context)
        val activeProv = prefs.activeProvider
        val geminiModel = if (activeProv == AiProvider.GEMINI) modelName else prefs.getProviderModel(AiProvider.GEMINI)
        val providerModelsObj = JSONObject().apply {
            AiProvider.values().forEach { p ->
                val m = if (p == activeProv) modelName else prefs.getProviderModel(p)
                put(p.id, m)
            }
        }
        val customArr = JSONArray().apply {
            prefs.getCustomEndpoints().forEach { ep ->
                put(ep.toJson(includeApiKey = includeApiKeys))
            }
        }
        val root = JSONObject().apply {
            put("app", "Niobi")
            put("version", 3)
            put("exportedAt", System.currentTimeMillis())
            put("includeApiKeys", includeApiKeys)
            put("settings", JSONObject().apply {
                put("modelName", geminiModel)
                put("modelSelectionMode", prefs.modelSelectionMode)
                put("windowModeId", windowModeId)
                put("autoSendMessages", autoSendMessages)
                put("hideWaitsInReport", hideWaitsInReport)
                put("agentVisualEffectsEnabled", prefs.agentVisualEffectsEnabled)
                put("thinkingMode", thinkingMode)
                put("activeProviderId", prefs.activeProviderId)
                put("activeSearchProviderId", prefs.activeSearchProviderId)
                put("activeCustomEndpointId", prefs.activeCustomEndpointId)
                put("autoSwitchProvider", prefs.autoSwitchProvider)
                put("excludedAutoProviders", prefs.excludedAutoProvidersRaw)
                put("customProviderBaseUrl", prefs.customProviderBaseUrl)
                put("providerModels", providerModelsObj)
                if (customArr.length() > 0) {
                    put("customEndpoints", customArr)
                }
            })
            put("userMemory", userMemory)
            if (includeApiKeys) {
                val effGeminiRaw = apiKeysRaw.ifBlank { prefs.apiKeysRaw }
                put("apiKeysRaw", effGeminiRaw)
                val provKeysObj = JSONObject()
                AiProvider.values().forEach { p ->
                    if (p == AiProvider.CUSTOM) return@forEach
                    val raw = if (p == AiProvider.GEMINI) effGeminiRaw else prefs.getProviderKeysRaw(p)
                    if (raw.isNotBlank()) provKeysObj.put(p.id, raw)
                }
                put("providerKeys", provKeysObj)
                val searchKeysObj = JSONObject()
                SearchProvider.values().forEach { sp ->
                    val raw = prefs.getSearchProviderKeysRaw(sp)
                    if (raw.isNotBlank()) searchKeysObj.put(sp.id, raw)
                }
                if (searchKeysObj.length() > 0) {
                    put("searchProviderKeys", searchKeysObj)
                }
            }
            put("sessions", ChatHistoryStore.exportToJsonArray(context))
        }
        return try {
            root.toString(2)
        } catch (_: OutOfMemoryError) {
            root.toString()
        }
    }

    fun parsePreview(rawJson: String): Result<BackupPreview> {
        return try {
            val root = JSONObject(rawJson)
            val settings = root.optJSONObject("settings")
            val hasMemory = root.has("userMemory")
            var keysCount = 0
            val provKeys = root.optJSONObject("providerKeys")
            if (provKeys != null) {
                val it = provKeys.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val v = provKeys.optString(k, "")
                    keysCount += v.lines().map { l -> l.trim() }.count { l -> l.isNotEmpty() }
                }
            } else if (root.has("apiKeysRaw")) {
                val keysRaw = root.optString("apiKeysRaw", "")
                keysCount = keysRaw.lines().map { it.trim() }.count { it.isNotEmpty() }
            }
            val customArr = settings?.optJSONArray("customEndpoints")
            if (customArr != null) {
                for (i in 0 until customArr.length()) {
                    val key = customArr.optJSONObject(i)?.optString("apiKey", "")?.trim().orEmpty()
                    if (key.isNotEmpty()) keysCount++
                }
            }
            val searchProvKeysPreview = root.optJSONObject("searchProviderKeys")
            if (searchProvKeysPreview != null) {
                val it = searchProvKeysPreview.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val v = searchProvKeysPreview.optString(k, "")
                    keysCount += v.lines().map { l -> l.trim() }.count { l -> l.isNotEmpty() }
                }
            } else if (root.has("searchApiKeysRaw")) {
                keysCount += root.optString("searchApiKeysRaw", "").lines().map { it.trim() }.count { it.startsWith("tvly-", ignoreCase = true) }
            }
            val sessionsCount = root.optJSONArray("sessions")?.length() ?: 0
            if (settings == null && !hasMemory && keysCount == 0 && sessionsCount == 0) {
                return Result.failure(IllegalArgumentException("Файл не содержит данных Niobi"))
            }
            Result.success(BackupPreview(settings != null, hasMemory, keysCount, sessionsCount, rawJson))
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    fun applyBackup(context: Context, prefs: PrefsManager, rawJson: String): Result<String> {
        return try {
            val root = JSONObject(rawJson)
            val parts = mutableListOf<String>()
            var totalImportedKeys = 0

            root.optJSONObject("settings")?.let { s ->
                val m = s.optString("modelName", "").trim()
                if (m.isNotEmpty()) prefs.modelName = m
                val msm = s.optString("modelSelectionMode", "").trim()
                if (msm in listOf("auto", "manual")) prefs.modelSelectionMode = msm
                val wm = s.optString("windowModeId", "").trim()
                if (wm.isNotEmpty()) {
                    val mode = WindowMode.fromId(wm)
                    prefs.windowModeId = mode.id
                    AgentState.windowMode = mode
                    AgentAccessibilityService.instance?.onWindowModeChanged(mode)
                    OverlayService.instance?.refreshWindowModeButton()
                }
                if (s.has("autoSendMessages")) {
                    prefs.autoSendMessages = s.optBoolean("autoSendMessages", prefs.autoSendMessages)
                }
                if (s.has("hideWaitsInReport")) {
                    prefs.hideWaitsInReport = s.optBoolean("hideWaitsInReport", prefs.hideWaitsInReport)
                }
                if (s.has("agentVisualEffectsEnabled")) {
                    prefs.agentVisualEffectsEnabled = s.optBoolean("agentVisualEffectsEnabled", prefs.agentVisualEffectsEnabled)
                }
                val tm = s.optString("thinkingMode", "").trim()
                if (tm in listOf("auto", "always", "off")) prefs.thinkingMode = tm

                val ap = s.optString("activeProviderId", "").trim()
                if (ap.isNotEmpty()) prefs.activeProviderId = AiProvider.fromId(ap).id
                val asp = s.optString("activeSearchProviderId", "").trim()
                if (asp.isNotEmpty()) prefs.activeSearchProviderId = SearchProvider.fromId(asp).id
                if (s.has("autoSwitchProvider")) {
                    prefs.autoSwitchProvider = s.optBoolean("autoSwitchProvider", true)
                }
                if (s.has("customProviderBaseUrl")) {
                    prefs.customProviderBaseUrl = s.optString("customProviderBaseUrl", "").trim()
                }
                if (s.has("excludedAutoProviders")) {
                    prefs.excludedAutoProvidersRaw = s.optString("excludedAutoProviders", "")
                }
                s.optJSONArray("customEndpoints")?.let { arr ->
                    val existingById = prefs.getCustomEndpoints().associateBy { it.id }
                    val importedList = mutableListOf<CustomEndpoint>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val parsed = CustomEndpoint.fromJson(obj) ?: continue
                        val mergedKey = parsed.apiKey.ifBlank { existingById[parsed.id]?.apiKey.orEmpty() }
                        val merged = parsed.copy(apiKey = mergedKey)
                        importedList.add(merged)
                        if (parsed.apiKey.isNotBlank()) totalImportedKeys++
                    }
                    if (importedList.isNotEmpty()) {
                        prefs.saveCustomEndpoints(importedList)
                        val actCid = s.optString("activeCustomEndpointId", "").trim()
                        if (actCid.isNotEmpty()) prefs.setActiveCustomEndpoint(actCid)
                    }
                }
                s.optJSONObject("providerModels")?.let { pm ->
                    AiProvider.values().forEach { p ->
                        val pmVal = pm.optString(p.id, "").trim()
                        if (pmVal.isNotEmpty()) prefs.setProviderModel(p, pmVal)
                    }
                }
                parts.add("настройки")
            }

            if (root.has("userMemory")) {
                prefs.userMemory = root.optString("userMemory", "")
                parts.add("память")
            }

            val provKeys = root.optJSONObject("providerKeys")
            if (provKeys != null) {
                AiProvider.values().forEach { p ->
                    val raw = provKeys.optString(p.id, "")
                    if (raw.isNotBlank()) {
                        if (p == AiProvider.CUSTOM) {
                            if (prefs.getCustomEndpoints().isEmpty()) {
                                val legacyUrl = prefs.customProviderBaseUrl
                                val firstKey = raw.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
                                if (firstKey.isNotEmpty()) {
                                    prefs.upsertCustomEndpoint(
                                        CustomEndpoint(
                                            name = CustomEndpoint.deriveNameFromUrl(legacyUrl),
                                            baseUrl = legacyUrl,
                                            apiKey = firstKey
                                        ),
                                        makeActive = true
                                    )
                                    totalImportedKeys++
                                }
                            }
                        } else {
                            prefs.setProviderKeysRaw(p, raw)
                            totalImportedKeys += raw.lines().map { it.trim() }.count { it.isNotEmpty() }
                        }
                    }
                }
            } else if (root.has("apiKeysRaw")) {
                val importedKeys = root.optString("apiKeysRaw", "")
                if (importedKeys.isNotBlank()) {
                    prefs.apiKeysRaw = importedKeys
                    totalImportedKeys += importedKeys.lines().map { it.trim() }.count { it.isNotEmpty() }
                }
            }
            val searchProvKeys = root.optJSONObject("searchProviderKeys")
            if (searchProvKeys != null) {
                SearchProvider.values().forEach { sp ->
                    val raw = searchProvKeys.optString(sp.id, "")
                    if (raw.isNotBlank()) {
                        prefs.setSearchProviderKeysRaw(sp, raw)
                        totalImportedKeys += raw.lines().map { it.trim() }.count { it.isNotEmpty() }
                    }
                }
            } else if (root.has("searchApiKeysRaw")) {
                val tvlyOnly = root.optString("searchApiKeysRaw", "").lines()
                    .map { it.trim() }
                    .filter { it.startsWith("tvly-", ignoreCase = true) }
                if (tvlyOnly.isNotEmpty()) {
                    prefs.setSearchProviderKeysRaw(SearchProvider.TAVILY, tvlyOnly.joinToString("\n"))
                    totalImportedKeys += tvlyOnly.size
                }
            }
            if (totalImportedKeys > 0) {
                parts.add("API-ключи ($totalImportedKeys)")
            }

            val sessionsArr: JSONArray? = root.optJSONArray("sessions")
            if (sessionsArr != null && sessionsArr.length() > 0) {
                val count = ChatHistoryStore.importFromJsonArray(context, sessionsArr)
                parts.add("чаты ($count)")
                AgentState.notifyHistoryChanged()
            }

            Result.success("Восстановлено: ${parts.joinToString(", ")}")
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }
}
