package com.boogie.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class ChatTier(val id: String) {
    FAST("fast"),
    BALANCED("balanced"),
    SMART("smart")
}

data class RouterCandidate(
    val provider: AiProvider,
    val model: String,
    val label: String,
    val customEndpoint: CustomEndpoint? = null,
    val estTtftMs: Long = 0L,
    val fromStats: Boolean = false
)

data class ChatRoutePlan(
    val tier: ChatTier = ChatTier.BALANCED,
    val thinkLevel: Int = 0, // 0=off, 1=light(512), 2=deep(2048)
    val needSearch: Boolean = false,
    val searchQuery: String = "",
    val source: String = "heuristic",
    val routerMs: Long = 0L
)

object FastChatRouter {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val routerNoThinkingModels = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val THINK_BLOCK_REGEX = Regex("""<think>[\s\S]*?</think>""", RegexOption.IGNORE_CASE)

    private val routerClient: OkHttpClient = GeminiKeyValidator.sharedHttpClient.newBuilder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2600, TimeUnit.MILLISECONDS)
        .writeTimeout(1800, TimeUnit.MILLISECONDS)
        .callTimeout(3200, TimeUnit.MILLISECONDS)
        .build()

    private val ROUTER_SYS_PROMPT = """
Ты сверхбыстрый роутер запросов. Верни ТОЛЬКО валидный JSON без markdown и пояснений:
{"t":"f|b|s","k":0|1|2,"w":0|1,"q":""}
t: f=простой вопрос/болтовня/перевод/короткий ответ; b=средний вопрос/объяснение/письмо; s=сложный код/алгоритмы/математика/физика/глубокий анализ.
k: 0=без размышлений; 1=краткое обдумывание; 2=глубокие пошаговые размышления.
w: 1 если нужны актуальные факты из интернета (новости, погода, курсы, цены, версии 2025-2026+, расписание, свежие релизы), иначе 0.
q: короткий точный поисковый запрос если w=1, иначе "".
    """.trimIndent()

    private val TRIVIAL_CHAT_REGEX = Regex(
        """^(?:привет|хай|здаров\w*|ку|добр\w+\s+(?:утр\w*|ден\w*|вечер\w*)|спасиб\w*|спс|ок|окей|понял\w*|ясно|круто|класс|норм|хорошо|да|нет|ага|угу|лол|кек|хаха\w*|как\s+дела|что\s+делаешь|ты\s+тут|hi|hello|hey|ok|thanks|thx)[\s!?.),]*$""",
        RegexOption.IGNORE_CASE
    )
    private val COMPLEX_HINT_REGEX = Regex(
        """(докажи|выведи\s+формул|интеграл|производн|дифференциал|предел|вероятност|байес|комбинатор|егэ|олимпиад|уравнени|неравенств|задач\w+\s+по\s+(?:матем|физик|информ|химии)|напиши\s+(?:код|скрипт|программ|класс|функци|алгоритм|бот|парсер|плагин)|отлад|исправь\s+(?:ошибк|баг|код)|рефактор|архитектур|оптимизир|аудит|разбери\s+подробн|пошагов|сравни\s+подробн|```|\b(?:kotlin|python|java|javascript|typescript|c\+\+|rust|sql|regex|gradle|docker|linux)\b)""",
        RegexOption.IGNORE_CASE
    )
    private val WEB_HINT_REGEX = Regex(
        """(поищи|загугл|прогугл|найди\s+в\s+(?:сети|инет|интернет)|проверь\s+(?:в\s+(?:сети|интернет\w*|инет\w*)|актуальн|курс|цен|погод|новост|лимит|тариф|инф|сайт|ссылк|расписан|наличи|верси|статус|дату)|чекн\w*\s+(?:в\s+(?:сети|интернет\w*|инет\w*)|актуальн|курс|цен|погод|новост|лимит|тариф|инф|сайт|ссылк|расписан|наличи|верси|статус|дату)|в\s+инет|в\s+интернет|в\s+сети|погод|новост|курс\s+(?:доллар|евро|валют|биткоин|рубл|ton|btc|eth)|(?<![А-Яа-яЁёA-Za-z0-9_])цен[аеуы](?![А-Яа-яЁёA-Za-z0-9_])|(?<![А-Яа-яЁёA-Za-z0-9_])стои[тм](?![А-Яа-яЁёA-Za-z0-9_])|тариф|подписк|free\s*tier|выш(?:ел|ла|ли)|202[6-9]|сегодня|вчера|завтра|(?<![А-Яа-яЁёA-Za-z0-9_])матч|расписан|сейчас\s+доступн)""",
        RegexOption.IGNORE_CASE
    )
    private val FILE_OR_IMG_REGEX = Regex(
        """(нарисуй|сгенерируй\s+(?:картин|изображ|фото|арт|баннер)|создай\s+файл|отредактируй\s+(?:фото|картин|файл)|\[\[)""",
        RegexOption.IGNORE_CASE
    )

    fun cancelActiveRouterRequests() {
        try {
            routerClient.dispatcher.cancelAll()
        } catch (_: Exception) {}
    }

    private fun isSlowOrUnsuitableForRouter(model: String): Boolean {
        val low = model.lowercase(Locale.ROOT)
        if (ModelScanner.isNonChatModel(low)) return true
        return low.contains("reasoner") ||
            low.contains("reasoning") ||
            low.contains("thinking") ||
            low.contains("orpheus") ||
            low.contains("-r1") ||
            low.startsWith("o1") ||
            low.startsWith("o3") ||
            low.startsWith("o4") ||
            low.contains("opus") ||
            low.contains("ultra") ||
            (low.contains("pro") && !low.contains("flash"))
    }

    private fun isLikelyReasoningOpenAiModel(model: String): Boolean {
        val low = model.lowercase(Locale.ROOT)
        return low.contains("gpt-oss") ||
            low.contains("qwen3") ||
            low.contains("qwen-3") ||
            low.contains("reason") ||
            low.contains("thinking") ||
            low.contains("-r1") ||
            low.startsWith("o1") ||
            low.startsWith("o3") ||
            low.startsWith("o4") ||
            low.contains("gpt-5") ||
            low.contains("gpt-6")
    }

    private fun isModelCoolingOrBlocked(
        provider: AiProvider,
        model: String,
        baseUrl: String,
        keys: List<String>,
        nowMs: Long
    ): Boolean {
        if (keys.isEmpty()) return true
        val scope = if (provider == AiProvider.GEMINI) "gemini" else MultiProviderAdapter.providerScopeKey(provider, baseUrl)
        val cKey = "$scope|$model"
        if ((GeminiApiClient.modelBlockedUntilMs[cKey] ?: 0L) > nowMs) return true
        if (ModelAvailabilityTester.isFreshlyUnavailable(scope, model, nowMs)) return true
        val ovKey = if (provider == AiProvider.GEMINI) model else cKey
        if ((GeminiApiClient.overloadedUntilMs[ovKey] ?: 0L) > nowMs) return true
        if (provider != AiProvider.GEMINI && keys.all { (GeminiApiClient.providerBlockedUntilMs["$scope|$it"] ?: 0L) > nowMs }) {
            return true
        }
        val allRateLimited = keys.all { k ->
            val ks = if (provider == AiProvider.GEMINI) "$model|$k" else "$cKey|$k"
            (GeminiApiClient.keyRateLimitedUntilMs[ks] ?: 0L) > nowMs
        }
        return allRateLimited
    }

    fun resolveManualRouterCandidate(prefs: PrefsManager): RouterCandidate? {
        val mProviderId = prefs.routerProviderId.trim()
        val mModel = prefs.routerModel.trim()
        if (mProviderId.isEmpty() || mModel.isEmpty()) return null
        val prov = AiProvider.fromId(mProviderId)
        val nowMs = System.currentTimeMillis()
        if (prov == AiProvider.CUSTOM) {
            val epId = prefs.routerCustomEndpointId.trim()
            val ep = prefs.getCustomEndpoints().firstOrNull { it.id == epId } ?: prefs.getActiveCustomEndpoint() ?: return null
            if (!ep.isReady()) return null
            if (isModelCoolingOrBlocked(AiProvider.CUSTOM, mModel, ep.normalizedBaseUrl(), listOf(ep.apiKey.trim()), nowMs)) return null
            return RouterCandidate(
                provider = AiProvider.CUSTOM,
                model = mModel,
                label = ep.name,
                customEndpoint = ep,
                fromStats = false
            )
        }
        val keys = prefs.getProviderKeysList(prov)
        if (keys.isEmpty()) return null
        val baseUrl = prov.effectiveBaseUrl(prefs)
        if (isModelCoolingOrBlocked(prov, mModel, baseUrl, keys, nowMs)) return null
        return RouterCandidate(
            provider = prov,
            model = mModel,
            label = prov.shortName,
            fromStats = false
        )
    }

    fun resolveEffectiveTopRouter(prefs: PrefsManager): RouterCandidate? {
        if (!prefs.smartRouterEnabled) return null
        return if (prefs.routerSelectionMode == "manual") {
            resolveManualRouterCandidate(prefs)
        } else {
            resolveRouterCandidates(prefs).firstOrNull()
        }
    }

    fun resolveRouterCandidates(prefs: PrefsManager): List<RouterCandidate> {
        val eligibleProviders = prefs.getProviderCandidateOrder()
        if (eligibleProviders.isEmpty()) return emptyList()
        val eligibleSet = eligibleProviders.toSet()
        val nowMs = System.currentTimeMillis()
        val customEps = if (AiProvider.CUSTOM in eligibleSet) {
            prefs.getCustomEndpointsForRouting(isPrimaryProvider = prefs.activeProvider == AiProvider.CUSTOM)
        } else {
            emptyList()
        }
        val customById = customEps.associateBy { it.id }

        val out = mutableListOf<RouterCandidate>()
        val seen = HashSet<String>()

        fun addCandidate(cand: RouterCandidate) {
            val sig = "${cand.provider.id}|${cand.customEndpoint?.id.orEmpty()}|${cand.model.lowercase(Locale.ROOT)}"
            if (seen.add(sig)) out.add(cand)
        }

        val scannedByProv = eligibleProviders.filter { it != AiProvider.CUSTOM }.associateWith { prov ->
            prefs.getScannedModelsList(prov).map { it.lowercase(Locale.ROOT) }.toSet()
        }
        val scannedByEp = customEps.associate { ep ->
            ep.id to ep.scannedModels.map { it.lowercase(Locale.ROOT) }.toSet()
        }

        // 1. Сначала берём самые быстрые проверенные модели из реальной статистики (EWMA TTFT)
        val statModels = ProviderStatsStore.getModelSnapshot()
            .filter { m ->
                m.successCount >= 1 &&
                    m.ewmaTtftMs in 1L..2800L &&
                    m.successRatePct >= 65 &&
                    !isSlowOrUnsuitableForRouter(m.model)
            }
            .sortedBy { m ->
                val reliabilityPenalty = ((100 - m.successRatePct) * 18L)
                m.ewmaTtftMs + reliabilityPenalty
            }

        for (m in statModels) {
            val prov = AiProvider.fromId(m.providerId)
            if (prov !in eligibleSet) continue
            if (prov == AiProvider.CUSTOM) {
                val ep = customById[m.customEndpointId] ?: continue
                if (!ep.isReady()) continue
                val epAllowed = scannedByEp[ep.id].orEmpty()
                if (epAllowed.isNotEmpty() && m.model.lowercase(Locale.ROOT) !in epAllowed) continue
                if (isModelCoolingOrBlocked(prov, m.model, ep.normalizedBaseUrl(), listOf(ep.apiKey.trim()), nowMs)) continue
                addCandidate(
                    RouterCandidate(
                        provider = prov,
                        model = m.model,
                        label = ep.name,
                        customEndpoint = ep,
                        estTtftMs = m.ewmaTtftMs,
                        fromStats = true
                    )
                )
            } else {
                val keys = prefs.getProviderKeysList(prov)
                val baseUrl = prov.effectiveBaseUrl(prefs)
                val provAllowed = scannedByProv[prov].orEmpty()
                if (provAllowed.isNotEmpty() && m.model.lowercase(Locale.ROOT) !in provAllowed) continue
                if (isModelCoolingOrBlocked(prov, m.model, baseUrl, keys, nowMs)) continue
                addCandidate(
                    RouterCandidate(
                        provider = prov,
                        model = m.model,
                        label = prov.shortName,
                        estTtftMs = m.ewmaTtftMs,
                        fromStats = true
                    )
                )
            }
            if (out.size >= 4) break
        }

        // 2. Холодный старт / резерв: берём из просканированных (или defaultModels, если провайдер ещё не сканирован)
        val preferredHints = mapOf(
            AiProvider.GROQ to listOf("llama-3.1-8b-instant", "allam-2-7b", "openai/gpt-oss-20b", "qwen/qwen3"),
            AiProvider.GEMINI to listOf("gemini-3.5-flash-lite", "gemini-flash-lite-latest", "gemini-3.5-flash", "gemini-3.6-flash", "gemini-flash-latest"),
            AiProvider.MISTRAL to listOf("ministral-8b-latest", "mistral-small-latest"),
            AiProvider.OPENAI to listOf("gpt-4.1-mini", "gpt-4o-mini"),
            AiProvider.DEEPSEEK to listOf("deepseek-chat"),
            AiProvider.NVIDIA to listOf("nvidia/nemotron-3.5-lightning-30b-a3b"),
            AiProvider.CLAUDE to listOf("claude-3-5-haiku-latest"),
            AiProvider.OPENROUTER to listOf("openrouter/free", "openrouter/auto")
        )
        for (prov in eligibleProviders) {
            if (prov == AiProvider.CUSTOM) continue
            val keys = prefs.getProviderKeysList(prov)
            val baseUrl = prov.effectiveBaseUrl(prefs)
            val scanned = prefs.getScannedModelsList(prov)
                .filter { !isSlowOrUnsuitableForRouter(it) }
                .distinct()
            val available = scanned.ifEmpty {
                prov.defaultModels.filter { !isSlowOrUnsuitableForRouter(it) }.distinct()
            }
            if (available.isEmpty()) continue
            val hints = preferredHints[prov].orEmpty()
            val fastAvail = available.filter { isFastModelName(it) && !isLikelyReasoningOpenAiModel(it) }
            val hintedAvail = hints.flatMap { h -> available.filter { it.equals(h, true) || it.contains(h, true) } }.distinct()
            val nonReasonAvail = available.filter { !isLikelyReasoningOpenAiModel(it) }
            val pool = (hintedAvail + fastAvail + nonReasonAvail + available).distinct()
            val picked = pool.firstOrNull { !isModelCoolingOrBlocked(prov, it, baseUrl, keys, nowMs) } ?: continue
            addCandidate(
                RouterCandidate(
                    provider = prov,
                    model = picked,
                    label = prov.shortName,
                    fromStats = false
                )
            )
        }
        for (ep in customEps) {
            val epScanned = ep.scannedModels.filter { !isSlowOrUnsuitableForRouter(it) }.distinct()
            val epAvail = epScanned.ifEmpty {
                listOf(ep.defaultModel).filter { it.isNotBlank() && !isSlowOrUnsuitableForRouter(it) }
            }
            if (epAvail.isEmpty()) continue
            val fastModel = (epAvail.filter { isFastModelName(it) && !isLikelyReasoningOpenAiModel(it) } + epAvail)
                .firstOrNull { !isModelCoolingOrBlocked(AiProvider.CUSTOM, it, ep.normalizedBaseUrl(), listOf(ep.apiKey.trim()), nowMs) }
                ?: continue
            addCandidate(
                RouterCandidate(
                    provider = AiProvider.CUSTOM,
                    model = fastModel,
                    label = ep.name,
                    customEndpoint = ep,
                    fromStats = false
                )
            )
        }
        return out
    }

    fun describeCurrentRouter(prefs: PrefsManager): String {
        if (prefs.routerSelectionMode == "manual") {
            val manual = resolveManualRouterCandidate(prefs)
            if (manual != null) {
                return "Вручную: ${manual.label} / ${manual.model}"
            }
            val rawM = prefs.routerModel.trim()
            if (rawM.isNotEmpty()) {
                val pLabel = if (prefs.routerProviderId == AiProvider.CUSTOM.id) {
                    prefs.getCustomEndpoints().firstOrNull { it.id == prefs.routerCustomEndpointId }?.name ?: "Свой API"
                } else {
                    AiProvider.fromId(prefs.routerProviderId).shortName
                }
                return "Вручную: $pLabel / $rawM (недоступно)"
            }
            return "Вручную: модель не выбрана"
        }
        val top = resolveRouterCandidates(prefs).firstOrNull()
            ?: return "Нет доступных ключей для роутера"
        return if (top.fromStats && top.estTtftMs > 0L) {
            "Авто: ${top.label} / ${top.model} (~${ProviderStatsStore.formatLatency(top.estTtftMs)})"
        } else {
            "Авто: ${top.label} / ${top.model}"
        }
    }

    fun isFastModelName(model: String): Boolean {
        val low = model.lowercase(Locale.ROOT)
        return low.contains("lite") ||
            low.contains("instant") ||
            low.contains("mini") ||
            low.contains("nano") ||
            low.contains("haiku") ||
            low.contains("7b") ||
            low.contains("8b") ||
            low.contains("20b") ||
            low.contains("lightning") ||
            low.contains("ministral")
    }

    fun isSmartModelName(model: String): Boolean {
        val low = model.lowercase(Locale.ROOT)
        return !isFastModelName(low) && (
            low.contains("pro") ||
                low.contains("ultra") ||
                low.contains("hydrogen") ||
                low.contains("opus") ||
                low.contains("sonnet") ||
                low.contains("large") ||
                low.contains("reasoner") ||
                low.contains("120b") ||
                low.contains("70b") ||
                low.contains("gpt-4.1") ||
                low.contains("gpt-5") ||
                low.contains("gpt-6")
            )
    }

    private fun heuristicPlan(
        cleanPrompt: String,
        attachments: List<ChatAttachment>,
        source: String = "local_heuristic"
    ): ChatRoutePlan {
        val hasWeb = WEB_HINT_REGEX.containsMatchIn(cleanPrompt) &&
            !NiobiSelfKnowledge.isSelfRelated(cleanPrompt, emptyList())
        if (attachments.isNotEmpty()) {
            return ChatRoutePlan(
                tier = ChatTier.SMART,
                thinkLevel = 1,
                needSearch = hasWeb,
                searchQuery = if (hasWeb) cleanPrompt.take(160) else "",
                source = source
            )
        }
        val isComplex = cleanPrompt.length > 260 || COMPLEX_HINT_REGEX.containsMatchIn(cleanPrompt)
        if (isComplex) {
            return ChatRoutePlan(
                tier = ChatTier.SMART,
                thinkLevel = 2,
                needSearch = hasWeb,
                searchQuery = if (hasWeb) cleanPrompt.take(160) else "",
                source = source
            )
        }
        if (hasWeb) {
            return ChatRoutePlan(
                tier = ChatTier.BALANCED,
                thinkLevel = 0,
                needSearch = true,
                searchQuery = cleanPrompt.take(160),
                source = source
            )
        }
        val isShortSimple = cleanPrompt.length <= 75 && !cleanPrompt.contains('\n')
        return ChatRoutePlan(
            tier = if (isShortSimple) ChatTier.FAST else ChatTier.BALANCED,
            thinkLevel = 0,
            needSearch = false,
            searchQuery = "",
            source = source
        )
    }

    suspend fun route(
        prefs: PrefsManager,
        recentHistory: List<ChatMessage>,
        userPrompt: String,
        attachments: List<ChatAttachment>,
        log: (String) -> Unit
    ): ChatRoutePlan = withContext(Dispatchers.IO) {
        val cleanQ = userPrompt.substringAfter("Запрос пользователя:", userPrompt).trim().ifEmpty { userPrompt.trim() }

        // 0-ms локальные отсечки: вложения, приветствия, короткая болтовня, вопросы о Niobi, strict mode
        if (attachments.isNotEmpty()) {
            val plan = heuristicPlan(cleanQ, attachments, source = "local_media_0ms")
            log("[ROUTER] 0ms (медиа) -> tier=${plan.tier.id}, think=${plan.thinkLevel}, search=${plan.needSearch}")
            return@withContext plan
        }
        if (TRIVIAL_CHAT_REGEX.matches(cleanQ)) {
            val plan = ChatRoutePlan(tier = ChatTier.FAST, thinkLevel = 0, needSearch = false, source = "local_fast_0ms")
            log("[ROUTER] 0ms (простой чат) -> tier=fast, think=0, search=false")
            return@withContext plan
        }
        if (NiobiSelfKnowledge.isSelfRelated(cleanQ, emptyList()) && !WEB_HINT_REGEX.containsMatchIn(cleanQ)) {
            val plan = ChatRoutePlan(tier = ChatTier.FAST, thinkLevel = 0, needSearch = false, source = "local_self_0ms")
            log("[ROUTER] 0ms (о Niobi) -> tier=fast, think=0, search=false")
            return@withContext plan
        }
        if (cleanQ.length <= 34 &&
            !cleanQ.any { it.isDigit() } &&
            !WEB_HINT_REGEX.containsMatchIn(cleanQ) &&
            !COMPLEX_HINT_REGEX.containsMatchIn(cleanQ) &&
            !FILE_OR_IMG_REGEX.containsMatchIn(cleanQ) &&
            recentHistory.isEmpty()
        ) {
            val plan = ChatRoutePlan(tier = ChatTier.FAST, thinkLevel = 0, needSearch = false, source = "local_short_0ms")
            log("[ROUTER] 0ms (короткий запрос) -> tier=fast, think=0, search=false")
            return@withContext plan
        }

        if (!prefs.smartRouterEnabled || prefs.isDevStrictModelActive) {
            val plan = heuristicPlan(cleanQ, attachments, source = if (prefs.isDevStrictModelActive) "strict_heuristic" else "local_heuristic")
            log("[ROUTER] локально -> tier=${plan.tier.id}, think=${plan.thinkLevel}, search=${plan.needSearch}")
            return@withContext plan
        }

        val isManualRouter = prefs.routerSelectionMode == "manual"
        val candidates = if (isManualRouter) {
            val mc = resolveManualRouterCandidate(prefs)
            if (mc == null) {
                val fb = heuristicPlan(cleanQ, attachments, source = "manual_router_unavailable")
                log("[ROUTER] ручной роутер недоступен/не выбран -> локальная эвристика (tier=${fb.tier.id}, think=${fb.thinkLevel}, search=${fb.needSearch})")
                return@withContext fb
            }
            listOf(mc)
        } else {
            resolveRouterCandidates(prefs)
        }
        if (candidates.isEmpty()) {
            return@withContext heuristicPlan(cleanQ, attachments, source = "local_no_candidates")
        }

        val userMsg = buildString {
            val prevUser = recentHistory.lastOrNull { it.role == "user" }?.body?.trim()?.take(110).orEmpty()
            val prevBot = recentHistory.lastOrNull { it.role != "user" }?.body?.trim()?.take(110).orEmpty()
            if (cleanQ.length < 75 && (prevUser.isNotEmpty() || prevBot.isNotEmpty())) {
                appendLine("Контекст: U=${prevUser.replace("\n", " ")} | A=${prevBot.replace("\n", " ")}")
            }
            append("Запрос: ")
            append(cleanQ.take(360))
        }

        val tried = if (isManualRouter) candidates else candidates.take(2)
        val failNotes = mutableListOf<String>()
        for (cand in tried) {
            if (!isActive) throw CancellationException("Router canceled")
            val startedMs = System.currentTimeMillis()
            val (raw, failReason) = callRouterCandidate(prefs, cand, userMsg)
            val durMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
            if (raw != null) {
                val parsed = parseRouterJson(raw, cleanQ, "${cand.label}/${cand.model}", durMs)
                if (parsed != null) {
                    ProviderStatsStore.recordSuccess(
                        providerName = cand.label,
                        model = cand.model,
                        latencyMs = durMs,
                        ttftMs = durMs,
                        outputChars = raw.length,
                        providerId = cand.provider.id,
                        customEndpointId = cand.customEndpoint?.id.orEmpty(),
                        isRouterCall = true
                    )
                    val srcTag = when {
                        isManualRouter -> "manual"
                        cand.fromStats -> "stats"
                        else -> "fast"
                    }
                    log("[ROUTER] ${cand.label}/${cand.model} ($srcTag, ${durMs}ms) -> tier=${parsed.tier.id}, think=${parsed.thinkLevel}, search=${parsed.needSearch}${if (parsed.searchQuery.isNotEmpty()) " (${parsed.searchQuery.take(50)})" else ""}")
                    return@withContext parsed
                } else {
                    failNotes.add("${cand.label}/${cand.model}:bad_json(${raw.take(40).replace("\n", " ")})")
                }
            } else {
                failNotes.add("${cand.label}/${cand.model}:${failReason.ifBlank { "err" }}(${durMs}ms)")
            }
            if (durMs >= 2600L) break
        }

        val fb = heuristicPlan(cleanQ, attachments, source = "fallback_heuristic")
        val why = if (failNotes.isNotEmpty()) " [${failNotes.joinToString("; ")}]" else ""
        log("[ROUTER] фолбэк-эвристика$why -> tier=${fb.tier.id}, think=${fb.thinkLevel}, search=${fb.needSearch}")
        return@withContext fb
    }

    private suspend fun callRouterCandidate(
        prefs: PrefsManager,
        cand: RouterCandidate,
        userMessage: String
    ): Pair<String?, String> {
        val apiKey = if (cand.customEndpoint != null) {
            cand.customEndpoint.apiKey.trim()
        } else {
            prefs.getNextProviderApiKey(cand.provider)?.trim().orEmpty()
        }
        if (apiKey.isEmpty()) return null to "no_key"

        val baseUrl = cand.customEndpoint?.normalizedBaseUrl() ?: cand.provider.effectiveBaseUrl(prefs)
        val provScope = if (cand.provider == AiProvider.GEMINI) "gemini" else MultiProviderAdapter.providerScopeKey(cand.provider, baseUrl)
        val modelSlot = "$provScope|${cand.model}"

        var retriedNoThinking = false
        while (true) {
            val useGeminiThinkingOff = cand.provider.protocol == ApiProtocol.GEMINI &&
                !cand.model.contains("2.0", ignoreCase = true) &&
                cand.model !in routerNoThinkingModels

            val req = when (cand.provider.protocol) {
                ApiProtocol.GEMINI -> {
                    val url = GeminiKeyValidator.buildGenerateUrl(cand.model, apiKey, stream = false)
                    val genCfg = JSONObject().apply {
                        put("temperature", 0.0)
                        put("maxOutputTokens", 96)
                        put("responseMimeType", "application/json")
                        if (useGeminiThinkingOff) {
                            put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                        }
                    }
                    val body = JSONObject().apply {
                        put("systemInstruction", JSONObject().apply {
                            put("parts", JSONArray().put(JSONObject().put("text", ROUTER_SYS_PROMPT)))
                        })
                        put("contents", JSONArray().put(JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().put(JSONObject().put("text", userMessage)))
                        }))
                        put("generationConfig", genCfg)
                    }.toString()
                    Request.Builder().url(url).post(body.toRequestBody(jsonMedia)).build()
                }
                ApiProtocol.OPENAI -> {
                    if (baseUrl.isEmpty()) return null to "no_url"
                    val isReasonModel = isLikelyReasoningOpenAiModel(cand.model)
                    val body = JSONObject().apply {
                        put("model", cand.model)
                        put("stream", false)
                        if (!isReasonModel) {
                            put("temperature", 0.0)
                            put("max_tokens", 96)
                        } else {
                            // Reasoning-моделям (gpt-oss / qwen3) нужен запас токенов, иначе content будет пустым
                            put("max_tokens", 320)
                            if (cand.model.contains("gpt-oss", ignoreCase = true)) {
                                put("reasoning_effort", "low")
                            }
                        }
                        put("messages", JSONArray().apply {
                            put(JSONObject().put("role", "system").put("content", ROUTER_SYS_PROMPT))
                            put(JSONObject().put("role", "user").put("content", userMessage))
                        })
                    }.toString()
                    Request.Builder()
                        .url("$baseUrl/chat/completions")
                        .header("Authorization", "Bearer $apiKey")
                        .apply {
                            if (cand.provider == AiProvider.OPENROUTER) {
                                header("HTTP-Referer", "https://github.com/bgbxxx/niobi")
                                header("X-Title", "Niobi")
                            }
                        }
                        .post(body.toRequestBody(jsonMedia))
                        .build()
                }
                ApiProtocol.ANTHROPIC -> {
                    val body = JSONObject().apply {
                        put("model", cand.model)
                        put("max_tokens", 96)
                        put("temperature", 0.0)
                        put("system", ROUTER_SYS_PROMPT)
                        put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", userMessage)))
                    }.toString()
                    Request.Builder()
                        .url("$baseUrl/messages")
                        .header("x-api-key", apiKey)
                        .header("anthropic-version", "2023-06-01")
                        .post(body.toRequestBody(jsonMedia))
                        .build()
                }
            }

            val call = routerClient.newCall(req)
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            try {
                call.execute().use { resp ->
                    val code = resp.code
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful || bodyStr.isBlank()) {
                        if (code == 400 && useGeminiThinkingOff && !retriedNoThinking && bodyStr.contains("thinking", ignoreCase = true)) {
                            routerNoThinkingModels.add(cand.model)
                            retriedNoThinking = true
                            return@use
                        }
                        val low = bodyStr.lowercase(Locale.ROOT)
                        if (code == 404 || (code == 429 && low.contains("limit: 0"))) {
                            val blockMs = if (code == 404) GeminiApiClient.NOT_FOUND_COOLDOWN_MS else GeminiApiClient.ZERO_LIMIT_COOLDOWN_MS
                            GeminiApiClient.markModelBlocked(modelSlot, blockMs)
                        } else if (code == 503 || code == 500 || code == 502 || code == 504) {
                            val ovKey = if (cand.provider == AiProvider.GEMINI) cand.model else modelSlot
                            GeminiApiClient.overloadedUntilMs[ovKey] = System.currentTimeMillis() + 120_000L
                        } else if (code == 429) {
                            val ks = if (cand.provider == AiProvider.GEMINI) "${cand.model}|$apiKey" else "$modelSlot|$apiKey"
                            GeminiApiClient.keyRateLimitedUntilMs[ks] = System.currentTimeMillis() + GeminiApiClient.KEY_429_COOLDOWN_MS
                        }
                        ProviderStatsStore.recordError(
                            providerName = cand.label,
                            errorSnippet = "Router HTTP $code",
                            model = cand.model,
                            providerId = cand.provider.id,
                            customEndpointId = cand.customEndpoint?.id.orEmpty(),
                            isRouterCall = true
                        )
                        return null to "HTTP_$code"
                    }
                    val txt = extractPlainText(cand.provider.protocol, bodyStr)
                    return if (txt != null) txt to "" else null to "empty_content"
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (!currentCoroutineContext().isActive) throw CancellationException("Router canceled")
                ProviderStatsStore.recordError(
                    providerName = cand.label,
                    errorSnippet = "Router ${e.javaClass.simpleName}",
                    model = cand.model,
                    providerId = cand.provider.id,
                    customEndpointId = cand.customEndpoint?.id.orEmpty(),
                    isRouterCall = true
                )
                return null to e.javaClass.simpleName
            } finally {
                cancelHandle?.dispose()
            }
            if (!retriedNoThinking) break
        }
        return null to "retry_abort"
    }

    private fun extractPlainText(protocol: ApiProtocol, rawBody: String): String? {
        return try {
            val root = JSONObject(rawBody)
            when (protocol) {
                ApiProtocol.GEMINI -> {
                    val parts = root.optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts") ?: return null
                    val sb = StringBuilder()
                    for (i in 0 until parts.length()) {
                        val p = parts.optJSONObject(i) ?: continue
                        if (!p.optBoolean("thought", false)) {
                            sb.append(p.optString("text", ""))
                        }
                    }
                    sb.toString().trim().takeIf { it.isNotEmpty() }
                }
                ApiProtocol.OPENAI -> {
                    val msg = root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message") ?: return null
                    val content = if (msg.isNull("content")) "" else msg.optString("content", "")
                    content.trim().takeIf { it.isNotEmpty() }
                }
                ApiProtocol.ANTHROPIC -> {
                    val content = root.optJSONArray("content") ?: return null
                    val sb = StringBuilder()
                    for (i in 0 until content.length()) {
                        val item = content.optJSONObject(i) ?: continue
                        if (item.optString("type") == "text") sb.append(item.optString("text", ""))
                    }
                    sb.toString().trim().takeIf { it.isNotEmpty() }
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseRouterJson(raw: String, fallbackQuery: String, source: String, routerMs: Long): ChatRoutePlan? {
        return try {
            val cleaned = THINK_BLOCK_REGEX.replace(raw, "")
                .trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val s = cleaned.indexOf('{')
            val e = cleaned.lastIndexOf('}')
            val slice = if (s >= 0 && e > s) cleaned.substring(s, e + 1) else cleaned
            val obj = JSONObject(slice)

            val tRaw = (obj.optString("t", "").ifBlank { obj.optString("tier", "b") }).trim().lowercase(Locale.ROOT)
            val tier = when {
                tRaw.startsWith("f") -> ChatTier.FAST
                tRaw.startsWith("s") -> ChatTier.SMART
                else -> ChatTier.BALANCED
            }
            val kVal = when {
                obj.has("k") -> obj.optInt("k", 0)
                obj.has("think") -> obj.optInt("think", 0)
                else -> 0
            }.coerceIn(0, 2)
            val wVal = when {
                obj.has("w") -> {
                    val any = obj.opt("w")
                    any == true || (any is Number && any.toInt() != 0) || any.toString() == "1"
                }
                obj.has("search") -> {
                    val any = obj.opt("search")
                    any == true || (any is Number && any.toInt() != 0) || any.toString() == "1"
                }
                else -> false
            }
            val qVal = obj.optString("q", "").trim().take(160)
            val finalQuery = if (wVal) qVal.ifEmpty { fallbackQuery.take(160) } else ""
            ChatRoutePlan(
                tier = tier,
                thinkLevel = kVal,
                needSearch = wVal,
                searchQuery = finalQuery,
                source = source,
                routerMs = routerMs
            )
        } catch (_: Exception) {
            null
        }
    }
}
