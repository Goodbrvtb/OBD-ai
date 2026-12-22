package com.example.obdaiscanner

/**
 * Каталог on-device моделей (Hugging Face LiteRT Community).
 * Файлы .task — MediaPipe LLM Inference на Android.
 * Скачивание почти всегда требует HF-токен + Accept лицензии репо.
 */
data class OnDeviceModelSpec(
    val id: String,
    val title: String,
    val fileName: String,
    /** litert-community/xxx */
    val repo: String,
    val sizeBytes: Long,
    val minRamGb: Int,
    val tier: String,
    val preferGpu: Boolean,
    val maxTokens: Int,
    val description: String,
    /** "task" — MediaPipe LiteRT; "gguf" — llama.cpp (arm64). */
    val format: String = FORMAT_TASK,
    /** false — публичный репозиторий, HF-токен для скачивания не обязателен. */
    val needsToken: Boolean = true,
    /** Публичный GitHub-репозиторий (owner/repo) с зеркалом в Releases. */
    val githubRepo: String = "",
    /** Тег GitHub Release с ассетами-частями файла. */
    val githubTag: String = "",
    /** Имена ассетов релиза по порядку: GitHub ограничивает файл 2 ГиБ. */
    val githubAssets: List<String> = emptyList(),
    /** Размер каждой части, кроме последней (последняя — остаток `sizeBytes`). */
    val githubPartBytes: Long = DEFAULT_GITHUB_PART_BYTES
) {
    val isGguf: Boolean get() = format == FORMAT_GGUF

    val licenseUrl: String get() = "https://huggingface.co/$repo"

    fun sizeLabel(): String {
        val mb = sizeBytes / (1024.0 * 1024.0)
        return if (mb >= 1024) "%.1f ГБ".format(mb / 1024.0) else "%.0f МБ".format(mb)
    }

    fun spinnerLabel(): String = "${tierMark()} $title · ${sizeLabel()}"

    fun githubUrls(): List<String> {
        if (githubRepo.isBlank() || githubTag.isBlank() || githubAssets.isEmpty()) return emptyList()
        return githubAssets.map { "https://github.com/$githubRepo/releases/download/$githubTag/$it" }
    }

    fun hasGithubSource(): Boolean = githubUrls().isNotEmpty()

    /** HF + зеркало (если HF режет по региону). */
    fun hfUrls(): List<String> {
        val path = "$repo/resolve/main/$fileName"
        return listOf(
            "https://huggingface.co/$path",
            "https://hf-mirror.com/$path"
        )
    }

    /** Все ссылки для ручного скачивания: сначала GitHub-части, потом HF. */
    fun downloadUrls(): List<String> = githubUrls() + hfUrls()

    /** Источники для загрузки: один источник — одна или несколько частей одного файла. */
    fun downloadSources(): List<List<String>> = buildList {
        val gh = githubUrls()
        if (gh.isNotEmpty()) add(gh)
        hfUrls().forEach { add(listOf(it)) }
    }

    /** Байтовый диапазон части `index` (включительно) в итоговом файле. */
    fun githubPartRange(index: Int): LongRange {
        require(index in githubAssets.indices) { "Нет части GitHub #$index" }
        val start = index.toLong() * githubPartBytes
        val endExclusive = if (index == githubAssets.lastIndex) {
            sizeBytes
        } else {
            minOf((index + 1) * githubPartBytes, sizeBytes)
        }
        require(endExclusive > start) { "Части GitHub не покрывают файл: $start..$endExclusive" }
        return start until endExclusive
    }

    private fun tierMark(): String = when (tier) {
        "light" -> "○"
        "balanced" -> "●"
        "powerful" -> "◆"
        "extreme" -> "★"
        else -> "•"
    }

    companion object {
        const val FORMAT_TASK = "task"
        const val FORMAT_GGUF = "gguf"
        /** Меньше лимита GitHub Release 2 ГиБ (2 147 483 648 байт). */
        const val DEFAULT_GITHUB_PART_BYTES = 1_700_000_000L
    }
}

object OnDeviceModelCatalog {
    /** Публичный репозиторий с Release-ассетами моделей (owner/repo). */
    const val GITHUB_MODELS_REPO = "Goodbrvtb/OBD-ai"
    const val GITHUB_MODELS_TAG = "models"

    val MODELS: List<OnDeviceModelSpec> = listOf(
        OnDeviceModelSpec(
            id = "gemma3_270m_q8",
            title = "Gemma 3 270M",
            fileName = "gemma3-270m-it-q8.task",
            repo = "litert-community/gemma-3-270m-it",
            sizeBytes = 303_950_933L,
            minRamGb = 4,
            tier = "light",
            preferGpu = false,
            maxTokens = 512,
            description = "Лёгкая. Нужен HF-токен + Agree на странице модели."
        ),
        OnDeviceModelSpec(
            id = "gemma3_1b_int4",
            title = "Gemma 3 1B INT4",
            fileName = "gemma3-1b-it-int4.task",
            repo = "litert-community/Gemma3-1B-IT",
            sizeBytes = 554_661_243L,
            minRamGb = 6,
            tier = "balanced",
            preferGpu = true,
            maxTokens = 768,
            description = "Баланс качество/размер. HF-токен + Agree."
        ),
        OnDeviceModelSpec(
            id = "gemma3_1b_q8",
            title = "Gemma 3 1B Q8",
            fileName = "Gemma3-1B-IT_multi-prefill-seq_q8_ekv1280.task",
            repo = "litert-community/Gemma3-1B-IT",
            sizeBytes = 1_054_012_582L,
            minRamGb = 8,
            tier = "powerful",
            preferGpu = true,
            maxTokens = 1024,
            description = "1B Q8 — умнее INT4. ~1 ГБ."
        ),
        OnDeviceModelSpec(
            id = "qwen25_15b_q8",
            title = "Qwen2.5 1.5B Instruct Q8",
            fileName = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
            repo = "litert-community/Qwen2.5-1.5B-Instruct",
            sizeBytes = 1_597_913_616L,
            minRamGb = 8,
            tier = "powerful",
            preferGpu = true,
            maxTokens = 1024,
            description = "Рекомендуется для Magic 5 Pro. HF-токен нужен."
        ),
        OnDeviceModelSpec(
            id = "deepseek_r1_15b_q8",
            title = "DeepSeek-R1 Distill Qwen 1.5B",
            fileName = "DeepSeek-R1-Distill-Qwen-1.5B_multi-prefill-seq_q8_ekv1280.task",
            repo = "litert-community/DeepSeek-R1-Distill-Qwen-1.5B",
            sizeBytes = 1_861_094_737L,
            minRamGb = 8,
            tier = "powerful",
            preferGpu = true,
            maxTokens = 1280,
            description = "Рассуждающая. ~1.8 ГБ."
        ),
        OnDeviceModelSpec(
            id = "gemma2_2b_q8",
            title = "Gemma 2 2B IT Q8",
            fileName = "Gemma2-2B-IT_multi-prefill-seq_q8_ekv1280.task",
            repo = "litert-community/Gemma2-2B-IT",
            sizeBytes = 2_713_274_466L,
            minRamGb = 10,
            tier = "extreme",
            preferGpu = true,
            maxTokens = 1280,
            description = "Очень мощная. ~2.5 ГБ."
        ),
        OnDeviceModelSpec(
            id = "gemma3_4b_int4",
            title = "Gemma 3 4B INT4",
            fileName = "gemma3-4b-it-int4-web.task",
            repo = "litert-community/Gemma3-4B-IT",
            sizeBytes = 2_559_442_944L,
            minRamGb = 12,
            tier = "extreme",
            preferGpu = true,
            maxTokens = 1536,
            description = "Максимум. ~2.4 ГБ, 12+ ГБ RAM. На HF нужен Request access (gated) — без одобрения скачивание запрещено."
        ),

        // ---------- GGUF (llama.cpp, только arm64, CPU) · офлайн-резерв ----------
        OnDeviceModelSpec(
            id = "carpsy_qwen3_06b_gguf",
            title = "CARpsy v2 · Qwen3 0.6B (DTC) GGUF",
            fileName = "CARpsy-v2-qwen3-0.6b.Q4_K_M.gguf",
            repo = "gazzimon/CARpsy-v2-qwen3-0.6b-GGUF",
            sizeBytes = 396_700_000L,
            minRamGb = 3,
            tier = "light",
            preferGpu = false,
            maxTokens = 600,
            description = "Офлайн-резерв, дообучена на ~28 000 кодов DTC. ~0.4 ГБ, токен HF не нужен. " +
                "Хорошо расшифровывает коды, по живым данным слабее облака. Движок: llama.cpp (arm64).",
            format = OnDeviceModelSpec.FORMAT_GGUF,
            needsToken = false
        ),
        OnDeviceModelSpec(
            id = "qwen25_15b_q4km_gguf",
            title = "Qwen2.5 1.5B Instruct Q4_K_M GGUF",
            fileName = "qwen2.5-1.5b-instruct-q4_k_m.gguf",
            repo = "Qwen/Qwen2.5-1.5B-Instruct-GGUF",
            sizeBytes = 1_117_400_000L,
            minRamGb = 6,
            tier = "balanced",
            preferGpu = false,
            maxTokens = 700,
            description = "Универсальная офлайн-модель умнее CARpsy: лучше следует формату и читает тренды. " +
                "~1.1 ГБ, токен HF не нужен. Движок: llama.cpp (arm64).",
            format = OnDeviceModelSpec.FORMAT_GGUF,
            needsToken = false
        ),
        OnDeviceModelSpec(
            id = "pocket_mechanic_e2b_gguf",
            title = "Pocket Mechanic · Gemma 4 E2B GGUF",
            fileName = "pocket-mechanic-q4_k_m.gguf",
            repo = "MindFreakGamer/gemma-4-E2B-pocket-mechanic-GGUF",
            sizeBytes = 3_427_878_656L,
            minRamGb = 12,
            tier = "extreme",
            preferGpu = false,
            maxTokens = 800,
            description = "Эксперимент: OBD-датчики → причина и ремонт. ~3.2 ГБ, 12+ ГБ RAM, на CPU медленно. " +
                "Скачивается после установки (GitHub Releases частями, HF — резерв). " +
                "Архитектура Gemma 4 — если не загрузится, используйте Qwen2.5 GGUF или CARpsy.",
            format = OnDeviceModelSpec.FORMAT_GGUF,
            needsToken = false,
            githubRepo = GITHUB_MODELS_REPO,
            githubTag = GITHUB_MODELS_TAG,
            githubAssets = listOf(
                "pocket-mechanic-q4_k_m.gguf.part1",
                "pocket-mechanic-q4_k_m.gguf.part2"
            ),
            githubPartBytes = 1_713_939_328L
        )
    )

    fun byId(id: String): OnDeviceModelSpec =
        MODELS.firstOrNull { it.id == id } ?: MODELS.first()
}
