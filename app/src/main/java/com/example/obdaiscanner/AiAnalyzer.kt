package com.example.obdaiscanner

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * AI-анализ OBD:
 * 1) локальные правила (diagnostic_model.json) — всегда;
 * 2) скачанная on-device нейросеть (MediaPipe Gemma) — опционально;
 * 3) облачный LLM по API-ключу — опционально.
 */
class AiAnalyzer(context: Context) {

    private val appCtx = context.applicationContext
    private val localModel = LocalDiagnosticModel(appCtx)
    private val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val onDeviceStore = OnDeviceModelStore(appCtx)
    private val onDeviceLlm = OnDeviceLlmEngine(appCtx)

    private fun effectiveDtcs(pack: AiContextPrep.Pack): List<String> =
        if (pack.options.includeDtcs) (pack.dtcs + pack.permanentDtcs).distinct() else emptyList()

    fun analyzeLocal(pack: AiContextPrep.Pack): String {
        val result = localModel.infer(
            effectiveDtcs(pack),
            if (pack.options.includeSensors) pack.sensors else emptyMap()
        )
        val base = localModel.format(result)
        return buildString {
            append(base)
            if (pack.options.includeWorkLog && pack.workLog.isNotBlank()) {
                append("\n\n— Лог работы (${pack.workLogLabel}) —\n")
                append(AiContextPrep.truncateLog(pack.workLog, 400))
            }
            if (pack.options.includeTrip && pack.tripSummary.isNotBlank()) {
                append("\n\n— Поездка (${pack.tripLabel}) —\n")
                append(AiContextPrep.truncateLog(pack.tripSummary, 500))
            }
        }
    }

    /**
     * Быстрый разбор: только локальные правила, без сети и без модели.
     * Занимает миллисекунды — годится для «посмотреть сразу».
     */
    fun analyzeQuick(pack: AiContextPrep.Pack): String =
        "⚡ Быстрый разбор (правила OBD)\n\n" + analyzeLocal(pack)

    /** Короткая сводка правил — вкладывается в промпт LLM как гипотеза. */
    private fun localSummary(pack: AiContextPrep.Pack): String =
        try {
            localModel.formatForPrompt(
                localModel.infer(
                    effectiveDtcs(pack),
                    if (pack.options.includeSensors) pack.sensors else emptyMap()
                )
            )
        } catch (e: Exception) {
            DebugLog.w("localSummary: ${e.message}")
            ""
        }

    fun onDeviceStore(): OnDeviceModelStore = onDeviceStore
    fun onDeviceEngine(): OnDeviceLlmEngine = onDeviceLlm

    fun isOnDeviceEnabled(): Boolean {
        val cfg = loadRemoteConfig()
        return cfg.provider.id == "ondevice_llm" && onDeviceStore.isDownloaded()
    }

    /** Генерация ответа скачанной нейросетью. Вызывать в фоне. */
    fun analyzeOnDevice(pack: AiContextPrep.Pack): String {
        if (!onDeviceStore.isDownloaded()) {
            throw IllegalStateException("Локальная нейросеть не скачана")
        }
        val cfg = loadRemoteConfig()
        if (cfg.provider.id == "ondevice_llm" && cfg.model.isNotBlank()) {
            val spec = OnDeviceModelCatalog.MODELS.firstOrNull { it.id == cfg.model }
            if (spec != null) onDeviceStore.setSelectedId(spec.id)
        }
        return onDeviceLlm.analyzeObd(pack.shrinkForOnDevice(), localSummary(pack))
    }

    data class RemoteConfig(
        val provider: LlmProvider,
        val model: String,
        val apiKey: String,
        val customUrl: String
    )

    fun loadRemoteConfig(): RemoteConfig {
        val savedId = prefs.getString(KEY_PROVIDER, "local_only")!!
        val provider = LlmProviders.byId(savedId)
        val model = if (provider.id == savedId) {
            prefs.getString(KEY_MODEL, provider.models.firstOrNull().orEmpty()).orEmpty()
        } else {
            provider.models.firstOrNull().orEmpty()
        }
        val key = prefs.getString(KEY_API_KEY, "").orEmpty()
        val customUrl = prefs.getString(KEY_CUSTOM_URL, provider.baseUrl).orEmpty()
        return RemoteConfig(provider, model, key, customUrl)
    }

    fun saveRemoteConfig(providerId: String, model: String, apiKey: String, customUrl: String) {
        prefs.edit()
            .putString(KEY_PROVIDER, providerId)
            .putString(KEY_MODEL, model)
            .putString(KEY_API_KEY, apiKey.trim())
            .putString(KEY_CUSTOM_URL, customUrl.trim())
            .apply()
    }

    fun isRemoteEnabled(): Boolean {
        if (!Features.CLOUD_AI) return false
        val cfg = loadRemoteConfig()
        if (cfg.provider.id == "local_only" || cfg.provider.id == "ondevice_llm") return false
        if (cfg.apiKey.isBlank()) return false
        if (cfg.provider.models.isEmpty() && cfg.model.isBlank()) return false
        if (cfg.provider.apiStyle == LlmProvider.ApiStyle.OPENAI) {
            val url = effectiveUrl(cfg)
            if (url.isBlank()) return false
        }
        return true
    }

    data class RemoteResult(
        val text: String,
        val modelUsed: String,
        val attempts: List<String>
    )

    /**
     * Облачный анализ с автоперебором моделей провайдера.
     * Старт с выбранной модели, при ошибке/пустом ответе — следующая.
     * Вызывать в фоне.
     */
    fun analyzeRemote(
        pack: AiContextPrep.Pack,
        isCancelled: () -> Boolean = { false }
    ): RemoteResult {
        if (!VehicleProfiles.cloudConsent(appCtx)) {
            throw IllegalStateException("Нет согласия на облачный AI (Настройки → AI)")
        }
        val cfg = loadRemoteConfig()
        if (!isRemoteEnabled()) throw IllegalStateException("Облачный API не настроен (провайдер/ключ)")

        val prompt = AiPromptBuilder.buildFromPack(pack.shrinkForCloud(), localSummary(pack), compact = false)
        val promptKey = prompt.system + "\n" + prompt.user
        val queue = modelFallbackQueue(cfg)
        if (queue.isEmpty()) throw IllegalStateException("Нет моделей для перебора")

        val attempts = mutableListOf<String>()
        var lastError: Exception? = null
        pruneExpiredCache()

        for (model in queue) {
            if (isCancelled()) throw AiCancelledException()
            val digest = sha256Hex(cfg.provider.id + "|" + model + "|" + promptKey)
            val cacheKey = "cache_v2_$digest"
            val metaKey = "cache_meta_$digest"
            prefs.getString(cacheKey, null)?.let { cached ->
                val savedAt = prefs.getLong(metaKey, 0L)
                if (savedAt > 0L && System.currentTimeMillis() - savedAt < CACHE_TTL_MS) {
                    attempts += "$model: кэш"
                    return RemoteResult("📦 Из кэша ($model):\n$cached", model, attempts)
                }
                prefs.edit().remove(cacheKey).remove(metaKey).apply()
            }
            try {
                val tryCfg = cfg.copy(model = model)
                val text = when (cfg.provider.apiStyle) {
                    LlmProvider.ApiStyle.GEMINI -> callGemini(tryCfg, prompt)
                    LlmProvider.ApiStyle.OPENAI -> callOpenAiCompatible(tryCfg, prompt)
                }.let { AiText.clean(it) }
                if (text.isBlank()) {
                    attempts += "$model: пустой ответ"
                    continue
                }
                putCache(cacheKey, metaKey, text)
                prefs.edit().putString(KEY_MODEL, model).apply()
                attempts += "$model: OK"
                val prefix = if (attempts.size > 1) {
                    "↪ После перебора моделей:\n" + attempts.joinToString("\n") + "\n\n"
                } else ""
                return RemoteResult(prefix + text, model, attempts)
            } catch (e: Exception) {
                if (isCancelled()) throw AiCancelledException()
                lastError = e
                attempts += "$model: ${e.message?.take(120) ?: e.javaClass.simpleName}"
            }
        }

        val detail = attempts.joinToString("\n")
        throw Exception(
            "Все модели не ответили (${queue.size}):\n$detail",
            lastError
        )
    }

    private fun sha256Hex(s: String): String {
        val dig = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        return dig.joinToString("") { "%02x".format(it) }
    }

    private fun putCache(cacheKey: String, metaKey: String, text: String) {
        val ed = prefs.edit()
            .putString(cacheKey, text)
            .putLong(metaKey, System.currentTimeMillis())
        ed.apply()
        pruneCacheSize()
    }

    private fun pruneExpiredCache() {
        val now = System.currentTimeMillis()
        val ed = prefs.edit()
        var changed = false
        prefs.all.keys.filter { it.startsWith("cache_meta_") }.forEach { metaKey ->
            val savedAt = prefs.getLong(metaKey, 0L)
            if (savedAt <= 0L || now - savedAt >= CACHE_TTL_MS) {
                val digest = metaKey.removePrefix("cache_meta_")
                ed.remove(metaKey).remove("cache_v2_$digest")
                // legacy hashCode keys cleanup opportunistically
                changed = true
            }
        }
        // remove old hashCode cache_* without meta
        prefs.all.keys.filter { it.startsWith("cache_") && !it.startsWith("cache_v2_") && !it.startsWith("cache_meta_") }
            .forEach {
                ed.remove(it)
                changed = true
            }
        if (changed) ed.apply()
    }

    private fun pruneCacheSize() {
        val metas = prefs.all.entries
            .filter { it.key.startsWith("cache_meta_") }
            .mapNotNull { e ->
                val t = (e.value as? Long) ?: return@mapNotNull null
                e.key to t
            }
            .sortedByDescending { it.second }
        if (metas.size <= CACHE_MAX_ENTRIES) return
        val ed = prefs.edit()
        metas.drop(CACHE_MAX_ENTRIES).forEach { (metaKey, _) ->
            val digest = metaKey.removePrefix("cache_meta_")
            ed.remove(metaKey).remove("cache_v2_$digest")
        }
        ed.apply()
    }

    /** Выбранная модель первой, затем остальные из списка провайдера без дублей. */
    private fun modelFallbackQueue(cfg: RemoteConfig): List<String> {
        val fromProvider = cfg.provider.models.filter { it.isNotBlank() && it != "—" }
        val selected = cfg.model.takeIf { it.isNotBlank() && it != "—" }
        return buildList {
            if (selected != null) add(selected)
            fromProvider.forEach { if (it !in this) add(it) }
        }
    }

    private fun effectiveUrl(cfg: RemoteConfig): String =
        when {
            cfg.provider.id == "custom" && cfg.customUrl.isNotBlank() -> cfg.customUrl
            cfg.customUrl.isNotBlank() && cfg.provider.id == "custom" -> cfg.customUrl
            else -> cfg.provider.baseUrl.ifBlank { cfg.customUrl }
        }

    private fun callOpenAiCompatible(cfg: RemoteConfig, prompt: AiPromptBuilder.Prompt): String {
        val url = effectiveUrl(cfg)
        val body = JSONObject().apply {
            put("model", cfg.model)
            put("messages", JSONArray()
                .put(JSONObject().apply {
                    put("role", "system")
                    put("content", prompt.system)
                })
                .put(JSONObject().apply {
                    put("role", "user")
                    put("content", prompt.user)
                }))
            // запас под reasoning-модели (gpt-oss, qwen3, nemotron) — их «мысли» тоже считаются
            put("max_tokens", MAX_OUT_TOKENS)
            put("temperature", 0.2)
        }
        val conn = openPost(url)
        conn.setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
        if (url.contains("openrouter.ai")) {
            conn.setRequestProperty("HTTP-Referer", "https://obd-ai-scanner.local")
            conn.setRequestProperty("X-Title", "OBD AI Scanner")
        }
        writeBody(conn, body)
        val json = readJson(conn)
        return json.getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
            .getString("content")
            .trim()
    }

    private fun callGemini(cfg: RemoteConfig, prompt: AiPromptBuilder.Prompt): String {
        val model = cfg.model.ifBlank { "gemini-3.1-flash-lite" }
        val url =
            "${cfg.provider.baseUrl.trimEnd('/')}/$model:generateContent?key=${cfg.apiKey}"
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().apply {
                    put("text", prompt.system)
                }))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().apply {
                    put("text", prompt.user)
                }))
            }))
            put("generationConfig", JSONObject().apply {
                put("maxOutputTokens", MAX_OUT_TOKENS)
                put("temperature", 0.2)
            })
        }
        val conn = openPost(url)
        writeBody(conn, body)
        val json = readJson(conn)
        return json.getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
            .trim()
    }

    /**
     * Отмена облачного запроса: обрывает активное соединение. Перебор моделей остановит
     * проверка isCancelled в analyzeRemote (привязана к конкретному запуску).
     */
    fun cancelRemote() {
        try {
            activeConn?.disconnect()
        } catch (_: Exception) {
        }
    }

    class AiCancelledException : Exception("Анализ отменён пользователем")

    @Volatile private var activeConn: HttpURLConnection? = null

    private fun openPost(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        activeConn = conn
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.doOutput = true
        conn.connectTimeout = 20000
        conn.readTimeout = 60000
        return conn
    }

    private fun writeBody(conn: HttpURLConnection, body: JSONObject) {
        conn.outputStream.use { os ->
            os.write(body.toString().toByteArray(Charsets.UTF_8))
        }
    }

    private fun readJson(conn: HttpURLConnection): JSONObject {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.readText().orEmpty()
        if (code !in 200..299) {
            val err = try {
                JSONObject(text).optString("error").ifBlank {
                    JSONObject(text).optJSONObject("error")?.optString("message").orEmpty()
                }.ifBlank { text.take(300) }
            } catch (_: Exception) {
                text.take(300)
            }
            throw Exception("HTTP $code: $err")
        }
        return JSONObject(text)
    }

    companion object {
        private const val MAX_OUT_TOKENS = 2048
        private const val CACHE_TTL_MS = 24L * 60 * 60 * 1000
        private const val CACHE_MAX_ENTRIES = 20
        const val PREFS = "obd_ai_prefs"
        const val KEY_PROVIDER = "llm_provider"
        const val KEY_MODEL = "llm_model"
        const val KEY_API_KEY = "llm_api_key"
        const val KEY_CUSTOM_URL = "llm_custom_url"
    }
}
