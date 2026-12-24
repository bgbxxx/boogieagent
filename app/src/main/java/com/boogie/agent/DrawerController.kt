package com.boogie.agent

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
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
    private var searchInput: EditText? = null
    private var searchClearBtn: TextView? = null
    private var currentSearchQuery: String = ""
    private var lastActiveSessionId: String = ""
    private val timeFmt = SimpleDateFormat("dd MMM, HH:mm", Locale("ru"))
    private val wsRegex = Regex("\\s+")

    private class SearchGlyphView(ctx: Context, color: Int) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = 1.7f * d
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = minOf(w, h) * 0.28f
            val cx = w * 0.42f
            val cy = h * 0.42f
            canvas.drawCircle(cx, cy, r, paint)
            val off = r * 0.72f
            canvas.drawLine(cx + off, cy + off, w * 0.84f, h * 0.84f, paint)
        }
    }

    fun buildDrawerView(initialModelName: String): LinearLayout {
        val density = activity.resources.displayMetrics.density
        val drawerWidth = minOf(dp(308), (activity.resources.displayMetrics.widthPixels * 0.83f).toInt())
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
            setPadding(dp(4), dp(2), dp(4), dp(12))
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

        // Связанная пара MD3E-кнопок: [ + Новый чат | Импорт ]
        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val newChatBtn = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = Md3eStyle.connectedHorizontalDrawable(pal.primary, 0, 2, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                marginEnd = dp(3)
            }
            Md3eStyle.applySpringPress(this, 0.96f)
            setOnClickListener {
                clearSearchAndHideKeyboard()
                onNewChat()
                drawerLayout.closeDrawer(GravityCompat.START)
            }
        }
        newChatBtn.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_add)
            setColorFilter(pal.onPrimary)
            layoutParams = LinearLayout.LayoutParams(dp(17), dp(17)).apply { marginEnd = dp(6) }
        })
        newChatBtn.addView(TextView(activity).apply {
            text = "Новый чат"
            textSize = 13.5f
            isSingleLine = true
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onPrimary)
        })

        val importGeminiBtn = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(11), dp(10), dp(11))
            background = Md3eStyle.connectedHorizontalDrawable(pal.secondaryContainer, 1, 2, density)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f)
            Md3eStyle.applySpringPress(this, 0.96f)
            setOnClickListener {
                clearSearchAndHideKeyboard()
                drawerLayout.closeDrawer(GravityCompat.START)
                onImportGeminiLink()
            }
        }
        importGeminiBtn.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_chat)
            setColorFilter(pal.onSecondaryContainer)
            layoutParams = LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(6) }
        })
        importGeminiBtn.addView(TextView(activity).apply {
            text = "Импорт"
            textSize = 13f
            isSingleLine = true
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSecondaryContainer)
        })
        actionsRow.addView(newChatBtn)
        actionsRow.addView(importGeminiBtn)
        drawer.addView(actionsRow)

        // Поле живого поиска по заголовкам и тексту сообщений
        val searchBox = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(2), dp(6), dp(2))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(20).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply { bottomMargin = dp(10) }
        }
        searchBox.addView(SearchGlyphView(activity, pal.onSurfaceVariant).apply {
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) }
        })
        val searchEt = EditText(activity).apply {
            hint = "Поиск по чатам..."
            textSize = 13.5f
            setTextColor(pal.onSurface)
            setHintTextColor(pal.onSurfaceVariant)
            background = null
            isSingleLine = true
            setPadding(0, dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val clearBtn = TextView(activity).apply {
            text = "✕"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(pal.onSurfaceVariant)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
            setOnClickListener {
                searchEt.setText("")
                searchEt.clearFocus()
            }
        }
        searchEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty()
                currentSearchQuery = q
                clearBtn.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                refreshSessions(lastActiveSessionId)
            }
        })
        searchInput = searchEt
        searchClearBtn = clearBtn
        searchBox.addView(searchEt)
        searchBox.addView(clearBtn)
        drawer.addView(searchBox)

        // Заголовок списка чатов + счётчик
        val listHeaderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(6))
        }
        listHeaderRow.addView(TextView(activity).apply {
            text = "История"
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.primary)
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
            clipChildren = false
            clipToPadding = false
            setPadding(0, 0, 0, dp(8))
        }
        listScroll.addView(sessionsContainer)
        drawer.addView(listScroll)

        // Закреплённая кнопка "Настройки" внизу
        val settingsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainer)
                cornerRadius = dp(22).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            Md3eStyle.applySpringPress(this, 0.97f)
            setOnClickListener {
                hideSearchKeyboard()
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

    private fun hideSearchKeyboard() {
        val et = searchInput ?: return
        et.clearFocus()
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(et.windowToken, 0)
    }

    private fun clearSearchAndHideKeyboard() {
        hideSearchKeyboard()
        if (currentSearchQuery.isNotEmpty()) {
            searchInput?.setText("")
        }
    }

    fun updateModelSubtitle(modelName: String) {
        if (::settingsSubtitleTv.isInitialized) {
            settingsSubtitleTv.text = modelName
        }
    }

    private fun findMatchSnippet(session: ChatSession, queryLow: String): String? {
        if (queryLow.isEmpty()) return null
        if (session.title.lowercase().contains(queryLow)) return null
        val matchedMsg = session.messages.lastOrNull { it.body.lowercase().contains(queryLow) } ?: return null
        val flat = matchedMsg.body.replace("\n", " ").replace(wsRegex, " ").trim()
        val idx = flat.lowercase().indexOf(queryLow)
        if (idx < 0) return flat.take(56)
        val start = (idx - 14).coerceAtLeast(0)
        val end = (idx + queryLow.length + 34).coerceAtMost(flat.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < flat.length) "…" else ""
        return prefix + flat.substring(start, end) + suffix
    }

    fun refreshSessions(activeSessionId: String) {
        lastActiveSessionId = activeSessionId
        if (!::sessionsContainer.isInitialized) return
        val allSessions = ChatHistoryStore.getAllSessions(activity)
        val queryLow = currentSearchQuery.trim().lowercase()
        val filtered = if (queryLow.isEmpty()) {
            allSessions
        } else {
            allSessions.filter { s ->
                s.title.lowercase().contains(queryLow) ||
                    s.messages.any { it.body.lowercase().contains(queryLow) }
            }
        }

        countBadgeTv.text = if (queryLow.isEmpty()) {
            allSessions.size.toString()
        } else {
            "${filtered.size}/${allSessions.size}"
        }

        for (i in 0 until sessionsContainer.childCount) {
            sessionsContainer.getChildAt(i)?.animate()?.cancel()
        }
        sessionsContainer.removeAllViews()

        if (filtered.isEmpty()) {
            sessionsContainer.addView(TextView(activity).apply {
                text = if (queryLow.isEmpty()) "История пока пуста" else "Ничего не найдено по «${currentSearchQuery.trim()}»"
                textSize = 13f
                setTextColor(pal.onSurfaceVariant)
                setPadding(dp(8), dp(14), dp(8), dp(14))
            })
            return
        }

        val density = activity.resources.displayMetrics.density
        val pinned = filtered.filter { it.isPinned }
        val regular = filtered.filter { !it.isPinned }

        fun addSectionLabel(label: String, topDp: Int) {
            sessionsContainer.addView(TextView(activity).apply {
                text = label
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onSurfaceVariant)
                setPadding(dp(6), dp(topDp), dp(6), dp(5))
            })
        }

        fun renderGroup(group: List<ChatSession>, bottomSpaceDp: Int) {
            val size = group.size
            group.forEachIndexed { idx, session ->
                val isSelected = session.id == activeSessionId
                val snippet = findMatchSnippet(session, queryLow)
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(8), dp(10))
                    background = Md3eStyle.segmentedDrawable(
                        bgColor = if (isSelected) pal.secondaryContainer else pal.surfaceContainer,
                        index = idx,
                        count = size,
                        density = density,
                        outerDp = 18f,
                        innerDp = 5f,
                        strokeColor = if (isSelected) pal.primary else null
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = if (idx < size - 1) dp(3) else dp(bottomSpaceDp)
                    }
                    Md3eStyle.applySpringPress(this, 0.975f)
                    setOnClickListener {
                        hideSearchKeyboard()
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

                row.clipChildren = false
                row.clipToPadding = false
                if (session.isPinned) {
                    row.addView(Md3eHeartIconView(activity, pal, filled = true, sizeDp = 18, tintColor = pal.primary).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                            marginEnd = dp(10)
                        }
                    })
                } else {
                    row.addView(ImageView(activity).apply {
                        setImageResource(R.drawable.ic_chat)
                        setColorFilter(if (isSelected) pal.primary else pal.onSurfaceVariant)
                        layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                            marginEnd = dp(10)
                        }
                    })
                }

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
                    text = snippet ?: "${timeFmt.format(Date(session.updatedAt))} • $tasksCnt зад."
                    textSize = 11f
                    setTextColor(if (snippet != null) pal.primary else pal.onSurfaceVariant)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })

                val delBg = if (isSelected) {
                    Color.argb(145, Color.red(pal.bgSurface), Color.green(pal.bgSurface), Color.blue(pal.bgSurface))
                } else {
                    pal.surfaceContainerHigh
                }
                val delBtn = Md3eCircleIconButton(
                    activity,
                    pal,
                    icon = Md3eIcon.DELETE,
                    sizeDp = 32,
                    bgColor = delBg,
                    iconColor = if (isSelected) pal.onSecondaryContainer else pal.onSurfaceVariant
                ).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
                    onButtonClick = { confirmDelete(session) }
                }

                row.addView(textCol)
                row.addView(delBtn)
                sessionsContainer.addView(row)
            }
        }

        if (pinned.isNotEmpty()) {
            addSectionLabel("Закреплённые", topDp = 2)
            renderGroup(pinned, bottomSpaceDp = if (regular.isNotEmpty()) 8 else 2)
            if (regular.isNotEmpty()) {
                addSectionLabel("Остальные", topDp = 2)
                renderGroup(regular, bottomSpaceDp = 2)
            }
        } else {
            renderGroup(regular, bottomSpaceDp = 2)
        }
    }

    private fun showSessionActionsPopup(anchor: View, session: ChatSession) {
        val density = activity.resources.displayMetrics.density
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
            elevation = dp(10).toFloat()
        }

        var popup: android.widget.PopupWindow? = null

        val itemsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun addPopupItem(iconRes: Int?, glyph: String?, label: String, tint: Int, onClick: () -> Unit) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(18), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                Md3eStyle.applySpringPress(this, 0.96f)
                setOnClickListener {
                    popup?.dismiss()
                    onClick()
                }
            }
            if (iconRes != null) {
                row.addView(ImageView(activity).apply {
                    setImageResource(iconRes)
                    setColorFilter(tint)
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) }
                })
            } else if (glyph == "HEART_FILLED" || glyph == "HEART_OUTLINE") {
                row.addView(
                    Md3eHeartIconView(
                        activity,
                        pal,
                        filled = (glyph == "HEART_FILLED"),
                        sizeDp = 18,
                        tintColor = tint
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) }
                    }
                )
            } else if (!glyph.isNullOrEmpty()) {
                row.addView(TextView(activity).apply {
                    text = glyph
                    textSize = 15.5f
                    gravity = Gravity.CENTER
                    setTextColor(tint)
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) }
                })
            }
            row.addView(TextView(activity).apply {
                text = label
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(if (tint == pal.onErrorContainer) pal.onErrorContainer else pal.onSurface)
            })
            itemsBox.addView(row)
        }

        addPopupItem(
            iconRes = null,
            glyph = if (session.isPinned) "HEART_OUTLINE" else "HEART_FILLED",
            label = if (session.isPinned) "Открепить" else "Закрепить",
            tint = pal.primary
        ) {
            val nowPinned = ChatHistoryStore.togglePinSession(activity, session.id)
            refreshSessions(lastActiveSessionId)
            Toast.makeText(
                activity,
                if (nowPinned) "Чат закреплён" else "Чат откреплён",
                Toast.LENGTH_SHORT
            ).show()
        }

        addPopupItem(
            iconRes = R.drawable.ic_edit,
            glyph = null,
            label = "Переименовать",
            tint = pal.onSurface
        ) {
            showRenameSessionDialog(session)
        }

        addPopupItem(
            iconRes = R.drawable.ic_logs,
            glyph = null,
            label = "Экспорт логов",
            tint = pal.primary
        ) {
            onExportSessionLogs(session.id)
        }

        addPopupItem(
            iconRes = R.drawable.ic_delete,
            glyph = null,
            label = "Удалить",
            tint = pal.onErrorContainer
        ) {
            confirmDelete(session)
        }

        Md3eStyle.applySegmentedGroup(itemsBox, pal.surfaceContainer, density, gapDp = 2, outerDp = 14f, innerDp = 4f)
        card.addView(itemsBox)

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

    private fun showRenameSessionDialog(session: ChatSession) {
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
            text = "Переименовать чат"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
            setPadding(0, 0, 0, dp(10))
        })
        val input = EditText(activity).apply {
            setText(session.title)
            setSelection(session.title.length)
            setTextColor(pal.onSurface)
            setHintTextColor(pal.onSurfaceVariant)
            hint = "Название чата"
            textSize = 14.5f
            isSingleLine = true
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = GradientDrawable().apply {
                setColor(pal.surfaceContainerHigh)
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        card.addView(input)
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
        row.addView(makePill("Сохранить", pal.primary, pal.onPrimary).apply {
            setOnClickListener {
                val next = input.text?.toString()?.trim().orEmpty()
                if (next.isNotEmpty() && ChatHistoryStore.renameSession(activity, session.id, next)) {
                    refreshSessions(lastActiveSessionId)
                }
                dialog?.dismiss()
            }
        })
        card.addView(row)
        dialog = AlertDialog.Builder(activity).setView(card).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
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
            Md3eStyle.applySpringPress(this, 0.95f)
        }
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()
}
