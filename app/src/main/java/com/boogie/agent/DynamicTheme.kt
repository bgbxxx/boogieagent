package com.boogie.agent

import android.content.Context
import android.graphics.Color
import android.os.Build
import androidx.core.content.ContextCompat

enum class ThemePreset(val id: String, val label: String, val description: String) {
    SYSTEM("system", "Система", "Динамические цвета Material You из обоев устройства"),
    PINK("pink", "Niobi Pink", "Фирменная пастельно-розовая тема на тёмной основе"),
    LAVENDER("lavender", "Лаванда", "Мягкий фиолетово-лавандовый акцент Material 3"),
    MINT("mint", "Мята", "Спокойный мятно-изумрудный акцент для долгого чтения"),
    SKY("sky", "Небо", "Холодный голубой акцент с высокой читаемостью");

    companion object {
        fun fromId(id: String?): ThemePreset {
            val clean = id?.trim()?.lowercase().orEmpty()
            return values().firstOrNull { it.id == clean } ?: SYSTEM
        }
    }
}

data class ExpressivePalette(
    val bgSurface: Int,
    val surfaceContainer: Int,
    val surfaceContainerHigh: Int,
    val primary: Int,
    val onPrimary: Int,
    val secondaryContainer: Int,
    val onSecondaryContainer: Int,
    val onSurface: Int,
    val onSurfaceVariant: Int,
    val outlineVariant: Int,
    val errorContainer: Int = Color.parseColor("#5C1919"),
    val onErrorContainer: Int = Color.parseColor("#FFDAD6")
)

object DynamicTheme {
    private const val PREFS_NAME = "boogie_agent_prefs"
    private const val KEY_THEME_PRESET = "theme_preset_id"
    private const val KEY_AMOLED_BG = "amoled_black_bg"

    fun getThemeSignature(context: Context): String {
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val preset = ThemePreset.fromId(sp.getString(KEY_THEME_PRESET, ThemePreset.SYSTEM.id)).id
        val amoled = sp.getBoolean(KEY_AMOLED_BG, false)
        return "$preset|$amoled"
    }

    fun getPalette(context: Context): ExpressivePalette {
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val preset = ThemePreset.fromId(sp.getString(KEY_THEME_PRESET, ThemePreset.SYSTEM.id))
        val amoled = sp.getBoolean(KEY_AMOLED_BG, false)
        val base = when (preset) {
            ThemePreset.SYSTEM -> buildSystemPalette(context)
            ThemePreset.PINK -> ExpressivePalette(
                bgSurface = Color.parseColor("#120E10"),
                surfaceContainer = Color.parseColor("#1E181B"),
                surfaceContainerHigh = Color.parseColor("#2B2226"),
                primary = Color.parseColor("#F9B4C7"),
                onPrimary = Color.parseColor("#4D1529"),
                secondaryContainer = Color.parseColor("#573441"),
                onSecondaryContainer = Color.parseColor("#FFD9E3"),
                onSurface = Color.parseColor("#F2E7EA"),
                onSurfaceVariant = Color.parseColor("#D0C2C6"),
                outlineVariant = Color.parseColor("#54454B")
            )
            ThemePreset.LAVENDER -> ExpressivePalette(
                bgSurface = Color.parseColor("#0F0E14"),
                surfaceContainer = Color.parseColor("#1C1A23"),
                surfaceContainerHigh = Color.parseColor("#282532"),
                primary = Color.parseColor("#D0BCFF"),
                onPrimary = Color.parseColor("#381E72"),
                secondaryContainer = Color.parseColor("#4A4458"),
                onSecondaryContainer = Color.parseColor("#E8DEF8"),
                onSurface = Color.parseColor("#E8E2F0"),
                onSurfaceVariant = Color.parseColor("#CAC4D4"),
                outlineVariant = Color.parseColor("#4B4557")
            )
            ThemePreset.MINT -> ExpressivePalette(
                bgSurface = Color.parseColor("#0D1210"),
                surfaceContainer = Color.parseColor("#171F1C"),
                surfaceContainerHigh = Color.parseColor("#222C28"),
                primary = Color.parseColor("#8DE0B9"),
                onPrimary = Color.parseColor("#063824"),
                secondaryContainer = Color.parseColor("#274B3C"),
                onSecondaryContainer = Color.parseColor("#C6F5DE"),
                onSurface = Color.parseColor("#E3EDE8"),
                onSurfaceVariant = Color.parseColor("#BCCAC3"),
                outlineVariant = Color.parseColor("#404F49")
            )
            ThemePreset.SKY -> ExpressivePalette(
                bgSurface = Color.parseColor("#0D1116"),
                surfaceContainer = Color.parseColor("#171D25"),
                surfaceContainerHigh = Color.parseColor("#222B36"),
                primary = Color.parseColor("#9CCAFF"),
                onPrimary = Color.parseColor("#06315B"),
                secondaryContainer = Color.parseColor("#284564"),
                onSecondaryContainer = Color.parseColor("#D1E4FF"),
                onSurface = Color.parseColor("#E3E9F0"),
                onSurfaceVariant = Color.parseColor("#BCC7D4"),
                outlineVariant = Color.parseColor("#404C5B")
            )
        }
        return if (amoled) {
            base.copy(
                bgSurface = Color.BLACK,
                surfaceContainer = Color.parseColor("#111114"),
                surfaceContainerHigh = Color.parseColor("#1D1D22"),
                outlineVariant = Color.parseColor("#35353E")
            )
        } else {
            base
        }
    }

    private fun buildSystemPalette(context: Context): ExpressivePalette {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                return ExpressivePalette(
                    bgSurface = ContextCompat.getColor(context, android.R.color.system_neutral1_900),
                    surfaceContainer = ContextCompat.getColor(context, android.R.color.system_neutral1_800),
                    surfaceContainerHigh = ContextCompat.getColor(context, android.R.color.system_neutral2_800),
                    primary = ContextCompat.getColor(context, android.R.color.system_accent1_200),
                    onPrimary = ContextCompat.getColor(context, android.R.color.system_accent1_800),
                    secondaryContainer = ContextCompat.getColor(context, android.R.color.system_accent2_700),
                    onSecondaryContainer = ContextCompat.getColor(context, android.R.color.system_accent2_100),
                    onSurface = ContextCompat.getColor(context, android.R.color.system_neutral1_100),
                    onSurfaceVariant = ContextCompat.getColor(context, android.R.color.system_neutral2_200),
                    outlineVariant = ContextCompat.getColor(context, android.R.color.system_neutral2_600)
                )
            } catch (_: Exception) {}
        }
        return ExpressivePalette(
            bgSurface = Color.parseColor("#0E0D13"),
            surfaceContainer = Color.parseColor("#1D1B20"),
            surfaceContainerHigh = Color.parseColor("#2B2930"),
            primary = Color.parseColor("#D0BCFF"),
            onPrimary = Color.parseColor("#381E72"),
            secondaryContainer = Color.parseColor("#4A4458"),
            onSecondaryContainer = Color.parseColor("#E8DEF8"),
            onSurface = Color.parseColor("#E6E0E9"),
            onSurfaceVariant = Color.parseColor("#CAC4D0"),
            outlineVariant = Color.parseColor("#49454F")
        )
    }
}
