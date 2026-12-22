package com.example.obdaiscanner

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.text.util.LinkifyCompat

/** Тексты инструкций и хелперы ошибок (ссылки / копирование). */
object AppGuide {

    const val HF_TOKENS_URL = "https://huggingface.co/settings/tokens"
    const val HF_HOME = "https://huggingface.co"

    fun localModelGuide(licenseUrl: String? = null): String = buildString {
        appendLine("ЛОКАЛЬНАЯ НЕЙРОСЕТЬ — КАК СКАЧАТЬ")
        appendLine()
        appendLine("Без Hugging Face токена будет ошибка HTTP 401.")
        appendLine("Токен бесплатный.")
        appendLine()
        appendLine("Шаг 1. Аккаунт")
        appendLine("• Откройте сайт huggingface.co")
        appendLine("• Зарегистрируйтесь (Sign Up) или войдите")
        appendLine()
        appendLine("Шаг 2. Лицензия модели")
        appendLine("• Откройте страницу выбранной модели")
        if (!licenseUrl.isNullOrBlank()) {
            appendLine("• Сейчас выбрана: $licenseUrl")
        }
        appendLine("• Нажмите «Agree and access» или «Request access»")
        appendLine("  Gemma 3 4B и часть Gemma — gated: без одобрения HF пишет")
        appendLine("  «not in the authorized list» — это нормально, запросите доступ на странице модели")
        appendLine()
        appendLine("Шаг 3. Токен")
        appendLine("• Сайт → Settings → Access Tokens")
        appendLine("• Create new token → тип Read")
        appendLine("• Скопируйте токен (начинается с hf_)")
        appendLine()
        appendLine("Шаг 4. В приложении → Настройки")
        appendLine("• Вставьте токен в поле «HF токен»")
        appendLine("• Нажмите «Сохранить HF-токен»")
        appendLine("• Выберите модель (для Magic 5 Pro — Qwen 1.5B)")
        appendLine("• Нажмите «Скачать» (Wi‑Fi, 0.3–2.5 ГБ)")
        appendLine("• Провайдер → «Локальная нейросеть» → Сохранить")
        appendLine("• Меню → AI / диагностика → «Запустить AI-анализ»")
        appendLine()
        appendLine("Если вылетает на главный экран — модель слишком тяжёлая,")
        appendLine("возьмите Gemma 3 270M или 1B INT4.")
        appendLine()
        appendLine("ОБЛАЧНЫЙ AI (без скачивания)")
        appendLine("• Настройки → провайдер Groq / Gemini / OpenRouter")
        appendLine("• Вставьте API-ключ провайдера → Сохранить")
        appendLine("• AI / диагностика → Запустить AI-анализ")
        appendLine()
        appendLine("ОБЩИЙ ПОРЯДОК ДИАГНОСТИКИ")
        appendLine("1) Подключение или Демо")
        appendLine("2) Все датчики → Скан / Опрос")
        appendLine("3) Ошибки (DTC) · Сервис (процедуры блока)")
        appendLine("4) Настройки AI (один раз) → AI / диагностика")
    }

    fun shortGuide(): String =
        "1) HF-аккаунт → Accept лицензии модели\n" +
            "2) Access Tokens (Read) → скопировать hf_...\n" +
            "3) Настройки → вставить токен → Сохранить\n" +
            "4) Выбрать модель → Скачать → провайдер «Локальная нейросеть»\n" +
            "5) AI / диагностика → Запустить анализ"

    fun downloadErrorText(error: CharSequence, spec: OnDeviceModelSpec): String = buildString {
        appendLine(error.toString().trim())
        appendLine()
        appendLine("———")
        appendLine("Модель: ${spec.title} (${spec.id})")
        appendLine("Страница (Agree): ${spec.licenseUrl}")
        appendLine("Токены HF: $HF_TOKENS_URL")
        appendLine("Скачать вручную:")
        spec.downloadUrls().forEach { appendLine(it) }
        if (spec.githubAssets.size > 1) {
            appendLine("Части GitHub скачать все и склеить по порядку (copy /b part1+part2+... в ${spec.fileName}).")
        }
    }

    fun setLinkifiedText(tv: TextView, text: CharSequence) {
        tv.text = text
        LinkifyCompat.addLinks(tv, Linkify.WEB_URLS)
        tv.movementMethod = LinkMovementMethod.getInstance()
        tv.linksClickable = true
        tv.setTextIsSelectable(true)
    }

    fun copyText(context: Context, label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, "Скопировано в буфер", Toast.LENGTH_SHORT).show()
    }

    fun openUrl(context: Context, url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(context, "Не удалось открыть браузер", Toast.LENGTH_SHORT).show()
        }
    }

    fun showLocalModelDialog(activity: AppCompatActivity, licenseUrl: String? = null) {
        val msg = localModelGuide(licenseUrl)
        ObdDialogs.appCompatBuilder(activity)
            .setTitle("Инструкция")
            .setMessage(msg)
            .setPositiveButton("Открыть токены HF") { _, _ ->
                openUrl(activity, HF_TOKENS_URL)
            }
            .setNeutralButton("Страница модели") { _, _ ->
                openUrl(activity, licenseUrl ?: HF_HOME)
            }
            .setNegativeButton("Закрыть", null)
            .create()
            .also { ObdDialogs.ensureReadable(it) }
            .show()
    }

    fun showDownloadErrorDialog(activity: AppCompatActivity, errorBody: String, spec: OnDeviceModelSpec) {
        val tv = TextView(activity).apply {
            setPadding(48, 24, 48, 8)
            textSize = 13f
            setTextIsSelectable(true)
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, R.color.obd_dialog_text))
        }
        setLinkifiedText(tv, errorBody)
        ObdDialogs.appCompatBuilder(activity)
            .setTitle("Ошибка скачивания")
            .setView(tv)
            .setPositiveButton("Копировать") { _, _ ->
                copyText(activity, "download_error", errorBody)
            }
            .setNeutralButton("Модель HF") { _, _ ->
                openUrl(activity, spec.licenseUrl)
            }
            .setNegativeButton("Токены") { _, _ ->
                openUrl(activity, HF_TOKENS_URL)
            }
            .create()
            .also { ObdDialogs.ensureReadable(it) }
            .show()
    }

    fun showAboutDialog(activity: AppCompatActivity) {
        ObdDialogs.appCompatBuilder(activity)
            .setTitle("OBD AI Scanner")
            .setMessage(
                "Диагностика OBD-II + AI.\n\n" +
                    "• Подключение ELM327 / Демо\n" +
                    "• Датчики, график, DTC\n" +
                    "• Локальная нейросеть (нужен HF-токен)\n" +
                    "• Облачные API: Groq, Gemini, OpenRouter…\n\n" +
                    "Инструкция по модели — в Настройках."
            )
            .setPositiveButton("Настройки") { _, _ ->
                activity.startActivity(Intent(activity, SettingsActivity::class.java))
            }
            .setNegativeButton("OK", null)
            .create()
            .also { ObdDialogs.ensureReadable(it) }
            .show()
    }
}
