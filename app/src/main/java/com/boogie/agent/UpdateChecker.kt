package com.boogie.agent

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

object UpdateChecker {
    private const val RELEASES_API = "https://api.github.com/repos/bgbxxx/boogieagent/releases/latest"
    private const val PREFS_NAME = "niobi_updater_prefs"
    private const val KEY_LAST_SEEN_VERSION = "last_seen_version"
    private const val KEY_LAST_AUTO_CHECK_MS = "last_auto_check_ms"
    private const val AUTO_CHECK_COOLDOWN_MS = 6L * 60L * 60L * 1000L

    @Volatile
    private var isDownloading = false

    private val apiClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    private val downloadClient = apiClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private fun updatesDir(context: Context): File = File(context.cacheDir, "updates")

    fun cleanupAfterUpdate(context: Context) {
        val appCtx = context.applicationContext
        Thread {
            if (isDownloading) return@Thread
            try {
                val sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val prevVer = sp.getString(KEY_LAST_SEEN_VERSION, null)
                val curVer = BuildConfig.VERSION_NAME.trim()
                val versionChanged = prevVer != null && prevVer != curVer

                val dir = updatesDir(appCtx)
                var freedBytes = 0L
                var removedCount = 0
                if (dir.exists()) {
                    val now = System.currentTimeMillis()
                    dir.listFiles()?.forEach { file ->
                        val isTemp = file.name.endsWith(".part", ignoreCase = true)
                        val isStale = (now - file.lastModified()) > 30 * 60 * 1000L
                        if (versionChanged || isTemp || isStale) {
                            val sz = file.length()
                            if (file.delete()) {
                                freedBytes += sz
                                removedCount++
                            }
                        }
                    }
                    if (dir.listFiles().isNullOrEmpty()) {
                        dir.delete()
                    }
                }
                AttachmentManager.cleanupStaleTempCaches(appCtx)

                if (prevVer != curVer) {
                    sp.edit().putString(KEY_LAST_SEEN_VERSION, curVer).apply()
                }

                if (versionChanged && removedCount > 0) {
                    val mb = String.format(Locale.US, "%.1f", freedBytes / (1024.0 * 1024.0))
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(
                            appCtx,
                            "Обновление установлено • APK удалён ($mb МБ)",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (_: Exception) {}
        }.start()
    }

    fun checkOnLaunchIfDue(activity: AppCompatActivity) {
        if (isDownloading) return
        val appCtx = activity.applicationContext
        val sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = android.os.SystemClock.elapsedRealtime()
        val last = sp.getLong(KEY_LAST_AUTO_CHECK_MS, Long.MIN_VALUE)
        if (last != Long.MIN_VALUE && now >= last && (now - last) < AUTO_CHECK_COOLDOWN_MS) return
        sp.edit().putLong(KEY_LAST_AUTO_CHECK_MS, now).apply()
        checkAndShow(activity = activity, silent = true, onDone = null)
    }

    fun checkAndShow(activity: AppCompatActivity, onDone: (() -> Unit)? = null) =
        checkAndShow(activity = activity, silent = false, onDone = onDone)

    private fun checkAndShow(activity: AppCompatActivity, silent: Boolean, onDone: (() -> Unit)? = null) {
        Thread {
            try {
                val req = Request.Builder()
                    .url(RELEASES_API)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "Niobi-Android/${BuildConfig.VERSION_NAME}")
                    .get()
                    .build()

                apiClient.newCall(req).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful || bodyStr.isBlank()) {
                        activity.runOnUiThread {
                            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                            onDone?.invoke()
                            if (!silent) {
                                Toast.makeText(activity, "Не удалось проверить обновления (HTTP ${resp.code})", Toast.LENGTH_SHORT).show()
                            }
                        }
                        return@use
                    }

                    val json = JSONObject(bodyStr)
                    val tag = json.optString("tag_name", "").trim()
                    val title = json.optString("name", "").trim().ifEmpty { tag }
                    val notes = json.optString("body", "").trim()
                    val htmlUrl = json.optString("html_url", "https://github.com/bgbxxx/boogieagent/releases").trim()

                    var apkUrl = ""
                    var apkName = "Niobi_update.apk"
                    val assets = json.optJSONArray("assets")
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val a = assets.optJSONObject(i) ?: continue
                            val name = a.optString("name", "").trim()
                            if (name.endsWith(".apk", ignoreCase = true)) {
                                apkUrl = a.optString("browser_download_url", "").trim()
                                if (name.isNotEmpty()) apkName = name
                                break
                            }
                        }
                    }

                    val currentVer = BuildConfig.VERSION_NAME.trim()
                    val currentNorm = currentVer.removePrefix("v")
                    val currentCore = currentNorm.substringBefore("-")
                    val commitHash = Regex("""[.\-]([0-9a-f]{7})(?:-|$)""", RegexOption.IGNORE_CASE)
                        .find(currentNorm)?.groupValues?.getOrNull(1).orEmpty()
                    val combinedRemote = "$tag $title $notes"
                    val remoteHash = Regex("""(?:коммита\s+|\()([0-9a-f]{7})(?:\)|\b)""", RegexOption.IGNORE_CASE)
                        .find(combinedRemote)?.groupValues?.getOrNull(1).orEmpty()
                    val isSame = when {
                        commitHash.isNotEmpty() && remoteHash.isNotEmpty() ->
                            commitHash.equals(remoteHash, ignoreCase = true)
                        commitHash.isNotEmpty() ->
                            combinedRemote.contains(commitHash, ignoreCase = true)
                        else ->
                            (currentCore.isNotEmpty() && combinedRemote.contains(currentCore, ignoreCase = true)) ||
                                (tag.isNotEmpty() && !tag.equals("latest", ignoreCase = true) && currentVer.contains(tag.removePrefix("v"), ignoreCase = true))
                    }

                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        onDone?.invoke()
                        if (silent && isSame) return@runOnUiThread
                        showResultDialog(
                            activity = activity,
                            currentVer = currentVer,
                            latestTitle = title.ifEmpty { "Последний релиз" },
                            notes = notes,
                            apkUrl = apkUrl,
                            apkFileName = apkName,
                            htmlUrl = htmlUrl,
                            isUpToDate = isSame
                        )
                    }
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    onDone?.invoke()
                    if (!silent) {
                        Toast.makeText(activity, "Ошибка сети: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }.start()
    }

    private fun showResultDialog(
        activity: AppCompatActivity,
        currentVer: String,
        latestTitle: String,
        notes: String,
        apkUrl: String,
        apkFileName: String,
        htmlUrl: String,
        isUpToDate: Boolean
    ) {
        val pal = DynamicTheme.getPalette(activity)
        val d = activity.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * d).toInt() }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }
        val titleTv = TextView(activity).apply {
            text = if (isUpToDate) "Установлена актуальная версия" else "Доступно обновление"
            textSize = 17.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
        }
        card.addView(titleTv)
        card.addView(TextView(activity).apply {
            text = "Текущая: v$currentVer\nНа GitHub: $latestTitle"
            textSize = 13f
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(6), 0, dp(10))
        })

        if (notes.isNotBlank()) {
            val sv = ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(150)
                )
                background = GradientDrawable().apply {
                    setColor(pal.surfaceContainer)
                    cornerRadius = dp(16).toFloat()
                }
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            sv.addView(TextView(activity).apply {
                text = notes.take(2000)
                textSize = 12.5f
                setTextColor(pal.onSurface)
            })
            card.addView(sv)
        }

        // Блок прогресса загрузки (скрыт до старта)
        val progressBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(12), 0, 0)
        }
        val progressTv = TextView(activity).apply {
            text = "Подготовка загрузки..."
            textSize = 12.5f
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, 0, 0, dp(6))
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = true
            progressTintList = ColorStateList.valueOf(pal.primary)
            progressBackgroundTintList = ColorStateList.valueOf(pal.surfaceContainerHigh)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(8)
            )
        }
        progressBox.addView(progressTv)
        progressBox.addView(progressBar)
        card.addView(progressBox)

        var dlg: AlertDialog? = null
        val activeCall = AtomicReference<Call?>(null)
        var readyApkFile: File? = null

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(14), 0, 0)
        }

        fun pill(label: String, bg: Int, fg: Int): TextView {
            return TextView(activity).apply {
                text = label
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(fg)
                setPadding(dp(14), dp(9), dp(14), dp(9))
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(20).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
        }

        val cancelBtn = pill("Закрыть", pal.secondaryContainer, pal.onSecondaryContainer).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        }
        val primaryLabel = when {
            isUpToDate -> "Открыть релиз"
            apkUrl.isNotEmpty() -> "Обновить"
            else -> "Открыть релиз"
        }
        val primaryBtn = pill(primaryLabel, pal.primary, pal.onPrimary)

        fun launchInstaller(apkFile: File) {
            if (!activity.packageManager.canRequestPackageInstalls()) {
                Toast.makeText(
                    activity,
                    "Разреши установку для Niobi и нажми «Установить APK»",
                    Toast.LENGTH_LONG
                ).show()
                try {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")
                    )
                    activity.startActivity(intent)
                } catch (_: Exception) {
                    Toast.makeText(activity, "Открой настройки неизвестных источников вручную", Toast.LENGTH_SHORT).show()
                }
                primaryBtn.text = "Установить APK"
                primaryBtn.isEnabled = true
                primaryBtn.alpha = 1f
                return
            }

            try {
                val contentUri = FileProvider.getUriForFile(
                    activity,
                    "${activity.packageName}.fileprovider",
                    apkFile
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(contentUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                dlg?.dismiss()
                activity.startActivity(installIntent)
            } catch (e: Exception) {
                Toast.makeText(activity, "Не удалось запустить установщик: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }

        fun startInAppDownload() {
            if (isDownloading) return
            val safeName = apkFileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "Niobi_update.apk" }
            val dir = updatesDir(activity).apply { mkdirs() }
            val finalFile = File(dir, safeName)
            val tempFile = File(dir, "$safeName.part")

            isDownloading = true
            progressBox.visibility = View.VISIBLE
            progressBar.isIndeterminate = true
            progressTv.text = "Подключение к GitHub..."
            primaryBtn.text = "Загрузка..."
            primaryBtn.isEnabled = false
            primaryBtn.alpha = 0.55f
            cancelBtn.text = "Отмена"
            dlg?.setCancelable(false)

            Thread {
                try {
                    val req = Request.Builder()
                        .url(apkUrl)
                        .header("User-Agent", "Niobi-Android/${BuildConfig.VERSION_NAME}")
                        .get()
                        .build()
                    val call = downloadClient.newCall(req)
                    activeCall.set(call)

                    call.execute().use { resp ->
                        val body = resp.body
                        if (!resp.isSuccessful || body == null) {
                            throw Exception("HTTP ${resp.code}")
                        }
                        val totalBytes = body.contentLength()
                        var downloaded = 0L
                        var lastUiMs = 0L

                        if (tempFile.exists()) tempFile.delete()
                        body.byteStream().use { inp ->
                            FileOutputStream(tempFile).use { out ->
                                val buf = ByteArray(16 * 1024)
                                while (true) {
                                    val read = inp.read(buf)
                                    if (read == -1) break
                                    out.write(buf, 0, read)
                                    downloaded += read

                                    val now = android.os.SystemClock.uptimeMillis()
                                    if (now - lastUiMs >= 120L) {
                                        lastUiMs = now
                                        val dlMb = String.format(Locale.US, "%.1f", downloaded / (1024.0 * 1024.0))
                                        activity.runOnUiThread {
                                            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                                            if (totalBytes > 0L) {
                                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                                val totMb = String.format(Locale.US, "%.1f", totalBytes / (1024.0 * 1024.0))
                                                progressBar.isIndeterminate = false
                                                progressBar.progress = pct
                                                progressTv.text = "Скачивание: $pct% ($dlMb / $totMb МБ)"
                                            } else {
                                                progressBar.isIndeterminate = true
                                                progressTv.text = "Скачано: $dlMb МБ"
                                            }
                                        }
                                    }
                                }
                                out.flush()
                            }
                        }

                        if (downloaded <= 0L || (totalBytes > 0L && downloaded < totalBytes)) {
                            throw java.io.IOException("Неполная загрузка APK ($downloaded / $totalBytes Б)")
                        }

                        if (finalFile.exists()) finalFile.delete()
                        if (!tempFile.renameTo(finalFile)) {
                            tempFile.copyTo(finalFile, overwrite = true)
                            tempFile.delete()
                        }

                        isDownloading = false
                        activeCall.set(null)
                        readyApkFile = finalFile

                        activity.runOnUiThread {
                            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                            dlg?.setCancelable(true)
                            progressBar.isIndeterminate = false
                            progressBar.progress = 100
                            val totMb = String.format(Locale.US, "%.1f", finalFile.length() / (1024.0 * 1024.0))
                            progressTv.text = "Загружено ($totMb МБ) — запуск установки..."
                            cancelBtn.text = "Закрыть"
                            primaryBtn.text = "Установить APK"
                            primaryBtn.isEnabled = true
                            primaryBtn.alpha = 1f
                            launchInstaller(finalFile)
                        }
                    }
                } catch (e: Exception) {
                    val canceled = activeCall.get()?.isCanceled() == true
                    isDownloading = false
                    activeCall.set(null)
                    tempFile.delete()
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        dlg?.setCancelable(true)
                        cancelBtn.text = "Закрыть"
                        primaryBtn.text = "Повторить"
                        primaryBtn.isEnabled = true
                        primaryBtn.alpha = 1f
                        if (canceled) {
                            progressTv.text = "Загрузка отменена"
                            progressBar.isIndeterminate = false
                            progressBar.progress = 0
                        } else {
                            progressTv.text = "Ошибка загрузки: ${e.message}"
                            progressBar.isIndeterminate = false
                            progressBar.progress = 0
                        }
                    }
                }
            }.start()
        }

        cancelBtn.setOnClickListener {
            if (isDownloading) {
                activeCall.get()?.cancel()
            } else {
                dlg?.dismiss()
            }
        }

        primaryBtn.setOnClickListener {
            val ready = readyApkFile
            when {
                ready != null && ready.exists() -> launchInstaller(ready)
                !isUpToDate && apkUrl.isNotEmpty() -> startInAppDownload()
                else -> {
                    dlg?.dismiss()
                    try {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(htmlUrl)))
                    } catch (_: Exception) {
                        Toast.makeText(activity, "Не удалось открыть ссылку", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        btnRow.addView(cancelBtn)
        btnRow.addView(primaryBtn)
        card.addView(btnRow)

        dlg = AlertDialog.Builder(activity).setView(card).create()
        dlg.setOnDismissListener { activeCall.get()?.cancel() }
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
    }
}
