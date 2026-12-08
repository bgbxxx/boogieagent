package com.boogie.agent

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object UpdateChecker {
    private const val RELEASES_API = "https://api.github.com/repos/bgbxxx/boogieagent/releases/latest"

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    fun checkAndShow(activity: AppCompatActivity, onDone: (() -> Unit)? = null) {
        Thread {
            try {
                val req = Request.Builder()
                    .url(RELEASES_API)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "Niobi-Android/${BuildConfig.VERSION_NAME}")
                    .get()
                    .build()

                client.newCall(req).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful || bodyStr.isBlank()) {
                        activity.runOnUiThread {
                            onDone?.invoke()
                            Toast.makeText(activity, "Не удалось проверить обновления (HTTP ${resp.code})", Toast.LENGTH_SHORT).show()
                        }
                        return@use
                    }

                    val json = JSONObject(bodyStr)
                    val tag = json.optString("tag_name", "").trim()
                    val title = json.optString("name", "").trim().ifEmpty { tag }
                    val notes = json.optString("body", "").trim()
                    val htmlUrl = json.optString("html_url", "https://github.com/bgbxxx/boogieagent/releases").trim()

                    var apkUrl = ""
                    val assets = json.optJSONArray("assets")
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val a = assets.optJSONObject(i) ?: continue
                            val name = a.optString("name", "")
                            if (name.endsWith(".apk", ignoreCase = true)) {
                                apkUrl = a.optString("browser_download_url", "").trim()
                                break
                            }
                        }
                    }

                    val currentVer = BuildConfig.VERSION_NAME.trim()
                    val currentCore = currentVer.removePrefix("v").substringBefore("-")
                    val commitHash = Regex("""\.([0-9a-f]{7})(?:-|$)""", RegexOption.IGNORE_CASE)
                        .find(currentVer)?.groupValues?.getOrNull(1).orEmpty()
                    val combinedRemote = "$tag $title $notes"
                    val isSame = (currentCore.isNotEmpty() && combinedRemote.contains(currentCore, ignoreCase = true)) ||
                        (commitHash.isNotEmpty() && combinedRemote.contains(commitHash, ignoreCase = true)) ||
                        (tag.isNotEmpty() && currentVer.contains(tag.removePrefix("v"), ignoreCase = true))

                    activity.runOnUiThread {
                        onDone?.invoke()
                        showResultDialog(
                            activity = activity,
                            currentVer = currentVer,
                            latestTitle = title.ifEmpty { "Последний релиз" },
                            notes = notes,
                            downloadUrl = apkUrl.ifEmpty { htmlUrl },
                            isUpToDate = isSame
                        )
                    }
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    onDone?.invoke()
                    Toast.makeText(activity, "Ошибка сети: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun showResultDialog(
        activity: AppCompatActivity,
        currentVer: String,
        latestTitle: String,
        notes: String,
        downloadUrl: String,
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
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }
        card.addView(TextView(activity).apply {
            text = if (isUpToDate) "Установлена актуальная версия" else "Доступно обновление"
            textSize = 17f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
        })
        card.addView(TextView(activity).apply {
            text = "Текущая: $currentVer\nНа GitHub: $latestTitle"
            textSize = 13f
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(6), 0, dp(10))
        })

        if (notes.isNotBlank()) {
            val sv = ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(160)
                )
                background = GradientDrawable().apply {
                    setColor(pal.surfaceContainer)
                    cornerRadius = dp(14).toFloat()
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

        var dlg: AlertDialog? = null
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(14), 0, 0)
        }
        fun pill(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView {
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
                setOnClickListener { onClick() }
            }
        }
        btnRow.addView(pill("Закрыть", pal.secondaryContainer, pal.onSecondaryContainer) {
            dlg?.dismiss()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        })
        btnRow.addView(pill(if (isUpToDate) "Открыть релиз" else "Скачать APK", pal.primary, pal.onPrimary) {
            dlg?.dismiss()
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)))
            } catch (_: Exception) {
                Toast.makeText(activity, "Не удалось открыть ссылку", Toast.LENGTH_SHORT).show()
            }
        })
        card.addView(btnRow)

        dlg = AlertDialog.Builder(activity).setView(card).create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
    }
}
