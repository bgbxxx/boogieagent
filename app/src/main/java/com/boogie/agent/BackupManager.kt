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
        val providerModelsObj = JSONObject().apply {
            AiProvider.values().forEach { p ->
                val m = if (p == AiProvider.GEMINI) modelName else prefs.getProviderModel(p)
                put(p.id, m)
            }
        }
        val root = JSONObject().apply {
            put("app", "Niobi")
            put("version", 2)
            put("exportedAt", System.currentTimeMillis())
            put("includeApiKeys", includeApiKeys)
            put("settings", JSONObject().apply {
                put("modelName", modelName)
                put("modelSelectionMode", prefs.modelSelectionMode)
                put("windowModeId", windowModeId)
                put("autoSendMessages", autoSendMessages)
                put("hideWaitsInReport", hideWaitsInReport)
                put("thinkingMode", thinkingMode)
                put("activeProviderId", prefs.activeProviderId)
                put("autoSwitchProvider", prefs.autoSwitchProvider)
                put("excludedAutoProviders", prefs.excludedAutoProvidersRaw)
                put("customProviderBaseUrl", prefs.customProviderBaseUrl)
                put("providerModels", providerModelsObj)
            })
            put("userMemory", userMemory)
            if (includeApiKeys) {
                put("apiKeysRaw", apiKeysRaw)
                val provKeysObj = JSONObject()
                AiProvider.values().forEach { p ->
                    val raw = if (p == AiProvider.GEMINI) apiKeysRaw else prefs.getProviderKeysRaw(p)
                    if (raw.isNotBlank()) provKeysObj.put(p.id, raw)
                }
                put("providerKeys", provKeysObj)
            }
            put("sessions", ChatHistoryStore.exportToJsonArray(context))
        }
        return root.toString(2)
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
            val sessionsCount = root.optJSONArray("sessions")?.length() ?: 0
            if (settings == null && !hasMemory && keysCount == 0 && sessionsCount == 0) {
                return Result.failure(IllegalArgumentException("Файл не содержит данных Niobi"))
            }
            Result.success(BackupPreview(settings != null, hasMemory, keysCount, sessionsCount, rawJson))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun applyBackup(context: Context, prefs: PrefsManager, rawJson: String): Result<String> {
        return try {
            val root = JSONObject(rawJson)
            val parts = mutableListOf<String>()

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
                val tm = s.optString("thinkingMode", "").trim()
                if (tm in listOf("auto", "always", "off")) prefs.thinkingMode = tm

                val ap = s.optString("activeProviderId", "").trim()
                if (ap.isNotEmpty()) prefs.activeProviderId = AiProvider.fromId(ap).id
                if (s.has("autoSwitchProvider")) {
                    prefs.autoSwitchProvider = s.optBoolean("autoSwitchProvider", true)
                }
                if (s.has("customProviderBaseUrl")) {
                    prefs.customProviderBaseUrl = s.optString("customProviderBaseUrl", "").trim()
                }
if (s.has("excludedAutoProviders")) {
                    prefs.excludedAutoProvidersRaw = s.optString("excludedAutoProviders", "")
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

            var totalImportedKeys = 0
            val provKeys = root.optJSONObject("providerKeys")
            if (provKeys != null) {
                AiProvider.values().forEach { p ->
                    val raw = provKeys.optString(p.id, "")
                    if (raw.isNotBlank()) {
                        prefs.setProviderKeysRaw(p, raw)
                        totalImportedKeys += raw.lines().map { it.trim() }.count { it.isNotEmpty() }
                    }
                }
            } else if (root.has("apiKeysRaw")) {
                val importedKeys = root.optString("apiKeysRaw", "")
                if (importedKeys.isNotBlank()) {
                    prefs.apiKeysRaw = importedKeys
                    totalImportedKeys = importedKeys.lines().map { it.trim() }.count { it.isNotEmpty() }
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
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
