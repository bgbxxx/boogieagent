package com.boogie.agent

import java.util.Locale

sealed class FastCommand {
    data class SetAlarm(val hour: Int, val minute: Int, val label: String) : FastCommand()
    data class SetTimer(val seconds: Int, val label: String) : FastCommand()
    data class OpenApp(val appQuery: String) : FastCommand()
}

object LocalFastPath {

    private val appAliases = mapOf(
        "экстера" to "com.exteragram.messenger",
        "экстеру" to "com.exteragram.messenger",
        "экстерограм" to "com.exteragram.messenger",
        "exteragram" to "com.exteragram.messenger",
        "тг" to "com.exteragram.messenger",
        "телега" to "com.exteragram.messenger",
        "телегу" to "com.exteragram.messenger",
        "телеграм" to "com.exteragram.messenger",
        "вк" to "com.vkontakte.android",
        "вконтакте" to "com.vkontakte.android",
        "vk" to "com.vkontakte.android",
        "лайн" to "com.skiy.lane",
        "lane" to "com.skiy.lane",
        "хром" to "com.android.chrome",
        "chrome" to "com.android.chrome",
        "браузер" to "com.android.chrome",
        "настройки" to "com.android.settings",
        "часы" to "com.android.deskclock",
        "будильник" to "com.android.deskclock",
        "саундклауд" to "com.soundcloud.android",
        "soundcloud" to "com.soundcloud.android"
    )

    fun parse(rawGoal: String, prefs: PrefsManager? = null): FastCommand? {
        val text = rawGoal.trim()
        val lower = text.lowercase(Locale.getDefault())

        // Если команда составная (есть продолжение после "и", "потом", "затем") — отдаём в Gemini
        val compoundMarkers = listOf(
            " и ", " потом ", " затем ", " после ", " напиши", " скажи", " скинь",
            " найди", " отправ", " чат", " диалог", " пообщ", " жди", " зайди",
            " посмотр", " провер", " выключи", "@", ",", "\n"
        )
        if (compoundMarkers.any { lower.contains(it) }) {
            return null
        }

        // 1. Будильник: "поставь будильник на 7:30", "буд в 8 утра", "разбуди в 14 20"
        if (lower.contains("будильник") || lower.startsWith("буд ") || lower.contains("разбуди")) {
            val timeRegex = Regex("""(?:на|в)?\s*(\d{1,2})[:.\-\s](\d{2})""")
            val hourOnlyRegex = Regex("""(?:на|в)\s*(\d{1,2})(?:\s*(утра|дня|вечера|ночи))?""")

            var hour = -1
            var minute = 0

            val mFull = timeRegex.find(lower)
            if (mFull != null) {
                hour = mFull.groupValues[1].toIntOrNull() ?: -1
                minute = mFull.groupValues[2].toIntOrNull() ?: 0
            } else {
                val mHour = hourOnlyRegex.find(lower)
                if (mHour != null) {
                    hour = mHour.groupValues[1].toIntOrNull() ?: -1
                    val partOfDay = mHour.groupValues[2]
                    if ((partOfDay == "дня" || partOfDay == "вечера") && hour in 1..11) {
                        hour += 12
                    } else if (partOfDay == "ночи" && hour == 12) {
                        hour = 0
                    }
                }
            }

            if (hour in 0..23 && minute in 0..59) {
                val labelMatch = Regex("""(?:с подписью|название|подпись|метка)\s+(.+)$""", RegexOption.IGNORE_CASE).find(text)
                val label = labelMatch?.groupValues?.get(1)?.trim() ?: "Niobi"
                return FastCommand.SetAlarm(hour, minute, label)
            }
        }

        // 2. Таймер: "таймер на 10 минут", "поставь таймер 1 час 15 мин 30 сек"
        if (lower.contains("таймер") || lower.startsWith("засеки")) {
            var totalSec = 0
            Regex("""(\d+)\s*(?:ч|час\w*)""").find(lower)?.let {
                totalSec += (it.groupValues[1].toIntOrNull() ?: 0) * 3600
            }
            Regex("""(\d+)\s*(?:м|мин\w*)""").find(lower)?.let {
                totalSec += (it.groupValues[1].toIntOrNull() ?: 0) * 60
            }
            Regex("""(\d+)\s*(?:с|сек\w*)""").find(lower)?.let {
                totalSec += (it.groupValues[1].toIntOrNull() ?: 0)
            }
            if (totalSec > 0) {
                return FastCommand.SetTimer(totalSec, "Таймер")
            }
        }

        // 3. Открытие приложения: "открой экстеру", "запусти вк", "включи лайн"
        val openMatch = Regex("""^(?:(?:ниоби|пожалуйста)\s+)?(?:открой|запусти|включи|open)\s+(.+)$""", RegexOption.IGNORE_CASE).find(text)
        if (openMatch != null) {
            val rawTarget = openMatch.groupValues[1].trim().trimEnd('.', '!', '?')
            val key = rawTarget.lowercase(Locale.getDefault())
            val wordsCount = key.split(Regex("\\s+")).count { it.isNotEmpty() }
            val resolved = appAliases[key] ?: if (wordsCount <= 3) {
                prefs?.let { SystemScanner.findPackageInCache(it, key) }
            } else null
            if (!resolved.isNullOrBlank()) {
                return FastCommand.OpenApp(resolved)
            }
        }

        return null
    }
}
