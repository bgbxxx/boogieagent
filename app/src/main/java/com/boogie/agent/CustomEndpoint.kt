package com.boogie.agent

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.UUID

data class CustomEndpoint(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val defaultModel: String = "gpt-4o-mini",
    val scannedModels: List<String> = emptyList(),
    val enabledInAuto: Boolean = true
) {
    fun normalizedBaseUrl(): String = AiProvider.normalizeCustomBaseUrl(baseUrl)

    fun isReady(): Boolean = normalizedBaseUrl().isNotEmpty() && apiKey.trim().length >= 4

    fun toJson(includeApiKey: Boolean = true): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name.trim().ifEmpty { deriveNameFromUrl(baseUrl) })
        put("baseUrl", baseUrl.trim())
        put("apiKey", if (includeApiKey) apiKey.trim() else "")
        put("defaultModel", defaultModel.trim().ifEmpty { "gpt-4o-mini" })
        put("enabledInAuto", enabledInAuto)
        val arr = JSONArray()
        scannedModels.distinct().take(60).forEach { arr.put(it) }
        put("scannedModels", arr)
    }

    companion object {
        fun deriveNameFromUrl(rawUrl: String): String {
            return try {
                val norm = AiProvider.normalizeCustomBaseUrl(rawUrl)
                val host = URI(norm).host.orEmpty().removePrefix("api.").removePrefix("www.")
                host.substringBefore('.').replaceFirstChar { it.uppercase() }.ifBlank { "Свой API" }
            } catch (_: Exception) {
                "Свой API"
            }
        }

        fun fromJson(obj: JSONObject): CustomEndpoint? {
            val url = obj.optString("baseUrl", "").trim()
            val key = obj.optString("apiKey", "").trim()
            if (url.isEmpty() && key.isEmpty()) return null
            val scanned = mutableListOf<String>()
            val arr = obj.optJSONArray("scannedModels")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val m = arr.optString(i, "").trim()
                    if (m.isNotEmpty()) scanned.add(m)
                }
            }
            return CustomEndpoint(
                id = obj.optString("id", "").trim().ifEmpty { UUID.randomUUID().toString() },
                name = obj.optString("name", "").trim().ifEmpty { deriveNameFromUrl(url) },
                baseUrl = url,
                apiKey = key,
                defaultModel = obj.optString("defaultModel", "gpt-4o-mini").trim().ifEmpty { "gpt-4o-mini" },
                scannedModels = scanned.distinct(),
                enabledInAuto = obj.optBoolean("enabledInAuto", true)
            )
        }
    }
}
