package com.boogie.agent

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

object ModelPickerDialog {

    fun show(
        activity: AppCompatActivity,
        prefs: PrefsManager,
        onChanged: () -> Unit
    ) {
        val pal = DynamicTheme.getPalette(activity)
        val d = activity.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * d).toInt() }

        var viewingProvider = prefs.activeProvider

        fun applySpring(view: View) {
            view.setOnTouchListener { v, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(80).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f)
                        .setInterpolator(OvershootInterpolator(2.0f)).setDuration(190).start()
                }
                false
            }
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
                applySpring(this)
                setOnClickListener { onClick() }
            }
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(14))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }

        card.addView(TextView(activity).apply {
            text = "Провайдер и модель"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })

        val subTv = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(3), 0, dp(10))
        }
        card.addView(subTv)

        // Вкладки провайдеров
        val provScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 0, 0, dp(10))
        }
        val provRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        provScroll.addView(provRow)
        card.addView(provScroll)

        val listScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.46f).toInt()
            )
        }
        val listCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        listScroll.addView(listCol)
        card.addView(listScroll)

        var dlg: AlertDialog? = null
        lateinit var scanBtn: TextView
        lateinit var populateList: () -> Unit

        fun renderProviderTabs() {
            provRow.removeAllViews()
            AiProvider.values().forEach { prov ->
                val isViewing = prov == viewingProvider
                val keysCnt = prefs.getProviderKeysList(prov).size
                val isCurrentActive = prov == prefs.activeProvider
                val label = buildString {
                    if (isCurrentActive) append("● ")
                    append(prov.shortName)
                    if (keysCnt > 0) append(" ($keysCnt)")
                }
                val chip = TextView(activity).apply {
                    text = label
                    textSize = 12.5f
                    typeface = Typeface.create("sans-serif-medium", if (isViewing) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(
                        when {
                            isViewing -> pal.onPrimary
                            keysCnt > 0 -> pal.onSecondaryContainer
                            else -> pal.onSurfaceVariant
                        }
                    )
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    background = GradientDrawable().apply {
                        setColor(
                            when {
                                isViewing -> pal.primary
                                keysCnt > 0 -> pal.secondaryContainer
                                else -> pal.surfaceContainer
                            }
                        )
                        cornerRadius = dp(16).toFloat()
                        if (!isViewing && keysCnt == 0) setStroke(dp(1), pal.outlineVariant)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(6) }
                    applySpring(this)
                    setOnClickListener {
                        viewingProvider = prov
                        renderProviderTabs()
                        populateList()
                    }
                }
                provRow.addView(chip)
            }
        }

        populateList = {
            listCol.removeAllViews()
            val prov = viewingProvider
            val keysCnt = prefs.getProviderKeysList(prov).size
            val scanned = prefs.getScannedModelsList(prov)
            val models = if (scanned.isNotEmpty()) scanned else prov.defaultModels
            val isActiveProv = prov == prefs.activeProvider
            val isAuto = isActiveProv && prefs.modelSelectionMode == "auto"
            val currentModel = prefs.getProviderModel(prov)

            scanBtn.isEnabled = keysCnt > 0
            scanBtn.alpha = if (keysCnt > 0) 1f else 0.45f

            subTv.text = when {
                keysCnt == 0 -> "${prov.displayName}: ключи не добавлены"
                scanned.isNotEmpty() -> "${prov.displayName} • найдено моделей: ${scanned.size}"
                else -> "${prov.displayName} • базовый список (нажми «Сканировать»)"
            }

            if (keysCnt == 0) {
                val warnCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(11), dp(12), dp(11))
                    background = GradientDrawable().apply {
                        setColor(pal.surfaceContainerHigh)
                        cornerRadius = dp(18).toFloat()
                        setStroke(dp(1), pal.outlineVariant)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(10) }
                }
                warnCard.addView(TextView(activity).apply {
                    text = "Добавь API-ключ для ${prov.shortName}, чтобы активировать провайдер"
                    textSize = 12f
                    setTextColor(pal.onSurfaceVariant)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                })
                warnCard.addView(pill("Ключи", pal.primary, pal.onPrimary) {
                    dlg?.dismiss()
                    activity.startActivity(
                        Intent(activity, ApiKeysActivity::class.java)
                            .putExtra(ApiKeysActivity.EXTRA_PROVIDER_ID, prov.id)
                    )
                }.apply {
                    textSize = 12f
                    setPadding(dp(11), dp(6), dp(11), dp(6))
                })
                listCol.addView(warnCard)
            }

            // Пункт Авто-выбор сверху
            val autoRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(if (isAuto) pal.secondaryContainer else pal.surfaceContainer)
                    cornerRadius = dp(18).toFloat()
                    if (isAuto) setStroke(dp(1), pal.primary)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
                applySpring(this)
                setOnClickListener {
                    prefs.activeProvider = prov
                    prefs.modelSelectionMode = "auto"
                    onChanged()
                    dlg?.dismiss()
                    Toast.makeText(activity, "${prov.shortName}: включён авто-выбор модели", Toast.LENGTH_SHORT).show()
                }
            }
            val autoTextCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            autoTextCol.addView(TextView(activity).apply {
                text = "Авто-выбор (${prov.shortName})"
                textSize = 14.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(if (isAuto) pal.onSecondaryContainer else pal.onSurface)
            })
            autoTextCol.addView(TextView(activity).apply {
                text = "Сам подбирает живую модель с учётом лимитов"
                textSize = 11.5f
                setTextColor(if (isAuto) pal.onSecondaryContainer else pal.onSurfaceVariant)
            })
            autoRow.addView(autoTextCol)
            if (isAuto) {
                autoRow.addView(ImageView(activity).apply {
                    setImageResource(R.drawable.ic_check)
                    setColorFilter(pal.primary)
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                })
            }
            listCol.addView(autoRow)

            // Список моделей выбранного провайдера
            models.forEach { mName ->
                val isSelected = isActiveProv && !isAuto && mName.equals(currentModel, ignoreCase = true)
                val low = mName.lowercase()
                val badge = when {
                    low == "openrouter/free" || low.endsWith(":free") -> "Free"
                    low.contains("image") -> "Image"
                    low.contains("reasoner") || low.startsWith("o3") || low.startsWith("o4") -> "Think"
                    prov.supportsVisionModel(mName) && prov != AiProvider.GEMINI -> "Vision"
                    low.contains("pro") || low.contains("opus") -> "Pro"
                    low.contains("lite") || low.contains("mini") || low.contains("haiku") || low.contains("instant") -> "Fast"
                    low.contains("flash") || low.contains("sonnet") -> "Balanced"
                    else -> ""
                }
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    background = GradientDrawable().apply {
                        setColor(if (isSelected) pal.secondaryContainer else pal.surfaceContainer)
                        cornerRadius = dp(18).toFloat()
                        if (isSelected) setStroke(dp(1), pal.primary)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(7) }
                    applySpring(this)
                    setOnClickListener {
                        prefs.activeProvider = prov
                        prefs.modelSelectionMode = "manual"
                        prefs.setProviderModel(prov, mName)
                        onChanged()
                        dlg?.dismiss()
                        Toast.makeText(activity, "${prov.shortName}: $mName", Toast.LENGTH_SHORT).show()
                    }
                }
                row.addView(TextView(activity).apply {
                    text = mName
                    textSize = 14f
                    typeface = Typeface.create("sans-serif-medium", if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(if (isSelected) pal.onSecondaryContainer else pal.onSurface)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                })
                if (badge.isNotEmpty()) {
                    row.addView(TextView(activity).apply {
                        text = badge
                        textSize = 11f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(if (isSelected) pal.onPrimary else pal.onSurfaceVariant)
                        setPadding(dp(8), dp(3), dp(8), dp(3))
                        background = GradientDrawable().apply {
                            setColor(if (isSelected) pal.primary else pal.surfaceContainerHigh)
                            cornerRadius = dp(10).toFloat()
                        }
                    })
                }
                if (isSelected) {
                    row.addView(ImageView(activity).apply {
                        setImageResource(R.drawable.ic_check)
                        setColorFilter(pal.primary)
                        layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(8) }
                    })
                }
                listCol.addView(row)
            }
        }

        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        scanBtn = pill("Сканировать", pal.secondaryContainer, pal.onSecondaryContainer) {
            val targetProv = viewingProvider
            scanBtn.text = "Сканирую..."
            scanBtn.isEnabled = false
            ModelScanner.scanAsync(prefs, targetProv) { found, err ->
                activity.runOnUiThread {
                    scanBtn.text = "Сканировать"
                    scanBtn.isEnabled = true
                    if (err != null) {
                        Toast.makeText(activity, "Ошибка (${targetProv.shortName}): $err", Toast.LENGTH_SHORT).show()
                    } else {
                        populateList()
                        onChanged()
                        Toast.makeText(activity, "${targetProv.shortName}: найдено моделей ${found.size}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        }
        footer.addView(scanBtn)
        footer.addView(pill("Закрыть", pal.surfaceContainerHigh, pal.onSurface) {
            dlg?.dismiss()
        })
        card.addView(footer)

        renderProviderTabs()
        populateList()

        dlg = AlertDialog.Builder(activity).setView(card).create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
    }
}
