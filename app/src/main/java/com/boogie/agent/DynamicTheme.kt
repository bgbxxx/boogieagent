package com.boogie.agent

import android.content.Context
import android.graphics.Color
import android.os.Build
import androidx.core.content.ContextCompat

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
    fun getPalette(context: Context): ExpressivePalette {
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
                    outlineVariant = ContextCompat.getColor(context, android.R.color.system_neutral2_600),
                    errorContainer = Color.parseColor("#5C1919"),
                    onErrorContainer = Color.parseColor("#FFDAD6")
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
            outlineVariant = Color.parseColor("#49454F"),
            errorContainer = Color.parseColor("#5C1919"),
            onErrorContainer = Color.parseColor("#FFDAD6")
        )
    }
}
