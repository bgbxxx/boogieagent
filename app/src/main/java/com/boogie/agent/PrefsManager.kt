package com.boogie.agent

import android.content.Context

class PrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("boogie_agent_prefs", Context.MODE_PRIVATE)
    private var keyIndex = 0

    var apiKeysRaw: String
        get() = prefs.getString("api_keys", "") ?: ""
        set(value) = prefs.edit().putString("api_keys", value).apply()

    var userMemory: String
        get() = prefs.getString(
            "user_memory",
            "Меня зовут Саша (17 лет). Общайся от моего имени естественно, вежливо и без канцелярита, подстраиваясь под стиль собеседника в переписке."
        ) ?: ""
        set(value) = prefs.edit().putString("user_memory", value).apply()

    var modelName: String
        get() = prefs.getString("model_name", "gemini-2.5-flash") ?: "gemini-2.5-flash"
        set(value) = prefs.edit().putString("model_name", value).apply()

    fun getApiKeysList(): List<String> {
        return apiKeysRaw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    fun getNextApiKey(): String? {
        val keys = getApiKeysList()
        if (keys.isEmpty()) return null
        val key = keys[keyIndex % keys.size]
        keyIndex++
        return key
    }
}
