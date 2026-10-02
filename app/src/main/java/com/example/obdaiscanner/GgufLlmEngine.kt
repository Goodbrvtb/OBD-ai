package com.example.obdaiscanner

import android.os.Build
import dev.ffmpegkit.llama.Llama
import dev.ffmpegkit.llama.LlamaConfig
import dev.ffmpegkit.llama.LlamaModel
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * Офлайн-движок для GGUF (llama.cpp через AAR dev.ffmpegkit-maintained:llama-android).
 * Только arm64-v8a, CPU. Все вызовы блокирующие — запускать из фонового потока.
 */
class GgufLlmEngine {

    private var model: LlamaModel? = null
    private var loadedPath: String? = null
    var lastTokensPerSecond: Float = 0f
        private set

    fun isSupported(): Boolean = Build.SUPPORTED_64_BIT_ABIS.any { it == "arm64-v8a" }

    @Synchronized
    fun ensureLoaded(spec: OnDeviceModelSpec, file: File) {
        if (!isSupported()) {
            throw IllegalStateException(
                "GGUF-движок работает только на 64-битном ARM (arm64-v8a). " +
                    "Этот телефон не подходит — выберите модель .task или облако."
            )
        }
        val path = file.absolutePath
        if (model?.isLoaded == true && loadedPath == path) return
        close()

        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        DebugLog.i("GGUF: загрузка ${spec.id} ($path), threads=$threads")
        try {
            model = runBlocking {
                Llama.loadModel(
                    modelPath = path,
                    config = LlamaConfig(contextSize = CONTEXT_SIZE, threads = threads)
                )
            }
            loadedPath = path
            DebugLog.i("GGUF: загружена ${spec.id}")
        } catch (t: Throwable) {
            model = null
            loadedPath = null
            throw Exception(
                "Не удалось загрузить GGUF «${spec.title}»: ${t.message ?: t.javaClass.simpleName}. " +
                    "Нужно ≥${spec.minRamGb} ГБ RAM; возможно, архитектура модели не поддерживается движком.",
                t
            )
        }
    }

    @Synchronized
    fun generate(spec: OnDeviceModelSpec, file: File, system: String, user: String): String {
        ensureLoaded(spec, file)
        val m = model ?: throw IllegalStateException("GGUF-модель не загружена")
        try {
            val result = runBlocking {
                Llama.complete(m, user, system, spec.maxTokens)
            }
            lastTokensPerSecond = result.tokensPerSecond
            DebugLog.i(
                "GGUF: ${result.tokensGenerated} ток, %.1f ток/с, prompt-eval ${result.promptEvalTimeMs} мс"
                    .format(result.tokensPerSecond)
            )
            val text = AiText.clean(result.text)
            if (text.isBlank()) throw Exception("Пустой ответ GGUF-модели")
            return text
        } catch (t: Throwable) {
            throw Exception("Ошибка генерации GGUF: ${t.message ?: t.javaClass.simpleName}", t)
        }
    }

    @Synchronized
    fun close() {
        try {
            model?.let { Llama.releaseModel(it) }
        } catch (e: Throwable) {
            DebugLog.i("GGUF close: ${e.message}")
        }
        model = null
        loadedPath = null
    }

    companion object {
        /** Промпт с трендами ≈ 1–1.5k токенов + ответ до ~800. */
        private const val CONTEXT_SIZE = 4096
    }
}
