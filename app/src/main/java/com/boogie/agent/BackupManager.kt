package com.boogie.agent

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class BackupPreview(
    val hasSettings: Boolean,
    val hasMemory: Boolean,
    val apiKeysCount: Int,
    val sessionsCount: Int,
    val mediaCount: Int = 0,
    val mediaBytes: Long = 0L,
    val isZip: Boolean = false,
    val rawJson: String = "",
    val stagedZipFile: File? = null
) {
    fun cleanupTemp() {
        try {
            stagedZipFile?.let { if (it.exists()) it.delete() }
        } catch (_: Exception) {}
    }
}

object BackupManager {

    private const val BACKUP_JSON_ENTRY = "backup.json"
    private const val MEDIA_DIR_PREFIX = "media/"
    private const val MAX_JSON_ENTRY_BYTES = 32L * 1024L * 1024L
    private const val MAX_MEDIA_ENTRY_BYTES = 24L * 1024L * 1024L
    private const val MAX_ZIP_ENTRIES = 600

    private fun attachmentsDir(context: Context): File =
        File(context.applicationContext.filesDir, "attachments").apply { mkdirs() }

    private fun backupTempDir(context: Context): File =
        File(context.applicationContext.cacheDir, "backup_tmp").apply { mkdirs() }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[^a-zA-Z0-9а-яА-ЯёЁ._\\- ]"), "_").trim()
        return cleaned.take(72).ifEmpty { "file" }
    }

    private fun buildBackupRoot(
        context: Context,
        modelName: String,
        windowModeId: String,
        autoSendMessages: Boolean,
        hideWaitsInReport: Boolean,
        userMemory: String,
        apiKeysRaw: String,
        includeApiKeys: Boolean,
        thinkingMode: String,
        mediaMapOut: MutableMap<String, File>? = null
    ): JSONObject {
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

        val sessionsArr = ChatHistoryStore.exportToJsonArray(context)
        if (mediaMapOut != null) {
            val pathToZipEntry = LinkedHashMap<String, String>()
            val usedEntries = HashSet<String>()
            for (i in 0 until sessionsArr.length()) {
                val sObj = sessionsArr.optJSONObject(i) ?: continue
                val msgs = sObj.optJSONArray("messages") ?: continue
                for (j in 0 until msgs.length()) {
                    val mObj = msgs.optJSONObject(j) ?: continue
                    val atts = mObj.optJSONArray("attachments") ?: continue
                    for (k in 0 until atts.length()) {
                        val aObj = atts.optJSONObject(k) ?: continue
                        val localPath = aObj.optString("localPath", "").trim()
                        if (localPath.isEmpty()) continue
                        val cachedEntry = pathToZipEntry[localPath]
                        if (cachedEntry != null) {
                            aObj.put("zipEntry", cachedEntry)
                            continue
                        }
                        val f = File(localPath)
                        if (!f.exists() || !f.isFile || f.length() <= 0L || f.length() > MAX_MEDIA_ENTRY_BYTES) continue
                        val baseName = sanitizeFileName(f.name)
                        var entryName = "$MEDIA_DIR_PREFIX$baseName"
                        var dedupIdx = 1
                        while (!usedEntries.add(entryName)) {
                            val dot = baseName.lastIndexOf('.')
                            val stem = if (dot > 0) baseName.substring(0, dot) else baseName
                            val ext = if (dot > 0) baseName.substring(dot) else ""
                            entryName = "$MEDIA_DIR_PREFIX${stem}_${dedupIdx++}$ext"
                        }
                        pathToZipEntry[localPath] = entryName
                        mediaMapOut[entryName] = f
                        aObj.put("zipEntry", entryName)
                    }
                }
            }
        }

        return JSONObject().apply {
            put("app", "Niobi")
            put("version", 5)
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
                put("smartRouterEnabled", prefs.smartRouterEnabled)
                put("routerSelectionMode", prefs.routerSelectionMode)
                put("routerProviderId", prefs.routerProviderId)
                put("routerCustomEndpointId", prefs.routerCustomEndpointId)
                put("routerModel", prefs.routerModel)
                put("excludedAutoProviders", prefs.excludedAutoProvidersRaw)
                put("customProviderBaseUrl", prefs.customProviderBaseUrl)
                put("providerModels", providerModelsObj)
                if (customArr.length() > 0) {
                    put("customEndpoints", customArr)
                }
                put("themePresetId", prefs.themePresetId)
                put("amoledBlackBg", prefs.amoledBlackBg)
                put("assistCometEnabled", prefs.assistCometEnabled)
                put("assistCometClockwise", prefs.assistCometClockwise)
                put("assistCometSpeedMode", prefs.assistCometSpeedMode)
                put("assistCometSpeed", prefs.assistCometSpeed.toDouble())
                put("assistCometThicknessDp", prefs.assistCometThicknessDp.toDouble())
                put("assistCometTailFraction", prefs.assistCometTailFraction.toDouble())
                put("assistCometFlashSpeed", prefs.assistCometFlashSpeed.toDouble())
                put("assistCometGlowEnabled", prefs.assistCometGlowEnabled)
                put("assistCometPulseEnabled", prefs.assistCometPulseEnabled)
                put("showAgentScenarios", prefs.showAgentScenarios)
                val scenariosArr = JSONArray()
                prefs.getAgentScenarios().forEach { sc ->
                    scenariosArr.put(JSONObject().apply {
                        put("l", sc.label)
                        put("p", sc.prompt)
                    })
                }
                put("agentScenarios", scenariosArr)
                val pinnedObj = JSONObject()
                AiProvider.values().forEach { p ->
                    if (p == AiProvider.CUSTOM) return@forEach
                    val pins = prefs.getPinnedModels(p)
                    if (pins.isNotEmpty()) {
                        val arr = JSONArray()
                        pins.forEach { arr.put(it) }
                        pinnedObj.put(p.id, arr)
                    }
                }
                prefs.getCustomEndpoints().forEach { ep ->
                    val pins = prefs.getPinnedModels(AiProvider.CUSTOM, ep.id)
                    if (pins.isNotEmpty()) {
                        val arr = JSONArray()
                        pins.forEach { arr.put(it) }
                        pinnedObj.put("custom:${ep.id}", arr)
                    }
                }
                if (pinnedObj.length() > 0) {
                    put("pinnedModels", pinnedObj)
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
            put("sessions", sessionsArr)
        }
    }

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
        val root = buildBackupRoot(
            context = context,
            modelName = modelName,
            windowModeId = windowModeId,
            autoSendMessages = autoSendMessages,
            hideWaitsInReport = hideWaitsInReport,
            userMemory = userMemory,
            apiKeysRaw = apiKeysRaw,
            includeApiKeys = includeApiKeys,
            thinkingMode = thinkingMode,
            mediaMapOut = null
        )
        return try {
            root.toString(2)
        } catch (_: OutOfMemoryError) {
            root.toString()
        }
    }

    fun exportBackupZipToUri(
        context: Context,
        uri: Uri,
        modelName: String,
        windowModeId: String,
        autoSendMessages: Boolean,
        hideWaitsInReport: Boolean,
        userMemory: String,
        apiKeysRaw: String,
        includeApiKeys: Boolean,
        thinkingMode: String = "auto"
    ): Result<Pair<Int, Long>> {
        return try {
            val mediaMap = LinkedHashMap<String, File>()
            val root = buildBackupRoot(
                context = context,
                modelName = modelName,
                windowModeId = windowModeId,
                autoSendMessages = autoSendMessages,
                hideWaitsInReport = hideWaitsInReport,
                userMemory = userMemory,
                apiKeysRaw = apiKeysRaw,
                includeApiKeys = includeApiKeys,
                thinkingMode = thinkingMode,
                mediaMapOut = mediaMap
            )
            val jsonBytes = root.toString().toByteArray(Charsets.UTF_8)
            val outStream = context.contentResolver.openOutputStream(uri)
                ?: return Result.failure(IllegalStateException("Не удалось открыть файл для записи"))

            var totalMediaBytes = 0L
            var packedMedia = 0
            outStream.use { rawOut ->
                ZipOutputStream(BufferedOutputStream(rawOut, 32 * 1024)).use { zos ->
                    zos.setLevel(6)
                    zos.putNextEntry(ZipEntry(BACKUP_JSON_ENTRY))
                    zos.write(jsonBytes)
                    zos.closeEntry()

                    val buf = ByteArray(32 * 1024)
                    for ((entryName, file) in mediaMap) {
                        if (!file.exists() || !file.isFile) continue
                        try {
                            zos.putNextEntry(ZipEntry(entryName))
                            file.inputStream().use { inp ->
                                while (true) {
                                    val n = inp.read(buf)
                                    if (n <= 0) break
                                    zos.write(buf, 0, n)
                                    totalMediaBytes += n
                                }
                            }
                            zos.closeEntry()
                            packedMedia++
                        } catch (_: Exception) {
                            try { zos.closeEntry() } catch (_: Exception) {}
                        }
                    }
                    zos.finish()
                }
            }
            Result.success(packedMedia to totalMediaBytes)
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    private fun readZipHeader(file: File): Boolean {
        return try {
            file.inputStream().use { inp ->
                val sig = ByteArray(4)
                val n = inp.read(sig)
                n >= 2 && sig[0] == 0x50.toByte() && sig[1] == 0x4B.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun parsePreviewFromUri(context: Context, uri: Uri): Result<BackupPreview> {
        val tmpDir = backupTempDir(context)
        val tmpFile = File(tmpDir, "import_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.tmp")
        return try {
            val inp = context.contentResolver.openInputStream(uri)
                ?: return Result.failure(IllegalArgumentException("Не удалось открыть выбранный файл"))
            inp.use { src ->
                FileOutputStream(tmpFile).use { dst ->
                    src.copyTo(dst, 32 * 1024)
                }
            }
            if (readZipHeader(tmpFile)) {
                var backupJson: String? = null
                var mediaCount = 0
                var mediaBytes = 0L
                var entriesSeen = 0
                ZipInputStream(BufferedInputStream(tmpFile.inputStream(), 32 * 1024)).use { zis ->
                    while (entriesSeen < MAX_ZIP_ENTRIES) {
                        val entry = zis.nextEntry ?: break
                        entriesSeen++
                        val name = entry.name.replace('\\', '/')
                        if (entry.isDirectory || name.contains("..")) {
                            zis.closeEntry()
                            continue
                        }
                        if (name == BACKUP_JSON_ENTRY) {
                            val bos = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(16 * 1024)
                            var total = 0L
                            while (true) {
                                val r = zis.read(buf)
                                if (r <= 0) break
                                total += r
                                if (total > MAX_JSON_ENTRY_BYTES) {
                                    throw IllegalArgumentException("backup.json превышает допустимый размер")
                                }
                                bos.write(buf, 0, r)
                            }
                            backupJson = bos.toString("UTF-8")
                        } else if (name.startsWith(MEDIA_DIR_PREFIX)) {
                            mediaCount++
                            if (entry.size > 0L) {
                                mediaBytes += entry.size
                            } else {
                                val buf = ByteArray(16 * 1024)
                                var sz = 0L
                                while (true) {
                                    val r = zis.read(buf)
                                    if (r <= 0) break
                                    sz += r
                                    if (sz > MAX_MEDIA_ENTRY_BYTES) break
                                }
                                mediaBytes += sz
                            }
                        }
                        zis.closeEntry()
                    }
                }
                val json = backupJson
                if (json.isNullOrBlank()) {
                    tmpFile.delete()
                    return Result.failure(IllegalArgumentException("В архиве не найден backup.json"))
                }
                val basePreview = parsePreview(json).getOrElse { err ->
                    tmpFile.delete()
                    return Result.failure(err)
                }
                Result.success(
                    basePreview.copy(
                        mediaCount = mediaCount,
                        mediaBytes = mediaBytes,
                        isZip = true,
                        stagedZipFile = tmpFile
                    )
                )
            } else {
                val rawJson = tmpFile.readText(Charsets.UTF_8)
                tmpFile.delete()
                parsePreview(rawJson)
            }
        } catch (e: Throwable) {
            if (tmpFile.exists()) tmpFile.delete()
            Result.failure(e)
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
            Result.success(BackupPreview(settings != null, hasMemory, keysCount, sessionsCount, rawJson = rawJson))
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    fun applyBackupPreview(context: Context, prefs: PrefsManager, preview: BackupPreview): Result<String> {
        return try {
            val extractedMediaPaths = HashMap<String, String>()
            var restoredMediaCount = 0
            if (preview.isZip && preview.stagedZipFile != null && preview.stagedZipFile.exists()) {
                val attachDir = attachmentsDir(context)
                val attachCanon = attachDir.canonicalPath + File.separator
                var entriesSeen = 0
                val buf = ByteArray(32 * 1024)
                ZipInputStream(BufferedInputStream(preview.stagedZipFile.inputStream(), 32 * 1024)).use { zis ->
                    while (entriesSeen < MAX_ZIP_ENTRIES) {
                        val entry = zis.nextEntry ?: break
                        entriesSeen++
                        val rawName = entry.name.replace('\\', '/')
                        if (entry.isDirectory || rawName.contains("..") || !rawName.startsWith(MEDIA_DIR_PREFIX)) {
                            zis.closeEntry()
                            continue
                        }
                        val relName = rawName.removePrefix(MEDIA_DIR_PREFIX).substringAfterLast('/')
                        val safeName = sanitizeFileName(relName)
                        val dest = File(attachDir, safeName)
                        if (!dest.canonicalPath.startsWith(attachCanon)) {
                            zis.closeEntry()
                            continue
                        }
                        try {
                            var written = 0L
                            var exceeded = false
                            FileOutputStream(dest).use { fos ->
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n <= 0) break
                                    written += n
                                    if (written > MAX_MEDIA_ENTRY_BYTES) {
                                        exceeded = true
                                        break
                                    }
                                    fos.write(buf, 0, n)
                                }
                            }
                            if (exceeded || written <= 0L) {
                                dest.delete()
                            } else {
                                extractedMediaPaths[rawName] = dest.absolutePath
                                restoredMediaCount++
                            }
                        } catch (_: Exception) {
                            if (dest.exists()) dest.delete()
                        }
                        zis.closeEntry()
                    }
                }
            }
            applyBackup(context, prefs, preview.rawJson, extractedMediaPaths, restoredMediaCount)
        } catch (e: Throwable) {
            Result.failure(e)
        } finally {
            preview.cleanupTemp()
        }
    }

    fun applyBackup(
        context: Context,
        prefs: PrefsManager,
        rawJson: String,
        extractedMediaMap: Map<String, String> = emptyMap(),
        restoredMediaCount: Int = 0
    ): Result<String> {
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
                if (s.has("smartRouterEnabled")) {
                    prefs.smartRouterEnabled = s.optBoolean("smartRouterEnabled", true)
                }
                if (s.has("routerSelectionMode")) {
                    prefs.routerSelectionMode = s.optString("routerSelectionMode", "auto")
                }
                if (s.has("routerProviderId")) {
                    prefs.routerProviderId = s.optString("routerProviderId", "")
                }
                if (s.has("routerCustomEndpointId")) {
                    prefs.routerCustomEndpointId = s.optString("routerCustomEndpointId", "")
                }
                if (s.has("routerModel")) {
                    prefs.routerModel = s.optString("routerModel", "")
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
                val themeId = s.optString("themePresetId", "").trim()
                if (themeId.isNotEmpty()) {
                    prefs.themePresetId = ThemePreset.fromId(themeId).id
                }
                if (s.has("amoledBlackBg")) {
                    prefs.amoledBlackBg = s.optBoolean("amoledBlackBg", prefs.amoledBlackBg)
                }
                if (s.has("assistCometEnabled")) {
                    prefs.assistCometEnabled = s.optBoolean("assistCometEnabled", prefs.assistCometEnabled)
                }
                if (s.has("assistCometClockwise")) {
                    prefs.assistCometClockwise = s.optBoolean("assistCometClockwise", prefs.assistCometClockwise)
                }
                val csm = s.optString("assistCometSpeedMode", "").trim()
                if (csm == "angular" || csm == "linear") {
                    prefs.assistCometSpeedMode = csm
                }
                if (s.has("assistCometSpeed")) {
                    prefs.assistCometSpeed = s.optDouble("assistCometSpeed", prefs.assistCometSpeed.toDouble()).toFloat()
                }
                if (s.has("assistCometThicknessDp")) {
                    prefs.assistCometThicknessDp = s.optDouble("assistCometThicknessDp", prefs.assistCometThicknessDp.toDouble()).toFloat()
                }
                if (s.has("assistCometTailFraction")) {
                    prefs.assistCometTailFraction = s.optDouble("assistCometTailFraction", prefs.assistCometTailFraction.toDouble()).toFloat()
                }
                if (s.has("assistCometFlashSpeed")) {
                    prefs.assistCometFlashSpeed = s.optDouble("assistCometFlashSpeed", prefs.assistCometFlashSpeed.toDouble()).toFloat()
                }
                if (s.has("assistCometGlowEnabled")) {
                    prefs.assistCometGlowEnabled = s.optBoolean("assistCometGlowEnabled", prefs.assistCometGlowEnabled)
                }
                if (s.has("assistCometPulseEnabled")) {
                    prefs.assistCometPulseEnabled = s.optBoolean("assistCometPulseEnabled", prefs.assistCometPulseEnabled)
                }
                if (s.has("showAgentScenarios")) {
                    prefs.showAgentScenarios = s.optBoolean("showAgentScenarios", prefs.showAgentScenarios)
                }
                if (s.has("agentScenarios")) {
                    val scArr = s.optJSONArray("agentScenarios")
                    if (scArr != null) {
                        val importedScenarios = mutableListOf<AgentScenario>()
                        for (i in 0 until scArr.length()) {
                            val o = scArr.optJSONObject(i) ?: continue
                            val lbl = o.optString("l", "").trim()
                            val pr = o.optString("p", "")
                            if (lbl.isNotEmpty() && pr.isNotBlank()) {
                                importedScenarios.add(AgentScenario(lbl, pr))
                            }
                        }
                        prefs.saveAgentScenarios(importedScenarios)
                    }
                }
                s.optJSONObject("pinnedModels")?.let { pinsObj ->
                    val keysIt = pinsObj.keys()
                    while (keysIt.hasNext()) {
                        val k = keysIt.next()
                        val arr = pinsObj.optJSONArray(k) ?: continue
                        val list = mutableListOf<String>()
                        for (i in 0 until arr.length()) {
                            val m = arr.optString(i, "").trim()
                            if (m.isNotEmpty()) list.add(m)
                        }
                        if (k.startsWith("custom:")) {
                            val cid = k.removePrefix("custom:")
                            if (cid.isNotEmpty()) prefs.setPinnedModels(AiProvider.CUSTOM, list, cid)
                        } else {
                            AiProvider.values().firstOrNull { it.id == k }?.let { prov ->
                                prefs.setPinnedModels(prov, list)
                            }
                        }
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
                if (extractedMediaMap.isNotEmpty()) {
                    for (i in 0 until sessionsArr.length()) {
                        val sObj = sessionsArr.optJSONObject(i) ?: continue
                        val msgs = sObj.optJSONArray("messages") ?: continue
                        for (j in 0 until msgs.length()) {
                            val mObj = msgs.optJSONObject(j) ?: continue
                            val atts = mObj.optJSONArray("attachments") ?: continue
                            for (k in 0 until atts.length()) {
                                val aObj = atts.optJSONObject(k) ?: continue
                                val zipEntry = aObj.optString("zipEntry", "").trim()
                                val mappedPath = if (zipEntry.isNotEmpty()) extractedMediaMap[zipEntry] else null
                                if (!mappedPath.isNullOrBlank()) {
                                    aObj.put("localPath", mappedPath)
                                }
                            }
                        }
                    }
                }
                val count = ChatHistoryStore.importFromJsonArray(context, sessionsArr)
                parts.add("чаты ($count)")
                if (restoredMediaCount > 0) parts.add("медиа ($restoredMediaCount)")
                AgentState.notifyHistoryChanged()
            }

            Result.success("Восстановлено: ${parts.joinToString(", ")}")
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }
}
