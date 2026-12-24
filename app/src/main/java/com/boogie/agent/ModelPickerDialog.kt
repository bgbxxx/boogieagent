package com.boogie.agent

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

object ModelPickerDialog {

    private val COLOR_OK = Md3eBadges.OK_BG
    private val COLOR_BUSY = Md3eBadges.BUSY_BG
    private val COLOR_BAD = Md3eBadges.BAD_BG
    private val COLOR_UNTESTED = Md3eBadges.UNTESTED_BG

    private data class RankedModel(
        val name: String,
        val isPinned: Boolean,
        val health: ModelHealthInfo,
        val intelScore: Int
    )

    private data class RowViews(
        val dot: View,
        val nameTv: TextView,
        val metaTv: TextView,
        val testBtn: Md3eCircleIconButton
    )

    fun show(
        activity: AppCompatActivity,
        prefs: PrefsManager,
        onChanged: () -> Unit
    ) {
        val pal = DynamicTheme.getPalette(activity)
        val d = activity.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * d).toInt() }

        var viewingProvider = prefs.activeProvider
        var viewingCustomId = prefs.getActiveCustomEndpoint()?.id.orEmpty()
        var activeProbe: ModelAvailabilityTester.ProbeHandle? = null
        var activeProbeSingleModel: String? = null
        var isBulkProbing = false
        var lastAbortNotice: String? = null
        val rowViewsMap = HashMap<String, RowViews>()

        fun pill(
            label: String,
            bg: Int,
            fg: Int,
            textSp: Float = 12.5f,
            padH: Int = 12,
            padV: Int = 8,
            onClick: () -> Unit
        ): TextView {
            return TextView(activity).apply {
                text = label
                textSize = textSp
                isSingleLine = true
                maxLines = 1
                gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(fg)
                setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(20).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                Md3eStyle.applySpringPress(this, 0.95f)
                setOnClickListener { onClick() }
            }
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(pal.bgSurface)
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), pal.outlineVariant)
            }
        }

        card.addView(TextView(activity).apply {
            text = "Провайдер и модель"
            textSize = 18.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.onSurface)
        })

        val subRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        fun setSubPlain(text: String) {
            subRow.removeAllViews()
            subRow.addView(TextView(activity).apply {
                this.text = text
                textSize = 12f
                setTextColor(pal.onSurfaceVariant)
            })
        }
        fun setSubStatusBadges(prefix: String, okCnt: Int, busyCnt: Int, badCnt: Int, suffix: String) {
            subRow.removeAllViews()
            subRow.addView(TextView(activity).apply {
                text = "$prefix • "
                textSize = 12f
                setTextColor(pal.onSurfaceVariant)
            })
            subRow.addView(Md3eBadges.makeCountCircle(activity, okCnt, Md3eBadges.OK_BG, Md3eBadges.OK_FG, 20))
            subRow.addView(Md3eBadges.makeCountCircle(activity, busyCnt, Md3eBadges.BUSY_BG, Md3eBadges.BUSY_FG, 20))
            subRow.addView(Md3eBadges.makeCountCircle(activity, badCnt, Md3eBadges.BAD_BG, Md3eBadges.BAD_FG, 20))
            subRow.addView(TextView(activity).apply {
                text = " • $suffix"
                textSize = 12f
                setTextColor(pal.onSurfaceVariant)
            })
        }
        card.addView(subRow)

        val probeWaveBar = Md3eWavyProgressView(activity, pal).apply {
            max = 100
            isIndeterminate = true
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(16)
            ).apply { bottomMargin = dp(8) }
        }
        card.addView(probeWaveBar)

        // Вкладки провайдеров — MD3E Connected Button Group
        val provScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            setPadding(0, 0, 0, dp(8))
        }
        val provGroup = Md3eConnectedGroup(activity, pal, fillWidth = false, buttonHeightDp = 38, textSizeSp = 12f)
        provScroll.addView(provGroup)
        card.addView(provScroll)

        // Второй ряд: сохранённые слоты «Свой API» — MD3E Connected Button Group
        val customSlotScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            setPadding(0, 0, 0, dp(8))
            visibility = View.GONE
        }
        val customSlotGroup = Md3eConnectedGroup(activity, pal, fillWidth = false, buttonHeightDp = 34, textSizeSp = 11.5f)
        customSlotScroll.addView(customSlotGroup)
        card.addView(customSlotScroll)

        val listScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.45f).toInt()
            )
        }
        val listCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        listScroll.addView(listCol)
        card.addView(listScroll)

        var dlg: AlertDialog? = null
        lateinit var testBtn: TextView
        lateinit var scanBtn: TextView
        lateinit var populateList: () -> Unit

        fun cancelAnyProbe() {
            activeProbe?.cancel()
            activeProbe = null
            activeProbeSingleModel = null
            isBulkProbing = false
            probeWaveBar.visibility = View.GONE
        }

        fun currentViewingCustomEndpoint(): CustomEndpoint? {
            val all = prefs.getCustomEndpoints()
            if (all.isEmpty()) return null
            return all.firstOrNull { it.id == viewingCustomId } ?: all.first().also { viewingCustomId = it.id }
        }

        fun dotColorFor(state: ModelHealthState): Int = when (state) {
            ModelHealthState.OK -> COLOR_OK
            ModelHealthState.BUSY -> COLOR_BUSY
            ModelHealthState.UNAVAILABLE -> COLOR_BAD
            ModelHealthState.UNTESTED -> COLOR_UNTESTED
        }

        fun buildMetaLine(info: ModelHealthInfo, nowMs: Long): String {
            val parts = mutableListOf<String>()
            when (info.state) {
                ModelHealthState.OK -> {
                    if (info.latencyMs > 0L) parts.add("${info.latencyMs} мс")
                    else parts.add("работает")
                    if (info.isFromPassive) parts.add("посл. ответ")
                }
                ModelHealthState.BUSY -> {
                    parts.add(info.detail.ifBlank { "занята (429/503)" })
                }
                ModelHealthState.UNAVAILABLE -> {
                    parts.add(info.detail.ifBlank { "недоступна" })
                }
                ModelHealthState.UNTESTED -> Unit
            }
            val age = ModelAvailabilityTester.getLastCheckedAgeLabel(info, nowMs)
            if (age.isNotEmpty() && info.state != ModelHealthState.UNTESTED && !info.isFromPassive) {
                parts.add(age)
            }
            if (info.noVision) parts.add("без фото")
            return parts.joinToString(" • ")
        }

        fun updateTestButtonAppearance(isReady: Boolean) {
            if (isBulkProbing) {
                testBtn.text = "Стоп"
                testBtn.isEnabled = true
                testBtn.alpha = 1f
                (testBtn.background as? GradientDrawable)?.setColor(pal.errorContainer)
                testBtn.setTextColor(pal.onErrorContainer)
            } else {
                testBtn.text = "Проверить"
                testBtn.isEnabled = isReady
                testBtn.alpha = if (isReady) 1f else 0.45f
                (testBtn.background as? GradientDrawable)?.setColor(pal.primary)
                testBtn.setTextColor(pal.onPrimary)
            }
        }

        fun sectionHeader(label: String): TextView {
            return TextView(activity).apply {
                text = label
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.primary)
                setPadding(dp(6), dp(9), dp(6), dp(5))
            }
        }

        fun renderCustomSlotTabs() {
            if (viewingProvider != AiProvider.CUSTOM) {
                customSlotScroll.visibility = View.GONE
                return
            }
            val endpoints = prefs.getCustomEndpoints()
            if (endpoints.isEmpty()) {
                customSlotScroll.visibility = View.GONE
                return
            }
            customSlotScroll.visibility = View.VISIBLE
            val curActiveId = prefs.getActiveCustomEndpoint()?.id
            val selectedEp = currentViewingCustomEndpoint()
            val segItems = endpoints.map { ep ->
                val isAct = prefs.activeProvider == AiProvider.CUSTOM && ep.id == curActiveId
                Md3eConnectedGroup.SegmentItem(
                    id = ep.id,
                    label = if (isAct) "● ${ep.name}" else ep.name,
                    mutedText = !ep.isReady()
                )
            }
            val selId = selectedEp?.id.orEmpty()
            if (customSlotGroup.currentIds() != segItems.map { it.id }) {
                customSlotGroup.setItems(segItems, initialSelectedId = selId)
                customSlotGroup.onItemSelected = { epId, _ ->
                    if (viewingCustomId != epId) {
                        cancelAnyProbe()
                        lastAbortNotice = null
                        viewingCustomId = epId
                        populateList()
                    }
                }
            } else {
                segItems.forEach { customSlotGroup.updateItemLabel(it.id, it.label, it.mutedText) }
                customSlotGroup.selectById(selId, animate = true, notify = false)
            }
        }

        fun renderProviderTabs() {
            val segItems = AiProvider.values().map { prov ->
                val keysCnt = if (prov == AiProvider.CUSTOM) {
                    prefs.getCustomEndpoints().count { it.isReady() }
                } else {
                    prefs.getProviderKeysList(prov).size
                }
                val isCurrentActive = prov == prefs.activeProvider
                val label = buildString {
                    if (isCurrentActive) append("● ")
                    append(prov.shortName)
                    if (keysCnt > 0) append(" ($keysCnt)")
                }
                Md3eConnectedGroup.SegmentItem(prov.id, label, mutedText = keysCnt == 0)
            }
            if (provGroup.currentIds() != segItems.map { it.id }) {
                provGroup.setItems(segItems, initialSelectedId = viewingProvider.id)
                provGroup.onItemSelected = { provId, _ ->
                    val next = AiProvider.fromId(provId)
                    if (viewingProvider != next) {
                        cancelAnyProbe()
                        lastAbortNotice = null
                        viewingProvider = next
                        renderCustomSlotTabs()
                        populateList()
                    }
                }
            } else {
                segItems.forEach { provGroup.updateItemLabel(it.id, it.label, it.mutedText) }
                provGroup.selectById(viewingProvider.id, animate = true, notify = false)
            }
        }

        fun runSingleModelProbe(prov: AiProvider, customEp: CustomEndpoint?, mName: String) {
            if (isBulkProbing) {
                Toast.makeText(activity, "Сначала дождись или останови текущую проверку", Toast.LENGTH_SHORT).show()
                return
            }
            cancelAnyProbe()
            activeProbeSingleModel = mName
            rowViewsMap[mName]?.let { rv ->
                rv.testBtn.isSpinning = true
                rv.testBtn.isEnabled = false
                rv.metaTv.text = "проверяю…"
                rv.metaTv.visibility = View.VISIBLE
            }
            activeProbe = ModelAvailabilityTester.probeSingleModelAsync(prefs, prov, mName, customEp) { info ->
                activeProbe = null
                activeProbeSingleModel = null
                if (activity.isFinishing || activity.isDestroyed || dlg?.isShowing != true) return@probeSingleModelAsync
                if (viewingProvider != prov || (prov == AiProvider.CUSTOM && customEp?.id != viewingCustomId)) return@probeSingleModelAsync
                populateList()
                val label = when (info.state) {
                    ModelHealthState.OK -> "Доступна: $mName (${info.latencyMs} мс)"
                    ModelHealthState.BUSY -> "Занята: $mName — ${info.detail}"
                    ModelHealthState.UNAVAILABLE -> "Недоступна: $mName — ${info.detail}"
                    ModelHealthState.UNTESTED -> mName
                }
                Toast.makeText(activity, label, Toast.LENGTH_SHORT).show()
            }
        }

        fun getSortedModelsForView(prov: AiProvider, customEp: CustomEndpoint?): List<RankedModel> {
            val scanned = if (prov == AiProvider.CUSTOM) {
                customEp?.scannedModels.orEmpty()
            } else {
                prefs.getScannedModelsList(prov)
            }
            val rawModels = (if (scanned.isNotEmpty()) scanned else prov.defaultModels)
                .filter { it.isNotBlank() && !ModelScanner.isNonChatModel(it) }
                .distinct()
                .ifEmpty { if (scanned.isNotEmpty()) scanned else prov.defaultModels }
            val pinnedSet = prefs.getPinnedModels(prov, customEp?.id.orEmpty())
            val nowMs = System.currentTimeMillis()
            return rawModels.map { mName ->
                RankedModel(
                    name = mName,
                    isPinned = mName in pinnedSet,
                    health = ModelAvailabilityTester.getHealth(prefs, prov, mName, customEp, nowMs),
                    intelScore = ModelScanner.intelligenceScore(prov, mName)
                )
            }.sortedWith(
                compareByDescending<RankedModel> { it.isPinned }
                    .thenBy { it.health.state.rank }
                    .thenByDescending { it.intelScore }
                    .thenBy { it.name.lowercase() }
            )
        }

        fun showGeminiProbeConfirmDialog(onConfirm: () -> Unit) {
            val cCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(18), dp(20), dp(16))
                background = GradientDrawable().apply {
                    setColor(pal.bgSurface)
                    cornerRadius = dp(28).toFloat()
                    setStroke(dp(1), pal.outlineVariant)
                }
            }
            cCard.addView(TextView(activity).apply {
                text = "Проверить модели Gemini?"
                textSize = 18f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.onSurface)
            })
            cCard.addView(TextView(activity).apply {
                text = "Проверка отправит до ${ModelAvailabilityTester.MAX_BULK_PROBE_GEMINI} коротких запросов (по ~16 токенов) и потратит немного дневной квоты.\n\nЛюбую одну модель можно проверить без диалога кнопкой обновления справа от неё."
                textSize = 13.5f
                setTextColor(pal.onSurfaceVariant)
                setLineSpacing(dp(2).toFloat(), 1.1f)
                setPadding(0, dp(10), 0, dp(16))
            })
            var cDlg: AlertDialog? = null
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            row.addView(pill("Отмена", pal.surfaceContainerHigh, pal.onSurface, 12.5f, 12, 8) {
                cDlg?.dismiss()
            }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8) })
            row.addView(pill("Проверить топ-${ModelAvailabilityTester.MAX_BULK_PROBE_GEMINI}", pal.primary, pal.onPrimary, 12.5f, 13, 8) {
                cDlg?.dismiss()
                onConfirm()
            })
            cCard.addView(row)
            cDlg = AlertDialog.Builder(activity).setView(cCard).create()
            cDlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            cDlg.show()
        }

        populateList = {
            listCol.removeAllViews()
            rowViewsMap.clear()
            val prov = viewingProvider
            val customEp = if (prov == AiProvider.CUSTOM) currentViewingCustomEndpoint() else null
            val isReady = if (prov == AiProvider.CUSTOM) {
                customEp?.isReady() == true
            } else {
                prefs.isProviderReady(prov)
            }
            val scanned = if (prov == AiProvider.CUSTOM) {
                customEp?.scannedModels.orEmpty()
            } else {
                prefs.getScannedModelsList(prov)
            }
            val ranked = getSortedModelsForView(prov, customEp)
            val isActiveTarget = if (prov == AiProvider.CUSTOM) {
                prefs.activeProvider == AiProvider.CUSTOM && customEp != null && customEp.id == prefs.getActiveCustomEndpoint()?.id
            } else {
                prov == prefs.activeProvider
            }
            val isAuto = isActiveTarget && prefs.modelSelectionMode == "auto"
            val currentModel = if (prov == AiProvider.CUSTOM) {
                customEp?.defaultModel.orEmpty().ifBlank { prov.defaultModel }
            } else {
                prefs.getProviderModel(prov)
            }
            val targetLabel = customEp?.name ?: prov.shortName
            val nowMs = System.currentTimeMillis()

            scanBtn.isEnabled = isReady && !isBulkProbing
            scanBtn.alpha = if (scanBtn.isEnabled) 1f else 0.45f
            updateTestButtonAppearance(isReady && ranked.isNotEmpty())

            val okCnt = ranked.count { it.health.state == ModelHealthState.OK }
            val busyCnt = ranked.count { it.health.state == ModelHealthState.BUSY }
            val badCnt = ranked.count { it.health.state == ModelHealthState.UNAVAILABLE }
            val hasAnyStatus = okCnt > 0 || busyCnt > 0 || badCnt > 0

            if (!isBulkProbing) {
                when {
                    prov == AiProvider.CUSTOM && customEp == null -> setSubPlain("Свой API: добавь хотя бы один эндпоинт")
                    !isReady -> setSubPlain("$targetLabel: не указан ключ или Base URL")
                    hasAnyStatus -> setSubStatusBadges(targetLabel, okCnt, busyCnt, badCnt, "по уму")
                    scanned.isNotEmpty() -> setSubPlain("$targetLabel • моделей: ${ranked.size} • по уму")
                    else -> setSubPlain("$targetLabel • базовый список (по уму)")
                }
            }

            if (!lastAbortNotice.isNullOrBlank()) {
                val errBanner = TextView(activity).apply {
                    text = "⚠ $lastAbortNotice"
                    textSize = 12f
                    setTextColor(pal.onErrorContainer)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    background = GradientDrawable().apply {
                        setColor(pal.errorContainer)
                        cornerRadius = dp(16).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }
                listCol.addView(errBanner)
            }

            if (!isReady) {
                val warnCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(11), dp(12), dp(11))
                    background = GradientDrawable().apply {
                        setColor(pal.surfaceContainerHigh)
                        cornerRadius = dp(18).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(10) }
                }
                warnCard.addView(TextView(activity).apply {
                    text = if (prov == AiProvider.CUSTOM) {
                        "Добавь Base URL и ключ эндпоинта в «Свой API»"
                    } else {
                        "Добавь API-ключ для ${prov.shortName}, чтобы активировать провайдер"
                    }
                    textSize = 12f
                    setTextColor(pal.onSurfaceVariant)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                })
                warnCard.addView(pill(if (prov == AiProvider.CUSTOM) "Настроить" else "Ключи", pal.primary, pal.onPrimary, 12f, 11, 6) {
                    dlg?.dismiss()
                    activity.startActivity(
                        Intent(activity, ApiKeysActivity::class.java)
                            .putExtra(ApiKeysActivity.EXTRA_PROVIDER_ID, prov.id)
                    )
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
                    cornerRadius = dp(20).toFloat()
                    if (isAuto) setStroke(dp(1), pal.primary)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                Md3eStyle.applySpringPress(this, 0.975f)
                setOnClickListener {
                    if (prov == AiProvider.CUSTOM && customEp == null) {
                        Toast.makeText(activity, "Сначала добавь эндпоинт в «Свой API»", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    prefs.activeProvider = prov
                    if (customEp != null) prefs.setActiveCustomEndpoint(customEp.id)
                    prefs.modelSelectionMode = "auto"
                    onChanged()
                    dlg?.dismiss()
                    Toast.makeText(activity, "$targetLabel: включён авто-выбор модели", Toast.LENGTH_SHORT).show()
                }
            }
            val autoTextCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            autoTextCol.addView(TextView(activity).apply {
                text = "Авто-выбор ($targetLabel)"
                textSize = 14f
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

            // Группируем модели по секциям, чтобы применить сегментированные скругления MD3E внутри каждой группы
            val showGroupHeaders = hasAnyStatus || ranked.any { it.isPinned }
            val grouped = LinkedHashMap<String, MutableList<RankedModel>>()
            ranked.forEach { item ->
                val sKey = if (!showGroupHeaders) {
                    "ALL"
                } else if (item.isPinned) {
                    "PIN"
                } else {
                    item.health.state.name
                }
                grouped.getOrPut(sKey) { mutableListOf() }.add(item)
            }

            grouped.forEach { (sectionKey, sectionItems) ->
                if (showGroupHeaders) {
                    val sLabel = when (sectionKey) {
                        "PIN" -> "Закреплённые"
                        ModelHealthState.OK.name -> "Доступные сейчас"
                        ModelHealthState.UNTESTED.name -> "Не проверены"
                        ModelHealthState.BUSY.name -> "Заняты (429 / 503)"
                        else -> "Недоступны"
                    }
                    listCol.addView(sectionHeader(sLabel))
                }

                val groupSize = sectionItems.size
                sectionItems.forEachIndexed { idxInGroup, item ->
                    val mName = item.name
                    val isSelected = isActiveTarget && !isAuto && mName.equals(currentModel, ignoreCase = true)
                    val low = mName.lowercase()
                    val badge = when {
                        low == "openrouter/free" || low.endsWith(":free") -> "Free"
                        low.contains("reasoner") || low.contains("reasoning") || low.startsWith("o3") || low.startsWith("o4") || low.startsWith("o1") -> "Think"
                        low.contains("ultra") || low.contains("opus") || low.contains("astra") -> "Top"
                        low.contains("pro") -> "Pro"
                        low.contains("lite") || low.contains("mini") || low.contains("nano") || low.contains("haiku") || low.contains("instant") -> "Fast"
                        low.contains("flash") || low.contains("sonnet") -> "Bal"
                        else -> ""
                    }
                    val isUnavailable = item.health.state == ModelHealthState.UNAVAILABLE

                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        clipChildren = false
                        clipToPadding = false
                        setPadding(dp(13), dp(11), dp(10), dp(11))
                        background = Md3eStyle.segmentedDrawable(
                            bgColor = if (isSelected) pal.secondaryContainer else pal.surfaceContainer,
                            index = idxInGroup,
                            count = groupSize,
                            density = d,
                            outerDp = 18f,
                            innerDp = 5f,
                            strokeColor = if (isSelected) pal.primary else null
                        )
                        alpha = if (isUnavailable && !isSelected) 0.66f else 1f
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = if (idxInGroup < groupSize - 1) dp(3) else dp(4) }
                        Md3eStyle.applySpringPress(this, 0.98f)
                        setOnClickListener {
                            if (prov == AiProvider.CUSTOM && customEp == null) {
                                Toast.makeText(activity, "Сначала добавь эндпоинт в «Свой API»", Toast.LENGTH_SHORT).show()
                                return@setOnClickListener
                            }
                            prefs.activeProvider = prov
                            if (customEp != null) {
                                prefs.setActiveCustomEndpoint(customEp.id)
                                prefs.upsertCustomEndpoint(customEp.copy(defaultModel = mName))
                            } else {
                                prefs.setProviderModel(prov, mName)
                            }
                            prefs.modelSelectionMode = "manual"
                            onChanged()
                            dlg?.dismiss()
                            Toast.makeText(activity, "$targetLabel: $mName", Toast.LENGTH_SHORT).show()
                        }
                    }

                    val dot = View(activity).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(dotColorFor(item.health.state))
                        }
                        layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply {
                            marginEnd = dp(9)
                        }
                    }
                    row.addView(dot)

                    val infoCol = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(6)
                        }
                    }
                    val nameTv = TextView(activity).apply {
                        text = if (isSelected) "✓ $mName" else mName
                        textSize = 13.5f
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                        typeface = Typeface.create("sans-serif-medium", if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                        setTextColor(if (isSelected) pal.onSecondaryContainer else pal.onSurface)
                    }
                    val metaText = buildMetaLine(item.health, nowMs)
                    val metaTv = TextView(activity).apply {
                        text = metaText
                        textSize = 11f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setTextColor(
                            when (item.health.state) {
                                ModelHealthState.OK -> COLOR_OK
                                ModelHealthState.BUSY -> COLOR_BUSY
                                ModelHealthState.UNAVAILABLE -> COLOR_BAD
                                ModelHealthState.UNTESTED -> pal.onSurfaceVariant
                            }
                        )
                        visibility = if (metaText.isNotEmpty()) View.VISIBLE else View.GONE
                        setPadding(0, dp(1), 0, 0)
                    }
                    infoCol.addView(nameTv)
                    infoCol.addView(metaTv)
                    row.addView(infoCol)

                    if (badge.isNotEmpty()) {
                        row.addView(TextView(activity).apply {
                            text = badge
                            textSize = 10.5f
                            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            setTextColor(if (isSelected) pal.onPrimary else pal.onSurfaceVariant)
                            setPadding(dp(7), dp(3), dp(7), dp(3))
                            background = GradientDrawable().apply {
                                setColor(if (isSelected) pal.primary else pal.surfaceContainerHigh)
                                cornerRadius = dp(9).toFloat()
                            }
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { marginEnd = dp(3) }
                        })
                    }

                    val btnBg = if (isSelected) {
                        Color.argb(145, Color.red(pal.bgSurface), Color.green(pal.bgSurface), Color.blue(pal.bgSurface))
                    } else {
                        pal.surfaceContainerHigh
                    }
                    val btnFg = if (isSelected) pal.onSecondaryContainer else pal.onSurfaceVariant
                    val singleTestBtn = Md3eCircleIconButton(
                        activity,
                        pal,
                        icon = Md3eIcon.REFRESH,
                        sizeDp = 32,
                        bgColor = btnBg,
                        iconColor = btnFg
                    ).apply {
                        isSpinning = (activeProbeSingleModel == mName)
                        isEnabled = isReady && !isBulkProbing && activeProbeSingleModel == null
                        layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(5) }
                        onButtonClick = {
                            if (isReady) runSingleModelProbe(prov, customEp, mName)
                        }
                    }
                    row.addView(singleTestBtn)

                    val pinBtn = Md3eHeartButton(
                        activity,
                        pal,
                        initialChecked = item.isPinned,
                        sizeDp = 32,
                        onSelectedSurface = isSelected
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
                        onToggled = {
                            val nowPinned = prefs.togglePinnedModel(prov, mName, customEp?.id.orEmpty())
                            postDelayed({
                                if (!activity.isFinishing && !activity.isDestroyed && dlg?.isShowing == true) {
                                    populateList()
                                }
                            }, 160L)
                            Toast.makeText(
                                activity,
                                if (nowPinned) "Закреплено: $mName" else "Откреплено: $mName",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    row.addView(pinBtn)

                    rowViewsMap[mName] = RowViews(dot, nameTv, metaTv, singleTestBtn)
                    listCol.addView(row)
                }
            }
        }

        fun startBulkProbe(targetProv: AiProvider, targetEp: CustomEndpoint?) {
            val ranked = getSortedModelsForView(targetProv, targetEp)
            if (ranked.isEmpty()) return
            val limit = if (targetProv == AiProvider.GEMINI) {
                ModelAvailabilityTester.MAX_BULK_PROBE_GEMINI
            } else {
                ModelAvailabilityTester.MAX_BULK_PROBE_DEFAULT
            }
            val currentModel = if (targetProv == AiProvider.CUSTOM) {
                targetEp?.defaultModel.orEmpty()
            } else {
                prefs.getProviderModel(targetProv)
            }
            val candidatesOrdered = ranked.sortedWith(
                compareByDescending<RankedModel> { it.isPinned || it.name.equals(currentModel, ignoreCase = true) }
                    .thenBy { if (it.health.state == ModelHealthState.UNTESTED) 0 else 1 }
                    .thenByDescending { it.intelScore }
            )
            val batch = candidatesOrdered.take(limit).map { it.name }

            lastAbortNotice = null
            isBulkProbing = true
            scanBtn.isEnabled = false
            scanBtn.alpha = 0.45f
            updateTestButtonAppearance(true)
            setSubPlain("Проверяю 0/${batch.size}…")
            probeWaveBar.max = batch.size.coerceAtLeast(1)
            probeWaveBar.isIndeterminate = true
            probeWaveBar.visibility = View.VISIBLE
            val targetName = targetEp?.name ?: targetProv.shortName

            activeProbe = ModelAvailabilityTester.probeBatchAsync(
                prefs = prefs,
                provider = targetProv,
                models = batch,
                customEndpoint = targetEp,
                onProgress = { mName, info, done, total ->
                    if (activity.isFinishing || activity.isDestroyed || dlg?.isShowing != true) return@probeBatchAsync
                    if (viewingProvider != targetProv || (targetProv == AiProvider.CUSTOM && targetEp?.id != viewingCustomId)) return@probeBatchAsync
                    setSubPlain("Проверяю $done/$total…")
                    probeWaveBar.isIndeterminate = false
                    probeWaveBar.max = total.coerceAtLeast(1)
                    probeWaveBar.progress = done
                    rowViewsMap[mName]?.let { rv ->
                        (rv.dot.background as? GradientDrawable)?.setColor(dotColorFor(info.state))
                        val meta = buildMetaLine(info, System.currentTimeMillis())
                        rv.metaTv.text = meta
                        rv.metaTv.setTextColor(
                            when (info.state) {
                                ModelHealthState.OK -> COLOR_OK
                                ModelHealthState.BUSY -> COLOR_BUSY
                                ModelHealthState.UNAVAILABLE -> COLOR_BAD
                                ModelHealthState.UNTESTED -> pal.onSurfaceVariant
                            }
                        )
                        rv.metaTv.visibility = if (meta.isNotEmpty()) View.VISIBLE else View.GONE
                    }
                },
                onComplete = { abortedReason ->
                    activeProbe = null
                    isBulkProbing = false
                    probeWaveBar.visibility = View.GONE
                    if (activity.isFinishing || activity.isDestroyed || dlg?.isShowing != true) return@probeBatchAsync
                    if (viewingProvider != targetProv || (targetProv == AiProvider.CUSTOM && targetEp?.id != viewingCustomId)) return@probeBatchAsync
                    if (!abortedReason.isNullOrBlank()) {
                        lastAbortNotice = abortedReason
                        Toast.makeText(activity, "$targetName: $abortedReason", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(activity, "$targetName: проверка завершена (${batch.size})", Toast.LENGTH_SHORT).show()
                    }
                    populateList()
                }
            )
        }

        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }

        testBtn = pill("Проверить", pal.primary, pal.onPrimary, 12f, 12, 8) {
            if (isBulkProbing) {
                cancelAnyProbe()
                populateList()
                Toast.makeText(activity, "Проверка остановлена", Toast.LENGTH_SHORT).show()
                return@pill
            }
            val targetProv = viewingProvider
            val targetEp = if (targetProv == AiProvider.CUSTOM) currentViewingCustomEndpoint() else null
            if (targetProv == AiProvider.GEMINI) {
                showGeminiProbeConfirmDialog { startBulkProbe(targetProv, targetEp) }
            } else {
                startBulkProbe(targetProv, targetEp)
            }
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6)
        }

        scanBtn = pill("Сканировать", pal.secondaryContainer, pal.onSecondaryContainer, 12f, 12, 8) {
            val targetProv = viewingProvider
            val targetEp = if (targetProv == AiProvider.CUSTOM) currentViewingCustomEndpoint() else null
            val targetName = targetEp?.name ?: targetProv.shortName
            scanBtn.text = "Сканирую..."
            scanBtn.isEnabled = false
            val onScanDone: (List<String>, String?) -> Unit = { found, err ->
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    scanBtn.text = "Сканировать"
                    if (dlg?.isShowing == true) {
                        populateList()
                        onChanged()
                    }
                    if (err != null) {
                        Toast.makeText(activity, "Ошибка ($targetName): $err", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(activity, "$targetName: найдено моделей ${found.size}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            if (targetProv == AiProvider.CUSTOM && targetEp != null) {
                ModelScanner.scanCustomEndpointAsync(prefs, targetEp, onScanDone)
            } else {
                ModelScanner.scanAsync(prefs, targetProv, onScanDone)
            }
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(6)
        }

        footer.addView(testBtn)
        footer.addView(scanBtn)
        footer.addView(pill("Закрыть", pal.surfaceContainerHigh, pal.onSurface, 12f, 12, 8) {
            dlg?.dismiss()
        })
        card.addView(footer)

        renderProviderTabs()
        renderCustomSlotTabs()
        populateList()

        dlg = AlertDialog.Builder(activity).setView(card).create()
        dlg.setOnDismissListener {
            cancelAnyProbe()
        }
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
    }
}
