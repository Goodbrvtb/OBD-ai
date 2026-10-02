package com.example.obdaiscanner

import android.content.Context
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import java.util.concurrent.atomic.AtomicReference

/**
 * Запуск скачанной локальной модели: .task (MediaPipe LLM Inference) или .gguf (llama.cpp).
 * Для мощных моделей сначала пробуем GPU, при ошибке — CPU.
 */
class OnDeviceLlmEngine(context: Context) {

    private val app = context.applicationContext
    private val store = OnDeviceModelStore(app)
    private val engine = AtomicReference<LlmInference?>(null)
    private val loadedPath = AtomicReference<String?>(null)
    private val loadedBackend = AtomicReference<String?>(null)
    private val gguf = GgufLlmEngine()

    fun isReady(): Boolean = store.isDownloaded()

    fun modelLabel(): String {
        val spec = store.selectedSpec()
        val backend = if (spec.isGguf) " · llama.cpp CPU"
        else loadedBackend.get()?.let { " · $it" }.orEmpty()
        return if (store.isDownloaded(spec)) spec.title + backend else "модель не скачана"
    }

    @Synchronized
    fun ensureLoaded() {
        val spec = store.selectedSpec()
        val path = store.localFile(spec).absolutePath
        if (!store.isDownloaded(spec)) {
            throw IllegalStateException("Сначала скачайте локальную модель на экране AI")
        }
        if (engine.get() != null && loadedPath.get() == path) return
        close()
        DebugLog.i("OnDeviceLlm: загрузка ${spec.id} ($path), preferGpu=${spec.preferGpu}")

        val backends = if (spec.preferGpu) {
            listOf(LlmInference.Backend.GPU, LlmInference.Backend.CPU)
        } else {
            listOf(LlmInference.Backend.CPU, LlmInference.Backend.GPU)
        }

        var lastError: Exception? = null
        for (backend in backends) {
            try {
                val options = LlmInference.LlmInferenceOptions.builder()
                    .setModelPath(path)
                    .setMaxTokens(spec.maxTokens)
                    .setPreferredBackend(backend)
                    .build()
                val llm = LlmInference.createFromOptions(app, options)
                engine.set(llm)
                loadedPath.set(path)
                loadedBackend.set(backend.name)
                DebugLog.i("OnDeviceLlm: загружена на ${backend.name}, maxTokens=${spec.maxTokens}")
                return
            } catch (e: Exception) {
                lastError = e
                DebugLog.w("OnDeviceLlm: backend ${backend.name} не подошёл: ${e.message}")
            }
        }
        engine.set(null)
        loadedPath.set(null)
        loadedBackend.set(null)
        throw Exception(
            "Не удалось загрузить «${spec.title}»: ${lastError?.message}. " +
                "Нужно ≥${spec.minRamGb} ГБ RAM или выберите модель легче.",
            lastError
        )
    }

    @Synchronized
    fun generate(prompt: String): String {
        ensureLoaded()
        val llm = engine.get() ?: throw IllegalStateException("LLM не инициализирован")
        var session: LlmInferenceSession? = null
        return try {
            val sessionOptions = LlmInferenceSession.LlmInferenceSessionOptions.builder()
                .setTemperature(0.25f)
                .setTopK(40)
                .build()
            session = LlmInferenceSession.createFromOptions(llm, sessionOptions)
            session.addQueryChunk(prompt)
            val text = session.generateResponse()?.trim().orEmpty()
            if (text.isBlank()) throw Exception("Пустой ответ локальной модели")
            text
        } catch (e: Exception) {
            try {
                val text = llm.generateResponse(prompt)?.trim().orEmpty()
                if (text.isBlank()) throw e
                text
            } catch (e2: Exception) {
                throw Exception("Ошибка генерации: ${e2.message ?: e.message}", e2)
            }
        } finally {
            try {
                session?.close()
            } catch (_: Exception) {
            }
        }
    }

    /** Освободить все локальные модели (MediaPipe и GGUF). */
    fun closeAll() {
        close()
        gguf.close()
    }

    /** Освободить только MediaPipe-модель. */
    @Synchronized
    fun close() {
        try {
            engine.getAndSet(null)?.close()
        } catch (e: Exception) {
            DebugLog.i("OnDeviceLlm close: ${e.message}")
        }
        loadedPath.set(null)
        loadedBackend.set(null)
    }

    /**
     * Анализ выбранной локальной моделью: .task → MediaPipe, .gguf → llama.cpp.
     * Модели маленькие, поэтому всегда компактный промпт.
     */
    fun analyzeObd(
        dtcs: List<String>,
        sensors: Map<String, Double>,
        localSummary: String = ""
    ): String {
        val spec = store.selectedSpec()
        val prompt = AiPromptBuilder.build(dtcs, sensors, localSummary, compact = true)
        return if (spec.isGguf) {
            // освобождаем RAM от MediaPipe-модели перед загрузкой GGUF
            close()
            gguf.generate(spec, store.localFile(spec), prompt.system, prompt.user)
        } else {
            gguf.close()
            AiText.clean(generate(prompt.merged()))
        }
    }
}
