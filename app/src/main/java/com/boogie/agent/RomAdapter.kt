package com.boogie.agent

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

enum class AndroidShell {
    ORIGIN_OS,
    HYPER_OS,
    ONE_UI,
    COLOR_OS,
    MAGIC_OS,
    NOTHING_OS,
    TRANSSION_OS,
    MOTOROLA_UI,
    PIXEL_AOSP,
    OTHER
}

data class FloatingGestureSpec(
    val startX: Int,
    val startY: Int,
    val endX: Int,
    val endY: Int,
    val moveMs: Long,
    val holdMs: Long
)

data class RomProfile(
    val shell: AndroidShell,
    val displayName: String,
    val romVersion: String,
    val recommendedWindowMode: WindowMode,
    val recentsHeaderIds: List<String>,
    val smallWindowKeywords: List<String>,
    val supportsRecentsMiniWindow: Boolean,
    val tryCardLongPressInRecents: Boolean,
    val autostartComponents: List<Pair<String, String>>
) {
    val shortTag: String
        get() = if (romVersion.isNotBlank()) "$displayName ($romVersion)" else displayName

    val fullDescription: String
        get() = if (romVersion.isNotBlank()) "$displayName $romVersion" else displayName

    fun buildFloatingGesture(realW: Int, realH: Int): FloatingGestureSpec? {
        return when (shell) {
            AndroidShell.ORIGIN_OS -> FloatingGestureSpec(
                startX = (realW * 0.50f).toInt(),
                startY = (realH - 14).coerceAtLeast(100),
                endX = (realW * 0.78f).toInt(),
                endY = (realH * 0.24f).toInt(),
                moveMs = 650L,
                holdMs = 420L
            )
            AndroidShell.HYPER_OS -> FloatingGestureSpec(
                startX = (realW * 0.50f).toInt(),
                startY = (realH - 14).coerceAtLeast(100),
                endX = (realW * 0.86f).toInt(),
                endY = (realH * 0.14f).toInt(),
                moveMs = 620L,
                holdMs = 360L
            )
            AndroidShell.COLOR_OS, AndroidShell.MAGIC_OS, AndroidShell.TRANSSION_OS -> FloatingGestureSpec(
                startX = (realW * 0.50f).toInt(),
                startY = (realH - 14).coerceAtLeast(100),
                endX = (realW * 0.83f).toInt(),
                endY = (realH * 0.18f).toInt(),
                moveMs = 640L,
                holdMs = 400L
            )
            AndroidShell.ONE_UI -> FloatingGestureSpec(
                startX = (realW - 12).coerceAtLeast(100),
                startY = 16,
                endX = (realW * 0.58f).toInt(),
                endY = (realH * 0.34f).toInt(),
                moveMs = 420L,
                holdMs = 120L
            )
            else -> null
        }
    }
}

object RomAdapter {

    private val commonSmallWinKeys = listOf(
        "маленькое окно", "маленьк", "мини-окн", "мини окн",
        "плавающее окно", "плавающ",
        "всплывающее окно", "во всплывающем", "всплывающ",
        "гибкое окно", "свободное окно", "свободной форме", "окно-молния",
        "small window", "mini window", "floating window",
        "pop-up view", "popup view", "open in pop-up", "pop-up window",
        "flexible window", "freeform", "free-form", "lightning multi-window"
    )

    // На HyperOS/MIUI верхняя кнопка "Плавающие окна" (мн. ч.) открывает общий список приложений,
    // а не сворачивает текущую карточку — поэтому оставляем только точные ключи кнопки карточки.
    private val hyperSmallWinKeys = listOf(
        "menu_item_small_window", "btn_small_window", "iv_small_window", "small_window",
        "маленькое окно", "мини-окн", "мини окн", "плавающее окно",
        "small window", "mini window", "floating window", "freeform"
    )

    private val magicSmallWinKeys = commonSmallWinKeys + listOf(
        "hw_multiwindow", "iv_floating", "btn_floating", "multi_window_btn"
    )

    private val knownLauncherPackages = setOf(
        "com.android.launcher",
        "com.android.launcher2",
        "com.android.launcher3",
        "com.bbk.launcher2",
        "com.vivo.launcher",
        "com.miui.home",
        "com.mi.android.globallauncher",
        "com.sec.android.app.launcher",
        "com.sec.android.app.easylauncher",
        "com.oppo.launcher",
        "com.coloros.launcher",
        "com.oneplus.launcher",
        "com.realme.launcher",
        "com.huawei.android.launcher",
        "com.hihonor.android.launcher",
        "com.google.android.apps.nexuslauncher",
        "com.nothing.launcher",
        "com.motorola.launcher3",
        "com.transsion.hilauncher",
        "com.transsion.xoslauncher",
        "com.transsion.itel.launcher",
        "com.zui.launcher",
        "com.lenovo.launcher",
        "com.meizu.flyme.launcher",
        "com.nubia.launcher",
        "com.asus.launcher",
        "com.sonymobile.home",
        "org.lineageos.trebuchet",
        "ginlemon.flowerfree",
        "ginlemon.flowerpro",
        "com.teslacoilsw.launcher",
        "ch.deletescape.lawnchair.plah",
        "app.lawnchair",
        "bitpit.launcher",
        "com.microsoft.launcher",
        "com.actionlauncher.playstore"
    )

    val current: RomProfile by lazy { detectRom() }

    private fun getSysProp(key: String): String {
        return try {
            val cls = Class.forName("android.os.SystemProperties")
            val getMethod = cls.getMethod("get", String::class.java, String::class.java)
            (getMethod.invoke(null, key, "") as? String)?.trim() ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    fun isLauncherPackage(pkg: String): Boolean {
        val low = pkg.lowercase()
        if (low.isEmpty()) return false
        if (low in knownLauncherPackages) return true
        return low.contains("launcher") || low == "com.miui.home" || low.endsWith(".home")
    }

    private fun detectRom(): RomProfile {
        val manu = Build.MANUFACTURER.lowercase()
        val brand = Build.BRAND.lowercase()
        val displayLow = Build.DISPLAY.lowercase()

        val vivoOs = getSysProp("ro.vivo.os.name")
        val vivoVer = getSysProp("ro.vivo.os.build.display.id")
            .replace(Regex("^(?i)(origin[\\s_]*os|funtouch[\\s_]*os)[\\s_]*"), "")
            .trim()
            .ifEmpty { getSysProp("ro.vivo.os.version") }
            .ifEmpty { getSysProp("ro.vivo.product.version") }
        val hyperVer = getSysProp("ro.mi.os.version.name")
        val miuiVer = getSysProp("ro.miui.ui.version.name")
        val oneUiVer = getSysProp("ro.build.version.oneui")
        val oplusVer = getSysProp("ro.build.version.oplusrom").ifEmpty { getSysProp("ro.build.version.opporom") }
        val magicVer = getSysProp("ro.build.version.magic")
        val emuiVer = getSysProp("ro.build.version.emui")
        val nothingVer = getSysProp("ro.nothing.version.id")
        val hiosVer = getSysProp("ro.hios.version").ifEmpty { getSysProp("ro.tranos.version") }
        val xosVer = getSysProp("ro.xos.version")

        if (vivoOs.isNotEmpty() || manu.contains("vivo") || brand.contains("vivo") || brand.contains("iqoo")) {
            val isOrigin = vivoOs.contains("origin", ignoreCase = true) ||
                getSysProp("ro.vivo.os.build.display.id").contains("OriginOS", ignoreCase = true)
            val name = if (isOrigin) "OriginOS" else "FuntouchOS"
            return RomProfile(
                shell = AndroidShell.ORIGIN_OS,
                displayName = name,
                romVersion = vivoVer,
                recommendedWindowMode = WindowMode.NATIVE_RECENTS,
                recentsHeaderIds = listOf(
                    "vivo.recents:id/label",
                    "vivo.recents:id/arrow",
                    "vivo.recents:id/menu",
                    "vivo.recents:id/title",
                    "vivo.recents:id/header",
                    "recents:id/label"
                ),
                smallWindowKeywords = commonSmallWinKeys,
                supportsRecentsMiniWindow = true,
                tryCardLongPressInRecents = false,
                autostartComponents = listOf(
                    "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
                    "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
                    "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
                    "com.vivo.abe" to "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity"
                )
            )
        }

        if (hyperVer.isNotEmpty() || miuiVer.isNotEmpty() || manu.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco")) {
            val isHyper = hyperVer.isNotEmpty() || miuiVer.startsWith("V816", ignoreCase = true)
            val name = if (isHyper) "HyperOS" else "MIUI"
            val ver = hyperVer.ifEmpty { miuiVer }
            return RomProfile(
                shell = AndroidShell.HYPER_OS,
                displayName = name,
                romVersion = ver,
                recommendedWindowMode = WindowMode.NATIVE_RECENTS,
                recentsHeaderIds = emptyList(),
                smallWindowKeywords = hyperSmallWinKeys,
                supportsRecentsMiniWindow = true,
                tryCardLongPressInRecents = true,
                autostartComponents = listOf(
                    "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
                    "com.miui.powerkeeper" to "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
                    "com.miui.powerkeeper" to "com.miui.powerkeeper.ui.PowerHideModeActivity"
                )
            )
        }

        if (oneUiVer.isNotEmpty() || manu.contains("samsung") || brand.contains("samsung")) {
            val formattedVer = oneUiVer.toIntOrNull()?.let { v ->
                val major = v / 10000
                val minor = (v % 10000) / 100
                "$major.$minor"
            } ?: oneUiVer
            return RomProfile(
                shell = AndroidShell.ONE_UI,
                displayName = "One UI",
                romVersion = formattedVer,
                recommendedWindowMode = WindowMode.NATIVE_RECENTS,
                recentsHeaderIds = listOf(
                    "sec.android.app.launcher:id/icon",
                    "sec.android.app.launcher:id/task_icon",
                    "icon_view",
                    "task_icon",
                    "app_icon",
                    "task_header"
                ),
                smallWindowKeywords = commonSmallWinKeys,
                supportsRecentsMiniWindow = true,
                tryCardLongPressInRecents = false,
                autostartComponents = listOf(
                    "com.samsung.android.lool" to "com.samsung.android.sm.battery.ui.BatteryActivity",
                    "com.samsung.android.lool" to "com.samsung.android.sm.ui.battery.BatteryActivity",
                    "com.samsung.android.sm_cn" to "com.samsung.android.sm.ui.ram.AutoRunActivity"
                )
            )
        }

        if (oplusVer.isNotEmpty() || manu.contains("oppo") || manu.contains("realme") || manu.contains("oneplus") ||
            brand.contains("oppo") || brand.contains("realme") || brand.contains("oneplus")
        ) {
            val name = when {
                brand.contains("realme") || manu.contains("realme") -> "Realme UI"
                brand.contains("oneplus") || manu.contains("oneplus") -> "OxygenOS"
                else -> "ColorOS"
            }
            return RomProfile(
                shell = AndroidShell.COLOR_OS,
                displayName = name,
                romVersion = oplusVer,
                recommendedWindowMode = WindowMode.NATIVE_RECENTS,
                recentsHeaderIds = listOf(
                    "oplus_task_header_menu_button",
                    "oplus_task_header_more",
                    "task_header_menu",
                    "more_btn",
                    "task_menu",
                    "menu_icon",
                    "header_more",
                    "option"
                ),
                smallWindowKeywords = commonSmallWinKeys,
                supportsRecentsMiniWindow = true,
                tryCardLongPressInRecents = false,
                autostartComponents = listOf(
                    "com.oplus.safecenter" to "com.oplus.safecenter.permission.startup.StartupAppListActivity",
                    "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                    "com.oplus.battery" to "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity",
                    "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity",
                    "com.coloros.oppoguardelf" to "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"
                )
            )
        }

        if (magicVer.isNotEmpty() || emuiVer.isNotEmpty() || manu.contains("honor") || manu.contains("huawei")) {
            val isMagic = magicVer.isNotEmpty() || manu.contains("honor") || brand.contains("honor")
            return RomProfile(
                shell = AndroidShell.MAGIC_OS,
                displayName = if (isMagic) "MagicOS" else "EMUI",
                romVersion = magicVer.ifEmpty { emuiVer },
                recommendedWindowMode = WindowMode.NATIVE_RECENTS,
                recentsHeaderIds = listOf("multi_window", "task_menu", "header_more", "more", "task_icon"),
                smallWindowKeywords = magicSmallWinKeys,
                supportsRecentsMiniWindow = true,
                tryCardLongPressInRecents = false,
                autostartComponents = listOf(
                    "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                    "com.hihonor.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                    "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                    "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity"
                )
            )
        }

        if (nothingVer.isNotEmpty() || manu.contains("nothing") || brand.contains("nothing") || displayLow.contains("nothing")) {
            return RomProfile(
                shell = AndroidShell.NOTHING_OS,
                displayName = "Nothing OS",
                romVersion = nothingVer,
                recommendedWindowMode = WindowMode.NATIVE_RECENTS,
                recentsHeaderIds = listOf("task_icon", "app_icon", "task_menu", "header_arrow", "more", "menu"),
                smallWindowKeywords = commonSmallWinKeys,
                supportsRecentsMiniWindow = true,
                tryCardLongPressInRecents = false,
                autostartComponents = emptyList()
            )
        }

        if (hiosVer.isNotEmpty() || xosVer.isNotEmpty() ||
            manu.contains("tecno") || manu.contains("infinix") || manu.contains("itel") || manu.contains("transsion") ||
            brand.contains("tecno") || brand.contains("infinix") || brand.contains("itel")
        ) {
            val isXos = xosVer.isNotEmpty() || brand.contains("infinix") || manu.contains("infinix")
            val name = when {
                isXos -> "XOS"
                brand.contains("itel") || manu.contains("itel") -> "itel OS"
                else -> "HiOS"
            }
            return RomProfile(
                shell = AndroidShell.TRANSSION_OS,
                displayName = name,
                romVersion = if (isXos) xosVer.ifEmpty { hiosVer } else hiosVer.ifEmpty { xosVer },
                recommendedWindowMode = WindowMode.NATIVE_RECENTS,
                recentsHeaderIds = listOf("task_menu", "header_more", "more", "menu", "task_icon", "icon"),
                smallWindowKeywords = commonSmallWinKeys,
                supportsRecentsMiniWindow = true,
                tryCardLongPressInRecents = false,
                autostartComponents = listOf(
                    "com.transsion.phonemaster" to "com.cyin.himgr.autostart.AutoStartActivity",
                    "com.transsion.phonemaster" to "com.transsion.phonemaster.autostart.AutoStartActivity"
                )
            )
        }

        if (manu.contains("motorola") || brand.contains("motorola")) {
            return RomProfile(
                shell = AndroidShell.MOTOROLA_UI,
                displayName = "Hello UI",
                romVersion = "Android ${Build.VERSION.RELEASE}",
                recommendedWindowMode = WindowMode.NATIVE_RECENTS,
                recentsHeaderIds = listOf("task_icon", "icon", "task_menu", "header"),
                smallWindowKeywords = commonSmallWinKeys,
                supportsRecentsMiniWindow = true,
                tryCardLongPressInRecents = false,
                autostartComponents = emptyList()
            )
        }

        if (manu.contains("google") || brand.contains("google")) {
            return RomProfile(
                shell = AndroidShell.PIXEL_AOSP,
                displayName = "Pixel UI",
                romVersion = "Android ${Build.VERSION.RELEASE}",
                recommendedWindowMode = WindowMode.SPLIT,
                recentsHeaderIds = listOf("icon", "task_menu"),
                smallWindowKeywords = commonSmallWinKeys,
                supportsRecentsMiniWindow = false,
                tryCardLongPressInRecents = false,
                autostartComponents = emptyList()
            )
        }

        return RomProfile(
            shell = AndroidShell.OTHER,
            displayName = "Android ${Build.VERSION.RELEASE}",
            romVersion = Build.MANUFACTURER,
            recommendedWindowMode = WindowMode.SPLIT,
            recentsHeaderIds = listOf("task_menu", "menu", "more", "icon", "label"),
            smallWindowKeywords = commonSmallWinKeys,
            supportsRecentsMiniWindow = true,
            tryCardLongPressInRecents = false,
            autostartComponents = emptyList()
        )
    }

    fun openBackgroundSettings(context: Context) {
        val pm = context.packageManager
        for ((pkg, cls) in current.autostartComponents) {
            try {
                val intent = Intent().apply {
                    component = ComponentName(pkg, cls)
                    putExtra("package_name", context.packageName)
                    putExtra("package_label", "Niobi")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (pm.resolveActivity(intent, 0) != null) {
                    context.startActivity(intent)
                    return
                }
            } catch (_: Throwable) {}
        }
        try {
            val fallback = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
        } catch (_: Throwable) {}
    }
}
