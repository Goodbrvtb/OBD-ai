package com.example.obdaiscanner

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/** Скачивание / хранение on-device моделей (.task и .gguf) в filesDir/models. */
class OnDeviceModelStore(context: Context) {

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val modelsDir = File(app.filesDir, "models").also { it.mkdirs() }
    private val cancelFlag = AtomicBoolean(false)

    fun selectedId(): String {
        val saved = prefs.getString(KEY_SELECTED, null)
        if (!saved.isNullOrBlank()) return saved
        val rec = DeviceAiHints.defaultModelId(app)
        prefs.edit().putString(KEY_SELECTED, rec).apply()
        return rec
    }

    fun setSelectedId(id: String) {
        prefs.edit().putString(KEY_SELECTED, id).apply()
    }

    fun hfToken(): String = prefs.getString(KEY_HF_TOKEN, "").orEmpty().trim()

    fun setHfToken(token: String) {
        prefs.edit().putString(KEY_HF_TOKEN, token.trim()).apply()
    }

    fun selectedSpec(): OnDeviceModelSpec = OnDeviceModelCatalog.byId(selectedId())

    fun localFile(spec: OnDeviceModelSpec = selectedSpec()): File =
        File(modelsDir, spec.fileName)

    fun isDownloaded(spec: OnDeviceModelSpec = selectedSpec()): Boolean {
        val f = localFile(spec)
        return f.exists() && f.length() > MIN_VALID_BYTES
    }

    fun statusText(spec: OnDeviceModelSpec = selectedSpec()): String {
        val f = localFile(spec)
        return when {
            !f.exists() -> "Не скачана (${spec.sizeLabel()})"
            f.length() < MIN_VALID_BYTES -> "Файл повреждён / неполный"
            else -> "Готова · ${"%.0f".format(f.length() / (1024.0 * 1024.0))} МБ на устройстве"
        }
    }

    fun cancelDownload() {
        cancelFlag.set(true)
    }

    /**
     * Скачивание с HF-токеном (нужен для Gemma и многих litert-community).
     * Редиректы обрабатываются вручную — иначе Authorization теряется.
     */
    fun download(
        spec: OnDeviceModelSpec,
        onProgress: (percent: Int, downloaded: Long, total: Long) -> Unit
    ) {
        cancelFlag.set(false)
        val token = hfToken()
        if (token.isBlank() && spec.needsToken) {
            throw Exception(
                "Нужен Hugging Face токен.\n" +
                    "1) huggingface.co → Sign up\n" +
                    "2) Примите лицензию модели (кнопка Agree на странице репо)\n" +
                    "3) Settings → Access Tokens → New token (Read)\n" +
                    "4) Вставьте токен в поле ниже и Сохраните\n" +
                    "Страница модели: ${spec.licenseUrl}"
            )
        }

        val dest = localFile(spec)
        val part = File(dest.absolutePath + ".part")
        var existing = if (part.exists()) part.length() else 0L

        val urls = spec.downloadUrls()
        var lastError: Exception? = null

        for (startUrl in urls) {
            try {
                downloadFromUrl(startUrl, token, part, existing, spec, onProgress)
                // успех
                if (part.length() < MIN_VALID_BYTES) {
                    part.delete()
                    throw Exception("Скачан слишком маленький файл (${part.length()} байт)")
                }
                if (dest.exists()) dest.delete()
                if (!part.renameTo(dest)) {
                    part.copyTo(dest, overwrite = true)
                    part.delete()
                }
                setSelectedId(spec.id)
                onProgress(100, dest.length(), dest.length())
                return
            } catch (e: Exception) {
                lastError = e
                DebugLog.w("download fail $startUrl: ${e.message}")
                if (cancelFlag.get()) throw e
                // при 401/403 нет смысла пробовать зеркало без доступа — но зеркало иногда открыто
                val msg = e.message.orEmpty()
                if (msg.contains("отменено", ignoreCase = true)) throw e
            }
        }
        throw lastError ?: Exception("Не удалось скачать модель")
    }

    private fun downloadFromUrl(
        startUrl: String,
        token: String,
        part: File,
        existingIn: Long,
        spec: OnDeviceModelSpec,
        onProgress: (Int, Long, Long) -> Unit
    ) {
        var existing = existingIn
        val conn = openAuthenticated(startUrl, token, existing)
        val code = conn.responseCode
        val errBody = if (code !in 200..299 && code != 206) {
            conn.errorStream?.bufferedReader()?.readText()?.take(280).orEmpty()
        } else ""

        when {
            code == 401 || code == 403 -> {
                conn.disconnect()
                val gated = errBody.contains("restricted", true) ||
                    errBody.contains("authorized list", true) ||
                    errBody.contains("ask for access", true)
                throw Exception(
                    if (gated) {
                        "HTTP $code: модель закрыта (gated) — ваш аккаунт не в списке доступа.\n" +
                            "1) Войдите на Hugging Face тем же аккаунтом, что и HF-токен\n" +
                            "2) Откройте ${spec.licenseUrl}\n" +
                            "3) Нажмите «Request access» / «Agree and access» и дождитесь одобрения (иногда мгновенно, иногда вручную)\n" +
                            "4) Повторите скачивание с тем же токеном\n" +
                            "Пока нет доступа — выберите Qwen2.5 1.5B или Gemma 3 270M/1B.\n" +
                            errBody.take(200)
                    } else {
                        "HTTP $code: нет доступа к модели.\n" +
                            "• Проверьте HF-токен (Read)\n" +
                            "• Откройте ${spec.licenseUrl} и нажмите Agree/Access\n" +
                            errBody.take(120)
                    }
                )
            }
            code !in 200..299 && code != 206 -> {
                conn.disconnect()
                throw Exception("HTTP $code: ${errBody.ifBlank { "ошибка сервера" }}")
            }
        }

        val totalFromHeader = conn.getHeaderField("Content-Length")?.toLongOrNull()
        val total = when {
            code == 206 && totalFromHeader != null -> existing + totalFromHeader
            code == 206 -> spec.sizeBytes
            totalFromHeader != null && totalFromHeader > 0 -> totalFromHeader
            else -> spec.sizeBytes
        }
        if (code != 206) {
            existing = 0L
            if (part.exists()) part.delete()
        }

        try {
            conn.inputStream.use { input ->
                FileOutputStream(part, existing > 0).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var downloaded = existing
                    var lastPct = -1
                    var lastCb = 0L
                    while (true) {
                        if (cancelFlag.get()) throw Exception("Скачивание отменено")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        val pct = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else 0
                        // не чаще 200 мс — меньше нагрузка на UI / Honor
                        if (pct != lastPct && now - lastCb >= 200) {
                            lastPct = pct
                            lastCb = now
                            onProgress(pct, downloaded, total)
                        }
                    }
                    out.fd.sync()
                    onProgress(100, downloaded, total.coerceAtLeast(downloaded))
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Ручные редиректы с сохранением Authorization (HF → CDN). */
    private fun openAuthenticated(url: String, token: String, existing: Long): HttpURLConnection {
        var current = url
        repeat(8) {
            if (cancelFlag.get()) throw Exception("Скачивание отменено")
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 45_000
                readTimeout = 180_000
                setRequestProperty("User-Agent", "OBD-AI-Scanner/1.0 (Android; HF)")
                setRequestProperty("Accept", "*/*")
                // HF принимает и Bearer, и token; для публичных GGUF токен не обязателен
                if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
                if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
            }
            val code = conn.responseCode
            if (code in REDIRECTS) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw Exception("Редирект без Location ($code)")
                current = if (loc.startsWith("http")) loc else URL(URL(current), loc).toString()
                // на CDN иногда токен не нужен, но оставляем — не мешает
                return@repeat
            }
            return conn
        }
        throw Exception("Слишком много редиректов")
    }

    fun delete(spec: OnDeviceModelSpec = selectedSpec()) {
        localFile(spec).delete()
        File(localFile(spec).absolutePath + ".part").delete()
    }

    companion object {
        private const val PREFS = "obd_ondevice_model"
        private const val KEY_SELECTED = "selected_model_id"
        private const val KEY_HF_TOKEN = "hf_token"
        private const val MIN_VALID_BYTES = 10L * 1024L * 1024L
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
    }
}
