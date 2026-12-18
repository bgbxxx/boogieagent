package com.boogie.agent

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DrawerController(
    private val activity: AppCompatActivity,
    private val pal: ExpressivePalette,
    private val drawerLayout: DrawerLayout,
    private val onNewChat: () -> Unit,
    private val onSelectSession: (String) -> Unit,
    private val onDeleteSession: (String) -> Unit,
    private val onOpenSettings: () -> Unit,
    private val onExportSessionLogs: (String) -> Unit = {},
    private val onImportGeminiLink: () -> Unit = {}
) {
    private lateinit var sessionsContainer: LinearLayout
    private lateinit var countBadgeTv: TextView
    private lateinit var settingsSubtitleTv: TextView
    private val timeFmt = SimpleDateFormat("dd MMM, HH:mm", Locale("ru"))

    fun buildDrawerView(initialModelName: String): LinearLayout {
        val drawerWidth = minOf(dp(304), (activity.resources.displayMetrics.widthPixels * 0.82f).toInt())
        val drawer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            isClickable = true
            setPadding(dp(14), dp(18), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadii = floatArrayOf(
                    0f, 0f,
                    dp(28).toFloat(), dp(28).toFloat(),
                    dp(28).toFloat(), dp(28).toFloat(),
                    0f, 0f
                )
                setStroke(dp(1), pal.outlineVariant)
            }
            layoutParams = DrawerLayout.LayoutParams(
                drawerWidth,
                DrawerLayout.LayoutParams.MATCH_PARENT,
                GravityCompat.START
            )
        }

        // Шапка меню: клевер + Niobi
        val brandRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(14))
        }
        val logoWrap = LinearLayout(activity).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.secondaryContainer)
            }
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                marginEnd = dp(12)
            }
        }
        logoWrap.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_launcher_monochrome)
            setColorFilter(pal.primary)
            scaleX = 1.25f
            scaleY = 1.25f
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
        })
        val brandTextCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        brandTextCol.addView(TextView(activity).apply {
            text = "Niobi"
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        brandTextCol.addView(TextView(activity).apply {
            text = "Автономный агент"
            textSize = 12f
            setTextColor(pal.onSurfaceVariant)
        })
        brandRow.addView(logoWrap)
        brandRow.addView(brandTextCol)
        drawer.addView(brandRow)

        // Кнопка "+ Новый чат"
        val newChatBtn = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(pal.primary)
                cornerRadius = dp(22).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
            applySpringTouch(this)
            setOnClickListener {
                onNewChat()
                drawerLayout.closeDrawer(GravityCompat.START)
            }
        }
        newChatBtn.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_add)
            setColorFilter(pal.onPrimary)
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                marginEnd = dp(8)
            }
        })
        newChatBtn.addView(TextView(activity).apply {
            text = "Новый чат"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onPrimary)
        })
        drawer.addView(newChatBtn)

        val importGeminiBtn = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(pal.secondaryContainer)
                cornerRadius = dp(20).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(14)
            }
            applySpringTouch(this)
            setOnClickListener {
                drawerLayout.closeDrawer(GravityCompat.START)
                onImportGeminiLink()
            }
        }
        importGeminiBtn.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_chat)
            setColorFilter(pal.onSecondaryContainer)
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                marginEnd = dp(8)
            }
        })
        importGeminiBtn.addView(TextView(activity).apply {
            text = "Импорт из Gemini"
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
        })
        drawer.addView(importGeminiBtn)

        // Заголовок списка чатов + счётчик
        val listHeaderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(8))
        }
        listHeaderRow.addView(TextView(activity).apply {
            text = "Чаты"
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurfaceVariant)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        countBadgeTv = TextView(activity).apply {
            text = "0"
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(12).toFloat()
            }
        }
        listHeaderRow.addView(countBadgeTv)
        drawer.addView(listHeaderRow)

        // Прокручиваемый список чатов
        val listScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        sessionsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        listScroll.addView(sessionsContainer)
        drawer.addView(listScroll)

        // Разделитель и закреплённая кнопка "Настройки" внизу
        drawer.addView(View(activity).apply {
            setBackgroundColor(pal.outlineVariant)
            alpha = 0.55f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(10)
            }
        })

        val settingsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainer)
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            applySpringTouch(this)
            setOnClickListener {
                drawerLayout.closeDrawer(GravityCompat.START)
                onOpenSettings()
            }
        }
        settingsRow.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_settings)
            setColorFilter(pal.primary)
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                marginEnd = dp(12)
            }
        })
        val settingsTextCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        settingsTextCol.addView(TextView(activity).apply {
            text = "Настройки"
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        settingsSubtitleTv = TextView(activity).apply {
            text = initialModelName
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(pal.onSurfaceVariant)
        }
        settingsTextCol.addView(settingsSubtitleTv)
        settingsRow.addView(settingsTextCol)
        drawer.addView(settingsRow)

        return drawer
    }

    fun updateModelSubtitle(modelName: String) {
        if (::settingsSubtitleTv.isInitialized) {
            settingsSubtitleTv.text = modelName
        }
    }

    fun refreshSessions(activeSessionId: String) {
        if (!::sessionsContainer.isInitialized) return
        val sessions = ChatHistoryStore.getAllSessions(activity)
        countBadgeTv.text = sessions.size.toString()
        for (i in 0 until sessionsContainer.childCount) {
            sessionsContainer.getChildAt(i)?.animate()?.cancel()
        }
        sessionsContainer.removeAllViews()

        if (sessions.isEmpty()) {
            sessionsContainer.addView(TextView(activity).apply {
                text = "История пока пуста"
                textSize = 13f
                setTextColor(pal.onSurfaceVariant)
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
            return
        }

        sessions.forEach { session ->
            val isSelected = session.id == activeSessionId
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(8), dp(10))
                background = GradientDrawable().apply {
                    setColor(if (isSelected) pal.secondaryContainer else pal.surfaceContainer)
                    cornerRadius = dp(18).toFloat()
                    if (isSelected) setStroke(dp(1), pal.primary)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(6)
                }
                applySpringTouch(this)
                setOnClickListener {
                    onSelectSession(session.id)
                    drawerLayout.closeDrawer(GravityCompat.START)
                }
                setOnLongClickListener { v ->
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    v.animate().scaleX(1f).scaleY(1f).setInterpolator(DecelerateInterpolator(2.0f)).setDuration(170L).start()
                    showSessionActionsPopup(v, session)
                    true
                }
            }

            row.addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_chat)
                setColorFilter(if (isSelected) pal.primary else pal.onSurfaceVariant)
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                    marginEnd = dp(10)
                }
            })

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
            }
            textCol.addView(TextView(activity).apply {
                text = session.title
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (isSelected) pal.onSecondaryContainer else pal.onSurface)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            val tasksCnt = session.messages.count { it.role == "user" }
            textCol.addView(TextView(activity).apply {
                text = "${timeFmt.format(Date(session.updatedAt))} • $tasksCnt зад."
                textSize = 11f
                setTextColor(pal.onSurfaceVariant)
                maxLines = 1
            })

            val delBtn = LinearLayout(activity).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
                applySpringTouch(this)
                setOnClickListener { confirmDelete(session) }
            }
            delBtn.addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_delete)
                setColorFilter(pal.onSurfaceVariant)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
            })

            row.addView(textCol)
            row.addView(delBtn)
            sessionsContainer.addView(row)
        }
    }

    private fun showSessionActionsPopup(anchor: View, session: ChatSession) {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            elevation = dp(10).toFloat()
        }

        var popup: android.widget.PopupWindow? = null

        val logsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(18), dp(11))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainer)
                cornerRadius = dp(13).toFloat()
            }
            applySpringTouch(this)
            setOnClickListener {
                popup?.dismiss()
                onExportSessionLogs(session.id)
            }
        }
        logsRow.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_logs)
            setColorFilter(pal.primary)
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                marginEnd = dp(10)
            }
        })
        logsRow.addView(TextView(activity).apply {
            text = "Логи"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        card.addView(logsRow)

        popup = android.widget.PopupWindow(
            card,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            isOutsideTouchable = true
            elevation = dp(12).toFloat()
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        popup.showAsDropDown(anchor, dp(14), -dp(4))
    }

    private fun confirmDelete(session: ChatSession) {
        if (session.messages.isEmpty()) {
            onDeleteSession(session.id)
            return
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(26).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }
        card.addView(TextView(activity).apply {
            text = "Удалить чат?"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })
        card.addView(TextView(activity).apply {
            text = "«${session.title}» и его сохранённые логи будут удалены."
            textSize = 13.5f
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(8), 0, dp(14))
        })
        var dialog: AlertDialog? = null
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(makePill("Отмена", pal.surfaceContainerHigh, pal.onSurface).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener { dialog?.dismiss() }
        })
        row.addView(makePill("Удалить", pal.errorContainer, pal.onErrorContainer).apply {
            setOnClickListener {
                onDeleteSession(session.id)
                dialog?.dismiss()
            }
        })
        card.addView(row)
        dialog = AlertDialog.Builder(activity).setView(card).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun makePill(label: String, bg: Int, fg: Int): TextView {
        return TextView(activity).apply {
            text = label
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(fg)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(24).toFloat()
            }
            applySpringTouch(this)
        }
    }

    private fun applySpringTouch(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.96f).scaleY(0.96f)
                    .setInterpolator(DecelerateInterpolator(1.8f)).setDuration(105).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f)
                    .setInterpolator(OvershootInterpolator(1.35f))
                    .setDuration(210).start()
            }
            false
        }
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()
}
