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
        val root = JSONObject().apply {
            put("app", "Niobi")
            put("version", 1)
            put("exportedAt", System.currentTimeMillis())
            put("includeApiKeys", includeApiKeys)
            put("settings", JSONObject().apply {
                put("modelName", modelName)
                put("windowModeId", windowModeId)
                put("autoSendMessages", autoSendMessages)
                put("hideWaitsInReport", hideWaitsInReport)
                put("thinkingMode", thinkingMode)
            })
            put("userMemory", userMemory)
            if (includeApiKeys) {
                put("apiKeysRaw", apiKeysRaw)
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
            val keysRaw = if (root.has("apiKeysRaw")) root.optString("apiKeysRaw", "") else ""
            val keysCount = keysRaw.lines().map { it.trim() }.count { it.isNotEmpty() }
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
                parts.add("настройки")
            }

            if (root.has("userMemory")) {
                prefs.userMemory = root.optString("userMemory", "")
                parts.add("память")
            }

            if (root.has("apiKeysRaw")) {
                val importedKeys = root.optString("apiKeysRaw", "")
                if (importedKeys.isNotBlank()) {
                    prefs.apiKeysRaw = importedKeys
                    val cnt = importedKeys.lines().map { it.trim() }.count { it.isNotEmpty() }
                    parts.add("API-ключи ($cnt)")
                }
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
