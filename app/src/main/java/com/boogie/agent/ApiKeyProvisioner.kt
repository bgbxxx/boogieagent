package com.boogie.agent

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject

class ApiKeyProvisioner(
    private val getActiveRoot: () -> AccessibilityNodeInfo?,
    private val isBrowserPackage: (String) -> Boolean,
    private val openUrl: (String) -> Boolean,
    private val clickNode: suspend (AccessibilityNodeInfo) -> Boolean,
    private val returnToKeysScreen: (capturedKey: String?, readClipboard: Boolean) -> Unit,
    private val clickCoords: suspend (Int, Int) -> Boolean = { _, _ -> false },
    private val scrollDown: suspend () -> Unit = {},
    private val captureScreenshot: suspend () -> String? = { null },
    private val askAiStep: suspend (String, String?) -> ProvisionAiAction? = { _, _ -> null }
) {
    companion object {
        const val AI_STUDIO_KEY_URL = "[https://aistudio.google.com/apikey](https://aistudio.google.com/apikey)"
        private const val MAX_DURATION_MS = 180_000L
        private const val CLICK_COOLDOWN_MS = 2200L
        private const val AI_ASSIST_AFTER_MS = 5500L
        private const val AI_CALL_COOLDOWN_MS = 4500L
        private const val MAX_AI_ATTEMPTS = 8
    }

    private data class FlatNode(
        val node: AccessibilityNodeInfo,
        val text: String,
        val desc: String,
        val id: String,
        val combinedLower: String,
        val rect: Rect,
        val clickable: Boolean,
        val checkable: Boolean,
        val checked: Boolean
    )

    suspend fun run(existingKeys: Set<String>) {
        AgentState.isKeyProvisioningActive = true
        AgentState.awaitingClipboardKey = true
        AgentState.pendingCapturedKey = ""
        AgentState.setStatus(Status.PROVISIONING_KEY, "Открываю Google AI Studio...")
        AgentState.addDetailedOnly("[KEYBOT] Старт автополучения ключа (уже есть: ${existingKeys.size}, bootstrap=${BootstrapKeyVault.hasBootstrapKeys()})")

        try {
            if (!openUrl(AI_STUDIO_KEY_URL)) {
                AgentState.setStatus(Status.IDLE, "Не удалось открыть браузер")
                AgentState.addDetailedOnly("[KEYBOT] Не удалось запустить браузер")
                return
            }

            delay(2200L)
            var activeElapsedMs = 0L
            var lastTickMs = System.currentTimeMillis()
            var lastClickAt = 0L
            var lastClickTag = ""
            var sameClickRepeats = 0
            var clickedCreateAt = 0L
            var lastProgressAt = System.currentTimeMillis()
            var lastAiCallAt = 0L
            var aiAttempts = 0
            var loggedStuckDump = false
            var manualFallbackAnnounced = false

            while (currentCoroutineContext().isActive && activeElapsedMs < MAX_DURATION_MS) {
                if (AgentState.status.value == Status.PAUSED) {
                    delay(250L)
                    lastTickMs = System.currentTimeMillis()
                    lastProgressAt = lastTickMs
                    continue
                }
                val tickNow = System.currentTimeMillis()
                activeElapsedMs += (tickNow - lastTickMs).coerceIn(0L, 2500L)
                lastTickMs = tickNow

                val root = getActiveRoot()
                val pkg = root?.packageName?.toString() ?: ""

                if (root == null || !isBrowserPackage(pkg)) {
                    if (activeElapsedMs > 5000L) {
                        AgentState.setStatus(Status.PROVISIONING_KEY, "Открой браузер с AI Studio (или нажми Пауза/Стоп)")
                    }
                    delay(700L)
                    continue
                }

                val nodes = mutableListOf<FlatNode>()
                collectNodes(root, nodes, 0)
                if (nodes.isEmpty()) {
                    delay(550L)
                    continue
                }

                val allText = nodes.joinToString("\n") { "${it.text} ${it.desc}" }
                val allLow = allText.lowercase()

                val foundKey = GeminiKeyValidator.extractKeysFromText(allText)
                    .firstOrNull { it !in existingKeys }
                if (foundKey != null) {
                    AgentState.addDetailedOnly("[KEYBOT] Ключ найден напрямую в DOM: ${GeminiKeyValidator.maskShort(foundKey)}")
                    AgentState.setStatus(Status.PROVISIONING_KEY, "Ключ найден! Возвращаюсь в Niobi...")
                    AgentState.pendingCapturedKey = foundKey
                    AgentState.awaitingClipboardKey = false
                    delay(250L)
                    returnToKeysScreen(foundKey, false)
                    return
                }

                val isGeoBlocked = allLow.contains("not available in your country") ||
                    allLow.contains("isn't available in your country") ||
                    allLow.contains("недоступно в вашей стране") ||
                    allLow.contains("unsupported region")
                if (isGeoBlocked) {
                    AgentState.setStatus(Status.PROVISIONING_KEY, "Нужен VPN: AI Studio недоступен в этом регионе")
                    lastProgressAt = System.currentTimeMillis()
                    delay(1200L)
                    continue
                }

                val isGoogleLogin = allLow.contains("accounts.google.com") ||
                    allLow.contains("выберите аккаунт") ||
                    allLow.contains("choose an account") ||
                    allLow.contains("введите пароль") ||
                    allLow.contains("enter your password") ||
                    allLow.contains("2-step verification") ||
                    allLow.contains("двухэтапная аутентификация") ||
                    (allLow.contains("войдите") && allLow.contains("google")) ||
                    (allLow.contains("sign in") && allLow.contains("google") && !allLow.contains("aistudio"))
                if (isGoogleLogin) {
                    AgentState.setStatus(Status.PROVISIONING_KEY, "Войди в Google-аккаунт — дальше продолжу сам")
                    lastProgressAt = System.currentTimeMillis()
                    loggedStuckDump = false
                    delay(900L)
                    continue
                }

                val now = System.currentTimeMillis()
                if ((now - lastClickAt) < CLICK_COOLDOWN_MS) {
                    delay(350L)
                    continue
                }

                val onAiStudio = allLow.contains("aistudio") ||
                    allLow.contains("ai studio") ||
                    allLow.contains("api key") ||
                    allLow.contains("ключ api") ||
                    allLow.contains("ключи api") ||
                    allLow.contains("gemini api")

                if (!onAiStudio) {
                    delay(700L)
                    continue
                }

                suspend fun tryClick(tag: String, target: FlatNode, statusMsg: String): Boolean {
                    if (AgentState.status.value == Status.PAUSED) return false
                    if (tag == lastClickTag) {
                        sameClickRepeats++
                        if (sameClickRepeats >= 3) return false
                    } else {
                        lastClickTag = tag
                        sameClickRepeats = 0
                    }
                    AgentState.setStatus(Status.PROVISIONING_KEY, statusMsg)
                    AgentState.addDetailedOnly("[KEYBOT] Клик [$tag]: txt=${target.text.take(35)} desc=${target.desc.take(35)} (${target.rect.centerX()},${target.rect.centerY()})")
                    val ok = clickNode(target.node)
                    lastClickAt = System.currentTimeMillis()
                    lastProgressAt = lastClickAt
                    loggedStuckDump = false
                    return ok
                }

                val uncheckedTos = nodes.firstOrNull { n ->
                    n.checkable && !n.checked && (
                        n.combinedLower.contains("consent") ||
                            n.combinedLower.contains("agree") ||
                            n.combinedLower.contains("accept") ||
                            n.combinedLower.contains("terms") ||
                            n.combinedLower.contains("соглас") ||
                            n.combinedLower.contains("принима") ||
                            n.combinedLower.contains("услов")
                        )
                }
                if (uncheckedTos != null) {
                    tryClick("tos_checkbox", uncheckedTos, "Принимаю условия AI Studio...")
                    delay(500L)
                    continue
                }

                val keyModalVisible = clickedCreateAt > 0L ||
                    allLow.contains("api key created") ||
                    allLow.contains("ключ api создан") ||
                    allLow.contains("copy api key") ||
                    allLow.contains("скопировать ключ") ||
                    allLow.contains("aiza")
                if (keyModalVisible) {
                    val copyBtn = findButtonByExactOrContains(
                        nodes,
                        exact = listOf("copy", "копировать", "copy api key", "скопировать ключ"),
                        contains = listOf("copy api key", "copy key", "скопировать ключ")
                    )
                    if (copyBtn != null) {
                        if (tryClick("copy_key", copyBtn, "Копирую ключ и возвращаюсь в Niobi...")) {
                            delay(550L)
                            returnToKeysScreen(null, true)
                            return
                        }
                    }
                }

                val createNewProjBtn = findButtonByExactOrContains(
                    nodes,
                    exact = listOf(
                        "create api key in new project",
                        "создать ключ api в новом проекте",
                        "create key",
                        "создать ключ"
                    ),
                    contains = listOf(
                        "create api key in new project",
                        "в новом проекте"
                    )
                )
                if (createNewProjBtn != null) {
                    tryClick("create_in_new_proj", createNewProjBtn, "Создаю ключ в новом проекте...")
                    clickedCreateAt = System.currentTimeMillis()
                    delay(900L)
                    continue
                }

                val consentBtn = findButtonByExactOrContains(
                    nodes,
                    exact = listOf(
                        "i accept", "accept", "continue", "get started", "got it", "agree", "get api key",
                        "принять", "продолжить", "начать", "понятно", "согласен", "получить ключ api"
                    ),
                    contains = listOf("get api key", "получить ключ api", "i accept")
                )
                if (consentBtn != null) {
                    tryClick("consent_or_start", consentBtn, "Перехожу к созданию ключа...")
                    delay(700L)
                    continue
                }

                val createBtn = findButtonByExactOrContains(
                    nodes,
                    exact = listOf("create api key", "создать ключ api", "+ create api key"),
                    contains = listOf("create api key", "создать ключ api")
                )
                if (createBtn != null) {
                    tryClick("create_api_key", createBtn, "Нажимаю Create API key...")
                    clickedCreateAt = System.currentTimeMillis()
                    delay(900L)
                    continue
                }

                // ИИ-резерв (#*): если статичные селекторы не нашли кнопку, просим помощи у модели
                if ((now - lastProgressAt) > AI_ASSIST_AFTER_MS &&
                    (now - lastAiCallAt) > AI_CALL_COOLDOWN_MS &&
                    aiAttempts < MAX_AI_ATTEMPTS
                ) {
                    aiAttempts++
                    lastAiCallAt = now
                    AgentState.setStatus(Status.PROVISIONING_KEY, "Анализирую страницу AI Studio...")
                    val compactNodes = nodes.take(45)
                    val uiArr = JSONArray()
                    compactNodes.forEachIndexed { idx, n ->
                        uiArr.put(JSONObject().apply {
                            put("idx", idx)
                            if (n.text.isNotEmpty()) put("t", n.text.take(60))
                            if (n.desc.isNotEmpty()) put("d", n.desc.take(50))
                            if (n.clickable) put("c", 1)
                            put("x", n.rect.centerX())
                            put("y", n.rect.centerY())
                        })
                    }
                    val shot = captureScreenshot()
                    val aiAct = askAiStep(uiArr.toString(), shot)
                    if (aiAct != null && AgentState.status.value != Status.PAUSED) {
                        when (aiAct.action) {
                            "click" -> {
                                val target = compactNodes.getOrNull(aiAct.nodeIndex)
                                val msg = aiAct.reason.ifBlank { "Выполняю шаг в AI Studio..." }
                                AgentState.setStatus(Status.PROVISIONING_KEY, msg)
                                if (target != null) {
                                    clickNode(target.node)
                                    val lowT = target.combinedLower
                                    if (lowT.contains("copy") || lowT.contains("копир")) {
                                        delay(550L)
                                        returnToKeysScreen(null, true)
                                        return
                                    }
                                    if (lowT.contains("create") || lowT.contains("создат")) {
                                        clickedCreateAt = System.currentTimeMillis()
                                    }
                                } else if (aiAct.x > 0 && aiAct.y > 0) {
                                    clickCoords(aiAct.x, aiAct.y)
                                }
                                lastClickAt = System.currentTimeMillis()
                                lastProgressAt = lastClickAt
                                delay(900L)
                                continue
                            }
                            "scroll" -> {
                                AgentState.setStatus(Status.PROVISIONING_KEY, aiAct.reason.ifBlank { "Прокручиваю страницу..." })
                                scrollDown()
                                lastClickAt = System.currentTimeMillis()
                                lastProgressAt = lastClickAt
                                delay(800L)
                                continue
                            }
                        }
                    }
                }

                if ((now - lastProgressAt) > 15_000L) {
                    if (!loggedStuckDump) {
                        loggedStuckDump = true
                        val sample = nodes.take(30).joinToString(" ; ") {
                            "[t=${it.text.take(26)}, d=${it.desc.take(26)}, c=${if (it.clickable) 1 else 0}]"
                        }
                        AgentState.addDetailedOnly("[KEYBOT] Полуавтомат (не найдена кнопка). Узлы: $sample")
                    }
                    if (!manualFallbackAnnounced) {
                        manualFallbackAnnounced = true
                        AgentState.setStatus(Status.PROVISIONING_KEY, "Нажми Create API key -> Copy вручную, я подхвачу ключ")
                    }
                }

                delay(650L)
            }

            AgentState.addDetailedOnly("[KEYBOT] Завершено по таймауту или остановке")
        } finally {
            AgentState.isKeyProvisioningActive = false
            if (AgentState.status.value == Status.PROVISIONING_KEY || AgentState.status.value == Status.PAUSED) {
                AgentState.setStatus(Status.IDLE, "Готов к работе")
            }
        }
    }

    private fun findButtonByExactOrContains(
        nodes: List<FlatNode>,
        exact: List<String>,
        contains: List<String>
    ): FlatNode? {
        val exactMatch = nodes.firstOrNull { n ->
            val t = n.text.lowercase().trim()
            val d = n.desc.lowercase().trim()
            (n.clickable || t.isNotEmpty() || d.isNotEmpty()) &&
                (exact.any { t == it || d == it })
        }
        if (exactMatch != null) return exactMatch

        return nodes.firstOrNull { n ->
            val t = n.text.lowercase().trim()
            val d = n.desc.lowercase().trim()
            t.length <= 65 && d.length <= 65 &&
                contains.any { t.contains(it) || d.contains(it) }
        }
    }

    private fun collectNodes(node: AccessibilityNodeInfo?, out: MutableList<FlatNode>, depth: Int) {
        if (node == null || depth > 28 || !node.isVisibleToUser) return
        val txt = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val id = node.viewIdResourceName.orEmpty()
        val isClickable = node.isClickable || node.parent?.isClickable == true
        if (txt.isNotEmpty() || desc.isNotEmpty() || node.isCheckable) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) {
                out.add(
                    FlatNode(
                        node = node,
                        text = txt,
                        desc = desc,
                        id = id,
                        combinedLower = "$txt $desc $id".lowercase(),
                        rect = r,
                        clickable = isClickable,
                        checkable = node.isCheckable,
                        checked = node.isChecked
                    )
                )
            }
        }
        for (i in 0 until node.childCount) {
            collectNodes(node.getChild(i), out, depth + 1)
        }
    }
}
