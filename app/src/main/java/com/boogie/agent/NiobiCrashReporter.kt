package com.boogie.agent

import android.app.Activity
import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CrashRecord(
    val fileName: String,
    val timestampMs: Long,
    val summary: String,
    val content: String
)

data class PrefItem(
    val prefsFile: String,
    val key: String,
    val typeLabel: String,
    val rawValue: String,
    val isSensitive: Boolean
)

object NiobiCrashReporter {
    private const val CRASH_DIR_NAME = "crash_logs"
    private const val LAST_CRASH_FILE = "last_crash.txt"
    private const val MAX_ARCHIVE_FILES = 5
    private const val META_PREFS = "niobi_crash_meta"
    private const val KEY_UNREAD_CRASH = "unread_crash"
    private const val KEY_LAST_CRASH_SUMMARY = "last_crash_summary"
    private const val KEY_LAST_CRASH_TS = "last_crash_ts"

    private val lock = Any()
    private val trail = ArrayDeque<String>(14)
    @Volatile private var installed = false
    @Volatile private var lastActivityName = "none"

    private fun fmtFull(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(ms))

    private fun fmtShort(ms: Long): String =
        SimpleDateFormat("dd.MM HH:mm:ss", Locale.US).format(Date(ms))

    private fun fmtStamp(ms: Long): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(ms))

    private fun recordTrail(event: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        synchronized(lock) {
            if (trail.size >= 12) trail.removeFirst()
            trail.addLast("[$ts] $event")
        }
    }

    fun install(app: Application) {
        if (installed) return
        installed = true

        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                recordTrail("${activity.javaClass.simpleName}.onCreate")
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {
                lastActivityName = activity.javaClass.simpleName
                recordTrail("${activity.javaClass.simpleName}.onResume")
            }
            override fun onActivityPaused(activity: Activity) {
                recordTrail("${activity.javaClass.simpleName}.onPause")
            }
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {
                recordTrail("${activity.javaClass.simpleName}.onDestroy")
            }
        })

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeCrashSync(app, thread, throwable)
            } catch (_: Throwable) {
            } finally {
                if (previous != null) {
                    previous.uncaughtException(thread, throwable)
                } else {
                    android.os.Process.killProcess(android.os.Process.myPid())
                    kotlin.system.exitProcess(10)
                }
            }
        }
    }

    private fun crashDir(context: Context): File =
        File(context.applicationContext.filesDir, CRASH_DIR_NAME).apply { mkdirs() }

    private fun writeCrashSync(context: Context, thread: Thread, throwable: Throwable) {
        val now = System.currentTimeMillis()
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val stack = sw.toString()

        val excTitle = "${throwable.javaClass.simpleName}: ${throwable.message.orEmpty().take(120)}".trimEnd(':', ' ')
        val summary = "${fmtShort(now)} • $excTitle ($lastActivityName)"

        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxMb = rt.maxMemory() / (1024L * 1024L)

        val trailSnap = synchronized(lock) { trail.toList() }
        val busSnap = try {
            NiobiEventBus.getSnapshot(NiobiLogTag.ALL, maxCount = 45)
        } catch (_: Throwable) {
            emptyList()
        }

        val report = buildString {
            appendLine("=== NIOBI CRASH REPORT ===")
            appendLine("Time: ${fmtFull(now)}")
            appendLine("Version: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("ROM: ${try { RomAdapter.current.fullDescription } catch (_: Throwable) { "unknown" }}")
            appendLine("Thread: ${thread.name} (id=${thread.id})")
            appendLine("Active Activity: $lastActivityName")
            appendLine("Heap: ${usedMb}MB / ${maxMb}MB")
            appendLine()
            appendLine("--- STACKTRACE ---")
            appendLine(stack.trim())
            if (trailSnap.isNotEmpty()) {
                appendLine()
                appendLine("--- ACTIVITY TRAIL ---")
                trailSnap.forEach { appendLine(it) }
            }
            if (busSnap.isNotEmpty()) {
                appendLine()
                appendLine("--- RECENT EVENTS (${busSnap.size}) ---")
                busSnap.forEach { ev ->
                    appendLine("[${NiobiEventBus.formatTime(ev.timestampMs)}] [${ev.tag.label}] ${ev.summary}")
                }
            }
        }

        val dir = crashDir(context)
        File(dir, LAST_CRASH_FILE).writeText(report, Charsets.UTF_8)
        File(dir, "crash_${fmtStamp(now)}.txt").writeText(report, Charsets.UTF_8)

        val archives = dir.listFiles { f -> f.isFile && f.name.startsWith("crash_") && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        if (archives.size > MAX_ARCHIVE_FILES) {
            archives.drop(MAX_ARCHIVE_FILES).forEach { runCatching { it.delete() } }
        }

        context.applicationContext.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_UNREAD_CRASH, true)
            .putString(KEY_LAST_CRASH_SUMMARY, summary)
            .putLong(KEY_LAST_CRASH_TS, now)
            .commit()
    }

    fun hasUnreadCrash(context: Context): Boolean {
        return try {
            context.applicationContext.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_UNREAD_CRASH, false)
        } catch (_: Exception) {
            false
        }
    }

    fun markCrashRead(context: Context) {
        try {
            context.applicationContext.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_UNREAD_CRASH, false).apply()
        } catch (_: Exception) {}
    }

    fun getLastCrash(context: Context): CrashRecord? {
        val dir = File(context.applicationContext.filesDir, CRASH_DIR_NAME)
        val f = File(dir, LAST_CRASH_FILE)
        if (!f.exists() || f.length() <= 0L) return null
        return try {
            val txt = f.readText(Charsets.UTF_8)
            val sp = context.applicationContext.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
            val ts = sp.getLong(KEY_LAST_CRASH_TS, f.lastModified())
            val savedSum = sp.getString(KEY_LAST_CRASH_SUMMARY, "").orEmpty()
            val summary = savedSum.ifBlank { extractSummaryFromCrash(txt, ts) }
            CrashRecord(f.name, ts, summary, txt)
        } catch (_: Exception) {
            null
        }
    }

    fun listCrashes(context: Context): List<CrashRecord> {
        val dir = File(context.applicationContext.filesDir, CRASH_DIR_NAME)
        if (!dir.exists()) return emptyList()
        val files = dir.listFiles { f -> f.isFile && f.name.startsWith("crash_") && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        if (files.isEmpty()) {
            return listOfNotNull(getLastCrash(context))
        }
        return files.mapNotNull { f ->
            try {
                val txt = f.readText(Charsets.UTF_8)
                val ts = f.lastModified()
                CrashRecord(f.name, ts, extractSummaryFromCrash(txt, ts), txt)
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun extractSummaryFromCrash(content: String, fallbackTs: Long): String {
        val lines = content.lines()
        val act = lines.firstOrNull { it.startsWith("Active Activity:") }?.substringAfter(":")?.trim().orEmpty()
        val stackIdx = lines.indexOfFirst { it.contains("--- STACKTRACE ---") }
        val excLine = if (stackIdx >= 0 && stackIdx + 1 < lines.size) lines[stackIdx + 1].trim() else "Crash"
        return "${fmtShort(fallbackTs)} • ${excLine.take(90)}${if (act.isNotEmpty()) " ($act)" else ""}"
    }

    fun clearCrashes(context: Context) {
        try {
            val dir = File(context.applicationContext.filesDir, CRASH_DIR_NAME)
            dir.listFiles()?.forEach { runCatching { it.delete() } }
            context.applicationContext.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_UNREAD_CRASH, false)
                .remove(KEY_LAST_CRASH_SUMMARY)
                .remove(KEY_LAST_CRASH_TS)
                .apply()
        } catch (_: Exception) {}
    }

    fun isSensitiveKey(key: String): Boolean {
        val low = key.lowercase(Locale.ROOT)
        return low.contains("api_key") ||
            low.contains("apikey") ||
            low.contains("_keys") ||
            low.endsWith("keys") ||
            low.contains("keys_raw") ||
            low.contains("token") ||
            low.contains("secret") ||
            low.contains("password") ||
            low.contains("auth") ||
            low.contains("cookie") ||
            low.contains("custom_endpoint") ||
            low.contains("user_memory") ||
            low.contains("bootstrap")
    }

    fun formatMaskedValue(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "[пусто]"
        val lines = trimmed.lines().count { it.isNotBlank() }
        return if (lines > 1) "[скрыто • ${trimmed.length} симв., $lines стр.]" else "[скрыто • ${trimmed.length} симв.]"
    }

    fun listSharedPrefsNames(context: Context): List<String> {
        val dir = File(context.applicationContext.applicationInfo.dataDir, "shared_prefs")
        val found = dir.listFiles { f -> f.isFile && f.name.endsWith(".xml") }
            ?.map { it.name.removeSuffix(".xml") }
            ?.sortedWith(
                compareBy<String> {
                    when {
                        it.contains("agent", ignoreCase = true) || it.contains("niobi_prefs", ignoreCase = true) -> 0
                        it.startsWith("niobi_") -> 1
                        else -> 2
                    }
                }.thenBy { it.lowercase(Locale.ROOT) }
            )
            .orEmpty()
        return found
    }

    fun readPrefsEntries(context: Context, prefsName: String): List<PrefItem> {
        return try {
            val all = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE).all
            all.entries
                .sortedBy { it.key.lowercase(Locale.ROOT) }
                .map { (k, v) ->
                    val typeLabel = when (v) {
                        is Boolean -> "BOOL"
                        is Int -> "INT"
                        is Long -> "LONG"
                        is Float -> "FLOAT"
                        is Set<*> -> "SET"
                        is String -> "STR"
                        else -> "ANY"
                    }
                    val raw = when (v) {
                        is Set<*> -> v.joinToString(", ")
                        null -> "null"
                        else -> v.toString()
                    }
                    PrefItem(
                        prefsFile = prefsName,
                        key = k,
                        typeLabel = typeLabel,
                        rawValue = raw,
                        isSensitive = isSensitiveKey(k)
                    )
                }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun removePrefKey(context: Context, prefsName: String, key: String): Boolean {
        return try {
            val sp = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            if (!sp.contains(key)) return false
            sp.edit().remove(key).apply()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun removeKeysMatching(context: Context, predicate: (String) -> Boolean): Int {
        var removed = 0
        for (pName in listSharedPrefsNames(context)) {
            if (pName == META_PREFS) continue
            try {
                val sp = context.applicationContext.getSharedPreferences(pName, Context.MODE_PRIVATE)
                val toRemove = sp.all.keys.filter { predicate(it) }
                if (toRemove.isNotEmpty()) {
                    val ed = sp.edit()
                    toRemove.forEach { ed.remove(it) }
                    ed.apply()
                    removed += toRemove.size
                }
            } catch (_: Exception) {}
        }
        return removed
    }

    @Suppress("DEPRECATION")
    fun computeSigningSha256(context: Context): String {
        return try {
            val pm = context.packageManager
            val pkg = context.packageName
            val sigBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                val si = pi.signingInfo
                val sigs = if (si?.hasMultipleSigners() == true) si.apkContentsSigners else si?.signingCertificateHistory
                sigs?.firstOrNull()?.toByteArray()
            } else {
                val pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
                pi.signatures?.firstOrNull()?.toByteArray()
            } ?: return "n/a"
            val digest = MessageDigest.getInstance("SHA-256").digest(sigBytes)
            digest.joinToString(":") { b -> String.format(Locale.US, "%02X", b.toInt() and 0xFF) }
        } catch (_: Exception) {
            "n/a"
        }
    }

    fun buildFullDebugReport(context: Context): String {
        val appCtx = context.applicationContext
        val prefs = PrefsManager(appCtx)
        val now = System.currentTimeMillis()
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxMb = rt.maxMemory() / (1024L * 1024L)

        val a11yOk = AgentAccessibilityService.instance != null
        val overlayOk = Settings.canDrawOverlays(appCtx)
        val notifOk = try {
            (Settings.Secure.getString(appCtx.contentResolver, "enabled_notification_listeners") ?: "")
                .contains(appCtx.packageName)
        } catch (_: Exception) { false }

        return buildString {
            appendLine("=== NIOBI FULL DEBUG REPORT ===")
            appendLine("Generated: ${fmtFull(now)}")
            appendLine("Version: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
            appendLine("Package: ${appCtx.packageName}")
            appendLine("Signing SHA-256: ${computeSigningSha256(appCtx)}")
            appendLine("Update Channel: ${UpdateChecker.getActiveChannel(appCtx).id} (devMode=${prefs.devModeEnabled})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("ROM: ${RomAdapter.current.fullDescription} (rec=${RomAdapter.current.recommendedWindowMode.id})")
            appendLine("Heap: ${usedMb}MB / ${maxMb}MB")
            appendLine("Services: A11y=$a11yOk | Overlay=$overlayOk | NotifListener=$notifOk")
            appendLine("Active Provider: ${prefs.getActiveProviderDisplayLabel()} | Model=${prefs.getProviderModel(prefs.activeProvider)} | Mode=${prefs.modelSelectionMode} | Keys=${prefs.getTotalConfiguredKeysCount()}")
            appendLine()

            // Active cooldowns & blocks
            appendLine("=== ACTIVE COOLDOWNS & MODEL BLOCKS ===")
            var cdCount = 0
            GeminiApiClient.overloadedUntilMs.forEach { (k, until) ->
                val rem = (until - now) / 1000L
                if (rem > 0L) { appendLine("  [429/503] $k : ${rem}s"); cdCount++ }
            }
            GeminiApiClient.modelBlockedUntilMs.forEach { (k, until) ->
                val rem = (until - now) / 1000L
                if (rem > 0L) { appendLine("  [BLOCK] $k : ${rem}s"); cdCount++ }
            }
            GeminiApiClient.providerBlockedUntilMs.forEach { (k, until) ->
                val rem = (until - now) / 1000L
                if (rem > 0L) { appendLine("  [PROVIDER] $k : ${rem}s"); cdCount++ }
            }
            GeminiApiClient.keyRateLimitedUntilMs.forEach { (k, until) ->
                val rem = (until - now) / 1000L
                if (rem > 0L) {
                    val modelPart = k.substringBefore('|')
                    val keyPart = k.substringAfter('|', "")
                    val masked = if (keyPart.length >= 8) "${keyPart.take(4)}…${keyPart.takeLast(4)}" else "key"
                    appendLine("  [KEY-429] $modelPart ($masked) : ${rem}s")
                    cdCount++
                }
            }
            MultiProviderAdapter.visionDisabledKeys.forEach { (k, until) ->
                val rem = (until - now) / 1000L
                if (rem > 0L) { appendLine("  [NO-VISION] ${k.take(24)} : ${rem}s"); cdCount++ }
            }
            if (cdCount == 0) appendLine("  (none)")
            appendLine()

            // Sanitized SharedPreferences snapshot
            appendLine("=== SHARED PREFERENCES (SANITIZED) ===")
            val prefFiles = listSharedPrefsNames(appCtx)
            if (prefFiles.isEmpty()) {
                appendLine("  (no shared_prefs files)")
            } else {
                for (pName in prefFiles) {
                    val items = readPrefsEntries(appCtx, pName)
                    appendLine("[$pName] (${items.size} keys)")
                    for (item in items) {
                        val shown = if (item.isSensitive) {
                            formatMaskedValue(item.rawValue)
                        } else {
                            val flat = item.rawValue.replace("\n", "\\n")
                            if (flat.length > 220) flat.take(217) + "…" else flat
                        }
                        appendLine("  ${item.key} (${item.typeLabel}) = $shown")
                    }
                }
            }
            appendLine()

            // Event bus recent logs
            val events = NiobiEventBus.getSnapshot(NiobiLogTag.ALL, maxCount = 180)
            appendLine("=== NIOBI EVENT BUS (${events.size} events) ===")
            if (events.isEmpty()) {
                appendLine("  (empty)")
            } else {
                events.forEach { ev ->
                    appendLine("[${NiobiEventBus.formatTime(ev.timestampMs)}] [${ev.tag.label.uppercase(Locale.ROOT)}] ${ev.detail.ifBlank { ev.summary }}")
                }
            }
            appendLine()

            // Agent state & tail logs
            appendLine("=== AGENT STATE ===")
            appendLine("status=${AgentState.status.value} | steps=${AgentState.stepCount} | windowMode=${AgentState.windowMode.id} | lastModel=${AgentState.lastUsedModel}")
            val agentTail = AgentState.getDetailedLogSnapshot().lines().filter { it.isNotBlank() }.takeLast(40)
            if (agentTail.isNotEmpty()) {
                agentTail.forEach { appendLine("  $it") }
            }
            appendLine()

            // Last crash
            val lastCrash = getLastCrash(appCtx)
            appendLine("=== LAST CRASH ===")
            if (lastCrash == null) {
                appendLine("  (no crash recorded)")
            } else {
                appendLine(lastCrash.content.trim())
            }
        }
    }

    fun exportDebugReportToDownloads(context: Context): Result<Pair<String, Uri?>> {
        return try {
            val appCtx = context.applicationContext
            val reportText = buildFullDebugReport(appCtx)
            val fileName = "niobi_debug_${fmtStamp(System.currentTimeMillis())}.txt"
            val bytes = reportText.toByteArray(Charsets.UTF_8)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = appCtx.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return Result.failure(IllegalStateException("Не удалось создать файл в Загрузках"))
                try {
                    resolver.openOutputStream(uri)?.use { it.write(bytes) }
                        ?: throw IllegalStateException("Не удалось открыть поток записи")
                    val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                    resolver.update(uri, done, null, null)
                } catch (e: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
                Result.success(fileName to uri)
            } else {
                @Suppress("DEPRECATION")
                val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dlDir.mkdirs()
                val f = File(dlDir, fileName)
                f.writeBytes(bytes)
                Result.success(fileName to Uri.fromFile(f))
            }
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }
}
