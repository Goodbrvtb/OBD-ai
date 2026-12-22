package com.example.obdaiscanner

/**
 * Пресеты бесплатных / freemium LLM API (ключ в UI).
 * Списки моделей актуализированы по публичным каталогам (окт 2026):
 * Groq, Gemini, OpenRouter :free, Mistral.
 * Каталоги часто меняются — при 404 смените модель в списке.
 */
data class LlmProvider(
    val id: String,
    val title: String,
    val apiStyle: ApiStyle,
    val baseUrl: String,
    val models: List<String>,
    val hint: String
) {
    enum class ApiStyle { OPENAI, GEMINI }
}

object LlmProviders {

    val ALL: List<LlmProvider> = listOf(
        LlmProvider(
            id = "local_only",
            title = "Правила OBD (JSON, без нейросети)",
            apiStyle = LlmProvider.ApiStyle.OPENAI,
            baseUrl = "",
            models = emptyList(),
            hint = "Всегда офлайн: diagnostic_model.json. Нейросеть — отдельный блок «Скачать модель»."
        ),
        LlmProvider(
            id = "ondevice_llm",
            title = "Локальная нейросеть (на телефоне)",
            apiStyle = LlmProvider.ApiStyle.OPENAI,
            baseUrl = "",
            models = OnDeviceModelCatalog.MODELS.map { it.id },
            hint = "Нужно скачать модель ниже (.task через MediaPipe или .gguf через llama.cpp, в т.ч. CARpsy — офлайн-резерв по DTC). " +
                "Работает без интернета и без API-ключа. Может быть медленно на слабых CPU."
        ),
        // ---------- ★ Диагностика Pro: сильные облачные модели первыми, дальше автоперебор ----------
        LlmProvider(
            id = "groq_pro",
            title = "★ Диагностика Pro · Groq (70B / 120B)",
            apiStyle = LlmProvider.ApiStyle.OPENAI,
            baseUrl = "https://api.groq.com/openai/v1/chat/completions",
            models = listOf(
                "llama-3.3-70b-versatile",
                "openai/gpt-oss-120b",
                "qwen/qwen3-32b",
                "meta-llama/llama-4-scout-17b-16e-instruct"
            ),
            hint = "Рекомендуется: самая быстрая крупная модель. Ключ: console.groq.com (без карты). " +
                "При лимите RPM/RPD сам перейдёт к следующей модели."
        ),
        LlmProvider(
            id = "gemini_pro",
            title = "★ Диагностика Pro · Gemini (крупные Flash)",
            apiStyle = LlmProvider.ApiStyle.GEMINI,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/models",
            models = listOf(
                "gemini-3.8-flash",
                "gemini-3.5-flash",
                "gemini-2.5-flash"
            ),
            hint = "Лучше всего читает длинные таблицы датчиков. Ключ: aistudio.google.com (free tier)."
        ),
        LlmProvider(
            id = "openrouter_pro",
            title = "★ Диагностика Pro · OpenRouter (120B free)",
            apiStyle = LlmProvider.ApiStyle.OPENAI,
            baseUrl = "https://openrouter.ai/api/v1/chat/completions",
            models = listOf(
                "nvidia/nemotron-3-super-120b-a12b:free",
                "qwen/qwen3.8-27b:free",
                "google/gemma-4-31b-it:free",
                "openrouter/free"
            ),
            hint = "Бесплатные крупные модели, 120B первой. Ключ: openrouter.ai. Список :free часто меняется — перебор включён."
        ),
        LlmProvider(
            id = "groq",
            title = "Groq (бесплатный лимит)",
            apiStyle = LlmProvider.ApiStyle.OPENAI,
            baseUrl = "https://api.groq.com/openai/v1/chat/completions",
            models = listOf(
                "llama-3.1-8b-instant",
                "llama-3.3-70b-versatile",
                "meta-llama/llama-4-scout-17b-16e-instruct",
                "openai/gpt-oss-20b",
                "openai/gpt-oss-120b",
                "qwen/qwen3-32b"
            ),
            hint = "Ключ: console.groq.com · без карты, лимиты RPM/RPD. Gemma/Mixtral сняты."
        ),
        LlmProvider(
            id = "gemini",
            title = "Google Gemini (бесплатный лимит)",
            apiStyle = LlmProvider.ApiStyle.GEMINI,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/models",
            models = listOf(
                "gemini-3.1-flash-lite",
                "gemini-3.5-flash-lite",
                "gemini-3.5-flash",
                "gemini-3-flash-preview",
                "gemini-3.8-flash",
                "gemini-2.5-flash",
                "gemini-2.5-flash-lite"
            ),
            hint = "Ключ: aistudio.google.com · Free tier по квоте проекта. 2.0 Flash отключён."
        ),
        LlmProvider(
            id = "openrouter",
            title = "OpenRouter (free-модели)",
            apiStyle = LlmProvider.ApiStyle.OPENAI,
            baseUrl = "https://openrouter.ai/api/v1/chat/completions",
            models = listOf(
                "openrouter/free",
                "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free",
                "nvidia/nemotron-3-super-120b-a12b:free",
                "nvidia/nemotron-3.5-lightning:free",
                "google/gemma-4-31b-it:free",
                "google/gemma-4-26b-a4b-it:free",
                "qwen/qwen3.8-27b:free",
                "poolside/laguna-s-2.1:free",
                "poolside/laguna-xs-2.1:free",
                "inclusionai/ling-3.0-flash-sante:free",
                "thinkingmachines/inkling:free",
                "thinkingmachines/inkling-small:free",
                "cohere/north-mini-code:free",
                "liquid/lfm-2.5-2.6b:free"
            ),
            hint = "Ключ: openrouter.ai · :free и роутер openrouter/free. Список часто меняется."
        ),
        LlmProvider(
            id = "mistral",
            title = "Mistral (Free mode)",
            apiStyle = LlmProvider.ApiStyle.OPENAI,
            baseUrl = "https://api.mistral.ai/v1/chat/completions",
            models = listOf(
                "mistral-small-latest",
                "mistral-medium-latest",
                "open-mistral-nemo",
                "ministral-8b-latest",
                "ministral-3b-latest"
            ),
            hint = "Ключ: console.mistral.ai · Free mode без карты, жёсткие лимиты."
        ),
        LlmProvider(
            id = "custom",
            title = "Свой OpenAI-совместимый URL",
            apiStyle = LlmProvider.ApiStyle.OPENAI,
            baseUrl = "https://api.openai.com/v1/chat/completions",
            models = listOf("gpt-4o-mini", "gpt-4o", "custom-model"),
            hint = "Любой совместимый endpoint + ключ"
        )
    )

    /** Провайдеры без выхода в облако. */
    private val LOCAL_IDS = setOf("local_only", "ondevice_llm")

    /** Провайдеры для UI: при выключенном облаке — только локальные. */
    val available: List<LlmProvider>
        get() = if (Features.CLOUD_AI) ALL else ALL.filter { it.id in LOCAL_IDS }

    fun byId(id: String): LlmProvider {
        val pool = available
        return pool.firstOrNull { it.id == id } ?: pool.first()
    }
}
