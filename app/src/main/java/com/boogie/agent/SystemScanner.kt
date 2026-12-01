package com.boogie.agent

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import org.json.JSONObject
import java.util.Locale
import java.util.TimeZone

object SystemScanner {

    fun scanAndSave(context: Context, prefs: PrefsManager): String {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveList = pm.queryIntentActivities(mainIntent, 0)

        val appsMap = linkedMapOf<String, String>() // lowercase label -> packageName
        val displayPairs = mutableListOf<String>()

        for (ri in resolveList) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == context.packageName) continue
            val label = ri.loadLabel(pm)?.toString()?.trim() ?: pkg
            val lowerLabel = label.lowercase(Locale.getDefault())
            if (!appsMap.containsKey(lowerLabel)) {
                appsMap[lowerLabel] = pkg
                displayPairs.add("$label=$pkg")
            }
        }

        // Определяем приложения по умолчанию (браузер, звонилка, часы)
        val defaultBrowser = resolveDefaultApp(pm, Intent(Intent.ACTION_VIEW, Uri.parse("https://google.com")))
        val defaultDialer = resolveDefaultApp(pm, Intent(Intent.ACTION_DIAL, Uri.parse("tel:123")))
        val defaultClock = resolveDefaultApp(pm, Intent(AlarmClock.ACTION_SHOW_ALARMS))

        val dm = context.resources.displayMetrics
        val tz = TimeZone.getDefault().id

        val sysSummary = buildString {
            appendLine("Устройство: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
            appendLine("Оболочка: ${RomAdapter.current.fullDescription}")
            appendLine("Экран: ${dm.widthPixels}x${dm.heightPixels} (${dm.densityDpi} dpi), Часовой пояс: $tz")
            appendLine("По умолчанию: браузер=$defaultBrowser, звонки=$defaultDialer, часы=$defaultClock")
            append("Установленные приложения (${displayPairs.size}): ")
            append(displayPairs.take(90).joinToString(", "))
        }

        val jsonMap = JSONObject()
        for ((k, v) in appsMap) {
            jsonMap.put(k, v)
        }

        prefs.cachedAppsJson = jsonMap.toString()
        prefs.systemProfileSummary = sysSummary
        prefs.isSystemScanned = true

        return "Найдено приложений: ${displayPairs.size}\nБраузер по умолчанию: $defaultBrowser\nЧасы/будильник: $defaultClock\nЭкран: ${dm.widthPixels}x${dm.heightPixels}"
    }

    private fun resolveDefaultApp(pm: PackageManager, intent: Intent): String {
        return try {
            val info = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            val pkg = info?.activityInfo?.packageName ?: return "не задано"
            val label = info.loadLabel(pm)?.toString()?.trim() ?: pkg
            "$label ($pkg)"
        } catch (_: Exception) {
            "не задано"
        }
    }

    fun findPackageInCache(prefs: PrefsManager, query: String): String? {
        val raw = prefs.cachedAppsJson
        if (raw.isEmpty()) return null
        return try {
            val obj = JSONObject(raw)
            val q = query.trim().lowercase(Locale.getDefault())
            if (obj.has(q)) return obj.getString(q)

            val keys = obj.keys()
            while (keys.hasNext()) {
                val label = keys.next()
                val pkg = obj.getString(label)
                if (label.contains(q) || pkg.lowercase().contains(q)) {
                    return pkg
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}
