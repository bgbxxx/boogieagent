package com.boogie.agent

import java.net.URI

enum class ApiProtocol {
    GEMINI,
    OPENAI,
    ANTHROPIC
}

enum class AiProvider(
    val id: String,
    val displayName: String,
    val shortName: String,
    val protocol: ApiProtocol,
    val baseUrl: String,
    val keysPageUrl: String,
    val keyHint: String,
    val defaultModel: String,
    val defaultModels: List<String>,
    val supportsAutoProvision: Boolean,
    val guideSteps: List<String>
) {
    GEMINI(
        id = "gemini",
        displayName = "Google Gemini",
        shortName = "Gemini",
        protocol = ApiProtocol.GEMINI,
        baseUrl = "https://generativelanguage.googleapis.com/v1beta",
        keysPageUrl = "https://aistudio.google.com/app/apikey",
        keyHint = "AIza... или AQ....",
        defaultModel = "gemini-3.8-flash",
        defaultModels = listOf(
            "gemini-flash-latest",
            "gemini-3.8-flash",
            "gemini-3.7-flash",
            "gemini-3.6-flash",
            "gemini-3.5-flash-lite",
            "gemini-flash-lite-latest"
        ),
        supportsAutoProvision = true,
        guideSteps = listOf(
            "1. Включи VPN (если находишься в регионе с ограничением Google AI Studio).",
            "2. Открой aistudio.google.com/app/apikey и войди в Google-аккаунт.",
            "3. Нажми «Create API key», скопируй ключ (AIza...) и вставь сюда.",
            "4. Либо нажми «Автополучение» — Niobi сам создаст ключ в браузере."
        )
    ),
    GROQ(
        id = "groq",
        displayName = "Groq",
        shortName = "Groq",
        protocol = ApiProtocol.OPENAI,
        baseUrl = "https://api.groq.com/openai/v1",
        keysPageUrl = "https://console.groq.com/keys",
        keyHint = "gsk_...",
        defaultModel = "meta-llama/llama-4-scout-17b-16e-instruct",
        defaultModels = listOf(
            "meta-llama/llama-4-scout-17b-16e-instruct",
            "openai/gpt-oss-120b",
            "openai/gpt-oss-20b",
            "qwen/qwen3-32b"
        ),
        supportsAutoProvision = false,
        guideSteps = listOf(
            "1. Открой console.groq.com/keys и войди через Google или GitHub.",
            "2. Нажми «Create API Key», задай любое имя и подтверди.",
            "3. Скопируй ключ формата gsk_... и после добавления нажми «Сканировать» в выборе модели."
        )
    ),
    MISTRAL(
        id = "mistral",
        displayName = "Mistral AI",
        shortName = "Mistral",
        protocol = ApiProtocol.OPENAI,
        baseUrl = "https://api.mistral.ai/v1",
        keysPageUrl = "https://console.mistral.ai/api-keys",
        keyHint = "ключ из console.mistral.ai",
        defaultModel = "mistral-small-latest",
        defaultModels = listOf(
            "mistral-small-latest",
            "mistral-medium-latest",
            "mistral-large-latest",
            "ministral-8b-latest",
            "codestral-latest"
        ),
        supportsAutoProvision = false,
        guideSteps = listOf(
            "1. Открой console.mistral.ai/api-keys и войди в аккаунт (бесплатный план работает без карты).",
            "2. При первом входе может потребоваться подтверждение номера телефона.",
            "3. Нажми «Create new key», скопируй ключ сразу (повторно он не показывается) и вставь сюда."
        )
    ),
    NVIDIA(
        id = "nvidia",
        displayName = "NVIDIA NIM",
        shortName = "NVIDIA",
        protocol = ApiProtocol.OPENAI,
        baseUrl = "https://integrate.api.nvidia.com/v1",
        keysPageUrl = "https://build.nvidia.com/settings/api-keys",
        keyHint = "nvapi-...",
        defaultModel = "nvidia/nemotron-3.5-super-vl-120b-a12b",
        defaultModels = listOf(
            "nvidia/nemotron-3.5-super-vl-120b-a12b",
            "nvidia/nemotron-3.5-lightning-30b-a3b",
            "moonshotai/kimi-k3.1-pro",
            "nvidia/nemotron-3-ultra-550b-a55b"
        ),
        supportsAutoProvision = false,
        guideSteps = listOf(
            "1. Открой build.nvidia.com и войди в аккаунт NVIDIA (бесплатно, карта не нужна).",
            "2. Перейди в настройки API Keys или открой любую модель и нажми «Generate API Key».",
            "3. Скопируй ключ формата nvapi-... и вставь сюда, затем нажми «Сканировать» в выборе модели."
        )
    ),
    OPENROUTER(
        id = "openrouter",
        displayName = "OpenRouter",
        shortName = "OpenRouter",
        protocol = ApiProtocol.OPENAI,
        baseUrl = "https://openrouter.ai/api/v1",
        keysPageUrl = "https://openrouter.ai/settings/keys",
        keyHint = "sk-or-v1-...",
        defaultModel = "openrouter/free",
        defaultModels = listOf(
            "openrouter/free",
            "openrouter/auto"
        ),
        supportsAutoProvision = false,
        guideSteps = listOf(
            "1. Открой openrouter.ai/settings/keys и войди через Google или GitHub (карта не нужна).",
            "2. Нажми «Create API Key», задай имя и скопируй ключ формата sk-or-v1-...",
            "3. Без пополнения доступно 50 запросов/день на :free и openrouter/free (1000/день после пополнения от $10).",
            "4. После добавления ключа нажми «Сканировать» в выборе модели, чтобы подтянуть живые :free модели."
        )
    ),
    DEEPSEEK(
        id = "deepseek",
        displayName = "DeepSeek",
        shortName = "DeepSeek",
        protocol = ApiProtocol.OPENAI,
        baseUrl = "https://api.deepseek.com/v1",
        keysPageUrl = "https://platform.deepseek.com/api_keys",
        keyHint = "sk-...",
        defaultModel = "deepseek-chat",
        defaultModels = listOf(
            "deepseek-chat",
            "deepseek-reasoner"
        ),
        supportsAutoProvision = false,
        guideSteps = listOf(
            "1. Открой platform.deepseek.com/api_keys и войди в аккаунт (обычно работает без VPN).",
            "2. Пополни баланс при необходимости и нажми «Create new API key».",
            "3. Скопируй ключ формата sk-... сразу после создания и вставь в поле."
        )
    ),
    OPENAI(
        id = "openai",
        displayName = "ChatGPT (OpenAI)",
        shortName = "ChatGPT",
        protocol = ApiProtocol.OPENAI,
        baseUrl = "https://api.openai.com/v1",
        keysPageUrl = "https://platform.openai.com/api-keys",
        keyHint = "sk-proj-... или sk-...",
        defaultModel = "gpt-4.1-mini",
        defaultModels = listOf(
            "gpt-4.1-mini",
            "gpt-4o-mini",
            "gpt-4.1",
            "gpt-4o"
        ),
        supportsAutoProvision = false,
        guideSteps = listOf(
            "1. Открой platform.openai.com/api-keys (может потребоваться VPN).",
            "2. Убедись, что на балансе OpenAI API есть средства (подписка ChatGPT Plus оплачивается отдельно).",
            "3. Нажми «Create new secret key», скопируй ключ (sk-proj-...) и вставь сюда."
        )
    ),
    CLAUDE(
        id = "claude",
        displayName = "Claude (Anthropic)",
        shortName = "Claude",
        protocol = ApiProtocol.ANTHROPIC,
        baseUrl = "https://api.anthropic.com/v1",
        keysPageUrl = "https://console.anthropic.com/settings/keys",
        keyHint = "sk-ant-...",
        defaultModel = "claude-sonnet-4-5-20250929",
        defaultModels = listOf(
            "claude-sonnet-4-5-20250929",
            "claude-3-7-sonnet-latest",
            "claude-3-5-haiku-latest",
            "claude-3-5-sonnet-latest"
        ),
        supportsAutoProvision = false,
        guideSteps = listOf(
            "1. Открой console.anthropic.com/settings/keys (может потребоваться VPN).",
            "2. Проверь наличие кредитов в разделе Billing.",
            "3. Нажми «Create Key», скопируй ключ формата sk-ant-... и добавь в Niobi."
        )
    ),
    CUSTOM(
        id = "custom",
        displayName = "Свой API (OpenAI-совместимый)",
        shortName = "Свой API",
        protocol = ApiProtocol.OPENAI,
        baseUrl = "",
        keysPageUrl = "",
        keyHint = "sk-... или токен доступа",
        defaultModel = "gpt-4o-mini",
        defaultModels = listOf(
            "gpt-4o-mini",
            "gpt-4.1-mini",
            "deepseek-chat",
            "llama-3.3-70b-versatile"
        ),
        supportsAutoProvision = false,
        guideSteps = listOf(
            "1. Укажи Base URL совместимого с OpenAI эндпоинта (например https://example.com/v1 или локальный хост).",
            "2. Вставь API-ключ или токен для этого сервера.",
            "3. Нажми «Сканировать» в выборе модели, чтобы подтянуть список моделей с /models."
        )
    );

    fun supportsVisionModel(model: String): Boolean {
        val low = model.lowercase()
        return when (this) {
            GEMINI -> true
            CLAUDE -> low.contains("claude-3") || low.contains("claude-4") || low.contains("sonnet") || low.contains("opus") || low.contains("haiku")
            OPENAI -> low.contains("4o") || low.contains("4.1") || low.contains("gpt-5") || low.contains("gpt-6") || low.contains("vision") || low.startsWith("o3") || low.startsWith("o4")
            GROQ -> low.contains("llama-4") || low.contains("vision")
            MISTRAL -> low.contains("pixtral") || low.contains("mistral-small") || low.contains("mistral-medium") ||
                low.contains("mistral-large") || low.contains("ministral")
            NVIDIA -> low.contains("-vl") || low.contains("vision") || low.contains("vlm") ||
                low.contains("llama-4") || low.contains("gemma") || low.contains("omni")
            OPENROUTER -> low == "openrouter/free" || low == "openrouter/auto" ||
                low.contains("-vl") || low.contains("vision") || low.contains("gemini") ||
                low.contains("claude") || low.contains("gpt-4o") || low.contains("gpt-4.1") ||
                low.contains("gpt-5") || low.contains("gpt-6") || low.contains("gemma") ||
                low.contains("llama-4") || low.contains("pixtral")
            DEEPSEEK -> low.contains("vl") || low.contains("vision")
            CUSTOM -> low.contains("-vl") || low.contains("vl") || low.contains("vision") ||
                low.contains("4o") || low.contains("4.1") || low.contains("gpt-5") ||
                low.contains("gpt-6") || low.contains("gemini") || low.contains("claude") ||
                low.contains("sonnet") || low.contains("opus") || low.contains("haiku") ||
                low.contains("gemma") || low.contains("llama-4") || low.contains("pixtral") ||
                low.contains("omni")
        }
    }

    fun extractKeysFromText(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        if (this == GEMINI) return GeminiKeyValidator.extractKeysFromText(raw)
        if (this == CUSTOM) {
            return raw.lines()
                .map { it.trim() }
                .filter { line ->
                    line.length >= 4 &&
                        !line.contains(' ') &&
                        !line.startsWith("http://", ignoreCase = true) &&
                        !line.startsWith("https://", ignoreCase = true)
                }
                .distinct()
        }
        val regex = when (this) {
            GROQ -> Regex("""gsk_[0-9A-Za-z_\-]{20,120}""")
            NVIDIA -> Regex("""nvapi-[0-9A-Za-z_\-]{20,160}""")
            OPENROUTER -> Regex("""sk-or-v1-[0-9A-Za-z_\-]{20,160}""")
            CLAUDE -> Regex("""sk-ant-[0-9A-Za-z_\-]{20,160}""")
            OPENAI -> Regex("""sk-(?:proj-|svcacct-)?[0-9A-Za-z_\-]{20,180}""")
            DEEPSEEK -> Regex("""sk-[0-9A-Za-z_\-]{20,120}""")
            MISTRAL -> Regex("""(?<![0-9A-Za-z_\-])[0-9A-Za-z]{28,64}(?![0-9A-Za-z_\-])""")
            GEMINI -> Regex("""AIza[0-9A-Za-z_\-]{30,50}""")
            CUSTOM -> Regex("""\S{4,256}""")
        }
        val matched = regex.findAll(raw).map { it.value.trim() }.distinct().toList()
        if (matched.isNotEmpty()) return matched
        return raw.lines()
            .map { it.trim() }
            .filter { it.length >= 16 && !it.contains(' ') }
            .distinct()
    }

    fun effectiveBaseUrl(prefs: PrefsManager): String {
        if (this != CUSTOM) return baseUrl
        return normalizeCustomBaseUrl(prefs.customProviderBaseUrl)
    }

    companion object {
        fun normalizeCustomBaseUrl(rawInput: String): String {
            val raw = rawInput.trim().trimEnd('/')
            if (raw.isEmpty()) return ""
            val withScheme = if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
                raw
            } else {
                "https://$raw"
            }
            val cleaned = withScheme
                .replace(Regex("""/(?:chat/completions|completions|models)$""", RegexOption.IGNORE_CASE), "")
                .trimEnd('/')
            return try {
                val uri = URI(cleaned)
                val path = uri.path.orEmpty().trimEnd('/')
                if (path.isEmpty()) "$cleaned/v1" else cleaned
            } catch (_: Exception) {
                if (Regex("""/v\d+$""").containsMatchIn(cleaned)) cleaned else "$cleaned/v1"
            }
        }

        fun fromId(id: String?): AiProvider {
            val clean = id?.trim()?.lowercase().orEmpty()
            return values().firstOrNull { it.id == clean } ?: GEMINI
        }
    }
}
